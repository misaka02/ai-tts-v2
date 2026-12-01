package com.aitts.v2.reader.parser

import java.io.File
import java.io.IOException
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Tolerant ZIP opener and entry-path helper handling wild EPUB/CBZ/DOCX archives
 * with GBK/Shift_JIS central-directory filenames or Windows backslash separators.
 */
public object EpubZipSupport {

    fun hasZipMagic(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 4L) return false
        val magic = ByteArray(4)
        file.inputStream().use { if (it.read(magic) < 4) return false }
        return magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
            magic[2] == 0x03.toByte() && magic[3] == 0x04.toByte()
    }

    fun openZipTolerant(file: File): Pair<ZipFile, Charset> {
        val candidates = listOfNotNull(
            Charsets.UTF_8,
            runCatching { Charset.forName("GB18030") }.getOrNull(),
            runCatching { Charset.forName("Shift_JIS") }.getOrNull(),
            Charsets.ISO_8859_1
        ).distinct()
        var lastErr: Throwable? = null
        for (cs in candidates) {
            val zip = try {
                ZipFile(file, cs)
            } catch (t: Throwable) {
                lastErr = t
                continue
            }
            val namesOk = runCatching {
                val entries = zip.entries()
                var hasReplacement = false
                while (entries.hasMoreElements()) {
                    if ('\uFFFD' in entries.nextElement().name) hasReplacement = true
                }
                !hasReplacement || cs == Charsets.ISO_8859_1
            }.getOrDefault(false)
            if (namesOk) return zip to cs
            runCatching { zip.close() }
        }
        throw IOException("无法读取压缩包目录: ${lastErr?.message ?: "未知编码错误"}", lastErr)
    }

    fun normalizeEntryName(raw: String): String? {
        val stack = ArrayDeque<String>()
        for (segment in raw.replace('\\', '/').trimStart('/').split('/')) {
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." -> if (stack.isEmpty()) return null else stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        return stack.joinToString("/").takeIf { it.isNotEmpty() }
    }

    fun findEntryCaseInsensitive(zip: ZipFile, normalizedPath: String): ZipEntry? {
        zip.getEntry(normalizedPath)?.let { return it }
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val norm = normalizeEntryName(entry.name) ?: continue
            if (norm.equals(normalizedPath, ignoreCase = true)) return entry
        }
        return null
    }
}
