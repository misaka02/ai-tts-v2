package com.aitts.v2.reader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookRecord
import com.aitts.v2.reader.model.ReadingProgress
import com.aitts.v2.reader.parser.BookFormatParser
import com.aitts.v2.reader.parser.BookFormatRegistry
import com.aitts.v2.reader.parser.CharsetDetector
import com.aitts.v2.reader.parser.EpubBookParser
import com.aitts.v2.reader.parser.EpubEncodingNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.UUID

/**
 * Imports EPUB / TXT / Markdown / HTML e-books safely from SAF, ACTION_VIEW, or cloud streams
 * into app-private storage, validating binary headers and normalizing text encoding to UTF-8.
 */
class BookImportManager(
    context: Context,
    private val library: BookLibraryRepository
) {
    private val appContext = context.applicationContext

    suspend fun importFromUri(uri: Uri, sourceSyncKey: String = ""): Result<BookRecord> = withContext(Dispatchers.IO) {
        try {
            val displayName = resolveDisplayName(uri)
            val rawStream = appContext.contentResolver.openInputStream(uri)
                ?: throw IOException("无法读取所选文件，请确认文件权限有效")
            importFromStream(displayName, rawStream, sourceSyncKey)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun importFromStream(
        displayName: String,
        rawStream: InputStream,
        sourceSyncKey: String = ""
    ): Result<BookRecord> = withContext(Dispatchers.IO) {
        if (sourceSyncKey.isNotBlank()) {
            library.booksFlow.value.firstOrNull { it.sourceSyncKey == sourceSyncKey }?.let { existing ->
                return@withContext Result.success(existing)
            }
        }
        val bookId = "book_${UUID.randomUUID().toString().take(8)}"
        val bookDir = library.bookDir(bookId).apply { mkdirs() }
        try {
            val cleanName = displayName.trim().ifBlank { "imported_book.txt" }
            val ext = cleanName.substringAfterLast('.', "").lowercase()
            val fallbackTitle = cleanName.substringBeforeLast('.').ifBlank { cleanName }.ifBlank { "未命名书籍" }

            val (sourceFile, resolvedName) = writeNormalizedSource(rawStream, bookDir, ext, cleanName)
            val parser = BookFormatRegistry.resolve(sourceFile, resolvedName)
            var coverFileName: String? = null
            val index = if (parser.format == BookFormat.PDF) {
                val (pdfIdx, pdfCover) = BookImportSupport.indexPdfAndSaveCover(sourceFile, fallbackTitle, bookDir)
                coverFileName = pdfCover
                pdfIdx
            } else {
                parser.indexBook(sourceFile, fallbackTitle)
            }
            library.saveBookIndex(bookId, index)

            if (coverFileName == null) {
                coverFileName = index.coverResourcePath?.let { coverPath ->
                    saveCoverIfPresent(parser, sourceFile, coverPath, bookDir)
                }
            }

            val now = System.currentTimeMillis()
            val record = BookRecord(
                id = bookId,
                title = index.title.ifBlank { fallbackTitle },
                author = index.author,
                format = parser.format,
                fileName = sourceFile.name,
                coverFileName = coverFileName,
                fileSizeBytes = sourceFile.length(),
                chapterCount = index.chapters.size.coerceAtLeast(1),
                addedAt = now,
                lastReadAt = now,
                sourceSyncKey = sourceSyncKey,
                progress = ReadingProgress(
                    chapterIndex = 0,
                    blockIndex = 0,
                    totalChapters = index.chapters.size.coerceAtLeast(1),
                    updatedAt = now
                )
            )
            library.upsertBook(record)
            Result.success(record)
        } catch (t: Throwable) {
            bookDir.deleteRecursively()
            Result.failure(t)
        }
    }

    private fun writeNormalizedSource(
        rawStream: InputStream,
        bookDir: File,
        ext: String,
        displayName: String
    ): Pair<File, String> {
        PushbackInputStream(BufferedInputStream(rawStream, 16 * 1024), PEEK_BYTES).use { pb ->
            val header = ByteArray(PEEK_BYTES)
            val read = readUpTo(pb, header)
            if (read > 0) pb.unread(header, 0, read)
            val peekSlice = if (read == header.size) header else header.copyOf(read.coerceAtLeast(0))
            if (hasMagicPrefix(peekSlice, 'R'.code, 'a'.code, 'r'.code, '!'.code)) {
                throw IOException("该文件实际为 RAR 压缩包而非标准电子书，请先解压后再导入")
            }
            val initialExt = resolveTargetExt(ext, peekSlice)
            if (initialExt !in BINARY_BOOK_EXTS && CharsetDetector.looksLikeBinary(peekSlice)) {
                throw IOException("暂不支持此二进制文件格式（支持 EPUB/MOBI/AZW3/PDF/FB2/DOCX/CBZ/TXT/MD/HTML）")
            }
            if (hasMagicPrefix(peekSlice, 0x50, 0x4B, 0x03, 0x04)) {
                return handleZipContainer(pb, bookDir, displayName)
            }
            val destFile = File(bookDir, "source.$initialExt")
            destFile.outputStream().use { out ->
                if (initialExt in RAW_COPY_EXTS) {
                    copyBounded(pb, out, MAX_BOOK_BYTES, displayName)
                } else {
                    CharsetDetector.transcodeToUtf8(pb, out, MAX_BOOK_BYTES)
                }
            }
            return destFile to displayName
        }
    }

    private fun handleZipContainer(pb: InputStream, bookDir: File, displayName: String): Pair<File, String> {
        val rawZip = File(bookDir, "raw_container.zip")
        rawZip.outputStream().use { copyBounded(pb, it, MAX_BOOK_BYTES, displayName) }
        val resolved = BookImportSupport.classifyOrUnwrapZip(rawZip, bookDir, displayName, MAX_BOOK_BYTES)
        val destFile = File(bookDir, "source.${resolved.detectedExt}")
        if (resolved.file != destFile) {
            if (!resolved.file.renameTo(destFile)) {
                resolved.file.copyTo(destFile, overwrite = true)
                resolved.file.delete()
            }
        }
        if (rawZip.exists() && rawZip != destFile) rawZip.delete()
        if (resolved.detectedExt == "epub") {
            EpubEncodingNormalizer.normalizeToUtf8IfNeeded(destFile)
            BookImportSupport.markEpubNormalized(bookDir)
        }
        return destFile to resolved.fileName
    }

    private fun resolveTargetExt(ext: String, peekSlice: ByteArray): String = when {
        hasMagicPrefix(peekSlice, 0x25, 0x50, 0x44, 0x46, 0x2D) -> "pdf"
        hasMobiMagic(peekSlice) -> "mobi"
        hasMagicPrefix(peekSlice, 0x50, 0x4B, 0x03, 0x04) || ext == "epub" -> "epub"
        ext in BookFormat.FB2.extensions || looksLikeFb2(peekSlice) -> "fb2"
        ext in BookFormat.DOCX.extensions -> "docx"
        ext in BookFormat.CBZ.extensions -> "cbz"
        ext in BookFormat.MOBI.extensions -> "mobi"
        ext in BookFormat.PDF.extensions -> "pdf"
        ext in BookFormat.MARKDOWN.extensions -> "md"
        ext in BookFormat.HTML.extensions -> "html"
        else -> "txt"
    }

    private fun hasMobiMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 68) return false
        val tag = String(bytes, 60, 8, Charsets.ISO_8859_1)
        return tag == "BOOKMOBI" || tag == "TEXtREAd"
    }

    private fun looksLikeFb2(bytes: ByteArray): Boolean =
        String(bytes, 0, minOf(1024, bytes.size), Charsets.ISO_8859_1).contains("<FictionBook", ignoreCase = true)

    private fun hasMagicPrefix(bytes: ByteArray, vararg magic: Int): Boolean {
        if (bytes.size < magic.size) return false
        return magic.indices.all { idx -> (bytes[idx].toInt() and 0xFF) == magic[idx] }
    }

    private fun readUpTo(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = stream.read(buffer, total, buffer.size - total)
            if (count <= 0) break
            total += count
        }
        return total
    }

    private fun copyBounded(
        input: InputStream,
        output: java.io.OutputStream,
        maxBytes: Long,
        displayName: String
    ) {
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buf)
            if (count <= 0) break
            total += count
            if (total > maxBytes) {
                throw IOException("$displayName 超出 ${maxBytes / (1024 * 1024)} MB 大小上限")
            }
            output.write(buf, 0, count)
        }
        output.flush()
    }

    private fun saveCoverIfPresent(
        parser: BookFormatParser,
        sourceFile: File,
        coverPath: String,
        bookDir: File
    ): String? {
        val bytes = parser.readResource(sourceFile, coverPath) ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_COVER_BYTES) return null
        val file = File(bookDir, "cover.img")
        file.writeBytes(bytes)
        return file.name
    }

    private fun resolveDisplayName(uri: Uri): String {
        val queried = runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        val segment = uri.lastPathSegment?.substringAfterLast('/')
        if (!segment.isNullOrBlank()) return segment
        val mime = appContext.contentResolver.getType(uri).orEmpty()
        val ext = when {
            mime.contains("epub") -> "epub"
            mime.contains("markdown") -> "md"
            mime.contains("html") -> "html"
            else -> "txt"
        }
        return "imported_book.$ext"
    }

    companion object {
        private const val PEEK_BYTES = 4096
        private const val MAX_BOOK_BYTES = 200L * 1024L * 1024L
        private const val MAX_COVER_BYTES = 6 * 1024 * 1024
        private val BINARY_BOOK_EXTS = setOf("epub", "pdf", "mobi", "docx", "cbz")
        private val RAW_COPY_EXTS = setOf("epub", "pdf", "mobi", "docx", "cbz", "fb2")
    }
}
