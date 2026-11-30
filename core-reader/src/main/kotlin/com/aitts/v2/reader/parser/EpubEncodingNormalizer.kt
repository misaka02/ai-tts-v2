package com.aitts.v2.reader.parser

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Normalizes non-UTF-8 EPUB text/markup/CSS entries to clean UTF-8 without BOM
 * so Readium 3.0.0's strict UTF-8 HtmlInjector never produces replacement mojibake.
 */
object EpubEncodingNormalizer {

    private const val MAX_TEXT_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 768L * 1024 * 1024
    private const val MAX_MIMETYPE_BYTES = 256L
    private val TEXT_EXTS = setOf("xhtml", "html", "htm", "opf", "ncx", "css", "xml", "svg")
    private val XML_ENCODING_ATTR_RE = Regex(
        """(<\?xml\b[^>]*\bencoding\s*=\s*["'])([^"']+)(["'])""",
        RegexOption.IGNORE_CASE
    )
    private val META_CHARSET_RE = Regex(
        """(<meta\b[^>]*\bcharset\s*=\s*["']?\s*)([A-Za-z0-9._-]+)""",
        RegexOption.IGNORE_CASE
    )
    private val CSS_CHARSET_RE = Regex(
        """(@charset\s+["'])([^"']+)(["']\s*;)""",
        RegexOption.IGNORE_CASE
    )

    fun normalizeToUtf8IfNeeded(epubFile: File): Boolean {
        if (!epubFile.exists() || !epubFile.isFile) return false
        val needsRewrite = ZipFile(epubFile).use { zip -> scanNeedsRewrite(zip) }
        if (!needsRewrite) return false

        val parent = epubFile.parentFile ?: return false
        val tempFile = File(parent, "${epubFile.name}.utf8tmp")
        try {
            ZipFile(epubFile).use { zip ->
                ZipOutputStream(tempFile.outputStream().buffered()).use { zout ->
                    writeNormalizedArchive(zip, zout)
                }
            }
            if (!tempFile.exists() || tempFile.length() < 64L) {
                tempFile.delete()
                return false
            }
            if (!epubFile.delete() || !tempFile.renameTo(epubFile)) {
                tempFile.copyTo(epubFile, overwrite = true)
                tempFile.delete()
            }
            return true
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun scanNeedsRewrite(zip: ZipFile): Boolean {
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || !isTextEntry(entry.name)) continue
            val bytes = readBoundedEntry(zip, entry) ?: continue
            val detected = CharsetDetector.detectMarkup(bytes, isTruncatedSample = false)
            if (detected.charset != Charsets.UTF_8 || detected.bomLength > 0) return true
        }
        return false
    }

    private fun writeNormalizedArchive(zip: ZipFile, zout: ZipOutputStream) {
        zip.getEntry("mimetype")?.let { mtEntry ->
            val mtOut = ByteArrayOutputStream()
            zip.getInputStream(mtEntry).use { copyWithinBudget(it, mtOut, MAX_MIMETYPE_BYTES) }
            val mtBytes = mtOut.toByteArray()
            val stored = ZipEntry("mimetype").apply {
                method = ZipEntry.STORED
                size = mtBytes.size.toLong()
                compressedSize = mtBytes.size.toLong()
                crc = CRC32().apply { update(mtBytes) }.value
            }
            zout.putNextEntry(stored)
            zout.write(mtBytes)
            zout.closeEntry()
        }

        var budget = MAX_TOTAL_BYTES
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || entry.name == "mimetype") continue
            val next = ZipEntry(entry.name).apply {
                method = ZipEntry.DEFLATED
                if (entry.time > 0L) time = entry.time
            }
            zout.putNextEntry(next)
            val raw = if (isTextEntry(entry.name)) readBoundedEntry(zip, entry) else null
            budget -= if (raw != null) {
                val out = transcodeEntryIfNeeded(raw)
                zout.write(out)
                out.size.toLong()
            } else {
                zip.getInputStream(entry).use { copyWithinBudget(it, zout, budget) }
            }
            zout.closeEntry()
        }
    }

    /** Copies at most [limit] bytes; throws if the stream is larger (zip-bomb guard). Returns bytes copied. */
    private fun copyWithinBudget(input: java.io.InputStream, out: java.io.OutputStream, limit: Long): Long {
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > limit) throw java.io.IOException("EPUB 解压后体积超过安全上限")
            out.write(buf, 0, n)
        }
    }

    private fun transcodeEntryIfNeeded(raw: ByteArray): ByteArray {
        val detected = CharsetDetector.detectMarkup(raw, isTruncatedSample = false)
        if (detected.charset == Charsets.UTF_8 && detected.bomLength == 0) return raw
        val decoded = String(raw, detected.bomLength, raw.size - detected.bomLength, detected.charset)
        val updated = decoded
            .replace(XML_ENCODING_ATTR_RE) { m -> "${m.groupValues[1]}UTF-8${m.groupValues[3]}" }
            .replace(META_CHARSET_RE) { m -> "${m.groupValues[1]}UTF-8" }
            .replace(CSS_CHARSET_RE) { m -> "${m.groupValues[1]}UTF-8${m.groupValues[3]}" }
        return updated.toByteArray(Charsets.UTF_8)
    }

    private fun isTextEntry(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in TEXT_EXTS

    private fun readBoundedEntry(zip: ZipFile, entry: ZipEntry): ByteArray? {
        if (entry.size > MAX_TEXT_ENTRY_BYTES) return null
        zip.getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_TEXT_ENTRY_BYTES) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
