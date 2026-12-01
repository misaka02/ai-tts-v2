package com.aitts.v2.reader

import com.aitts.v2.reader.parser.EpubBookParser
import com.aitts.v2.reader.parser.EpubEncodingNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class EpubEncodingNormalizerTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun `leaves clean UTF-8 EPUB untouched`() {
        val file = buildTestEpub(
            "utf8.epub",
            charset = Charsets.UTF_8,
            declared = "UTF-8",
            bodyText = "沙滩彼端，零零散散地矗立着某种由木材与石材拼凑而成的物什。"
        )
        assertFalse(EpubEncodingNormalizer.normalizeToUtf8IfNeeded(file))
    }

    @Test
    fun `normalizes GB18030 and Shift_JIS EPUBs to clean UTF-8 keeping mimetype stored first`() {
        val gbBody = "第一章 风起青萍之末，大漠孤烟直，长河落日圆。"
        val gbEpub = buildTestEpub(
            "gbk.epub",
            charset = Charset.forName("GB18030"),
            declared = "GBK",
            bodyText = gbBody
        )
        assertTrue(EpubEncodingNormalizer.normalizeToUtf8IfNeeded(gbEpub))
        assertFalse(EpubEncodingNormalizer.normalizeToUtf8IfNeeded(gbEpub))

        ZipFile(gbEpub).use { zip ->
            val firstEntry = zip.entries().nextElement()
            assertEquals("mimetype", firstEntry.name)
            assertEquals(ZipEntry.STORED, firstEntry.method)
            val xhtml = zip.getInputStream(zip.getEntry("OEBPS/ch1.xhtml")).bufferedReader(Charsets.UTF_8).readText()
            assertTrue(xhtml.contains("encoding=\"UTF-8\""))
            assertTrue(xhtml.contains(gbBody))
        }

        val sjisBody = "プロローグ：ゴジラは海の深淵で夢を見ていた。"
        val sjisEpub = buildTestEpub(
            "sjis.epub",
            charset = Charset.forName("Shift_JIS"),
            declared = "Shift_JIS",
            bodyText = sjisBody
        )
        assertTrue(EpubEncodingNormalizer.normalizeToUtf8IfNeeded(sjisEpub))
        val parser = EpubBookParser()
        val index = parser.indexBook(sjisEpub, "sjis")
        val content = parser.loadChapter(sjisEpub, index.chapters.first())
        assertTrue(content.blocks.any { it.speakableText?.contains("ゴジラ") == true })
    }

    @Test
    fun `recovers GBK-filename ZIP EPUB with backslash paths and missing container xml`() {
        val gbk = Charset.forName("GB18030")
        val wildEpub = tempFolder.newFile("wild_gbk.epub")
        val opf = """<?xml version="1.0" encoding="GBK"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>野生图书</dc:title></metadata>
              <manifest><item id="c1" href="章节一.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="c1"/></spine>
            </package>
        """.trimIndent()
        val ch1 = """<?xml version="1.0" encoding="GBK"?>
            <html xmlns="http://www.w3.org/1999/xhtml"><head><title>第1章 初遇</title></head>
            <body><h1>第1章 初遇</h1><p>这是一段由 GBK 路径打包的无 container.xml 野生 EPUB 正文。</p></body></html>
        """.trimIndent()
        ZipOutputStream(wildEpub.outputStream(), gbk).use { zos ->
            zos.putNextEntry(ZipEntry("OEBPS\\content.opf"))
            zos.write(opf.toByteArray(gbk))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("OEBPS\\章节一.xhtml"))
            zos.write(ch1.toByteArray(gbk))
            zos.closeEntry()
        }

        val parser = EpubBookParser()
        assertTrue(parser.canParse(wildEpub, "wild_gbk.epub"))
        assertTrue(EpubEncodingNormalizer.normalizeToUtf8IfNeeded(wildEpub))
        assertFalse(EpubEncodingNormalizer.normalizeToUtf8IfNeeded(wildEpub))

        ZipFile(wildEpub, Charsets.UTF_8).use { zip ->
            assertEquals("mimetype", zip.entries().nextElement().name)
            assertTrue(zip.getEntry("META-INF/container.xml") != null)
            assertTrue(zip.getEntry("OEBPS/章节一.xhtml") != null)
        }
        val index = parser.indexBook(wildEpub, "wild_gbk")
        assertEquals("野生图书", index.title)
        val chapter = parser.loadChapter(wildEpub, index.chapters.first())
        assertTrue(chapter.blocks.any { it.speakableText?.contains("野生 EPUB 正文") == true })
    }

    private fun buildTestEpub(name: String, charset: Charset, declared: String, bodyText: String): File {
        val outFile = tempFolder.newFile(name)
        val container = """<?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>
        """.trimIndent()
        val opf = """<?xml version="1.0" encoding="$declared"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Test</dc:title></metadata>
              <manifest><item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="c1"/></spine>
            </package>
        """.trimIndent()
        val ch1 = """<?xml version="1.0" encoding="$declared"?>
            <html xmlns="http://www.w3.org/1999/xhtml"><head><meta charset="$declared"/><title>Ch1</title></head>
            <body><p>$bodyText</p></body></html>
        """.trimIndent()
        val mt = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        ZipOutputStream(outFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mt.size.toLong()
                compressedSize = mt.size.toLong()
                crc = CRC32().apply { update(mt) }.value
            })
            zos.write(mt)
            zos.closeEntry()

            for ((entryName, raw) in listOf(
                "META-INF/container.xml" to container.toByteArray(Charsets.UTF_8),
                "OEBPS/content.opf" to opf.toByteArray(charset),
                "OEBPS/ch1.xhtml" to ch1.toByteArray(charset)
            )) {
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(raw)
                zos.closeEntry()
            }
        }
        return outFile
    }
}
