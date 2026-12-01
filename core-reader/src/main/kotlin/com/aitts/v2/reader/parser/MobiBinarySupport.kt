package com.aitts.v2.reader.parser

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset

internal data class MobiHeaderInfo(
    val title: String,
    val author: String,
    val compression: Int,
    val textRecordCount: Int,
    val charset: Charset,
    val firstImageIndex: Int,
    val coverRecordOffset: Int,
    val extraDataFlags: Int,
    val recordOffsets: LongArray,
    val fileLength: Long
)

/**
 * Pure-JVM binary PalmDB / PalmDOC / MOBI / EXTH reader supporting uncompressed & LZ77-compressed
 * DRM-free MOBI / PRC / AZW / AZW3 files.
 */
internal object MobiBinarySupport {

    private const val MAX_DECOMPRESSED_BYTES = 48 * 1024 * 1024
    private const val MAX_RESOURCE_BYTES = 16 * 1024 * 1024

    fun isMobiMagic(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 80L) return false
        val head = ByteArray(68)
        file.inputStream().use { if (it.read(head) < 68) return false }
        val tag = String(head, 60, 8, Charsets.ISO_8859_1)
        return tag == "BOOKMOBI" || tag == "TEXtREAd"
    }

    fun readHeader(file: File): MobiHeaderInfo {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 80L) throw IOException("无效的 MOBI/AZW 文件")
            val pdbHead = ByteArray(78)
            raf.seek(0L)
            raf.readFully(pdbHead)
            val tag = String(pdbHead, 60, 8, Charsets.ISO_8859_1)
            if (tag != "BOOKMOBI" && tag != "TEXtREAd") throw IOException("非 MOBI/AZW 格式")
            val numRecords = u16(pdbHead, 76)
            if (numRecords < 2 || 78L + numRecords * 8L > len) throw IOException("MOBI 记录表损坏")

            val recTable = ByteArray(numRecords * 8)
            raf.readFully(recTable)
            val offsets = LongArray(numRecords) { idx -> u32(recTable, idx * 8) }
            val rec0 = readRecordSlice(raf, offsets, len, 0)
            return parseRecord0(pdbHead, rec0, offsets, len)
        }
    }

    private fun parseRecord0(
        pdbHead: ByteArray,
        rec0: ByteArray,
        offsets: LongArray,
        fileLength: Long
    ): MobiHeaderInfo {
        if (rec0.size < 16) throw IOException("MOBI 记录头损坏")
        val compression = u16(rec0, 0)
        val textRecords = u16(rec0, 8)
        val encryption = u16(rec0, 12)
        if (encryption != 0) throw IOException("该 MOBI/AZW3 文件受 DRM 加密保护，暂不支持直接打开")

        val pdbTitle = String(pdbHead, 0, 32, Charsets.ISO_8859_1).substringBefore('\u0000').trim()
        var title = pdbTitle
        var author = ""
        var charset = Charset.forName("windows-1252")
        var firstImage = offsets.size
        var coverOffset = -1
        var extraFlags = 0

        if (rec0.size >= 32 && String(rec0, 16, 4, Charsets.ISO_8859_1) == "MOBI") {
            val mobiLen = u32(rec0, 20).toInt().coerceAtLeast(16)
            val encCode = u32(rec0, 28).toInt()
            charset = if (encCode == 65001) Charsets.UTF_8 else Charset.forName("windows-1252")
            title = readFullName(rec0, charset).ifBlank { pdbTitle }
            if (rec0.size >= 112) firstImage = u32(rec0, 108).toInt().coerceIn(0, offsets.size)
            if (mobiLen >= 228 && rec0.size >= 244) extraFlags = u16(rec0, 242)
            val exthFlags = if (rec0.size >= 132) u32(rec0, 128).toInt() else 0
            if ((exthFlags and 0x40) != 0) {
                val exth = parseExth(rec0, 16 + mobiLen, charset)
                if (exth.title.isNotBlank()) title = exth.title
                author = exth.author
                coverOffset = exth.coverOffset
            }
        }
        return MobiHeaderInfo(
            title = title,
            author = author,
            compression = compression,
            textRecordCount = minOf(textRecords, offsets.size - 1),
            charset = charset,
            firstImageIndex = firstImage,
            coverRecordOffset = coverOffset,
            extraDataFlags = extraFlags,
            recordOffsets = offsets,
            fileLength = fileLength
        )
    }

    fun decodeHtmlText(file: File, info: MobiHeaderInfo): String {
        if (info.compression == 17480) {
            throw IOException("暂不支持 HUFF/CDIC 高压缩格式 MOBI（仅支持标准 PalmDOC/AZW3 无压缩与 LZ77 格式）")
        }
        if (info.compression != 1 && info.compression != 2) {
            throw IOException("不支持的 MOBI 压缩类型: ${info.compression}")
        }
        val out = ByteArrayOutputStream(minOf(info.textRecordCount * 4096, 1024 * 1024))
        RandomAccessFile(file, "r").use { raf ->
            for (idx in 1..info.textRecordCount) {
                val raw = readRecordSlice(raf, info.recordOffsets, info.fileLength, idx)
                val effectiveEnd = stripTrailingBytes(raw, info.extraDataFlags)
                if (info.compression == 1) {
                    if (out.size() + effectiveEnd > MAX_DECOMPRESSED_BYTES) throw IOException("MOBI 解压超出上限")
                    out.write(raw, 0, effectiveEnd)
                } else {
                    decompressPalmDoc(raw, effectiveEnd, out)
                }
            }
        }
        val bytes = out.toByteArray()
        val detected = CharsetDetector.detectMarkup(bytes, isTruncatedSample = false)
        val useCharset = if (info.charset == Charsets.UTF_8 || detected.charset == Charsets.UTF_8) {
            Charsets.UTF_8
        } else {
            detected.charset
        }
        return String(bytes, detected.bomLength, bytes.size - detected.bomLength, useCharset)
    }

    fun readImageRecord(file: File, info: MobiHeaderInfo, oneBasedRecIndex: Int): ByteArray? {
        if (oneBasedRecIndex <= 0) return null
        val recIdx = info.firstImageIndex + oneBasedRecIndex - 1
        if (recIdx !in info.recordOffsets.indices) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val slice = readRecordSlice(raf, info.recordOffsets, info.fileLength, recIdx)
                slice.takeIf { it.size in 8..MAX_RESOURCE_BYTES }
            }
        }.getOrNull()
    }

    private fun readRecordSlice(raf: RandomAccessFile, offsets: LongArray, fileLength: Long, index: Int): ByteArray {
        val start = offsets[index].coerceIn(0L, fileLength)
        val end = if (index + 1 < offsets.size) offsets[index + 1].coerceIn(start, fileLength) else fileLength
        val size = (end - start).coerceIn(0L, MAX_RESOURCE_BYTES.toLong()).toInt()
        val buf = ByteArray(size)
        raf.seek(start)
        raf.readFully(buf)
        return buf
    }

    private fun readFullName(rec0: ByteArray, charset: Charset): String {
        if (rec0.size < 92) return ""
        val off = u32(rec0, 84).toInt()
        val len = u32(rec0, 88).toInt()
        if (off <= 0 || len <= 0 || off + len > rec0.size) return ""
        return String(rec0, off, len, charset).trim('\u0000', ' ')
    }

    private data class ExthMeta(val title: String = "", val author: String = "", val coverOffset: Int = -1)

    private fun parseExth(rec0: ByteArray, start: Int, charset: Charset): ExthMeta {
        if (start + 12 > rec0.size || String(rec0, start, 4, Charsets.ISO_8859_1) != "EXTH") return ExthMeta()
        val count = u32(rec0, start + 8).toInt().coerceIn(0, 256)
        var pos = start + 12
        var title = ""
        var author = ""
        var cover = -1
        repeat(count) {
            if (pos + 8 > rec0.size) return@repeat
            val type = u32(rec0, pos).toInt()
            val len = u32(rec0, pos + 4).toInt()
            if (len < 8 || pos + len > rec0.size) return ExthMeta(title, author, cover)
            val dataLen = len - 8
            when (type) {
                100 -> if (author.isEmpty()) author = String(rec0, pos + 8, dataLen, charset).trim('\u0000', ' ')
                201 -> if (dataLen == 4) cover = u32(rec0, pos + 8).toInt()
                503 -> title = String(rec0, pos + 8, dataLen, charset).trim('\u0000', ' ')
            }
            pos += len
        }
        return ExthMeta(title, author, cover)
    }

    private fun stripTrailingBytes(data: ByteArray, flags: Int): Int {
        var end = data.size
        var f = flags ushr 1
        while (f != 0 && end > 0) {
            if ((f and 1) != 0) {
                var pos = end - 1
                var shift = 0
                var size = 0
                while (pos >= 0 && shift < 28) {
                    val v = data[pos].toInt() and 0xFF
                    size = size or ((v and 0x7F) shl shift)
                    if ((v and 0x80) != 0) break
                    shift += 7
                    pos--
                }
                end = (end - size).coerceAtLeast(0)
            }
            f = f ushr 1
        }
        if ((flags and 1) != 0 && end > 0) {
            val overlap = (data[end - 1].toInt() and 0x03) + 1
            end = (end - overlap).coerceAtLeast(0)
        }
        return end
    }

    private fun decompressPalmDoc(src: ByteArray, end: Int, out: ByteArrayOutputStream) {
        val tmp = ByteArrayListBuilder()
        var i = 0
        while (i < end) {
            val b = src[i++].toInt() and 0xFF
            when {
                b == 0 -> tmp.append(0)
                b <= 8 -> {
                    val count = minOf(b, end - i)
                    repeat(count) { tmp.append(src[i++].toInt() and 0xFF) }
                }
                b <= 0x7F -> tmp.append(b)
                b >= 0xC0 -> {
                    tmp.append(0x20)
                    tmp.append(b xor 0x80)
                }
                else -> {
                    if (i >= end) break
                    val b2 = src[i++].toInt() and 0xFF
                    val pair = (b shl 8) or b2
                    val dist = (pair ushr 3) and 0x07FF
                    val length = (pair and 0x07) + 3
                    if (dist > 0 && dist <= tmp.size) {
                        repeat(length) {
                            val srcPos = tmp.size - dist
                            tmp.append(tmp.get(srcPos))
                        }
                    }
                }
            }
            if (out.size() + tmp.size > MAX_DECOMPRESSED_BYTES) throw IOException("MOBI 解压超出上限")
        }
        tmp.writeTo(out)
    }

    private class ByteArrayListBuilder {
        private var buf = ByteArray(4096)
        var size: Int = 0
            private set

        fun append(byteVal: Int) {
            if (size >= buf.size) buf = buf.copyOf(buf.size * 2)
            buf[size++] = byteVal.toByte()
        }

        fun get(idx: Int): Int = buf[idx].toInt() and 0xFF
        fun writeTo(out: ByteArrayOutputStream) = out.write(buf, 0, size)
    }

    private fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)
}
