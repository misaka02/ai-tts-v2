package com.aitts.v2.reader

/**
 * Splits prose blocks into narration (`isDialogue = false`) and quoted dialogue
 * (`isDialogue = true`) using standard CJK/Western paired quotation delimiters.
 */
object ReaderDialogueSplitter {

    private val QUOTE_PAIRS = mapOf(
        '「' to '」',
        '『' to '』',
        '“' to '”'
    )

    fun splitDialogueSegments(text: String): List<Pair<String, Boolean>> {
        if (text.isBlank()) return emptyList()
        val raw = mutableListOf<Pair<String, Boolean>>()
        var i = 0
        var narrationStart = 0

        while (i < text.length) {
            val ch = text[i]
            val closeChar = QUOTE_PAIRS[ch]
            if (closeChar == null) {
                i++
                continue
            }
            val closeIdx = findMatchingClose(text, i, ch, closeChar)
            if (closeIdx < 0) {
                i++
                continue
            }
            if (i > narrationStart) {
                raw.add(text.substring(narrationStart, i) to false)
            }
            raw.add(text.substring(i, closeIdx + 1) to true)
            i = closeIdx + 1
            narrationStart = i
        }
        if (narrationStart < text.length) {
            raw.add(text.substring(narrationStart) to false)
        }
        return normalizeSegments(raw)
    }

    private fun findMatchingClose(text: String, openIdx: Int, openChar: Char, closeChar: Char): Int {
        var depth = 0
        for (j in openIdx until text.length) {
            when (text[j]) {
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return j
                }
            }
        }
        return -1
    }

    private fun normalizeSegments(raw: List<Pair<String, Boolean>>): List<Pair<String, Boolean>> {
        val merged = mutableListOf<Pair<String, Boolean>>()
        for ((seg, isDialogue) in raw) {
            val clean = seg.trim()
            if (clean.isEmpty() || !clean.any { it.isLetterOrDigit() }) continue
            val last = merged.lastOrNull()
            if (last != null && last.second == isDialogue) {
                merged[merged.lastIndex] = "${last.first} $clean" to isDialogue
            } else {
                merged.add(clean to isDialogue)
            }
        }
        return merged
    }
}
