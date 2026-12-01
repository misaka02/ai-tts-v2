package com.aitts.v2.reader.parser

import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.model.ReaderBlock
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * Pure-JVM FictionBook 2 (.fb2) XML parser supporting multi-section books,
 * poems/epigraphs/citations, embedded Base64 cover art, and inline illustrations.
 */
class Fb2BookParser : BookFormatParser {

    override val format: BookFormat = BookFormat.FB2
    override val extensions: List<String> = BookFormat.FB2.extensions

    override fun canParse(file: File, fileName: String): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 32L) return false
        if (fileName.substringAfterLast('.', "").lowercase() in extensions) return true
        val head = ByteArray(minOf(1024L, file.length()).toInt())
        file.inputStream().use { it.read(head) }
        val text = String(head, Charsets.ISO_8859_1)
        return text.contains("<FictionBook", ignoreCase = true)
    }

    override fun indexBook(file: File, fallbackTitle: String): BookIndex {
        val doc = parseFb2Document(file)
        val titleInfo = doc.selectFirst("description > title-info")
        val title = titleInfo?.selectFirst("book-title")?.text()?.trim()?.ifBlank { fallbackTitle } ?: fallbackTitle
        val author = extractAuthor(titleInfo)
        val lang = titleInfo?.selectFirst("lang")?.text()?.trim().orEmpty()
        val desc = titleInfo?.selectFirst("annotation")?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val coverHref = titleInfo?.selectFirst("coverpage image")?.let(::extractHref)?.takeIf { it.isNotBlank() }

        val sections = collectSections(doc)
        val chapters = if (sections.isEmpty()) {
            listOf(ChapterRef(0, title, "fb2:0"))
        } else {
            sections.mapIndexed { idx, sec ->
                val secTitle = sec.children().firstOrNull { it.tagName() == "title" }
                    ?.text()?.replace(Regex("\\s+"), " ")?.trim()
                    ?.ifBlank { "第 ${idx + 1} 章" }
                    ?: "第 ${idx + 1} 章"
                ChapterRef(idx, secTitle, "fb2:$idx")
            }
        }
        return BookIndex(title, author, lang, desc, chapters, coverHref)
    }

    override fun loadChapter(file: File, chapter: ChapterRef): ChapterContent {
        val doc = parseFb2Document(file)
        val sections = collectSections(doc)
        val target = sections.getOrNull(chapter.index)
            ?: doc.selectFirst("body")
            ?: return ChapterContent(chapter.index, chapter.title, emptyList())
        val blocks = mutableListOf<ReaderBlock>()
        visitSection(target, blocks, inQuote = false, headingDone = false)
        return ChapterContent(chapter.index, chapter.title, blocks)
    }

    override fun readResource(file: File, resourcePath: String): ByteArray? {
        val cleanId = resourcePath.trim().removePrefix("#")
        if (cleanId.isEmpty() || !file.exists()) return null
        return runCatching {
            val doc = parseFb2Document(file)
            val bin = doc.select("binary").firstOrNull { it.attr("id").equals(cleanId, ignoreCase = true) }
                ?: return null
            val cleanB64 = bin.text().replace(Regex("\\s+"), "")
            val decoded = Base64.getDecoder().decode(cleanB64)
            decoded.takeIf { it.size <= MAX_RESOURCE_BYTES }
        }.getOrNull()
    }

    private fun parseFb2Document(file: File): Document {
        if (file.length() > MAX_FB2_BYTES) {
            throw IOException("FB2 文件超出 ${MAX_FB2_BYTES / (1024 * 1024)} MB 上限")
        }
        val bytes = file.readBytes()
        val detected = CharsetDetector.detectMarkup(bytes, isTruncatedSample = false)
        val xml = String(bytes, detected.bomLength, bytes.size - detected.bomLength, detected.charset)
        return Jsoup.parse(xml, "", Parser.xmlParser())
    }

    private fun collectSections(doc: Document): List<Element> {
        val bodies = doc.select("body")
        val primary = bodies.firstOrNull { !it.attr("name").equals("notes", ignoreCase = true) }
            ?: bodies.firstOrNull()
            ?: return emptyList()
        val topSections = primary.children().filter { it.tagName() == "section" }
        return if (topSections.isNotEmpty()) topSections else listOf(primary)
    }

    private fun extractAuthor(titleInfo: Element?): String {
        val author = titleInfo?.selectFirst("author") ?: return ""
        val nick = author.selectFirst("nickname")?.text()?.trim().orEmpty()
        val parts = listOf("first-name", "middle-name", "last-name")
            .mapNotNull { author.selectFirst(it)?.text()?.trim()?.takeIf(String::isNotEmpty) }
        return if (parts.isNotEmpty()) parts.joinToString(" ") else nick
    }

    private fun visitSection(el: Element, blocks: MutableList<ReaderBlock>, inQuote: Boolean, headingDone: Boolean) {
        for (child in el.children()) {
            when (child.tagName().lowercase()) {
                "title" -> addTextBlocks(child, blocks, isHeading = true, level = if (headingDone) 2 else 1)
                "subtitle" -> addTextBlocks(child, blocks, isHeading = true, level = 2)
                "epigraph", "cite" -> visitSection(child, blocks, inQuote = true, headingDone = true)
                "poem" -> visitPoem(child, blocks)
                "p", "text-author" -> addParagraphOrImage(child, blocks, inQuote)
                "empty-line" -> blocks.add(ReaderBlock.Divider(blocks.size))
                "image" -> addImageBlock(child, blocks)
                "section", "stanza" -> visitSection(child, blocks, inQuote, headingDone = true)
                "v" -> addParagraphOrImage(child, blocks, inQuote = true)
            }
        }
    }

    private fun visitPoem(poem: Element, blocks: MutableList<ReaderBlock>) {
        for (child in poem.children()) {
            when (child.tagName().lowercase()) {
                "title", "subtitle" -> addTextBlocks(child, blocks, isHeading = true, level = 2)
                "stanza" -> {
                    visitSection(child, blocks, inQuote = true, headingDone = true)
                    blocks.add(ReaderBlock.Divider(blocks.size))
                }
                "text-author" -> addParagraphOrImage(child, blocks, inQuote = true)
            }
        }
    }

    private fun addTextBlocks(el: Element, blocks: MutableList<ReaderBlock>, isHeading: Boolean, level: Int) {
        val text = el.text().replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return
        if (isHeading) {
            blocks.add(ReaderBlock.Heading(blocks.size, text, level))
        } else {
            blocks.add(ReaderBlock.Paragraph(blocks.size, text))
        }
    }

    private fun addParagraphOrImage(el: Element, blocks: MutableList<ReaderBlock>, inQuote: Boolean) {
        val text = el.text().replace(Regex("\\s+"), " ").trim()
        if (text.isNotEmpty()) {
            blocks.add(ReaderBlock.Paragraph(blocks.size, text, isQuote = inQuote))
        }
        for (img in el.select("image")) addImageBlock(img, blocks)
    }

    private fun addImageBlock(img: Element, blocks: MutableList<ReaderBlock>) {
        val href = extractHref(img).takeIf { it.isNotBlank() } ?: return
        blocks.add(ReaderBlock.Image(blocks.size, href, img.attr("alt").trim()))
    }

    private fun extractHref(el: Element): String {
        for (attr in listOf("l:href", "xlink:href", "href")) {
            val raw = el.attr(attr).trim().removePrefix("#")
            if (raw.isNotEmpty()) return raw
        }
        return ""
    }

    companion object {
        private const val MAX_FB2_BYTES = 48L * 1024 * 1024
        private const val MAX_RESOURCE_BYTES = 16 * 1024 * 1024
    }
}
