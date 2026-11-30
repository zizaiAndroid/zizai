/*
 * Copyright (C) 2026 Zizai contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.zizai.zhtext

/** Quote and punctuation conventions. Taiwan and Hong Kong use corner brackets for quotes. */
enum class PunctuationLocale { MAINLAND, TAIWAN, HONG_KONG }

/**
 * Text clean-up for Chinese (docs/IMPLEMENTATION_PLAN.md P1-09): what speech recognizers get wrong in
 * Chinese text, independent of the script.
 */
object ZhText {
    /** True for a code point in the Han script (CJK Unified Ideographs and their extensions). */
    fun isHan(codePoint: Int): Boolean = Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN

    /** CJK symbols and punctuation, and full-width forms (，。！ and the like). */
    fun isCjkPunctuation(c: Char): Boolean = c in '　'..'〿' || c in '＀'..'￯' || c in "“”‘’…—·"

    private fun isCjk(cp: Int) = isHan(cp) || (cp <= 0xFFFF && isCjkPunctuation(cp.toChar()))

    /** The code point ending just before [end]: a surrogate pair counts as its character, not as two halves. */
    private fun codePointBefore(text: CharSequence, end: Int): Int? =
        if (end <= 0) null else Character.codePointBefore(text, end)

    private fun codePointAt(text: CharSequence, index: Int): Int? =
        if (index >= text.length) null else Character.codePointAt(text, index)

    /** Removes spaces (not line breaks) between two Han characters or CJK punctuation: `你 好 。` → `你好。`. */
    fun removeSpacesBetweenHan(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == ' ' || c == '　' || c == '\t') {
                var j = i
                while (j < text.length && (text[j] == ' ' || text[j] == '　' || text[j] == '\t')) j++
                // By code point: an emoji is a surrogate pair, and not Chinese text.
                val prev = codePointBefore(out, out.length)
                val next = codePointAt(text, j)
                if (prev != null && next != null && isCjk(prev) && isCjk(next)) {
                    i = j
                    continue
                }
                out.append(text, i, j)
                i = j
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /**
     * Turns ASCII punctuation that follows Chinese text into full-width punctuation, drops the space a
     * recognizer leaves after it, and applies the locale's quotes. Numbers keep `3.14`, `1,000` and `10:30`.
     */
    fun normalizePunctuation(text: String, locale: PunctuationLocale): String {
        val corner = locale != PunctuationLocale.MAINLAND
        val out = StringBuilder(text.length)
        var doubleOpen = true
        var sentenceHasHan = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val cp = Character.codePointAt(text, i)
            if (isHan(cp)) sentenceHasHan = true
            // A sentence already ended, or a new line, starts over: `你好。Hello.` keeps its Latin full stop.
            if (c in "。？！\n") sentenceHasHan = false
            val prev = out.lastOrNull()
            val afterCjk = codePointBefore(out, out.length)?.let(::isCjk) == true
            var j = i + 1
            while (text.getOrNull(j) == ' ') j++
            val beforeCjk = codePointAt(text, j)?.let(::isCjk) == true
            val betweenDigits = prev?.isDigit() == true && text.getOrNull(i + 1)?.isDigit() == true
            // A Chinese sentence that ends on a Latin word still ends with 。: `参加Google I/O.`
            val endsChineseSentence = sentenceHasHan && c in ".?!" &&
                text.getOrNull(i + 1).let { it == null || it.isWhitespace() }
            val mapped: String? = when {
                c == '.' && text.startsWith("...", i) && afterCjk -> { i += 2; "……" }
                !(afterCjk || endsChineseSentence || (beforeCjk && c != '(')) || betweenDigits -> null
                c == ',' -> "，"
                c == '.' -> "。"
                c == '?' -> "？"
                c == '!' -> "！"
                c == ':' -> "："
                c == ';' -> "；"
                c == '(' -> "（"
                c == ')' -> "）"
                else -> null
            }
            if (mapped != null) {
                if (mapped in SENTENCE_ENDS) sentenceHasHan = false
                out.append(mapped)
                i++
                if (text.getOrNull(i) == ' ') i++
                continue
            }
            if (Character.charCount(cp) == 2) {
                out.appendCodePoint(cp)
                i += 2
                continue
            }
            val nextIsCjk = codePointAt(text, i + 1)?.let(::isCjk) == true
            // An apostrophe inside a word (don’t) is not a closing quote.
            val inWord = prev?.isLetter() == true && text.getOrNull(i + 1)?.isLetter() == true
            if (c == '"' && (afterCjk || nextIsCjk)) {
                out.append(if (corner) (if (doubleOpen) '「' else '」') else (if (doubleOpen) '“' else '”'))
                doubleOpen = !doubleOpen
                i++
                continue
            }
            out.append(
                when {
                    corner && c == '“' -> '「'
                    corner && c == '”' -> '」'
                    corner && c == '‘' -> '『'
                    corner && c == '’' && !inWord -> '』'
                    !corner && c == '「' -> '“'
                    !corner && c == '」' -> '”'
                    !corner && c == '『' -> '‘'
                    !corner && c == '』' -> '’'
                    else -> c
                },
            )
            i++
        }
        return out.toString()
    }

    /** Puts a space between Han characters and Latin letters or digits: `用Kotlin写` → `用 Kotlin 写`. */
    fun cjkLatinSpacing(text: String): String {
        val out = StringBuilder(text.length + 8)
        var prevCp = -1
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (prevCp >= 0) {
                val a = isHan(prevCp)
                val b = isHan(cp)
                if ((a && isLatinOrDigit(cp)) || (b && isLatinOrDigit(prevCp))) out.append(' ')
            }
            out.appendCodePoint(cp)
            prevCp = cp
            i += Character.charCount(cp)
        }
        return out.toString()
    }

    private val SENTENCE_ENDS = setOf("。", "？", "！", "……")

    private fun isLatinOrDigit(cp: Int) = cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code || cp in '0'.code..'9'.code
}
