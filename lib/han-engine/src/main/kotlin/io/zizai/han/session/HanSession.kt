/*
 * Copyright (C) 2026 Zizai contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.zizai.han.session

import io.zizai.han.candidate.Candidate
import io.zizai.han.candidate.CandidateEngine
import io.zizai.han.candidate.CandidateKind
import io.zizai.han.candidate.CandidatePager
import io.zizai.han.lexicon.LexiconReader
import io.zizai.han.parse.DoublePinyin
import io.zizai.han.parse.EdgeKind
import io.zizai.han.parse.JyutpingParser
import io.zizai.han.parse.PinyinParser
import io.zizai.han.parse.PinyinScheme
import io.zizai.han.parse.SyllableLattice
import io.zizai.han.reading.Cantonese
import io.zizai.han.reading.Mandarin
import io.zizai.han.reading.Pinyin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The IME-owned, synchronous Chinese composition session (ADR-2, docs/ARCHITECTURE.md §6.2). Both the
 * hardware keyboard and the touch keyboard drive the same session.
 */
interface HanSession {
    val ui: StateFlow<HanUiState>
    val isActive: Boolean get() = ui.value.mode != SessionMode.IDLE

    /** Synchronous; must stay under 2 ms at the 95th percentile. */
    fun onKey(stroke: KeyStroke): KeyResult
    fun onCandidateTapped(page: Int, index: Int): KeyResult

    /** The first [count] candidates across pages, for the touch keyboard's scrolling strip. */
    fun peekCandidates(count: Int): List<Candidate>
    fun startReconversion(target: ReconversionTarget): KeyResult

    /** Commits the composition as typed (Shift tap, switching to English). */
    fun commitRaw(): KeyResult
    fun reset(reason: ResetReason)
}

