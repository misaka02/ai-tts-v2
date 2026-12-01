package com.aitts.v2.reader.parser

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Resolves declared legacy CJK charset aliases and scores decoded byte streams
 * across GB18030, Shift_JIS, and Big5 to avoid mojibake on unlabeled plain-text/HTML books.
 */
internal object CharsetScoringSupport {

    private val gb18030: Charset = runCatching { Charset.forName("GB18030") }.getOrElse { Charsets.UTF_8 }
    private val shiftJis: Charset? = runCatching { Charset.forName("Shift_JIS") }.getOrNull()
    private val big5: Charset? = runCatching { Charset.forName("Big5") }.getOrNull()
    private val eucJp: Charset? = runCatching { Charset.forName("EUC-JP") }.getOrNull()
    private val windows1252: Charset? = runCatching { Charset.forName("windows-1252") }.getOrNull()
    private val win1252Undefined = setOf(0x81, 0x8D, 0x8F, 0x90, 0x9D)

    private val COMMON_SC_CHARS = (
        "的一是不了在人有我他这中大为上个国以说时要就出会可也你对生能而子那得于着下自之年过发后作里用道行所然家种事成方多经么去法学如都同现当没动面起看定天分还进好小部其些主样理心她本前开但因只从想实第章"
        ).toSet()

    private val COMMON_TC_CHARS = (
        "的一是不了在人有我他這個們中來上大為和國地到以說時要就出會可也你對生能而子那得於著下自之年過發後作裡用道行所然家種事成方多經麼去法學如都同現當沒動面起看定天分還進好小部其些主樣理心她本前開但因只從想實第章點書話風見問頭長門無與"
        ).toSet()

    private val FULL_CJK_PUNCT = setOf('，', '。', '！', '？', '、', '；', '：', '「', '」', '『', '』', '（', '）', '—', '…', '　')

    fun resolveAlias(declaredName: String): Charset? {
        val norm = declaredName.trim().lowercase()
        return when (norm) {
            "gb2312", "gbk", "cp936", "ms936", "x-gbk" -> gb18030
            "shift_jis", "shift-jis", "sjis", "x-sjis", "ms932", "windows-31j", "cp932" -> shiftJis
            "big5", "big-5", "big5-hkscs", "cp950", "x-big5" -> big5
            "euc-jp", "eucjp", "x-euc-jp" -> eucJp
            "windows-1252", "cp1252", "iso-8859-1", "latin1", "latin-1" -> windows1252
            "windows-1251", "cp1251", "koi8-r", "euc-kr", "cp949" -> runCatching { Charset.forName(norm) }.getOrNull()
            else -> runCatching { Charset.forName(declaredName.trim()) }.getOrNull()
        }
    }

    fun pickLegacyCjkCharset(sample: ByteArray, isTruncatedSample: Boolean = false): Charset {
        val candidates = listOfNotNull(gb18030, shiftJis, big5, eucJp).distinct()
        var bestCharset = gb18030
        var bestScore = Int.MIN_VALUE
        for (candidate in candidates) {
            val score = scoreDecodedText(sample, candidate, isTruncatedSample)
            if (score > bestScore) {
                bestScore = score
                bestCharset = candidate
            }
        }
        val win = windows1252
        if (win != null && looksLikeSparseWestern(sample)) {
            val winScore = scoreWesternText(sample)
            if (winScore >= bestScore) return win
        }
        return bestCharset
    }

    private fun looksLikeSparseWestern(sample: ByteArray): Boolean {
        if (sample.isEmpty()) return false
        var highBytes = 0
        var undefinedWin1252 = 0
        for (raw in sample) {
            val b = raw.toInt() and 0xFF
            if (b >= 0x80) {
                highBytes++
                if (b in win1252Undefined) undefinedWin1252++
            }
        }
        return highBytes in 1..maxOf(1, (sample.size * 15) / 100) && undefinedWin1252 == 0
    }

    private fun scoreWesternText(sample: ByteArray): Int {
        var score = 0
        var run = 0
        for (raw in sample) {
            val b = raw.toInt() and 0xFF
            if (b < 0x80) {
                run = 0
            } else {
                run++
                score += if (run >= 2) -10 else 6
            }
        }
        return score
    }

    private fun scoreDecodedText(sample: ByteArray, charset: Charset, isTruncatedSample: Boolean): Int {
        val decoded = decodeSample(sample, charset) ?: return Int.MIN_VALUE / 2
        val limit = if (isTruncatedSample && decoded.endsWith('\uFFFD')) decoded.length - 1 else decoded.length
        var score = 0
        for (i in 0 until limit) {
            val ch = decoded[i]
            val code = ch.code
            when {
                ch == '\uFFFD' -> score -= 1200
                code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r' && ch != '\u000C' -> score -= 600
                ch in '\u3040'..'\u30FF' -> score += 16
                ch in '\uFF61'..'\uFF9F' -> score -= 6
                ch in FULL_CJK_PUNCT -> score += 8
                ch in '\u4E00'..'\u9FFF' -> score += scoreHanzi(ch, charset)
                ch in '\u0080'..'\u024F' -> score -= 3
            }
        }
        return score
    }

    private fun scoreHanzi(ch: Char, charset: Charset): Int = when {
        charset == gb18030 && ch in COMMON_SC_CHARS -> 8
        charset == big5 && ch in COMMON_TC_CHARS -> 8
        charset == shiftJis && ch in COMMON_TC_CHARS -> 3
        else -> 1
    }

    private fun decodeSample(sample: ByteArray, charset: Charset): String? = runCatching {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        decoder.decode(ByteBuffer.wrap(sample)).toString()
    }.getOrNull()
}
