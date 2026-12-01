package com.aitts.v2.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.parser.EpubEncodingNormalizer
import com.aitts.v2.reader.parser.EpubZipSupport
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

internal data class ZipResolution(
    val file: File,
    val fileName: String,
    val detectedExt: String
)

/**
 * Supports ZIP container sniffing/unwrapping (EPUB, DOCX, CBZ, zipped FB2/TXT/EPUB),
 * native Android `PdfRenderer` page indexing & cover generation, and lazy repair of legacy EPUBs.
 */
internal object BookImportSupport {

    private const val MARKER_EPUB_NORM = ".epub_norm_v2"
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
    private val INNER_BOOK_EXTS = setOf(
        "epub", "mobi", "azw3", "azw", "prc", "fb2", "docx",
        "pdf", "md", "markdown", "html", "htm", "xhtml", "txt"
    )

    private data class ZipScan(
        val hasEpubManifest: Boolean,
        val hasDocx: Boolean,
        val hasImage: Boolean,
        val innerEntry: java.util.zip.ZipEntry?,
        val innerName: String
    )

    fun ensureEpubNormalizedOnOpen(bookDir: File, epubFile: File): Boolean {
        val marker = File(bookDir, MARKER_EPUB_NORM)
        if (marker.exists() || !epubFile.exists()) return false
        return runCatching {
            val rewrote = EpubEncodingNormalizer.normalizeToUtf8IfNeeded(epubFile)
            marker.writeText("ok")
            rewrote
        }.getOrDefault(false)
    }

    fun markEpubNormalized(bookDir: File) {
        runCatching { File(bookDir, MARKER_EPUB_NORM).writeText("ok") }
    }

    fun classifyOrUnwrapZip(zipFile: File, bookDir: File, originalName: String, maxBytes: Long): ZipResolution {
        val ext = originalName.substringAfterLast('.', "").lowercase()
        EpubZipSupport.openZipTolerant(zipFile).first.use { zip ->
            val scan = scanZipArchive(zip)
            return when {
                scan.hasEpubManifest -> ZipResolution(zipFile, originalName, "epub")
                scan.hasDocx -> ZipResolution(zipFile, originalName, "docx")
                ext == "cbz" || (scan.hasImage && scan.innerEntry == null) ->
                    ZipResolution(zipFile, originalName, "cbz")
                scan.innerEntry != null -> extractInnerBook(zip, scan.innerEntry, scan.innerName, bookDir, maxBytes)
                ext == "epub" -> throw IOException("文件不是有效的 EPUB 电子书（缺少 META-INF/container.xml 或 OPF）")
                else -> throw IOException("压缩包内未找到受支持的电子书文件")
            }
        }
    }

    private fun scanZipArchive(zip: ZipFile): ZipScan {
        var hasEpub = false
        var hasDocx = false
        var hasImage = false
        var innerEntry: java.util.zip.ZipEntry? = null
        var innerName = ""
        var innerPriority = Int.MAX_VALUE
        var seen = 0
        val entries = zip.entries()
        while (entries.hasMoreElements() && seen++ < MAX_ZIP_SCAN_ENTRIES) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val norm = EpubZipSupport.normalizeEntryName(entry.name) ?: continue
            if (norm.startsWith("__MACOSX/", ignoreCase = true)) continue
            val entryExt = norm.substringAfterLast('.', "").lowercase()
            when {
                norm.equals("META-INF/container.xml", true) || entryExt == "opf" -> hasEpub = true
                norm.equals("word/document.xml", true) -> hasDocx = true
                entryExt in IMAGE_EXTS -> hasImage = true
                entryExt in INNER_BOOK_EXTS -> {
                    val rank = innerBookPriority(norm.substringAfterLast('/'), entryExt)
                    if (rank < innerPriority) {
                        innerPriority = rank
                        innerEntry = entry
                        innerName = norm.substringAfterLast('/')
                    }
                }
            }
        }
        return ZipScan(hasEpub, hasDocx, hasImage, innerEntry, innerName)
    }

    private fun innerBookPriority(fileName: String, ext: String): Int {
        val baseRank = when (ext) {
            "epub" -> 0
            "mobi", "azw3", "azw", "prc" -> 1
            "pdf" -> 2
            "fb2" -> 3
            "docx" -> 4
            "md", "markdown" -> 5
            "html", "htm", "xhtml" -> 6
            else -> 7
        }
        val lower = fileName.lowercase()
        val isDocNote = lower.startsWith("readme") || lower.startsWith("license") || lower.startsWith("changelog")
        return if (isDocNote) baseRank + 20 else baseRank
    }

    private const val MAX_ZIP_SCAN_ENTRIES = 50_000

    private fun extractInnerBook(
        zip: ZipFile,
        entry: java.util.zip.ZipEntry,
        innerName: String,
        bookDir: File,
        maxBytes: Long
    ): ZipResolution {
        val innerExt = innerName.substringAfterLast('.', "").lowercase()
        val destExt = when (innerExt) {
            "azw3", "azw", "prc", "mobi" -> "mobi"
            "markdown" -> "md"
            "htm", "xhtml" -> "html"
            else -> innerExt
        }
        val unwrapped = File(bookDir, "unwrapped.$destExt")
        zip.getInputStream(entry).use { input ->
            unwrapped.outputStream().use { out ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) throw IOException("$innerName 超出 ${maxBytes / (1024 * 1024)} MB 大小上限")
                    out.write(buf, 0, n)
                }
            }
        }
        return ZipResolution(unwrapped, innerName, destExt)
    }

    fun indexPdfAndSaveCover(pdfFile: File, fallbackTitle: String, bookDir: File): Pair<BookIndex, String?> {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        return pfd.use { fd ->
            PdfRenderer(fd).use { renderer ->
                val count = renderer.pageCount
                if (count <= 0) throw IOException("PDF 文档不包含有效页面")
                val chapters = (0 until count).map { i ->
                    ChapterRef(
                        index = i,
                        title = "第 ${i + 1} 页",
                        locator = "pdf:$i",
                        startOffset = i.toLong(),
                        endOffset = (i + 1).toLong()
                    )
                }
                val coverFileName = renderPdfCover(renderer, bookDir)
                BookIndex(title = fallbackTitle, chapters = chapters) to coverFileName
            }
        }
    }

    private fun renderPdfCover(renderer: PdfRenderer, bookDir: File): String? = runCatching {
        renderer.openPage(0).use { page ->
            val targetW = minOf(420, page.width.coerceAtLeast(180))
            val targetH = ((targetW.toFloat() / page.width.coerceAtLeast(1)) * page.height.coerceAtLeast(1))
                .toInt().coerceIn(120, 760)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val coverFile = File(bookDir, "cover.img")
                coverFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                coverFile.name
            } finally {
                bmp.recycle()
            }
        }
    }.getOrNull()
}
