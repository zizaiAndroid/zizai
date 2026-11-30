/*
 * Copyright (C) 2026 Zizai contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.zizai.ime

import android.inputmethodservice.InputMethodService
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.dictate.DictateController
import dev.patrickgold.florisboard.lib.FlorisLocale
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.keyboard.KeyData
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.text.key.KeyCode
import dev.patrickgold.florisboard.ime.text.key.KeyType
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.florisboard.nlpManager
import io.zizai.han.candidate.CandidateEngine
import io.zizai.han.candidate.HomophoneFilter
import io.zizai.han.candidate.ScriptFilter
import dev.patrickgold.florisboard.subtypeManager
import io.zizai.ZizaiPrefs
import io.zizai.han.session.DefaultHanSession
import io.zizai.han.session.HanSession
import io.zizai.han.session.HanSettings
import io.zizai.han.session.Key
import io.zizai.han.session.KeyResult
import io.zizai.han.session.KeyStroke
import io.zizai.han.session.ResetReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * The single entry point for Zizai's Chinese input in the IME service (docs/IMPLEMENTATION_PLAN.md P1-11).
 * Every upstream hook is one `// ZIZAI-HOOK:` line calling into this class; with no Chinese Pinyin subtype
 * active and no hardware keyboard in use, it changes nothing.
 *
 * The hardware keyboard (through [KeyRouter]) and the touch keyboard (through `KeyboardManager` hooks)
 * drive the same [HanSession], so both get the same candidates, segmentation and paging (P1-16).
 */
class ZizaiIme(private val ims: InputMethodService) : KeyRouterHost {
    init {
        current = this
    }

    private val subtypeManager by ims.subtypeManager()
    private val nlpManager by ims.nlpManager()
    private val keyboardManager by ims.keyboardManager()
    private val editorInstance by ims.editorInstance()
    private val appPrefs by FlorisPreferenceStore
    // A getter, not lazy: before the first unlock this is a stand-in, and the service outlives the unlock.
    private val prefs: ZizaiPrefs get() = ZizaiPrefs.get(ims)
    private val editor = EditorBridge(ims)
    private val hardware = HardwareMode(ims)
    private val router = KeyRouter(this)

    /** The session, rebuilt when the lexicon changes (the modern pack was installed or deleted, P1-08). */
    private val sessions = MutableStateFlow<HanSession?>(null)
    private var sessionGeneration = -1
    private var sessionLanguage: ZizaiPrefs.TypingLanguage? = null

    private val session: HanSession
        get() {
            val generation = HanAssets.generation.value
            val language = typingLanguage()
            val existing = sessions.value
            if (existing != null && generation == sessionGeneration && language == sessionLanguage) return existing
            existing?.reset(ResetReason.MODE_SWITCH)
            val cantonese = runCatching { HanAssets.cantonese(ims) }.getOrNull()
            // Typing Cantonese: the Cantonese lexicon is the main one, and the parser follows it (P3-01).
            val yue = language == ZizaiPrefs.TypingLanguage.CANTONESE && cantonese != null
            val lexicon = if (yue) cantonese!! else HanAssets.lexicon(ims)
            val learned = if (yue) HanUserDictionary.cantonese.get(ims) else HanUserDictionary.get(ims)
            val engine = CandidateEngine(lexicon, learned)
            return DefaultHanSession(lexicon, engine, settings = ::settings, editor = editor, cantonese = cantonese).also {
                sessionGeneration = generation
                sessionLanguage = language
                sessions.value = it
            }
        }

    private fun settings() = HanSettings(
        pageSize = prefs.pageSize,
        fullWidthPunctuation = prefs.fullWidthPunctuation,
        learning = learningAllowed(),
        scheme = prefs.scheme,
        fuzzy = prefs.fuzzy,
        flipCantonese = appPrefs.dictate.activeInputLanguage.get().startsWith("yue"),
        compact = prefs.compactKeyboard,
        lazySounds = prefs.lazySounds,
        // Cantonese is written in Traditional characters (係, 嚟); the Simplified default would hide them.
        filter = if (typingLanguage() == ZizaiPrefs.TypingLanguage.CANTONESE) {
            HomophoneFilter(script = ScriptFilter.TRADITIONAL)
        } else {
            HomophoneFilter()
        },
    )

