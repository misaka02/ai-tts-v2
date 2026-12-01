package com.aitts.v2.reader.parser

import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.model.ReaderBlock
import java.io.File
import java.io.IOException

/**
 * Pure-JVM CBZ comic archive parser supporting natural numeric page ordering
 * and chunked multi-chapter viewing.
 */
class CbzBookParser : BookFormatParser {

    override val format: BookFormat = BookFormat.CBZ
    override val extensions: List<String> = BookFormat.CBZ.extensions

    override fun canParse(file: File, fileName: String): Boolean {
        if (!EpubZipSupport.hasZipMagic(file)) return false
        return runCatching {
            EpubZipSupport.openZipTolerant(file).first.use { zip ->
                val hasEpub = EpubZipSupport.findEntryCaseInsensitive(zip, "META-INF/container.xml") != null ||
                    EpubXmlSupport.findOpfPath(zip) != null
                val hasDocx = EpubZipSupport.findEntryCaseInsensitive(zip, "word/document.xml") != null
                if (hasEpub || hasDocx) return@use false
                val extMatch = fileName.substringAfterLast('.', "").lowercase() in extensions
                val hasImages = listSortedImageEntries(zip).isNotEmpty()
                extMatch || hasImages
            }
        }.getOrDefault(false)
    }

    override fun indexBook(file: File, fallbackTitle: String): BookIndex {
        val entries = EpubZipSupport.openZipTolerant(file).first.use { zip -> listSortedImageEntries(zip) }
        if (entries.isEmpty()) throw IOException("CBZ 漫画压缩包内未找到图片页面")
        val chunkSize = if (entries.size <= 40) entries.size else CHAPTER_IMAGE_COUNT
        val chapters = entries.chunked(chunkSize).mapIndexed { idx, slice ->
            val start = idx * chunkSize
            val end = start + slice.size
            val title = if (entries.size <= chunkSize) fallbackTitle else "第 ${idx + 1} 话 (${start + 1}-$end)"
            ChapterRef(idx, title, "cbz:$start:$end", start.toLong(), end.toLong())
        }
        return BookIndex(title = fallbackTitle, chapters = chapters, coverResourcePath = entries.first())
    }

    override fun loadChapter(file: File, chapter: ChapterRef): ChapterContent {
        val entries = EpubZipSupport.openZipTolerant(file).first.use { zip -> listSortedImageEntries(zip) }
        val start = chapter.startOffset.toInt().coerceIn(0, entries.size)
        val end = if (chapter.endOffset <= 0L) entries.size else chapter.endOffset.toInt().coerceIn(start, entries.size)
        val blocks = entries.subList(start, end).mapIndexed { idx, path ->
            ReaderBlock.Image(index = idx, resourcePath = path, altText = "")
        }
        return ChapterContent(chapter.index, chapter.title, blocks)
    }

    override fun readResource(file: File, resourcePath: String): ByteArray? = runCatching {
        EpubZipSupport.openZipTolerant(file).first.use { zip ->
            EpubXmlSupport.readZipEntryBytes(zip, resourcePath, MAX_IMAGE_BYTES)
        }
    }.getOrNull()

    private fun listSortedImageEntries(zip: java.util.zip.ZipFile): List<String> {
        val out = mutableListOf<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (out.size >= MAX_ENTRIES) break
            if (e.isDirectory) continue
            val norm = EpubZipSupport.normalizeEntryName(e.name) ?: continue
            val ext = norm.substringAfterLast('.', "").lowercase()
            if (ext in IMAGE_EXTS && !norm.startsWith("__MACOSX/", ignoreCase = true)) {
                out.add(norm)
            }
        }
        return out.sortedWith(::compareNatural)
    }

    private fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                val ea = findDigitRunEnd(a, ia)
                val eb = findDigitRunEnd(b, ib)
                val na = a.substring(ia, ea).trimStart('0')
                val nb = b.substring(ib, eb).trimStart('0')
                val cmp = if (na.length != nb.length) na.length.compareTo(nb.length) else na.compareTo(nb)
                if (cmp != 0) return cmp
                ia = ea
                ib = eb
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }

    private fun findDigitRunEnd(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isDigit()) i++
        return i
    }

    companion object {
        private const val CHAPTER_IMAGE_COUNT = 25
        private const val MAX_ENTRIES = 20_000
        private const val MAX_IMAGE_BYTES = 24 * 1024 * 1024
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    }
}
