/*
 * Copyright (C) 2026 Zizai contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.zizai.han.candidate

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.zizai.han.lexicon.LexiconReader
import io.zizai.han.lexicon.coreLexiconFile
import io.zizai.han.parse.Fuzzy
import io.zizai.han.parse.PinyinParser

/** Long inputs with every fuzzy pair on stay interactive: no exponential path search. */
class StressTest : FunSpec({
    val engine = CandidateEngine(LexiconReader.open(coreLexiconFile))
    val all = Fuzzy.entries.toSet()
    for (input in listOf("zhang".repeat(8), "lang".repeat(8), "zhang".repeat(20), "lang".repeat(20), "a".repeat(200), "zhuangchuang".repeat(10), "shishishishishishishi", "zhangsanlisiwangwuzhaoliu")) {
        test("fuzzy $input") {
            val l = PinyinParser.parse(input, fuzzy = all)
            engine.candidates(l).take(18).toList() // warm up
            val t0 = System.nanoTime()
            engine.bestSentence(l)
            engine.candidates(l).take(18).toList()
            val ms = (System.nanoTime() - t0) / 1_000_000
            println("STRESS $input ${ms}ms")
            ms shouldBeLessThan 150L
        }
    }
})
