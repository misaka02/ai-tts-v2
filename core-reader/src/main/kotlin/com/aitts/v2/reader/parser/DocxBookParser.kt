package com.aitts.v2.reader.parser

import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.model.ReaderBlock
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Pure-JVM OOXML (.docx) parser reading `word/document.xml`, heading styles,
 * tables, `docProps/core.xml` metadata, and embedded `word/media/` illustrations.
 */
class DocxBookParser : BookFormatParser {

    override val format: BookFormat = BookFormat.DOCX
    override val extensions: List<String> = BookFormat.DOCX.extensions

    override fun canParse(file: File, fileName: String): Boolean {
        if (!EpubZipSupport.hasZipMagic(file)) return false
        return runCatching {
            EpubZipSupport.openZipTolerant(file).first.use { zip ->
                EpubZipSupport.findEntryCaseInsensitive(zip, "word/document.xml") != null
            }
        }.getOrDefault(false)
    }

    override fun indexBook(file: File, fallbackTitle: String): BookIndex {
        EpubZipSupport.openZipTolerant(file).first.use { zip ->
            val coreBytes = EpubXmlSupport.readZipEntryBytes(zip, "docProps/core.xml", MAX_XML_BYTES)
            val coreDoc = coreBytes?.let { EpubXmlSupport.parseXmlDocument(it) }
            val title = firstCoreText(coreDoc, "dc:title", "title").ifBlank { fallbackTitle }
            val author = firstCoreText(coreDoc, "dc:creator", "creator")

            val allBlocks = parseAllBlocks(zip)
            if (allBlocks.isEmpty()) throw IOException("DOCX 文档未包含可读正文内容")
            val coverPath = allBlocks.firstNotNullOfOrNull { (it as? ReaderBlock.Image)?.resourcePath }
            val chapters = splitBlocksIntoChapters(allBlocks, title)
            return BookIndex(title = title, author = author, chapters = chapters, coverResourcePath = coverPath)
        }
    }

    override fun loadChapter(file: File, chapter: ChapterRef): ChapterContent {
        EpubZipSupport.openZipTolerant(file).first.use { zip ->
            val allBlocks = parseAllBlocks(zip)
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
    }

    override fun readResource(file: File, resourcePath: String): ByteArray? = runCatching {
        EpubZipSupport.openZipTolerant(file).first.use { zip ->
            EpubXmlSupport.readZipEntryBytes(zip, resourcePath, MAX_IMAGE_BYTES)
        }
    }.getOrNull()

    private fun parseAllBlocks(zip: ZipFile): List<ReaderBlock> {
        val docBytes = EpubXmlSupport.readZipEntryBytes(zip, "word/document.xml", MAX_XML_BYTES)
            ?: throw IOException("缺少 word/document.xml")
        val doc = EpubXmlSupport.parseXmlDocument(docBytes) ?: throw IOException("word/document.xml 解析失败")
        val relsMap = loadRelationships(zip)
        val bodies = doc.getElementsByTagName("w:body")
        val body = (if (bodies.length > 0) bodies.item(0) as? Element else doc.documentElement) ?: return emptyList()

        val blocks = mutableListOf<ReaderBlock>()
        val children = body.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            when (child.tagName.substringAfter(':')) {
                "p" -> appendParagraph(child, relsMap, blocks)
                "tbl" -> appendTable(child, blocks)
            }
        }
        return blocks
    }