    /** Never learn in incognito mode, password fields, or fields that ask for no personalized learning. */
    private fun learningAllowed(): Boolean {
        if (keyboardManager.activeState.isIncognitoMode) return false
        val info = ims.currentInputEditorInfo ?: return false
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        return KeyRouter.isTextField(info)
    }

    override var chineseMode: Boolean = true
        set(value) {
            field = value
            renderPill()
        }

    /**
     * Whether the key left of the space bar is ours to act on: with Chinese as the only language there
     * is nothing to switch to, so its first tap adds English. English is upstream's own language, with
     * its suggestions, autocorrect and glide typing, which the Pinyin language can't offer.
     */
    fun ownsLanguageKey(): Boolean = chineseSubtype && subtypeManager.subtypes.size == 1

    /**
     * The language key names the active language instead of showing a globe: 中 for Chinese, EN for
     * English, and a short tag for the rest (see [shortLanguageLabel]). With Chinese alone it reads 中,
     * and its first tap adds English.
     */
    fun languageKeyLabel(): String = shortLanguageLabel(subtypeManager.activeSubtype.primaryLocale.languageTag())

    /** From `KeyboardManager.handleLanguageSwitch`; true when it added English and switched to it. */
    fun onLanguageKey(): Boolean = guard(false) {
        if (!ownsLanguageKey()) return@guard false
        val english = subtypeManager.getSubtypePresetForLocale(FlorisLocale.from("en", "US"))?.toSubtype()
            ?: return@guard false
        if (session.isActive) commitRawComposition()
        subtypeManager.addSubtype(english)
        // The list is saved asynchronously; switch once English is in it.
        (ims as LifecycleOwner).lifecycleScope.launch {
            val added = subtypeManager.subtypesFlow.first { list -> list.any { it.primaryLocale.language == "en" } }
            added.firstOrNull { it.primaryLocale.language == "en" }?.let { subtypeManager.switchToSubtypeById(it.id) }
        }
        true
    }

    // ---- Hooks ----

    /** After the upstream root view is added to the window's content. */
    fun attach(content: ViewGroup) {
        hardware.attach(content)
        hardware.pill.setOnClickListener {
            if (sessionActive) commitRawComposition()
            chineseMode = !chineseMode
        }
        (ims as LifecycleOwner).lifecycleScope.launch {
            session // create it, so the flow below has one to follow
            @OptIn(ExperimentalCoroutinesApi::class)
            val ui = sessions.filterNotNull().flatMapLatest { it.ui }
            combine(ui, DictateController.state) { ui, _ -> ui }.collect {
                renderPanel()
                renderPill()
                nlpManager.refreshCandidates()
            }
        }
        // Upstream's word suggestions, for the panel while nothing Chinese is composing: in hardware mode
        // the Smartbar is hidden with the rest of the keyboard, so English typed on a physical keyboard
        // used to get its suggestions computed and shown nowhere.
        (ims as LifecycleOwner).lifecycleScope.launch {
            nlpManager.activeCandidatesFlow.collect { renderPanel() }
        }
        // The pill names the language, which Shift (or the language key) may have just switched.
        (ims as LifecycleOwner).lifecycleScope.launch {
            subtypeManager.activeSubtypeFlow.collect { renderPill() }
        }
        // One Smartbar button per transcription provider that is set up (see ProviderActions).
        (ims as LifecycleOwner).lifecycleScope.launch {
            // Not before the settings have loaded: ProviderActions.sync would read the defaults.
            (ims.applicationContext as? dev.patrickgold.florisboard.FlorisApplication)
                ?.preferenceStoreLoaded?.first { it } ?: return@launch
            SuggestionToggles.sync() // before the providers, so the two writes cannot race
            appPrefs.dictate.providerAccounts.asFlow().collect { io.zizai.dictate.ProviderActions.sync(ims) }
        }
    }

