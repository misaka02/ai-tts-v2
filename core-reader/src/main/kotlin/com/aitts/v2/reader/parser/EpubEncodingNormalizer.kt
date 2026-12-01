package com.aitts.v2.reader.parser

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Normalizes non-UTF-8 EPUB text/markup/CSS entries, legacy GBK/Shift_JIS ZIP filenames,
 * Windows backslash separators, and missing container/mimetype records into strict UTF-8 EPUBs
 * for Readium 3.0.0.
 */
object EpubEncodingNormalizer {

    private const val MAX_TEXT_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
    private const val MAX_MIMETYPE_BYTES = 256L
    private const val EPUB_MIME = "application/epub+zip"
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
        val needsRewrite = EpubZipSupport.openZipTolerant(epubFile).let { (zip, zipCharset) ->
            zip.use { scanNeedsRewrite(it, zipCharset) }
        }
        if (!needsRewrite) return false

        val parent = epubFile.parentFile ?: return false
        val tempFile = File(parent, "${epubFile.name}.utf8tmp")
        try {
            val (zip, _) = EpubZipSupport.openZipTolerant(epubFile)
            zip.use { srcZip ->
                ZipOutputStream(tempFile.outputStream().buffered()).use { zout ->
                    writeNormalizedArchive(srcZip, zout)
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

    private fun scanNeedsRewrite(zip: ZipFile, zipCharset: Charset): Boolean {
        if (zipCharset != Charsets.UTF_8) return true
        val mime = zip.getEntry("mimetype")
        if (mime == null || mime.method != ZipEntry.STORED) return true

        var hasContainer = false
        var firstOpfPath: String? = null
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            if ('\\' in entry.name) return true
            val norm = EpubZipSupport.normalizeEntryName(entry.name) ?: continue
            if (norm.equals("META-INF/container.xml", ignoreCase = true)) hasContainer = true
            if (firstOpfPath == null && norm.endsWith(".opf", ignoreCase = true)) firstOpfPath = norm
            if (!isTextEntry(norm)) continue
            val bytes = readBoundedEntry(zip, entry) ?: continue
            val detected = CharsetDetector.detectMarkup(bytes, isTruncatedSample = false)
            if (detected.charset != Charsets.UTF_8 || detected.bomLength > 0) return true
        }
        return !hasContainer && firstOpfPath != null
    }

    private fun writeNormalizedArchive(zip: ZipFile, zout: ZipOutputStream) {
        val mimeBytes = writeStoredMimetype(zip, zout)
        val initialBudget = MAX_TOTAL_BYTES - mimeBytes.size
        val (hasContainer, firstOpfPath, remainingBudget) = copyNormalizedEntries(zip, zout, initialBudget)
        if (!hasContainer && firstOpfPath != null) {
            writeSynthesizedContainer(zout, firstOpfPath, remainingBudget)
        }
    }

    private fun writeStoredMimetype(zip: ZipFile, zout: ZipOutputStream): ByteArray {
        val mtBytes = zip.getEntry("mimetype")?.let { mtEntry ->
            val mtOut = ByteArrayOutputStream()
            zip.getInputStream(mtEntry).use { copyWithinBudget(it, mtOut, MAX_MIMETYPE_BYTES) }
            mtOut.toByteArray()
        } ?: EPUB_MIME.toByteArray(Charsets.US_ASCII)

        val storedMime = ZipEntry("mimetype").apply {
            method = ZipEntry.STORED
            size = mtBytes.size.toLong()
            compressedSize = mtBytes.size.toLong()
            crc = CRC32().apply { update(mtBytes) }.value
        }
        zout.putNextEntry(storedMime)
        zout.write(mtBytes)
        zout.closeEntry()
        return mtBytes
    }

    private fun copyNormalizedEntries(
        zip: ZipFile,
        zout: ZipOutputStream,
        initialBudget: Long
    ): Triple<Boolean, String?, Long> {
        var budget = initialBudget
        var hasContainer = false
        var firstOpfPath: String? = null
        val seenNames = HashSet<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val normName = EpubZipSupport.normalizeEntryName(entry.name) ?: continue
            if (normName == "mimetype" || !seenNames.add(normName)) continue
            if (normName.equals("META-INF/container.xml", ignoreCase = true)) hasContainer = true
            if (firstOpfPath == null && normName.endsWith(".opf", ignoreCase = true)) firstOpfPath = normName

            val next = ZipEntry(normName).apply {
                method = ZipEntry.DEFLATED
                if (entry.time > 0L) time = entry.time
            }
            zout.putNextEntry(next)
            budget -= writeSingleEntry(zip, entry, normName, zout, budget)
            zout.closeEntry()
        }
        return Triple(hasContainer, firstOpfPath, budget)
    }

    private fun writeSingleEntry(
        zip: ZipFile,
        entry: ZipEntry,
        normName: String,
        zout: ZipOutputStream,
        budget: Long
    ): Long {
        val raw = if (isTextEntry(normName)) readBoundedEntry(zip, entry) else null
        if (raw == null) return zip.getInputStream(entry).use { copyWithinBudget(it, zout, budget) }
        val out = transcodeEntryIfNeeded(raw)
        if (out.size.toLong() > budget) throw IOException("EPUB 解压后体积超过安全上限")
        zout.write(out)
        return out.size.toLong()
    }

    private fun writeSynthesizedContainer(zout: ZipOutputStream, opfPath: String, budget: Long) {
        val escapedOpf = opfPath.replace("&", "&amp;").replace("\"", "&quot;")
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="$escapedOpf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        if (xml.size.toLong() > budget) throw IOException("EPUB 解压后体积超过安全上限")
        zout.putNextEntry(ZipEntry("META-INF/container.xml").apply { method = ZipEntry.DEFLATED })
        zout.write(xml)
        zout.closeEntry()
    }

    /** Copies at most [limit] bytes; throws if the stream exceeds [limit] (zip-bomb guard). */
    private fun copyWithinBudget(input: java.io.InputStream, out: java.io.OutputStream, limit: Long): Long {
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > limit) throw IOException("EPUB 解压后体积超过安全上限")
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
