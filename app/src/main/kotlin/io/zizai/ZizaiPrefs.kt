/*
 * Copyright (C) 2026 Zizai contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.zizai

import android.content.Context
import android.content.SharedPreferences
import androidx.core.os.UserManagerCompat
import io.zizai.han.parse.Fuzzy
import io.zizai.han.parse.PinyinScheme
import io.zizai.zhtext.PunctuationLocale
import io.zizai.zhtext.ZhScript

/**
 * Zizai's own settings, kept apart from upstream's `AppPrefs` so merges never conflict
 * (docs/IMPLEMENTATION_PLAN.md P1-17). Reads are cheap and always current, so changes apply without a
 * restart.
 */
class ZizaiPrefs private constructor(private val sp: SharedPreferences) {
    /** Script for dictated Chinese text. Simplified by default (Simplified-first, §12). */
    var outputScript: ZhScript
        get() = enumOr(KEY_OUTPUT_SCRIPT, ZhScript.SIMPLIFIED)
        set(v) = sp.edit().putString(KEY_OUTPUT_SCRIPT, v.name).apply()

    val punctuationLocale: PunctuationLocale
        get() = when (outputScript) {
            ZhScript.TAIWAN, ZhScript.TAIWAN_PHRASES -> PunctuationLocale.TAIWAN
            ZhScript.HONG_KONG -> PunctuationLocale.HONG_KONG
            else -> PunctuationLocale.MAINLAND
        }

    /** Space between Chinese and Latin text in dictation. Off by default. */
    var cjkLatinSpacing: Boolean
        get() = sp.getBoolean(KEY_CJK_SPACING, false)
        set(v) = sp.edit().putBoolean(KEY_CJK_SPACING, v).apply()

    var fullWidthPunctuation: Boolean
        get() = sp.getBoolean(KEY_FULL_WIDTH, true)
        set(v) = sp.edit().putBoolean(KEY_FULL_WIDTH, v).apply()

    /** Candidates per page in the hardware panel, 5–10. */
    var pageSize: Int
        get() = sp.getInt(KEY_PAGE_SIZE, 9).coerceIn(5, 10)
        set(v) = sp.edit().putInt(KEY_PAGE_SIZE, v.coerceIn(5, 10)).apply()

    var hardwareMode: HardwareModeSetting
        get() = enumOr(KEY_HARDWARE_MODE, HardwareModeSetting.AUTO)
        set(v) = sp.edit().putString(KEY_HARDWARE_MODE, v.name).apply()

    /** Full Pinyin or a double-Pinyin scheme (P2-03). */
    var scheme: PinyinScheme
        get() = enumOr(KEY_SCHEME, PinyinScheme.QUANPIN)
        set(v) = sp.edit().putString(KEY_SCHEME, v.name).apply()

    /** What the keyboard types: Mandarin in Pinyin, or Cantonese in Jyutping (P3-01). */
    var typingLanguage: TypingLanguage
        get() = enumOr(KEY_TYPING_LANGUAGE, TypingLanguage.MANDARIN)
        set(v) = sp.edit().putString(KEY_TYPING_LANGUAGE, v.name).apply()

    /** Jyutping lazy sounds (懶音): off by default. */
    var lazySounds: Boolean
        get() = sp.getBoolean(KEY_LAZY_SOUNDS, false)
        set(v) = sp.edit().putBoolean(KEY_LAZY_SOUNDS, v).apply()

    /** Fuzzy Pinyin pairs that are on; none by default. */
    var fuzzy: Set<Fuzzy>
        get() = sp.getStringSet(KEY_FUZZY, emptySet()).orEmpty()
            .mapNotNull { runCatching { Fuzzy.valueOf(it) }.getOrNull() }.toSet()
        set(v) = sp.edit().putStringSet(KEY_FUZZY, v.map { it.name }.toSet()).apply()

    /** LLM homophone proofreading of dictation (P2-08): off by default, and with no default model. */
    var proofreadEnabled: Boolean
        get() = sp.getBoolean(KEY_PROOFREAD, false)
        set(v) = sp.edit().putBoolean(KEY_PROOFREAD, v).apply()

    /**
     * The punctuation settings the Smartbar switch turned off, as a
     * [io.zizai.ime.SuggestionToggles.Punctuation] mask, so switching back on restores them. -1 when
     * nothing is remembered.
     */
    var punctuationSwitchMemory: Int
        get() = sp.getInt(KEY_PUNCTUATION_MEMORY, -1)
        set(v) = sp.edit().putInt(KEY_PUNCTUATION_MEMORY, v).apply()

    /** The dictation mic as a large button that floats over the screen (io.zizai.ime.FloatingMic). On by default. */
    var floatingMic: Boolean
        get() = sp.getBoolean(KEY_FLOATING_MIC, true)
        set(v) = sp.edit().putBoolean(KEY_FLOATING_MIC, v).apply()

    /** Where the floating mic was left, as fractions of the screen; -1 until it is first moved. */
    var floatingMicX: Float
        get() = sp.getFloat(KEY_FLOATING_MIC_X, -1f)
        set(v) = sp.edit().putFloat(KEY_FLOATING_MIC_X, v).apply()