    /**
     * What the floating panel shows in hardware mode: the cheat sheet while it is up, the session's
     * candidates while it composes or flips, and otherwise upstream's word suggestions, tappable.
     */
    private fun renderPanel() {
        if (cheatSheetShown) return
        when {
            !hardware.active -> hardware.panel.render(io.zizai.han.session.HanUiState.Idle)
            session.isActive -> hardware.panel.render(session.ui.value)
            else -> hardware.panel.renderWords(panelWords(), numbered = numberedWords().isNotEmpty()) {
                keyboardManager.commitCandidate(it)
            }
        }
        if (hardware.active) hardware.position()
    }

    /** Esc turned the numbers off for the word being typed; they come back with the next word. */
    private var wordNumbersOff = false

    /**
     * The words digits pick from, as the panel numbers them: only while a word is being typed, so a
     * digit after a space, or anywhere else, still types itself.
     */
    private fun numberedWords(): List<SuggestionCandidate> {
        if (!hardware.active || cheatSheetShown || session.isActive) return emptyList()
        if (editorInstance.textCompletionWouldReplace().isEmpty()) {
            wordNumbersOff = false
            return emptyList()
        }
        if (wordNumbersOff) return emptyList()
        return panelWords().take(CandidatePanel.MAX_WORDS)
    }

    override fun pickWord(index: Int): Boolean = guard(false) {
        val word = numberedWords().getOrNull(index) ?: return@guard false
        keyboardManager.commitCandidate(word)
        true
    }

    override fun hideWordNumbers(): Boolean {
        if (numberedWords().isEmpty()) return false
        wordNumbersOff = true
        renderPanel()
        return true
    }

    /** Upstream's suggestions for the panel; none in a password field, where the strip never echoes typing. */
    private fun panelWords(): List<SuggestionCandidate> {
        val info = editorInfo ?: return emptyList()
        if (KeyRouter.isPasswordField(info)) return emptyList()
        return nlpManager.activeCandidates.filter { it !is HanSuggestionCandidate }
    }

    /**
     * The subtype upstream should compute word suggestions with, when it is not the active one: English
     * while the Pinyin or Jyutping language is in 英 mode. Their suggestion provider is upstream's Han
     * shape-based one, which offers Chinese for Latin letters, so English typed in 英 mode got the wrong
     * candidates or none. Null leaves upstream's choice alone.
     */
    fun suggestionSubtype(): Subtype? {
        if (!chineseSubtype || chineseMode) return null
        subtypeManager.subtypes.firstOrNull { it.primaryLocale.language == "en" }?.let { return it }
        return englishPreset ?: subtypeManager.getSubtypePresetForLocale(FlorisLocale.from("en", "US"))
            ?.toSubtype()?.also { englishPreset = it }
    }

    private var englishPreset: Subtype? = null

    fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (prefs.hardwareMode == ZizaiPrefs.HardwareModeSetting.TOUCH && !session.isActive) return false
        return guard(false) { router.onKeyDown(keyCode, event) }
    }

    fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean = guard(false) { router.onKeyUp(keyCode, event) }

    /** The window stays shown in hardware mode (spike S2: the microphone needs it). */
    val keepsWindowShown: Boolean get() = hardware.active

    /** Returns true when hardware mode supplied the insets. */
    fun computeInsets(outInsets: InputMethodService.Insets): Boolean {
        if (!hardware.active) return false
        hardware.computeInsets(outInsets)
        return true
    }

    fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo) {
        if (hardware.active) hardware.onUpdateCursorAnchorInfo(info)
    }

    /**
     * Returns true when upstream must not reconcile the selection: while the session owns the composing
     * text (spike S1 showed upstream's reconciliation duplicating it). Otherwise upstream keeps tracking, or
     * its idea of the selection goes stale (it showed the prompt strip for a selection that wasn't there). If the app dropped
     * our composition (it cleared the field, say), the session resets instead of fighting it.
     */
    fun onUpdateSelection(candidatesStart: Int): Boolean {
        val echo = editor.consumeUpdate()
        if (!echo && session.isActive && candidatesStart < 0) {
            session.reset(ResetReason.COMPOSITION_LOST)
        }
        return session.isActive
    }

    fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        io.zizai.app.SmartbarActionsShortcut.consumePending(ims) // the settings entry asked for the editor
        if (!restarting) {
            resetAll(ResetReason.FIELD_CHANGED)
            editor.onNewField()
        }
    }

    /** A tap in the editor: back to the touch keyboard, unless the user always wants hardware mode. */
    fun onViewClicked() {
        if (session.isActive) commitRawComposition()
        if (prefs.hardwareMode != ZizaiPrefs.HardwareModeSetting.HARDWARE) hardware.exit()
    }

    /** API 34+: a finger or stylus in the editor means touch mode. */
    fun onUpdateEditorToolType(toolType: Int) {
        if (toolType == MotionEvent.TOOL_TYPE_FINGER || toolType == MotionEvent.TOOL_TYPE_STYLUS) onViewClicked()
    }

    fun onFinishInputView() {
        proofread = null // suspects belong to the field they were found in
        resetAll(ResetReason.FIELD_CHANGED)
        hardware.exit()
    }

    // ---- Touch path (P1-16) ----

    /** From `KeyboardManager.onInputKeyUp`; true when the session took the key. */
    fun onTouchKey(data: KeyData): Boolean = guard(false) {
        if (io.zizai.dictate.ProviderActions.onKey(data)) return@guard true // a provider button on the Smartbar
        if (SuggestionToggles.onKey(data, ims)) return@guard true // completions/autocorrect switch on the Smartbar
        val info = editorInfo ?: return@guard false
        if (!session.isActive && !(chineseSubtype && chineseMode && KeyRouter.isTextField(info))) return@guard false
        val stroke = when {
            data.code == KeyCode.DELETE -> KeyStroke(Key.BACKSPACE)
            data.code == KeyCode.SPACE -> KeyStroke(Key.SPACE)
            data.code == KeyCode.ENTER -> KeyStroke(Key.ENTER)
            // A real character key has its character as the code; actions (the Smartbar's settings gear,
            // say) have negative codes even when typed CHARACTER, and their text is a name ("settings").
            data.type == KeyType.CHARACTER && data.code > 0 -> {
                val text = data.asString(isForDisplay = false)
                if (text.isEmpty()) return@guard false
                val cp = text.codePointAt(0)
                KeyStroke(Key.CHAR, cp, shift = Character.isUpperCase(cp))
            }
            else -> return@guard false
        }
        dispatch(stroke, fromHardware = false)
    }

    /**
     * The Smartbar's candidates while the session composes or flips; when idle after a Chinese character
     * in Chinese mode, the 改 chip that flips it (P1-18). Null lets upstream assemble its own.
     */
    fun touchCandidates(): List<SuggestionCandidate>? {
        if (!session.isActive) {
            stripOffset = 0
            stripHistory.clear()
            return flipChip()?.let(::listOf)
        }
        // A new composition (or flip) starts at the first window.
        val key = session.ui.value.let { "${it.mode}|${it.preedit}|${it.toneFilter}" }
        if (key != stripKey) {
            stripKey = key
            stripOffset = 0
            stripHistory.clear()
        }
        // P2-05: up to ten candidates at a time, drawn by HanCandidateStrip in one row with ◂ and ▸, so
        // every homophone can be reached by touch. The tone filter stays on Tab for hardware keyboards.
        val pulled = session.peekCandidates(stripOffset + TOUCH_CANDIDATES + 1)
        val window = pulled.drop(stripOffset).take(TOUCH_CANDIDATES)
        return buildList {
            if (stripOffset > 0) add(HanSuggestionCandidate("◂", HanSuggestionCandidate.PREVIOUS_CHIP))
            window.forEachIndexed { i, c -> add(HanSuggestionCandidate(c.text, stripOffset + i)) }
            if (pulled.size > stripOffset + TOUCH_CANDIDATES) add(HanSuggestionCandidate("▸", HanSuggestionCandidate.NEXT_CHIP))
        }
    }

    private var stripOffset = 0
    private var stripKey = ""

    /** Where each earlier window started, for ◂: windows differ in size with how many words fit. */
    private val stripHistory = ArrayDeque<Int>()

    /** How many candidates the strip last fitted on screen; ▸ continues after them. */
    @Volatile var stripShown = TOUCH_CANDIDATES

    private fun flipChip(): SuggestionCandidate? {
        if (hardware.active || !chineseSubtype || !chineseMode) return null
        val before = editor.textBeforeCursor(2)?.toString() ?: return null
        if (before.isEmpty()) return null
        val cp = before.codePointBefore(before.length)
        if (!io.zizai.zhtext.ZhText.isHan(cp)) return null
        return HanSuggestionCandidate("改 " + String(Character.toChars(cp)), HanSuggestionCandidate.FLIP_CHIP)
    }

    /** From `KeyboardManager.commitCandidate`; true when it was one of ours. */
    fun onTouchCandidate(candidate: SuggestionCandidate): Boolean = guard(false) {
        val han = candidate as? HanSuggestionCandidate ?: return@guard false
        when (han.index) {
            HanSuggestionCandidate.FLIP_CHIP -> {
                dispatch(KeyStroke(Key.FLIP), fromHardware = false)
                nlpManager.refreshCandidates()
                return@guard true
            }
            HanSuggestionCandidate.NEXT_CHIP -> {
                stripHistory.addLast(stripOffset)
                stripOffset += stripShown.coerceAtLeast(1)
                nlpManager.refreshCandidates()
                return@guard true
            }
            HanSuggestionCandidate.PREVIOUS_CHIP -> {
                stripOffset = stripHistory.removeLastOrNull() ?: 0
                nlpManager.refreshCandidates()
                return@guard true
            }
        }
        val size = prefs.pageSize
        (session.onCandidateTapped(han.index / size, han.index % size) as? KeyResult.Handled)?.let { editor.apply(it.edits) }
        verifyReconversion()
        true
    }

    // ---- KeyRouterHost ----

    override val editorInfo: EditorInfo? get() = ims.currentInputEditorInfo
    override val flipKey: Int get() = prefs.flipKey
    override val pushToTalkKey: Int get() = prefs.pushToTalkKey
    override val suspectKey: Int get() = prefs.suspectKey
    override fun bypassed(packageName: String?): Boolean = packageName != null && packageName in prefs.bypassPackages

    override val chineseSubtype: Boolean
        get() = subtypeManager.activeSubtype.primaryLocale.languageTag().lowercase().let {
            (it.startsWith("zh") && "pinyin" in it) || "jyutping" in it
        }

    /** The language Shift last switched away from, so the next tap goes back to it. */
    private var shiftLeftSubtype: Long? = null

    override fun onShiftTap() {
        if (session.isActive) commitRawComposition()
        // In 英 within Chinese, Shift goes back to 中 first.
        if (chineseSubtype && !chineseMode) {
            chineseMode = true
            return
        }
        fun language(s: Subtype) = HardwareShortcuts.Language(s.id, HardwareShortcuts.isChineseTag(s.primaryLocale.languageTag()))
        val active = subtypeManager.activeSubtype
        val target = HardwareShortcuts.shiftTarget(language(active), subtypeManager.subtypes.map(::language), shiftLeftSubtype)
        if (target == null) {
            if (chineseSubtype) chineseMode = !chineseMode // Chinese alone: 中/英 as before
            return
        }
        shiftLeftSubtype = active.id
        chineseMode = true // arriving in Chinese means 中
        subtypeManager.switchToSubtypeById(target)
    }

    /** Cantonese when the active language is 粵語 (Jyutping), else what 中文 settings say for Pinyin's language. */
    private fun typingLanguage(): ZizaiPrefs.TypingLanguage =
        if ("jyutping" in subtypeManager.activeSubtype.primaryLocale.languageTag().lowercase()) {
            ZizaiPrefs.TypingLanguage.CANTONESE
        } else {
            prefs.typingLanguage
        }

    override val sessionActive: Boolean get() = session.isActive

    override fun dispatch(stroke: KeyStroke): Boolean = dispatch(stroke, fromHardware = true)

    private fun dispatch(stroke: KeyStroke, fromHardware: Boolean): Boolean = when (val r = KeyLatency.measure { session.onKey(stroke) }) {
        KeyResult.NotHandled -> false
        is KeyResult.Handled -> {
            if (fromHardware && session.isActive) enterHardwareMode()
            editor.apply(r.edits)
            verifyReconversion()
            !r.passThrough
        }
    }

    /**
     * After each flip step, read the text back (spike S3). An editor that didn't take the change is tried
     * once more with `replaceText` on API 34+; failing that, it gets the original back rather than a
     * mangled field (P1-18).
     */
    private fun verifyReconversion() {
        val ui = session.ui.value
        if (ui.mode != io.zizai.han.session.SessionMode.RECONVERTING) return
        if (editor.readsBack(ui.preedit)) return
        if (editor.replaceInstead(ui.preedit)) {
            Log.w("Zizai", "flip read-back mismatch; using replaceText in this field")
            return
        }
        Log.w("Zizai", "flip read-back mismatch; restoring the original")
        (session.onKey(KeyStroke(Key.ESCAPE)) as? KeyResult.Handled)?.let { editor.apply(it.edits) }
    }

    override fun commitRawComposition() {
        (session.commitRaw() as? KeyResult.Handled)?.let { editor.apply(it.edits) }
    }

    override fun enterHardwareMode() {
        if (prefs.hardwareMode == ZizaiPrefs.HardwareModeSetting.TOUCH || hardware.active) return
        hardware.enter()
        renderPill() // the language may have changed since it was last drawn
        renderPanel()
        // The first time: show the shortcuts once (P1-17 onboarding).
        if (!prefs.hardwareOnboardingShown) {
            prefs.hardwareOnboardingShown = true
            showCheatSheet()
        }
    }

    override fun toggleDictation() = DictateController.onMicClick(ims)

    override fun cancelDictation(): Boolean {
        if (DictateController.state.value !is DictateController.UiState.Recording) return false
        DictateController.cancelRecording()
        return true
    }

    override fun pushToTalk(down: Boolean) {
        if (down) DictateController.onPushToTalkDown(ims) else DictateController.onPushToTalkUp(ims, send = true)
    }

    override fun toggleFullWidth() {
        prefs.fullWidthPunctuation = !prefs.fullWidthPunctuation
    }

    private var cheatSheetShown = false

    override fun toggleCheatSheet() {
        if (cheatSheetShown) return hideCheatSheet()
        prefs.hardwareOnboardingShown = true // asked for it, so no need to show it unasked
        if (prefs.hardwareMode != ZizaiPrefs.HardwareModeSetting.TOUCH) hardware.enter()
        showCheatSheet()
    }

    override fun hideCheatSheet() {
        if (!cheatSheetShown) return
        cheatSheetShown = false
        renderPanel()
    }

    private fun showCheatSheet() {
        if (!hardware.active) return
        cheatSheetShown = true
        hardware.panel.showText(ims.getString(dev.patrickgold.florisboard.R.string.zizai__cheat_sheet))
        hardware.position()
    }

    // ---- Internals ----

    private fun resetAll(reason: ResetReason) {
        if (session.isActive) session.reset(reason)
        editor.resetUpdates()
        router.reset()
    }

    private fun renderPill() {
        val tag = subtypeManager.activeSubtype.primaryLocale.languageTag()
        hardware.pill.render(
            label = when {
                chineseSubtype -> if (chineseMode) "中" else "英"
                tag.lowercase().startsWith("en") -> "英"
                else -> shortLanguageLabel(tag)
            },
            recording = DictateController.state.value is DictateController.UiState.Recording,
            suspects = proofread?.suspects?.size ?: 0,
        )
    }

    // ---- Proofreading (P2-08) ----

    /** The last dictation's text, where it was inserted, and what the model found in it. */
    private class ProofreadSpan(val start: Int, val text: String, val suspects: MutableList<io.zizai.zhtext.Suspect>)

    private var proofread: ProofreadSpan? = null
    private var suspectIndex = -1
    private var proofreadJob: kotlinx.coroutines.Job? = null

    /** From the dictation sink, once [text] is in the editor. Asks the chosen model in the background. */
    fun onDictationCommitted(text: String) {
        if (!io.zizai.dictate.Proofreader.applies(prefs, text)) return
        val cursor = editor.cursorPosition()
        if (cursor < text.length) return
        val start = cursor - text.length
        proofreadJob?.cancel()
        proofreadJob = (ims as LifecycleOwner).lifecycleScope.launch {
            val found = io.zizai.dictate.Proofreader.check(prefs, text)
            proofread = if (found.isEmpty()) null else ProofreadSpan(start, text, found.toMutableList())
            suspectIndex = -1
            renderPill()
        }
    }

    /**
     * Selects the next suspect and opens the flip on it, the model's suggestions first. A suspect whose
     * text no longer reads back as it did (the user changed it, or the field moved on) is dropped; nothing
     * changes without the user confirming.
     */
    override fun nextSuspect(forward: Boolean): Boolean = guard(false) {
        val span = proofread ?: return@guard false
        if (session.isActive) return@guard false
        val et = ims.currentInputConnection?.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
        val full = et?.text?.toString() ?: return@guard false
        repeat(span.suspects.size) {
            if (span.suspects.isEmpty()) return@repeat
            suspectIndex = (suspectIndex + if (forward) 1 else -1).mod(span.suspects.size)
            val s = span.suspects[suspectIndex]
            val at = span.start + s.start - et.startOffset
            if (at < 0 || at + s.original.length > full.length || full.substring(at, at + s.original.length) != s.original) {
                span.suspects.removeAt(suspectIndex)
                suspectIndex -= 1
                return@repeat
            }
            val target = io.zizai.han.session.ReconversionTarget(
                s.original, span.start + s.start, span.start + s.end,
                before = span.text.substring(maxOf(0, s.start - 6), s.start),
                after = span.text.substring(s.end, minOf(span.text.length, s.end + 6)),
                preferred = s.suggestions,
            )
            val r = session.startReconversion(target)
            if (r is KeyResult.Handled) {
                enterHardwareMode()
                editor.apply(r.edits)
                verifyReconversion()
                renderPill()
                return@guard true
            }
        }
        if (span.suspects.isEmpty()) proofread = null
        renderPill()
        false
    }

    /** Any exception inside our code resets the session and lets the key through (P1-20). */
    private inline fun <T> guard(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        Log.e("Zizai", "key handling failed; resetting", e)
        runCatching { session.reset(ResetReason.ERROR) }
        router.reset()
        fallback
    }

    companion object {
        const val TOUCH_CANDIDATES = 10

        /**
         * A language's mark on the language key, from its BCP 47 tag: its own character where keyboards
         * have one (中, 粵, あ, 한), else the language code in capitals (EN, DE, FR).
         */
        fun shortLanguageLabel(tag: String): String {
            val t = tag.lowercase()
            val lang = t.substringBefore('-')
            return when {
                lang == "yue" || (lang == "zh" && ("-hk" in t || "jyut" in t || "yue" in t) && "pinyin" !in t) -> "粵"
                lang == "zh" -> "中"
                lang == "ja" -> "あ"
                lang == "ko" -> "한"
                else -> lang.uppercase().take(3)
            }
        }

        /** The live instance, for hooks in upstream classes that can't reach the service's field. */
        @Volatile var current: ZizaiIme? = null
            private set
    }
}
