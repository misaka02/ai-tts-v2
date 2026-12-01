package com.aitts.v2.reader.model

import kotlinx.serialization.Serializable

@Serializable
enum class BookFormat(val label: String, val extensions: List<String>) {
    EPUB("EPUB", listOf("epub")),
    TXT("TXT", listOf("txt", "text", "log")),
    MARKDOWN("Markdown", listOf("md", "markdown")),
    HTML("HTML", listOf("html", "htm", "xhtml")),
    FB2("FB2", listOf("fb2")),
    DOCX("DOCX", listOf("docx")),
    MOBI("MOBI / AZW3", listOf("mobi", "prc", "azw", "azw3")),
    PDF("PDF", listOf("pdf")),
    CBZ("CBZ 漫画", listOf("cbz"))
}

@Serializable
data class ReadingProgress(
    val chapterIndex: Int = 0,
    val blockIndex: Int = 0,
    val charOffset: Int = 0,
    val totalChapters: Int = 1,
    val locatorJson: String = "",
    val totalProgression: Float = 0f,
    val updatedAt: Long = 0L
) {
    val progressPercent: Int
        get() {
            if (locatorJson.isNotBlank() || totalProgression > 0f) {
                return (totalProgression * 100f).toInt().coerceIn(0, 100)
            }
            val total = totalChapters.coerceAtLeast(1)
            val current = (chapterIndex + 1).coerceIn(1, total)
            return ((current.toFloat() / total) * 100f).toInt().coerceIn(0, 100)
        }
}

@Serializable
data class BookBookmark(
    val id: String,
    val chapterIndex: Int,
    val blockIndex: Int,
    val chapterTitle: String,
    val snippet: String,
    val createdAt: Long,
    val locatorJson: String = ""
)

@Serializable
data class BookHighlight(
    val id: String,
    val chapterIndex: Int = 0,
    val blockIndex: Int = 0,
    val locatorJson: String = "",
    val quote: String,
    val note: String = "",
    val colorHex: Long = 0xFFFFD54FL,
    val createdAt: Long = 0L
)

@Serializable
data class BookRecord(
    val id: String,
    val title: String,
    val author: String = "",
    val format: BookFormat,
    val fileName: String,
    val coverFileName: String? = null,
    val fileSizeBytes: Long = 0L,
    val chapterCount: Int = 1,
    val addedAt: Long = 0L,
    val lastReadAt: Long = 0L,
    val progress: ReadingProgress = ReadingProgress(),
    val bookmarks: List<BookBookmark> = emptyList(),
    val highlights: List<BookHighlight> = emptyList(),
    val category: String = "",
    val isPinned: Boolean = false,
    val sourceSyncKey: String = "",
    val readingTimeMs: Long = 0L
)

@Serializable
data class ChapterRef(
    val index: Int,
    val title: String,
    val locator: String,
    val startOffset: Long = 0L,
    val endOffset: Long = 0L,
    val depth: Int = 0,
    val fragment: String = ""
)

@Serializable
data class BookIndex(
    val title: String,
    val author: String = "",
    val language: String = "",
    val description: String = "",
    val chapters: List<ChapterRef>,
    val coverResourcePath: String? = null
)

sealed interface ReaderBlock {
    val index: Int
    val speakableText: String?

    data class Heading(
        override val index: Int,
        val text: String,
        val level: Int = 1
    ) : ReaderBlock {
        override val speakableText: String get() = text
    }

    data class Paragraph(
        override val index: Int,
        val text: String,
        val isQuote: Boolean = false
    ) : ReaderBlock {
        override val speakableText: String get() = text
    }

    data class Image(
        override val index: Int,
        val resourcePath: String,
        val altText: String = ""
    ) : ReaderBlock {
        override val speakableText: String? get() = null
    }

    data class Divider(
        override val index: Int
    ) : ReaderBlock {
        override val speakableText: String? get() = null
    }
}

data class ChapterContent(
    val chapterIndex: Int,
    val title: String,
    val blocks: List<ReaderBlock>
)

data class BookSearchHit(
    val chapterIndex: Int,
    val chapterTitle: String,
    val blockIndex: Int,
    val snippet: String
)
