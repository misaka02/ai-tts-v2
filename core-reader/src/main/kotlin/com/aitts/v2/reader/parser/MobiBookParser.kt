package com.aitts.v2.reader.parser

import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.model.ReaderBlock
import java.io.File
import java.io.IOException

/**
 * Pure-JVM DRM-free MOBI / PRC / AZW / AZW3 parser backed by [MobiBinarySupport] and [EpubHtmlParser].
 */
class MobiBookParser : BookFormatParser {

    override val format: BookFormat = BookFormat.MOBI
    override val extensions: List<String> = BookFormat.MOBI.extensions

    override fun canParse(file: File, fileName: String): Boolean = MobiBinarySupport.isMobiMagic(file)

    override fun indexBook(file: File, fallbackTitle: String): BookIndex {
        val header = MobiBinarySupport.readHeader(file)
        val html = MobiBinarySupport.decodeHtmlText(file, header)
        val blocks = parseMobiBlocks(html)
        if (blocks.isEmpty()) throw IOException("MOBI/AZW 文件未解析到可读内容")
        val title = header.title.ifBlank { fallbackTitle }
        val chapters = splitBlocksIntoChapters(blocks, title)
        val coverPath = if (header.coverRecordOffset >= 0) {
            "mobi_img:${header.coverRecordOffset + 1}"
        } else {
            blocks.firstNotNullOfOrNull { (it as? ReaderBlock.Image)?.resourcePath }
        }
        return BookIndex(
            title = title,
            author = header.author,
            chapters = chapters,
            coverResourcePath = coverPath
        )
    }

    override fun loadChapter(file: File, chapter: ChapterRef): ChapterContent {
        val header = MobiBinarySupport.readHeader(file)
        val html = MobiBinarySupport.decodeHtmlText(file, header)
        val allBlocks = parseMobiBlocks(html)
        val start = chapter.startOffset.toInt().coerceIn(0, allBlocks.size)
        val end = if (chapter.endOffset <= 0L) allBlocks.size else chapter.endOffset.toInt().coerceIn(start, allBlocks.size)
        val slice = allBlocks.subList(start, end).mapIndexed { idx, block ->
            when (block) {
                is ReaderBlock.Heading -> block.copy(index = idx)
                is ReaderBlock.Paragraph -> block.copy(index = idx)
                is ReaderBlock.Image -> block.copy(index = idx)
                is ReaderBlock.Divider -> block.copy(index = idx)
            }
        }
        return ChapterContent(chapter.index, chapter.title, slice)
    }

    override fun readResource(file: File, resourcePath: String): ByteArray? {
        val clean = resourcePath.trim()
        if (!clean.startsWith(IMG_PREFIX)) return null
        val recNum = clean.removePrefix(IMG_PREFIX).toIntOrNull() ?: return null
        return runCatching {
            val header = MobiBinarySupport.readHeader(file)
            MobiBinarySupport.readImageRecord(file, header, recNum)
        }.getOrNull()
    }

    private fun parseMobiBlocks(rawHtml: String): List<ReaderBlock> {
        val normalized = rawHtml
            .replace(RECINDEX_IMG_RE) { m -> "<img src=\"$IMG_PREFIX${m.groupValues[1].toIntOrNull() ?: 1}\" />" }
            .replace(PAGEBREAK_RE, "<hr />")
        return EpubHtmlParser.parse(normalized, "", smartRubyReading = true, stripNoterefMarkers = false)
    }

    private fun splitBlocksIntoChapters(blocks: List<ReaderBlock>, bookTitle: String): List<ChapterRef> {
        val headingPoints = blocks.mapIndexedNotNull { idx, b ->
            if (b is ReaderBlock.Heading && b.level <= 2) idx to b.text else null
        }
        if (headingPoints.size >= 2) {
            val out = mutableListOf<ChapterRef>()
            if (headingPoints.first().first > 0) {
                val firstEnd = headingPoints.first().first
                out.add(ChapterRef(0, "序言 / 扉页", "mobi:0:$firstEnd", 0L, firstEnd.toLong()))
            }
            headingPoints.forEachIndexed { idx, (start, title) ->
                val end = if (idx + 1 < headingPoints.size) headingPoints[idx + 1].first else blocks.size
                if (end > start) out.add(ChapterRef(out.size, title, "mobi:$start:$end", start.toLong(), end.toLong()))
            }
            return out
        }
        val out = mutableListOf<ChapterRef>()
        var cursor = 0
        while (cursor < blocks.size) {
            val end = minOf(cursor + VIRTUAL_CHAPTER_BLOCKS, blocks.size)
            val title = if (cursor == 0 && end == blocks.size) bookTitle else "第 ${out.size + 1} 节"
            out.add(ChapterRef(out.size, title, "mobi:$cursor:$end", cursor.toLong(), end.toLong()))
            cursor = end
        }
        return out
    }

    companion object {
        private const val IMG_PREFIX = "mobi_img:"
        private const val VIRTUAL_CHAPTER_BLOCKS = 100
        private val RECINDEX_IMG_RE = Regex(
            """<img\b[^>]*(?:media)?recindex\s*=\s*["']?(\d+)["']?[^>]*>""",
            RegexOption.IGNORE_CASE
        )
        private val PAGEBREAK_RE = Regex("""<mbp:pagebreak\b[^>]*/?>""", RegexOption.IGNORE_CASE)
    }
}
