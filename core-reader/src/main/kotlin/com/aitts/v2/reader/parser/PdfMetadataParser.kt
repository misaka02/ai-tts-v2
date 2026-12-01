package com.aitts.v2.reader.parser

import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.model.ChapterRef
import java.io.File

/**
 * Pure-JVM PDF magic detector & metadata fallback parser.
 * Actual page counts and bitmap rendering are handled on Android via `PdfRenderer`.
 */
class PdfMetadataParser : BookFormatParser {

    override val format: BookFormat = BookFormat.PDF
    override val extensions: List<String> = BookFormat.PDF.extensions

    override fun canParse(file: File, fileName: String): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 8L) return false
        val magic = ByteArray(5)
        file.inputStream().use { if (it.read(magic) < 5) return false }
        return magic.contentEquals(PDF_MAGIC)
    }

    override fun indexBook(file: File, fallbackTitle: String): BookIndex =
        BookIndex(
            title = fallbackTitle,
            chapters = listOf(ChapterRef(0, "第 1 页", "pdf:0", 0L, 1L))
        )

    override fun loadChapter(file: File, chapter: ChapterRef): ChapterContent =
        ChapterContent(chapter.index, chapter.title, emptyList())

    companion object {
        private val PDF_MAGIC = "%PDF-".toByteArray(Charsets.US_ASCII)
    }
}