class DefaultHanSession(
    private val lexicon: LexiconReader,
    private val engine: CandidateEngine = CandidateEngine(lexicon),
    private val settings: () -> HanSettings = { HanSettings() },
    private val editor: EditorContext = EditorContext.None,
    /** Cantonese readings (han-yue.bin), for flipping Cantonese dictation (P2-10). */
    private val cantonese: LexiconReader? = null,
) : HanSession {
    private val state = MutableStateFlow(HanUiState.Idle)
    override val ui: StateFlow<HanUiState> = state.asStateFlow()

    private val punctuation = Punctuation { settings().punctuationStyle }

    private var mode = SessionMode.IDLE

    // Composition
    private val input = StringBuilder()
    private val selections = ArrayList<Selection>()
    private var lattice: SyllableLattice? = null
    private var pager: CandidatePager? = null
    private var page = 0
    private var highlight = 0
    private var toneFilter = 0
    private var grid: List<GridRow> = emptyList()
    private var gridEnd = 0
    private var gridRow = 0
    private var gridColumn = 0

    // Reconversion
    private var recon: Reconversion? = null

    private class Selection(val text: String, val consumed: String)
    /** A flip in progress; [wholeWord] for Ctrl+F2, whose options are words, not characters. */
    private class Reconversion(
        val target: ReconversionTarget,
        val syllables: List<Int>,
        var options: List<String>,
        var index: Int,
        val wholeWord: Boolean = false,
        /** Whose readings and homophones the flip uses: Mandarin, or Cantonese. */
        val lex: LexiconReader,
    )

    override fun onKey(stroke: KeyStroke): KeyResult = when (mode) {
        SessionMode.IDLE -> onIdleKey(stroke)
        SessionMode.COMPOSING -> onComposingKey(stroke)
        SessionMode.EXPANDED -> onExpandedKey(stroke)
        SessionMode.RECONVERTING -> onReconvertingKey(stroke)
    }

    override fun onCandidateTapped(page: Int, index: Int): KeyResult {
        if (mode == SessionMode.RECONVERTING) return pickReconversion(page * pageSize + index)
        val c = pager?.page(page)?.getOrNull(index) ?: return handled()
        return select(c)
    }

    override fun peekCandidates(count: Int): List<Candidate> {
        // While flipping: the options from the first, so a strip index is an option index.
        recon?.let { r -> return r.options.take(count).map { Candidate(it, 0, CandidateKind.CHAR, 0.0) } }
        val p = pager ?: return emptyList()
        val out = ArrayList<Candidate>(count)
        var i = 0
        while (out.size < count) {
            val pg = p.page(i++)
            if (pg.isEmpty()) break
            out += pg
        }
        return out.take(count)
    }

    override fun commitRaw(): KeyResult {
        if (mode == SessionMode.RECONVERTING) return confirmReconversion()
        if (mode == SessionMode.IDLE) return KeyResult.NotHandled
        return commitAll(selections.joinToString("") { it.text } + input)
    }

    override fun reset(reason: ResetReason) {
        clearComposition()
        recon = null
        mode = SessionMode.IDLE
        publish()
    }

    // ---- Idle ----

    private fun onIdleKey(s: KeyStroke): KeyResult {
        if (s.key == Key.FLIP && !s.alt && !s.meta) editor.selection()?.let { return reconvertSelection(it) }
        if (s.key == Key.FLIP && s.ctrl && !s.alt && !s.meta) return reconvertWordBeforeCursor()
        if (s.hasCommandModifier) return KeyResult.NotHandled
        return when (s.key) {
            Key.CHAR -> {
                val c = s.codePoint
                when {
                    c in 'a'.code..'z'.code && !s.shift -> {
                        input.append(c.toChar())
                        mode = SessionMode.COMPOSING
                        refresh()
                        handled(preeditEdit())
                    }
                    settings().fullWidthPunctuation && c < 128 ->
                        punctuation.convert(c.toChar(), editor.textBeforeCursor(1))
                            ?.let { handled(EditorEdit.Commit(it)) } ?: KeyResult.NotHandled
                    else -> KeyResult.NotHandled
                }
            }
            Key.FLIP -> reconvertBeforeCursor()
            else -> KeyResult.NotHandled
        }
    }

    private fun reconvertBeforeCursor(): KeyResult {
        val before = editor.textBeforeCursor(CONTEXT_UNITS + 2)?.toString() ?: return KeyResult.NotHandled
        val cursor = editor.cursorPosition()
        if (before.isEmpty() || cursor < 0) return KeyResult.NotHandled
        // Code points, not UTF-16 units, so Extension B characters flip whole.
        val cp = Character.codePointBefore(before, before.length)
        val len = Character.charCount(cp)
        val after = editor.textAfterCursor(CONTEXT_UNITS)?.toString().orEmpty()
        return startReconversion(
            ReconversionTarget(String(Character.toChars(cp)), cursor - len, cursor, before.dropLast(len), after),
        )
    }

    // ---- Composing ----

    private fun onComposingKey(s: KeyStroke): KeyResult {
        if (s.hasCommandModifier) {
            return when {
                s.ctrl && s.key == Key.BACKSPACE -> deleteSyllable()
                s.ctrl && s.key == Key.DELETE -> blockCurrent()
                else -> KeyResult.NotHandled
            }
        }
        return when (s.key) {
            Key.CHAR -> onComposingChar(s)
            Key.SPACE -> current()?.let(::select) ?: handled()
            Key.ENTER -> commitRaw()
            Key.ESCAPE -> cancel()
            // Compact keyboards have no Esc: holding Backspace (its auto-repeat) cancels the composition.
            Key.BACKSPACE -> if (settings().compact && s.repeatCount > 0) cancel() else deleteLetter()
            Key.TAB -> cycleTone(if (s.shift) -1 else 1)
            Key.LEFT -> moveHighlight(-1)
            Key.RIGHT -> moveHighlight(1)
            Key.DOWN -> expand()
            Key.PAGE_DOWN -> turnPage(1)
            Key.PAGE_UP -> turnPage(-1)
            else -> handled()
        }
    }

    private fun onComposingChar(s: KeyStroke): KeyResult {
        val c = s.codePoint
        if (settings().compact) {
            when (c) {
                ';'.code -> return pager?.page(page)?.getOrNull(1)?.let(::select) ?: handled()
                '\''.code -> return pager?.page(page)?.getOrNull(2)?.let(::select) ?: handled()
                ','.code -> return turnPage(-1)
                '.'.code -> return turnPage(1)
            }
        }
        return when {
            (c in 'a'.code..'z'.code && !s.shift) || c.toChar() in DoublePinyin.extraKeys(settings().scheme) -> {
                input.append(c.toChar())
                refresh()
                handled(preeditEdit())
            }
            c == '\''.code -> {
                if (input.isNotEmpty() && input.last() != '\'') {
                    input.append('\'')
                    refresh()
                }
                handled(preeditEdit())
            }
            c in '0'.code..'9'.code -> {
                val i = if (c == '0'.code) 9 else c - '1'.code
                pager?.page(page)?.getOrNull(i)?.let(::select) ?: handled()
            }
            c == '='.code -> turnPage(1)
            c == '-'.code -> turnPage(-1)
            c == '['.code || c == ']'.code -> {
                val cand = current() ?: return handled()
                val multi = cand.kind != CandidateKind.CHAR && cand.text.codePointCount(0, cand.text.length) > 1
                select(if (!multi) cand else if (c == '['.code) cand.firstCharacter() else cand.lastCharacter())
            }
            else -> {
                // Any other printable key commits the conversion, then types as it would when idle.
                val committed = commitBest()
                val then = onIdleKey(s)
                if (then is KeyResult.Handled) handled(committed + then.edits)
                else KeyResult.Handled(committed, passThrough = true)
            }
        }
    }

    private fun select(c: Candidate): KeyResult {
        val n = input.length
        val end = CandidateEngine.skipApostrophes(input.toString(), c.end).coerceAtMost(n)
        selections += Selection(c.text, input.substring(0, end))
        input.delete(0, end)
        if (input.isEmpty()) return commitAll(selections.joinToString("") { it.text })
        mode = SessionMode.COMPOSING
        refresh()
        return handled(preeditEdit())
    }

    /** The highlighted candidate's text if it covers the input, else the best sentence, else the letters. */
    private fun commitBest(): List<EditorEdit> {
        val c = current()
        val rest = when {
            c != null && c.end >= input.length -> c.text
            else -> lattice?.let { engine.bestSentence(it, filter())?.text } ?: input.toString()
        }
        val text = selections.joinToString("") { it.text } + rest
        if (c != null && c.end >= input.length) {
            selections += Selection(c.text, input.toString())
            learnSelections()
        }
        clearComposition()
        mode = SessionMode.IDLE
        publish()
        return listOf(EditorEdit.Commit(text))
    }

    private fun commitAll(text: String): KeyResult {
        learnSelections()
        clearComposition()
        mode = SessionMode.IDLE
        publish()
        return handled(EditorEdit.Commit(text))
    }

    /**
     * Teaches the user dictionary what was just committed: each pick, and the whole when it was put
     * together from several (造词). Only where learning is on, and only for picks whose reading is known.
     */
    private fun learnSelections() {
        if (!settings().learning || selections.isEmpty()) return
        val user = engine.user
        val readings = selections.map { readingFor(it.text, it.consumed) }
        selections.zip(readings).forEach { (sel, syl) -> if (syl != null) user.learn(sel.text, syl, assembled = false) }
        if (selections.size > 1 && readings.all { it != null }) {
            user.learn(selections.joinToString("") { it.text }, readings.flatMap { it!!.asList() }.toIntArray(), assembled = true)
        }
    }

    /** The syllables [text] was typed with, from [input]: one edge per character, each a reading of it. */
    private fun readingFor(text: String, input: String): IntArray? {
        val cps = text.codePoints().toArray()
        val l = parse(input)
        for (path in l.bestPaths(20)) {
            if (path.edges.size != cps.size) continue
            val out = IntArray(cps.size)
            var ok = true
            for (i in cps.indices) {
                val e = path.edges[i]
                val ch = lexicon.charIndex(cps[i])
                if (e.kind == EdgeKind.RAW || ch < 0) { ok = false; break }
                val s = (0 until lexicon.readingCount(ch)).map { LexiconReader.readingSyllable(lexicon.reading(ch, it)) }
                    .firstOrNull { it in e.first..e.last }
                if (s == null) { ok = false; break }
                out[i] = s
            }
            if (ok) return out
        }
        return null
    }

    /** Ctrl+Delete: the highlighted candidate never shows again (until it is typed and chosen again). */
    private fun blockCurrent(): KeyResult {
        val c = current() ?: return handled()
        if (c.kind == CandidateKind.RAW || c.kind == CandidateKind.SENTENCE) return handled()
        engine.user.block(c.text)
        refresh(keepTone = true)
        return handled(preeditEdit())
    }

    private fun cancel(): KeyResult {
        clearComposition()
        mode = SessionMode.IDLE
        publish()
        // Clearing the composing text first keeps the last letter from being committed (spike S1).
        return handled(EditorEdit.SetPreedit(""), EditorEdit.FinishComposing)
    }

    private fun deleteLetter(): KeyResult {
        if (input.isNotEmpty()) input.deleteCharAt(input.length - 1)
        while (input.isNotEmpty() && input.last() == '\'') input.deleteCharAt(input.length - 1)
        if (input.isEmpty() && selections.isNotEmpty()) input.insert(0, selections.removeAt(selections.size - 1).consumed)
        if (input.isEmpty()) return cancel()
        refresh()
        return handled(preeditEdit())
    }

    private fun deleteSyllable(): KeyResult {
        val last = lattice?.bestPaths(1)?.firstOrNull()?.edges?.lastOrNull()
        if (last == null || last.start == 0) {
            input.setLength(0)
        } else {
            input.setLength(last.start)
        }
        while (input.isNotEmpty() && input.last() == '\'') input.deleteCharAt(input.length - 1)
        if (input.isEmpty() && selections.isNotEmpty()) input.insert(0, selections.removeAt(selections.size - 1).consumed)
        if (input.isEmpty()) return cancel()
        refresh()
        return handled(preeditEdit())
    }

    private fun cycleTone(step: Int): KeyResult {
        toneFilter = (toneFilter + step).mod(lexicon.phonology.maxTone + 1)
        if (mode == SessionMode.EXPANDED) {
            buildGrid()
            publish()
            return handled()
        }
        refresh(keepTone = true)
        return handled(preeditEdit())
    }

    private fun moveHighlight(step: Int): KeyResult {
        val p = pager ?: return handled()
        val size = p.page(page).size
        val h = highlight + step
        when {
            h in 0 until size -> highlight = h
            h >= size && p.hasPage(page + 1) -> { page++; highlight = 0 }
            h < 0 && page > 0 -> { page--; highlight = p.page(page).size - 1 }
        }
        publish()
        return handled()
    }

    private fun turnPage(step: Int): KeyResult {
        val p = pager ?: return handled()
        val next = page + step
        if (next >= 0 && p.hasPage(next)) {
            page = next
            highlight = 0
            publish()
        }
        return handled()
    }

    // ---- Expanded grid ----

    private fun expand(): KeyResult {
        val first = lattice?.bestPaths(1)?.firstOrNull()?.edges?.firstOrNull() ?: return handled()
        if (first.kind == EdgeKind.RAW || first.first != first.last) return handled()
        gridEnd = first.end
        mode = SessionMode.EXPANDED
        gridRow = 0
        gridColumn = 0
        buildGrid()
        publish()
        return handled()
    }

    private fun buildGrid() {
        val first = lattice?.bestPaths(1)?.firstOrNull()?.edges?.firstOrNull() ?: return
        val syllable = first.first
        val rows = (1..lexicon.phonology.maxTone).filter { toneFilter == 0 || it == toneFilter }.map { tone ->
            val chars = ArrayList<String>()
            val start = lexicon.postingStart(syllable)
            for (p in start until start + lexicon.postingCount(syllable)) {
                if (lexicon.postingToneMask(p) and (1 shl tone) == 0) continue
                val cp = lexicon.postingCodePoint(p)
                if (settings().filter.copy(tone = 0).accepts(cp, lexicon.postingToneMask(p), lexicon.postingTier(p), lexicon.postingFlags(p))) {
                    chars += String(Character.toChars(cp))
                }
            }
            GridRow(toneLabel(syllable, tone), tone, chars)
        }.filter { it.characters.isNotEmpty() }
        grid = rows
        gridRow = gridRow.coerceIn(0, maxOf(0, rows.size - 1))
        gridColumn = gridColumn.coerceIn(0, maxOf(0, (rows.getOrNull(gridRow)?.characters?.size ?: 1) - 1))
    }

    private fun onExpandedKey(s: KeyStroke): KeyResult {
        if (s.hasCommandModifier) return KeyResult.NotHandled
        return when (s.key) {
            Key.ESCAPE -> { mode = SessionMode.COMPOSING; grid = emptyList(); publish(); handled() }
            Key.UP -> { gridRow = (gridRow - 1).coerceAtLeast(0); clampColumn(); publish(); handled() }
            Key.DOWN -> { gridRow = (gridRow + 1).coerceAtMost(maxOf(0, grid.size - 1)); clampColumn(); publish(); handled() }
            Key.LEFT -> { gridColumn = (gridColumn - 1).coerceAtLeast(0); publish(); handled() }
            Key.RIGHT -> { gridColumn++; clampColumn(); publish(); handled() }
            Key.TAB -> cycleTone(if (s.shift) -1 else 1)
            Key.SPACE, Key.ENTER -> {
                val text = grid.getOrNull(gridRow)?.characters?.getOrNull(gridColumn) ?: return handled()
                grid = emptyList()
                select(Candidate(text, gridEnd, CandidateKind.CHAR, 0.0))
            }
            Key.BACKSPACE -> { mode = SessionMode.COMPOSING; grid = emptyList(); deleteLetter() }
            else -> handled()
        }
    }

    private fun clampColumn() {
        gridColumn = gridColumn.coerceIn(0, maxOf(0, (grid.getOrNull(gridRow)?.characters?.size ?: 1) - 1))
    }

    // ---- Reconversion ----

    /**
     * Ctrl+F2 (P2-01): flips the word before the cursor as a unit. Takes the longest run of two to four
     * characters before the cursor that has same-sounding lexicon words (在见 → 再见, 公式 → 公司), and
     * falls back to the single character when there is none.
     */
    private fun reconvertWordBeforeCursor(): KeyResult {
        if (mode != SessionMode.IDLE) return KeyResult.NotHandled
        // The word lists are Mandarin; Cantonese flips one character at a time until Jyutping words come.
        if (flipsCantonese()) return reconvertBeforeCursor()
        val before = editor.textBeforeCursor(MAX_WORD_FLIP * 2)?.toString() ?: return KeyResult.NotHandled
        val cursor = editor.cursorPosition()
        if (cursor < 0) return KeyResult.NotHandled
        val chars = before.codePointStrings()
        for (len in minOf(MAX_WORD_FLIP, chars.size) downTo 2) {
            val window = chars.takeLast(len)
            val text = window.joinToString("")
            flipWord(window, ReconversionTarget(text, cursor - text.length, cursor, before.dropLast(text.length)))
                ?.let { return it }
        }
        return reconvertBeforeCursor()
    }

    /**
     * F2 or Ctrl+F2 with text selected flips exactly that: one character like F2, two to four like
     * Ctrl+F2's word flip. Longer selections are left to the app.
     */
    private fun reconvertSelection(sel: EditorSelection): KeyResult {
        if (mode != SessionMode.IDLE) return KeyResult.NotHandled
        val chars = sel.text.codePointStrings()
        val before = editor.textBeforeCursor(CONTEXT_UNITS)?.toString().orEmpty()
        val after = editor.textAfterCursor(CONTEXT_UNITS)?.toString().orEmpty()
        val target = ReconversionTarget(sel.text, sel.start, sel.end, before, after)
        return when {
            chars.size == 1 -> startReconversion(target)
            chars.size <= MAX_WORD_FLIP && !flipsCantonese() -> flipWord(chars, target) ?: KeyResult.NotHandled
            else -> KeyResult.NotHandled
        }
    }

    /** Starts a whole-word flip of [chars] at [target], or null when no other word reads like it. */
    private fun flipWord(chars: List<String>, target: ReconversionTarget): KeyResult? {
        val options = homophoneWords(chars)
        if (options.size < 2) return null
        recon = Reconversion(target, emptyList(), options, 1, wholeWord = true, lex = lexicon)
        toneFilter = 0
        mode = SessionMode.RECONVERTING
        publish()
        return handled(EditorEdit.MarkComposing(target.start, target.end), EditorEdit.SetPreedit(options[1]))
    }

    /**
     * [chars] first, then the lexicon words read like them: those using each character's main reading
     * first (在见 → 再见, not 在线 through 见's rarer xiàn), each group best first.
     */
    private fun homophoneWords(chars: List<String>): List<String> {
        val choices = chars.map { c ->
            val ch = lexicon.charIndex(c.codePointAt(0))
            if (ch < 0) return emptyList()
            (0 until lexicon.readingCount(ch)).map { LexiconReader.readingSyllable(lexicon.reading(ch, it)) }
                .distinct().take(3)
        }
        val original = chars.joinToString("")
        // text → (readings off the main one, score)
        val found = HashMap<String, Pair<Int, Int>>()
        val ids = IntArray(chars.size)
        fun combine(i: Int, offMain: Int) {
            if (i == chars.size) {
                lexicon.forEachWord(ids, ids, ids.size, true) { w ->
                    val t = lexicon.wordText(w)
                    val prev = found[t]
                    val score = lexicon.wordScore(w)
                    if (t != original && (prev == null || offMain < prev.first || (offMain == prev.first && score > prev.second))) {
                        found[t] = offMain to score
                    }
                    true
                }
                return
            }
            choices[i].forEachIndexed { k, s ->
                ids[i] = s
                combine(i + 1, offMain + if (k == 0) 0 else 1)
            }
        }
        combine(0, 0)
        if (found.isEmpty()) return emptyList()
        return listOf(original) + found.entries
            .sortedWith(compareBy<Map.Entry<String, Pair<Int, Int>>> { it.value.first }.thenByDescending { it.value.second }.thenBy { it.key })
            .map { it.key }
    }

    private fun flipsCantonese() = settings().flipCantonese && cantonese != null

    override fun startReconversion(target: ReconversionTarget): KeyResult {
        if (mode != SessionMode.IDLE || target.text.isEmpty()) return KeyResult.NotHandled
        if (target.preferred.isNotEmpty() && target.text.codePointCount(0, target.text.length) > 1) {
            // A suspect word (他的 → 她的): its suggestions are the options, as Ctrl+F2's word flip has.
            val options = (listOf(target.text) + target.preferred).distinct()
            if (options.size < 2) return KeyResult.NotHandled // the only suggestion is the word itself
            val r = Reconversion(target, emptyList(), options, 1, wholeWord = true, lex = this.lexicon)
            recon = r
            toneFilter = 0
            mode = SessionMode.RECONVERTING
            publish()
            return handled(EditorEdit.MarkComposing(target.start, target.end), EditorEdit.SetPreedit(options[1]))
        }
        val lexicon = if (flipsCantonese()) cantonese!! else this.lexicon
        val cp = target.text.codePointAt(0)
        val ch = lexicon.charIndex(cp)
        if (ch < 0) return KeyResult.NotHandled
        val own = (0 until lexicon.readingCount(ch)).map { LexiconReader.readingSyllable(lexicon.reading(ch, it)) }
        // The reading the surrounding word gives it comes first: 银行 makes 行 háng, not xíng.
        val context = if (lexicon === this.lexicon) contextSyllable(target) else null // Mandarin words only
        val syllables = (listOfNotNull(context) + own).distinct()
        val r = Reconversion(target, syllables, emptyList(), 0, lex = lexicon)
        toneFilter = 0
        r.options = reconversionOptions(r)
        if (r.options.size < 2) return KeyResult.NotHandled
        r.index = 1
        recon = r
        mode = SessionMode.RECONVERTING
        publish()
        return handled(EditorEdit.MarkComposing(target.start, target.end), EditorEdit.SetPreedit(r.options[1]))
    }

    /**
     * The original first; then the characters of its main reading that make a word with their
     * neighbours (在见 → 再见), best word first; then every other character sharing one of its readings,
     * best first. Only the main reading is boosted, or a rare one would jump ahead (在 → 才 in 我才).
     */
    private fun reconversionOptions(r: Reconversion): List<String> {
        val lexicon = r.lex
        val all = LinkedHashSet<String>()
        val main = HashSet<String>()
        val filter = settings().filter.copy(tone = toneFilter)
        for (s in r.syllables) {
            val start = lexicon.postingStart(s)
            for (p in start until start + lexicon.postingCount(s)) {
                val cp = lexicon.postingCodePoint(p)
                if (filter.accepts(cp, lexicon.postingToneMask(p), lexicon.postingTier(p), lexicon.postingFlags(p))) {
                    val c = String(Character.toChars(cp))
                    all += c
                    // Only characters common with this reading (they have a frequency for it): Unihan also lists
                    // archaic ones, such as 才 for zài.
                    if (s == r.syllables.first() && lexicon.postingScore(p) > 0) main += c
                }
            }
        }
        val prev = r.target.before.lastCodePointString()
        val next = r.target.after.firstCodePointString()
        val inWords = main.mapNotNull { c ->
            if (c == r.target.text) return@mapNotNull null
            val score = maxOf(wordScore(prev + c, prev.isNotEmpty()), wordScore(c + next, next.isNotEmpty()))
            if (score > 0) c to score else null
        }.sortedByDescending { it.second }.map { it.first }
        return (listOf(r.target.text) + r.target.preferred + inWords + all).distinct()
    }

    /** The best lexicon score of a word spelled exactly [text], or 0. */
    private fun wordScore(text: String, enabled: Boolean): Int {
        if (!enabled) return 0
        return lexicon.wordsWithText(text).maxOfOrNull { lexicon.wordScore(lexicon.wordByText(it)) } ?: 0
    }

    /** The syllable the best lexicon word around the target gives it, if the target sits in one. */
    private fun contextSyllable(t: ReconversionTarget): Int? {
        val before = t.before.codePointStrings().takeLast(3)
        val after = t.after.codePointStrings().take(3)
        var best: Int? = null
        var bestScore = 0
        for (k in 0..before.size) for (m in 0..after.size) {
            if (k + m == 0 || k + m > 3) continue
            val text = before.takeLast(k).joinToString("") + t.text + after.take(m).joinToString("")
            for (pos in lexicon.wordsWithText(text)) {
                val w = lexicon.wordByText(pos)
                if (lexicon.wordScore(w) > bestScore && lexicon.wordSyllableCount(w) == k + m + 1) {
                    bestScore = lexicon.wordScore(w)
                    best = lexicon.wordSyllable(w, k)
                }
            }
        }
        return best
    }

    private fun String.codePointStrings(): List<String> = codePoints().toArray().map { String(Character.toChars(it)) }

    private fun String.lastCodePointString(): String =
        if (isEmpty()) "" else String(Character.toChars(codePointBefore(length)))

    private fun String.firstCodePointString(): String =
        if (isEmpty()) "" else String(Character.toChars(codePointAt(0)))

    private fun onReconvertingKey(s: KeyStroke): KeyResult {
        val r = recon ?: return KeyResult.NotHandled
        if (s.hasCommandModifier) return confirmReconversion(passThrough = true)
        return when (s.key) {
            Key.FLIP -> flip(r, if (s.shift) -1 else 1)
            Key.DOWN, Key.RIGHT -> flip(r, 1)
            Key.UP, Key.LEFT -> flip(r, -1)
            Key.PAGE_DOWN -> flip(r, pageSize)
            Key.PAGE_UP -> flip(r, -pageSize)
            Key.TAB -> {
                if (r.wholeWord) return handled() // tones filter characters, not words
                toneFilter = (toneFilter + if (s.shift) -1 else 1).mod(r.lex.phonology.maxTone + 1)
                val current = r.options[r.index]
                r.options = reconversionOptions(r)
                r.index = r.options.indexOf(current).coerceAtLeast(0)
                publish()
                handled(EditorEdit.SetPreedit(r.options[r.index]))
            }
            Key.ENTER, Key.SPACE -> confirmReconversion()
            Key.ESCAPE -> {
                val original = r.target.text
                endReconversion()
                handled(EditorEdit.SetPreedit(original), EditorEdit.FinishComposing)
            }
            Key.CHAR -> {
                val c = s.codePoint
                if (c in '0'.code..'9'.code) {
                    val i = if (c == '0'.code) 9 else c - '1'.code
                    pickReconversion((r.index / pageSize) * pageSize + i)
                } else {
                    // Confirm, then the key types as usual (it may start a new composition).
                    endReconversion()
                    val then = onIdleKey(s)
                    if (then is KeyResult.Handled) handled(listOf(EditorEdit.FinishComposing) + then.edits)
                    else KeyResult.Handled(listOf(EditorEdit.FinishComposing), passThrough = true)
                }
            }
            else -> confirmReconversion(passThrough = true)
        }
    }

    private fun flip(r: Reconversion, step: Int): KeyResult {
        r.index = (r.index + step).mod(r.options.size)
        publish()
        return handled(EditorEdit.SetPreedit(r.options[r.index]))
    }

    private fun pickReconversion(index: Int): KeyResult {
        val r = recon ?: return handled()
        val text = r.options.getOrNull(index) ?: return handled()
        endReconversion()
        return handled(EditorEdit.SetPreedit(text), EditorEdit.FinishComposing)
    }

    private fun confirmReconversion(passThrough: Boolean = false): KeyResult {
        endReconversion()
        return KeyResult.Handled(listOf(EditorEdit.FinishComposing), passThrough)
    }

    private fun endReconversion() {
        recon = null
        toneFilter = 0
        mode = SessionMode.IDLE
        publish()
    }

    // ---- State ----

    private val pageSize get() = settings().pageSize

    private companion object {
        /** UTF-16 units of context read on each side of a flip: three characters, even surrogate pairs. */
        const val CONTEXT_UNITS = 6

        /** The longest word Ctrl+F2 flips as a unit. */
        const val MAX_WORD_FLIP = 4
    }

    private fun filter() = settings().filter.copy(tone = toneFilter)

    private fun current(): Candidate? = pager?.page(page)?.getOrNull(highlight)

    private fun refresh(keepTone: Boolean = false) {
        if (!keepTone) toneFilter = 0
        val l = parse(input.toString())
        lattice = l
        pager = CandidatePager(engine.candidates(l, filter()), pageSize)
        page = 0
        highlight = 0
        publish()
    }

    private fun clearComposition() {
        input.setLength(0)
        selections.clear()
        lattice = null
        pager = null
        page = 0
        highlight = 0
        toneFilter = 0
        grid = emptyList()
    }

    private fun parse(text: String): SyllableLattice {
        val s = settings()
        return when {
            // Typing Cantonese: the lexicon decides, and Jyutping is the spelling (P3-01).
            lexicon.phonology == Cantonese -> JyutpingParser.parse(text, lazy = s.lazySounds)
            s.scheme == PinyinScheme.QUANPIN -> PinyinParser.parse(text, fuzzy = s.fuzzy)
            else -> DoublePinyin.parse(text, s.scheme)
        }
    }

    /** shì for Pinyin; hai6 for Jyutping, which writes tones as digits. */
    private fun toneLabel(syllable: Int, tone: Int): String {
        val spelling = lexicon.phonology.syllables.spellingOf(syllable)
        return if (lexicon.phonology == Mandarin) Pinyin.toneMarked(spelling, tone) else "$spelling$tone"
    }

    private fun preeditText(): String {
        val l = lattice
        val path = if (l == null || l.length == 0) null else l.bestPaths(1).firstOrNull()
        val spelled = when {
            l == null || l.length == 0 -> ""
            path == null -> l.input
            // Double Pinyin shows the syllables its key pairs spell, not the keys.
            settings().scheme != PinyinScheme.QUANPIN -> path.edges.joinToString("'") {
                if (it.kind == EdgeKind.FULL) Pinyin.display(lexicon.phonology.syllables.spellingOf(it.first))
                else l.input.substring(it.start, it.end)
            }
            else -> path.spelling(l.input)
        }
        return selections.joinToString("") { it.text } + spelled
    }

    private fun preeditEdit() = EditorEdit.SetPreedit(preeditText())

    private fun publish() {
        state.value = when (mode) {
            SessionMode.IDLE -> HanUiState.Idle
            SessionMode.RECONVERTING -> {
                val r = recon!!
                val p = r.index / pageSize
                HanUiState(
                    mode = mode,
                    preedit = r.options[r.index],
                    candidates = r.options.drop(p * pageSize).take(pageSize).map { Candidate(it, 0, CandidateKind.CHAR, 0.0) },
                    highlighted = r.index - p * pageSize,
                    page = p,
                    hasPreviousPage = p > 0,
                    hasNextPage = (p + 1) * pageSize < r.options.size,
                    toneFilter = toneFilter,
                    maxTone = r.lex.phonology.maxTone,
                )
            }
            else -> {
                val pg = pager
                HanUiState(
                    mode = mode,
                    preedit = preeditText(),
                    candidates = pg?.page(page).orEmpty().toList(),
                    highlighted = highlight,
                    page = page,
                    hasPreviousPage = page > 0,
                    hasNextPage = pg?.hasPage(page + 1) == true,
                    toneFilter = toneFilter,
                    maxTone = lexicon.phonology.maxTone,
                    grid = if (mode == SessionMode.EXPANDED) grid else emptyList(),
                    gridRow = gridRow,
                    gridColumn = gridColumn,
                )
            }
        }
    }

    private fun handled(vararg edits: EditorEdit) = KeyResult.Handled(edits.toList())
    private fun handled(edits: List<EditorEdit>) = KeyResult.Handled(edits)
}