    private fun loadRelationships(zip: ZipFile): Map<String, String> {
        val relBytes = EpubXmlSupport.readZipEntryBytes(zip, "word/_rels/document.xml.rels", MAX_XML_BYTES) ?: return emptyMap()
        val relDoc = EpubXmlSupport.parseXmlDocument(relBytes) ?: return emptyMap()
        val map = HashMap<String, String>()
        val nodes = relDoc.getElementsByTagName("Relationship")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val id = el.getAttribute("Id").trim()
            val target = el.getAttribute("Target").trim()
            val mode = el.getAttribute("TargetMode").trim()
            if (id.isNotEmpty() && target.isNotEmpty() && !mode.equals("External", ignoreCase = true)) {
                EpubXmlSupport.normalizeZipPath("word", target)?.let { map[id] = it }
            }
        }
        return map
    }

    private fun appendParagraph(p: Element, relsMap: Map<String, String>, blocks: MutableList<ReaderBlock>) {
        val level = detectHeadingLevel(p)
        val sb = StringBuilder()
        val imgs = mutableListOf<String>()
        collectParagraphNodes(p, sb, imgs, relsMap)
        val text = sb.toString().replace(Regex("[ \\t\\r]+"), " ").trim()
        if (text.isNotEmpty()) {
            val block = if (level > 0) {
                ReaderBlock.Heading(blocks.size, text, level)
            } else {
                ReaderBlock.Paragraph(blocks.size, text)
            }
            blocks.add(block)
        }
        for (imgPath in imgs) {
            blocks.add(ReaderBlock.Image(blocks.size, imgPath, ""))
        }
    }

    private fun collectParagraphNodes(
        node: Node,
        sb: StringBuilder,
        imgs: MutableList<String>,
        relsMap: Map<String, String>
    ) {
        if (node !is Element) return
        when (node.tagName.substringAfter(':')) {
            "t", "delText" -> sb.append(node.textContent)
            "tab" -> sb.append("    ")
            "br", "cr" -> sb.append(' ')
            "blip" -> {
                val rid = node.getAttribute("r:embed").ifBlank { node.getAttribute("r:link") }
                relsMap[rid]?.let { imgs.add(it) }
            }
            "imagedata" -> {
                val rid = node.getAttribute("r:id").ifBlank { node.getAttribute("r:href") }
                relsMap[rid]?.let { imgs.add(it) }
            }
            else -> {
                val children = node.childNodes
                for (i in 0 until children.length) collectParagraphNodes(children.item(i), sb, imgs, relsMap)
            }
        }
    }

    private fun appendTable(tbl: Element, blocks: MutableList<ReaderBlock>) {
        val rows = tbl.getElementsByTagName("w:tr")
        for (i in 0 until rows.length) {
            val row = rows.item(i) as? Element ?: continue
            val cells = row.getElementsByTagName("w:tc")
            val cellTexts = (0 until cells.length).mapNotNull { c ->
                val tc = cells.item(c) as? Element ?: return@mapNotNull null
                tc.textContent.replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
            }
            if (cellTexts.isNotEmpty()) {
                blocks.add(ReaderBlock.Paragraph(blocks.size, cellTexts.joinToString(" | ")))
            }
        }
    }

    private fun detectHeadingLevel(p: Element): Int {
        val pPr = childByLocalName(p, "pPr") ?: return 0
        val pStyle = childByLocalName(pPr, "pStyle") ?: return 0
        val raw = pStyle.getAttribute("w:val").ifBlank { pStyle.getAttribute("val") }.trim()
        val match = HEADING_STYLE_RE.find(raw) ?: return 0
        return (match.groupValues[1].toIntOrNull() ?: 1).coerceIn(1, 4)
    }

    private fun childByLocalName(parent: Element, localName: String): Element? {
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val el = list.item(i) as? Element ?: continue
            if (el.tagName.substringAfter(':') == localName) return el
        }
        return null
    }

    private fun splitBlocksIntoChapters(blocks: List<ReaderBlock>, fallbackTitle: String): List<ChapterRef> {
        val headingPoints = blocks.mapIndexedNotNull { idx, b ->
            if (b is ReaderBlock.Heading && b.level <= 2) idx to b.text else null
        }
        if (headingPoints.size >= 2) {
            val out = mutableListOf<ChapterRef>()
            if (headingPoints.first().first > 0) {
                val end = headingPoints.first().first
                out.add(ChapterRef(0, "前言", "docx:0:$end", 0L, end.toLong()))
            }
            headingPoints.forEachIndexed { idx, (start, title) ->
                val end = if (idx + 1 < headingPoints.size) headingPoints[idx + 1].first else blocks.size
                if (end > start) out.add(ChapterRef(out.size, title, "docx:$start:$end", start.toLong(), end.toLong()))
            }
            return out
        }
        val out = mutableListOf<ChapterRef>()
        var cursor = 0
        while (cursor < blocks.size) {
            val end = minOf(cursor + VIRTUAL_CHAPTER_BLOCKS, blocks.size)
            val label = if (cursor == 0 && end == blocks.size) fallbackTitle else "第 ${out.size + 1} 节"
            out.add(ChapterRef(out.size, label, "docx:$cursor:$end", cursor.toLong(), end.toLong()))
            cursor = end
        }
        return out
    }

    private fun firstCoreText(doc: Document?, vararg tags: String): String {
        doc ?: return ""
        for (tag in tags) {
            val nodes = doc.getElementsByTagName(tag)
            if (nodes.length > 0) {
                val txt = nodes.item(0)?.textContent?.trim().orEmpty()
                if (txt.isNotEmpty()) return txt
            }
        }
        return ""
    }

    companion object {
        private const val MAX_XML_BYTES = 24 * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        private const val VIRTUAL_CHAPTER_BLOCKS = 120
        private val HEADING_STYLE_RE = Regex("""^(?:Heading|heading|标题|Title)?\s*([1-6])$""")
    }
}