    var floatingMicY: Float
        get() = sp.getFloat(KEY_FLOATING_MIC_Y, -1f)
        set(v) = sp.edit().putFloat(KEY_FLOATING_MIC_Y, v).apply()

    var proofreadProvider: String
        get() = sp.getString(KEY_PROOFREAD_PROVIDER, "").orEmpty()
        set(v) = sp.edit().putString(KEY_PROOFREAD_PROVIDER, v).apply()

    var proofreadModel: String
        get() = sp.getString(KEY_PROOFREAD_MODEL, "").orEmpty()
        set(v) = sp.edit().putString(KEY_PROOFREAD_MODEL, v).apply()

    /** The compact-keyboard preset (P2-04). */
    var compactKeyboard: Boolean
        get() = sp.getBoolean(KEY_COMPACT, false)
        set(v) = sp.edit().putBoolean(KEY_COMPACT, v).apply()

    /** Key codes bound to the flip, push-to-talk and the next proofreading suspect (P2-04). */
    var flipKey: Int
        get() = sp.getInt(KEY_FLIP_KEY, android.view.KeyEvent.KEYCODE_F2)
        set(v) = sp.edit().putInt(KEY_FLIP_KEY, v).apply()

    var pushToTalkKey: Int
        get() = sp.getInt(KEY_PTT_KEY, android.view.KeyEvent.KEYCODE_CTRL_RIGHT)
        set(v) = sp.edit().putInt(KEY_PTT_KEY, v).apply()

    var suspectKey: Int
        get() = sp.getInt(KEY_SUSPECT_KEY, android.view.KeyEvent.KEYCODE_F8)
        set(v) = sp.edit().putInt(KEY_SUSPECT_KEY, v).apply()

    /** Packages where Zizai lets every hardware key through. */
    var bypassPackages: Set<String>
        get() = sp.getStringSet(KEY_BYPASS, emptySet()).orEmpty().toSet()
        set(v) = sp.edit().putStringSet(KEY_BYPASS, v).apply()

    /** Whether the first-hardware-keyboard card has been shown. */
    var hardwareOnboardingShown: Boolean
        get() = sp.getBoolean(KEY_HW_ONBOARDING, false)
        set(v) = sp.edit().putBoolean(KEY_HW_ONBOARDING, v).apply()

    private inline fun <reified T : Enum<T>> enumOr(key: String, default: T): T =
        sp.getString(key, null)?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default

    enum class HardwareModeSetting { AUTO, TOUCH, HARDWARE }

    enum class TypingLanguage { MANDARIN, CANTONESE }

    companion object {
        private const val KEY_OUTPUT_SCRIPT = "output_script"
        private const val KEY_CJK_SPACING = "cjk_latin_spacing"
        private const val KEY_FULL_WIDTH = "full_width_punctuation"
        private const val KEY_PAGE_SIZE = "page_size"
        private const val KEY_HARDWARE_MODE = "hardware_mode"
        private const val KEY_HW_ONBOARDING = "hardware_onboarding_shown"
        private const val KEY_SCHEME = "pinyin_scheme"
        private const val KEY_FUZZY = "fuzzy_pinyin"
        private const val KEY_TYPING_LANGUAGE = "typing_language"
        private const val KEY_LAZY_SOUNDS = "lazy_sounds"
        private const val KEY_PROOFREAD = "proofread_enabled"
        private const val KEY_PUNCTUATION_MEMORY = "punctuation_switch_memory"
        private const val KEY_FLOATING_MIC = "floating_mic"
        private const val KEY_FLOATING_MIC_X = "floating_mic_x"
        private const val KEY_FLOATING_MIC_Y = "floating_mic_y"
        private const val KEY_COMPACT = "compact_keyboard"
        private const val KEY_FLIP_KEY = "flip_key"
        private const val KEY_PTT_KEY = "push_to_talk_key"
        private const val KEY_SUSPECT_KEY = "suspect_key"
        private const val KEY_BYPASS = "bypass_packages"
        private const val KEY_PROOFREAD_PROVIDER = "proofread_provider"
        private const val KEY_PROOFREAD_MODEL = "proofread_model"

        @Volatile private var instance: ZizaiPrefs? = null

        @Volatile private var beforeUnlock: ZizaiPrefs? = null

        /**
         * The settings. Before the first unlock after a reboot (Direct Boot: the keyboard runs on the
         * lock screen) credential-encrypted storage can't be opened at all, so until then this is a
         * stand-in in device-protected storage, with the defaults; it is never cached as the real one.
         */
        fun get(context: Context): ZizaiPrefs = instance ?: run {
            val app = context.applicationContext
            if (!UserManagerCompat.isUserUnlocked(app)) {
                return beforeUnlock ?: ZizaiPrefs(
                    app.createDeviceProtectedStorageContext().getSharedPreferences("zizai_before_unlock", Context.MODE_PRIVATE),
                ).also { beforeUnlock = it }
            }
            synchronized(this) {
                instance ?: ZizaiPrefs(app.getSharedPreferences("zizai", Context.MODE_PRIVATE)).also { instance = it }
            }
        }
    }
}
