package com.aitts.v2.reader

import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.ReaderBlock
import com.aitts.v2.reader.parser.BookFormatRegistry
import com.aitts.v2.reader.parser.CbzBookParser
import com.aitts.v2.reader.parser.DocxBookParser
import com.aitts.v2.reader.parser.Fb2BookParser
import com.aitts.v2.reader.parser.HtmlBookParser
import com.aitts.v2.reader.parser.MarkdownBookParser
import com.aitts.v2.reader.parser.MobiBookParser
import com.aitts.v2.reader.parser.PdfMetadataParser
import com.aitts.v2.reader.parser.TxtBookParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MultiFormatParsersTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val tinyPng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    )

    @Test
    fun `Fb2BookParser parses metadata, base64 cover, sections, poems, and inline images`() {
        val b64Img = Base64.getEncoder().encodeToString(tinyPng)
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink">
              <description>
                <title-info>
                  <book-title>星辰来信</book-title>
                  <author><first-name>明</first-name><last-name>林</last-name></author>
                  <coverpage><image l:href="#cover.png"/></coverpage>
                </title-info>
              </description>
              <body>
                <section>
                  <title><p>序幕</p></title>
                  <epigraph><p>仰望星空</p></epigraph>
                  <p>这是第一段正文内容。</p>
                  <empty-line/>
                  <image l:href="#cover.png" alt="插图"/>
                </section>
              </body>
              <binary id="cover.png" content-type="image/png">$b64Img</binary>
            </FictionBook>
        """.trimIndent()
        val file = tempFolder.newFile("sample.fb2").apply { writeText(xml, Charsets.UTF_8) }
        val parser = Fb2BookParser()
        assertTrue(parser.canParse(file, file.name))
        val idx = parser.indexBook(file, "fallback")
        assertEquals("星辰来信", idx.title)
        assertEquals("明 林", idx.author)
        assertEquals("cover.png", idx.coverResourcePath)
        val ch = parser.loadChapter(file, idx.chapters.first())
        assertTrue(ch.blocks.any { it is ReaderBlock.Heading && it.text == "序幕" })
        assertTrue(ch.blocks.any { it is ReaderBlock.Paragraph && it.isQuote && it.text == "仰望星空" })
        assertTrue(ch.blocks.any { it is ReaderBlock.Divider })
        assertArrayEquals(tinyPng, parser.readResource(file, "#cover.png"))
    }

    @Test
    fun `DocxBookParser extracts headings, paragraphs, tables, and embedded images`() {
        val docx = tempFolder.newFile("doc.docx")
        val docXml = """<?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                        xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第一章 总纲</w:t></w:r></w:p>
                <w:p><w:r><w:t>这是 DOCX 正文段落。</w:t></w:r></w:p>
                <w:p><w:r><w:drawing><a:blip r:embed="rId1"/></w:drawing></w:r></w:p>
                <w:tbl><w:tr><w:tc><w:p><w:r><w:t>项目</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>结果</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>第二章 实践</w:t></w:r></w:p>
                <w:p><w:r><w:t>第二章内容。</w:t></w:r></w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val relsXml = """<?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Target="media/img1.png"/>
            </Relationships>
        """.trimIndent()
        val coreXml = """<?xml version="1.0" encoding="UTF-8"?>
            <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties"
                               xmlns:dc="http://purl.org/dc/elements/1.1/">
              <dc:title>工程手册</dc:title><dc:creator>作者甲</dc:creator>
            </cp:coreProperties>
        """.trimIndent()
        ZipOutputStream(docx.outputStream()).use { z ->
            for ((n, bytes) in listOf(
                "word/document.xml" to docXml.toByteArray(),
                "word/_rels/document.xml.rels" to relsXml.toByteArray(),
                "docProps/core.xml" to coreXml.toByteArray(),
                "word/media/img1.png" to tinyPng
            )) {
                z.putNextEntry(ZipEntry(n)); z.write(bytes); z.closeEntry()
            }
        }
        val parser = DocxBookParser()
        assertTrue(parser.canParse(docx, docx.name))
        val idx = parser.indexBook(docx, "doc")
        assertEquals("工程手册", idx.title)
        assertEquals("作者甲", idx.author)
        assertEquals(2, idx.chapters.size)
        val ch1 = parser.loadChapter(docx, idx.chapters[0])
        assertTrue(ch1.blocks.any { it is ReaderBlock.Paragraph && it.text.contains("项目 | 结果") })
        assertArrayEquals(tinyPng, parser.readResource(docx, idx.coverResourcePath!!))
    }

    @Test
    fun `MobiBookParser decodes uncompressed MOBI with EXTH metadata and rejects DRM`() {
        val html = "<html><body><h1>第一章 开端</h1><p>中文 MOBI 电子书内容。<img recindex=\"00001\"/></p><h1>第二章</h1><p>后续段落。</p></body></html>"
        val mobi = buildSyntheticMobi("test.mobi", "云端小说", html.toByteArray(Charsets.UTF_8), encrypted = false)
        val parser = MobiBookParser()
        assertTrue(parser.canParse(mobi, mobi.name))
        val idx = parser.indexBook(mobi, "fallback")
        assertEquals("云端小说", idx.title)
        assertEquals(2, idx.chapters.size)
        val ch1 = parser.loadChapter(mobi, idx.chapters[0])
        assertTrue(ch1.blocks.any { it.speakableText?.contains("中文 MOBI 电子书内容") == true })
        assertArrayEquals(tinyPng, parser.readResource(mobi, "mobi_img:1"))

        val drmMobi = buildSyntheticMobi("drm.azw3", "Locked", html.toByteArray(Charsets.UTF_8), encrypted = true)
        var threwDrm = false
        try {
            parser.indexBook(drmMobi, "drm")
        } catch (_: IOException) {
            threwDrm = true
        }
        assertTrue(threwDrm)
    }

    @Test
    fun `CbzBookParser sorts pages naturally and PdfMetadataParser detects PDF magic`() {
        val cbz = tempFolder.newFile("comic.cbz")
        ZipOutputStream(cbz.outputStream()).use { z ->
            for (n in listOf("page10.png", "page2.png", "page1.png")) {
                z.putNextEntry(ZipEntry(n)); z.write(tinyPng); z.closeEntry()
            }
        }
        val cbzParser = CbzBookParser()
        assertTrue(cbzParser.canParse(cbz, "comic.cbz"))
        val idx = cbzParser.indexBook(cbz, "comic")
        assertEquals("page1.png", idx.coverResourcePath)
        val blocks = cbzParser.loadChapter(cbz, idx.chapters.first()).blocks.map { (it as ReaderBlock.Image).resourcePath }
        assertEquals(listOf("page1.png", "page2.png", "page10.png"), blocks)

        val pdf = tempFolder.newFile("doc.pdf").apply { writeBytes("%PDF-1.4\n%%EOF".toByteArray()) }
        val pdfParser = PdfMetadataParser()
        assertTrue(pdfParser.canParse(pdf, "doc.pdf"))
        assertFalse(pdfParser.canParse(cbz, "comic.cbz"))
        assertEquals(BookFormat.PDF, BookFormatRegistry.resolve(pdf, "doc.pdf").format)
    }

    @Test
    fun `Txt, Markdown, and Html parsers handle Japanese chapters, BOM headings, and visual noterefs`() {
        val jpTxt = tempFolder.newFile("jp.txt").apply { writeText("プロローグ\n最初の文。\n第1話 出会いの夜\n物語が始まる。", Charsets.UTF_8) }
        val txtIdx = TxtBookParser().indexBook(jpTxt, "jp")
        assertTrue(txtIdx.chapters.any { it.title == "プロローグ" })
        assertTrue(txtIdx.chapters.any { it.title.startsWith("第1話") })

        val bomMd = tempFolder.newFile("bom.md").apply {
            writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "# 封面标题\n正文内容。\n".toByteArray())
        }
        val mdIdx = MarkdownBookParser().indexBook(bomMd, "bom")
        assertEquals("封面标题", mdIdx.title)

        val utf16Md = tempFolder.newFile("u16.md").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "# 标题一\n正文段落\n## 章节二\n次页内容\n".toByteArray(Charsets.UTF_16LE))
        }
        val u16Idx = MarkdownBookParser().indexBook(utf16Md, "u16")
        assertEquals(2, u16Idx.chapters.size)
        assertEquals("章节二", u16Idx.chapters[1].title)

        val html = tempFolder.newFile("note.html").apply {
            writeText("<html><body><p>正文<a epub:type=\"noteref\" href=\"#n1\">[1]</a>继续。</p></body></html>")
        }
        val htmlParser = HtmlBookParser()
        val ch = htmlParser.loadChapter(html, htmlParser.indexBook(html, "note").chapters.first())
        val text = ch.blocks.firstOrNull()?.speakableText.orEmpty()
        assertNotNull(text)
        assertTrue("Visual note marker [1] should stay in HTML reader", text.contains("[1]"))
    }

    private fun buildSyntheticMobi(name: String, title: String, htmlBytes: ByteArray, encrypted: Boolean): File {
        val file = tempFolder.newFile(name)
        val titleBytes = title.toByteArray(Charsets.UTF_8)
        val rec0 = ByteArray(256 + titleBytes.size)
        val bb0 = ByteBuffer.wrap(rec0)
        bb0.putShort(0, 1) // no compression
        bb0.putInt(4, htmlBytes.size)
        bb0.putShort(8, 1) // 1 text record
        bb0.putShort(10, 4096)
        bb0.putShort(12, if (encrypted) 2 else 0)
        "MOBI".toByteArray().copyInto(rec0, 16)
        bb0.putInt(20, 232)
        bb0.putInt(28, 65001) // UTF-8
        bb0.putInt(84, 256)
        bb0.putInt(88, titleBytes.size)
        bb0.putInt(108, 2) // firstImageIndex = 2
        titleBytes.copyInto(rec0, 256)

        val records = listOf(rec0, htmlBytes, tinyPng)
        val headerSize = 78 + records.size * 8
        var offset = headerSize
        val out = ByteArrayOutputStream()
        val pdb = ByteArray(78)
        "BOOK".toByteArray().copyInto(pdb, 60)
        "MOBI".toByteArray().copyInto(pdb, 64)
        ByteBuffer.wrap(pdb).putShort(76, records.size.toShort())
        out.write(pdb)
        for (rec in records) {
            val entry = ByteArray(8)
            ByteBuffer.wrap(entry).putInt(0, offset)
            out.write(entry)
            offset += rec.size
        }
        for (rec in records) out.write(rec)
        file.writeBytes(out.toByteArray())
        return file
    }
}
