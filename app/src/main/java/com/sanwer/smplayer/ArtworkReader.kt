package com.sanwer.smplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * 内嵌封面读取：MP3(ID3v2 APIC/PIC)、FLAC(PICTURE)、M4A(covr)、OGG/Opus(METADATA_BLOCK_PICTURE)。
 *
 * 只读取文件头部有限长度，找不到就返回 null，不影响播放。
 * 供媒体会话（任务栏/锁屏/系统媒体控件）显示专辑封面。
 */
object ArtworkReader {

    private const val HEAD_LIMIT = 8 * 1024 * 1024

    /** 列表缩略图只需文件头部，读少一点，滚动更轻。 */
    private const val THUMB_LIMIT = 3 * 1024 * 1024

    fun read(context: Context, path: String, uri: Uri): ByteArray? = runCatching {
        val data = readHead(context, path, uri, HEAD_LIMIT) ?: return null
        pictureFrom(data)
    }.getOrNull()

    /** 读出内嵌封面并采样解码为不超过 [maxSize] 像素的缩略图；无封面返回 null。 */
    fun readBitmap(context: Context, path: String, uri: Uri, maxSize: Int): Bitmap? = runCatching {
        val data = readHead(context, path, uri, THUMB_LIMIT) ?: return null
        val bytes = pictureFrom(data) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxSize || bounds.outHeight / sample > maxSize) sample *= 2
        // 缩略图只为列表显示，RGB_565 足够，内存占用减半
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
            inScaled = false
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }.getOrNull()

    private fun pictureFrom(data: ByteArray): ByteArray? = when {
        data.startsWith("ID3") -> fromId3v2(data)
        data.startsWith("fLaC") -> fromFlac(data)
        data.size > 12 && data.startsWith("ftyp", 4) -> fromMp4(data)
        data.startsWith("OggS") -> fromOgg(data)
        else -> null
    }

    private fun readHead(context: Context, path: String, uri: Uri, limit: Int): ByteArray? {
        val file = path.takeIf { it.isNotEmpty() }?.let(::File)
        if (file != null && file.isFile && file.canRead()) {
            RandomAccessFile(file, "r").use { raf ->
                val size = minOf(raf.length(), limit.toLong()).toInt()
                val data = ByteArray(size)
                raf.readFully(data)
                return data
            }
        }
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        stream.use { input ->
            val buffer = ByteArray(limit)
            var read = 0
            while (read < buffer.size) {
                val count = input.read(buffer, read, buffer.size - read)
                if (count <= 0) break
                read += count
            }
            return buffer.copyOf(read)
        }
    }

    // ---------------- MP3 / ID3v2 ----------------

    private fun fromId3v2(data: ByteArray): ByteArray? {
        if (data.size < 10) return null
        val version = data[3].toInt() and 0xFF
        val flags = data[5].toInt() and 0xFF
        if (flags and 0x80 != 0) return null
        val tagSize = syncSafe(data, 6)
        var pos = 10
        if (flags and 0x40 != 0) {
            pos += if (version >= 4) syncSafe(data, pos) else readIntBE(data, pos) + 4
        }
        val end = minOf(data.size, 10 + tagSize)
        val idLength = if (version == 2) 3 else 4
        val headerLength = if (version == 2) 6 else 10
        var best: ByteArray? = null

        while (pos + headerLength <= end) {
            val id = String(data, pos, idLength, Charsets.ISO_8859_1)
            if (id[0] == '\u0000' || !id.all { it.isLetterOrDigit() }) break
            val frameSize = when {
                version == 2 -> readIntBE24(data, pos + 3)
                version >= 4 -> syncSafe(data, pos + 4)
                else -> readIntBE(data, pos + 4)
            }
            if (frameSize <= 0 || pos + headerLength + frameSize > end) break
            if (id == "APIC" || id == "PIC") {
                val body = data.copyOfRange(pos + headerLength, pos + headerLength + frameSize)
                extractPicture(version, body)?.let { picture ->
                    if (best == null || picture.size > best!!.size) best = picture
                }
            }
            pos += headerLength + frameSize
        }
        return best
    }

    private fun extractPicture(version: Int, body: ByteArray): ByteArray? {
        var index = 0
        val encoding = body.getOrNull(index++)?.toInt() ?: return null
        if (version == 2) {
            if (body.size < 5) return null
            index += 3 // 三字节图片格式标识
        } else {
            index = (indexOfZero(body, index) ?: return null) + 1
        }
        if (index >= body.size) return null
        index++ // 图片类型（3 = 封面正面）
        index = skipDescription(body, index, encoding)
        if (index >= body.size) return null
        return body.copyOfRange(index, body.size)
    }

    private fun skipDescription(body: ByteArray, start: Int, encoding: Int): Int {
        if (encoding == 1 || encoding == 2) {
            var index = start
            while (index + 1 < body.size) {
                if (body[index] == 0.toByte() && body[index + 1] == 0.toByte()) return index + 2
                index += 2
            }
            return body.size
        }
        return (indexOfZero(body, start) ?: return body.size) + 1
    }

    // ---------------- FLAC ----------------

    private fun fromFlac(data: ByteArray): ByteArray? {
        var pos = 4
        while (pos + 4 <= data.size) {
            val header = data[pos].toInt() and 0xFF
            val last = header and 0x80 != 0
            val type = header and 0x7F
            val length = readIntBE24(data, pos + 1)
            val body = pos + 4
            if (length < 0 || body + length > data.size) break
            if (type == 6) {
                parseFlacPicture(data, body, body + length)?.let { return it }
            }
            pos = body + length
            if (last) break
        }
        return null
    }

    private fun parseFlacPicture(data: ByteArray, start: Int, end: Int): ByteArray? {
        var pos = start
        if (pos + 8 > end) return null
        pos += 4 // 图片类型
        val mimeLength = readIntBE(data, pos)
        pos += 4 + mimeLength.coerceIn(0, end - pos)
        if (pos + 4 > end) return null
        val descLength = readIntBE(data, pos)
        pos += 4 + descLength.coerceIn(0, end - pos)
        pos += 16 // 宽、高、色深、颜色数
        if (pos + 4 > end) return null
        val dataLength = readIntBE(data, pos)
        pos += 4
        if (dataLength <= 0 || pos + dataLength > end) return null
        return data.copyOfRange(pos, pos + dataLength)
    }

    // ---------------- M4A / MP4 ----------------

    private fun fromMp4(data: ByteArray): ByteArray? {
        val result = arrayOfNulls<ByteArray>(1)
        walkMp4(data, 0, data.size, 0, result)
        return result[0]
    }

    private fun walkMp4(
        data: ByteArray,
        start: Int,
        end: Int,
        depth: Int,
        result: Array<ByteArray?>
    ) {
        if (depth > 8 || result[0] != null) return
        var pos = start
        while (pos + 8 <= end) {
            var size = readIntBE(data, pos).toLong() and 0xFFFFFFFFL
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (pos + 16 > end) return
                size = readLongBE(data, pos + 8)
                header = 16
            } else if (size == 0L) {
                size = (end - pos).toLong()
            }
            if (size < header || pos + size > end) return
            val bodyStart = pos + header
            val bodyEnd = (pos + size).toInt()
            when (type) {
                "moov", "udta" -> walkMp4(data, bodyStart, bodyEnd, depth + 1, result)
                "meta" -> walkMp4(data, bodyStart + 4, bodyEnd, depth + 1, result)
                "ilst" -> {
                    val cover = readIlstCover(data, bodyStart, bodyEnd)
                    if (cover != null) result[0] = cover
                    return
                }
            }
            pos = (pos + size).toInt()
        }
    }

    private fun readIlstCover(data: ByteArray, start: Int, end: Int): ByteArray? {
        var pos = start
        while (pos + 8 <= end) {
            val size = readIntBE(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            if (size < 8 || pos + size > end) return null
            if (type == "covr") {
                val bodyStart = pos + 8
                var inner = bodyStart
                while (inner + 8 <= pos + size) {
                    val innerSize = readIntBE(data, inner)
                    val innerType = String(data, inner + 4, 4, Charsets.ISO_8859_1)
                    if (innerSize < 8 || inner + innerSize > pos + size) break
                    if (innerType == "data") {
                        val payload = inner + 16
                        if (payload < inner + innerSize) {
                            return data.copyOfRange(payload, inner + innerSize)
                        }
                    }
                    inner += innerSize
                }
            }
            pos += size
        }
        return null
    }

    // ---------------- OGG / Opus ----------------

    private fun fromOgg(data: ByteArray): ByteArray? {
        val marker = "METADATA_BLOCK_PICTURE=".toByteArray(Charsets.ISO_8859_1)
        val index = indexOf(data, marker)
        if (index < 0) return null
        var end = index + marker.size
        while (end < data.size && isBase64(data[end])) end++
        if (end <= index + marker.size) return null
        val text = String(data, index + marker.size, end - index - marker.size, Charsets.ISO_8859_1)
        val block = runCatching { Base64.decode(text, Base64.DEFAULT) }.getOrNull() ?: return null
        return parseFlacPicture(block, 0, block.size)
    }

    private fun isBase64(value: Byte): Boolean {
        val ch = value.toInt().toChar()
        return ch.isLetterOrDigit() || ch == '+' || ch == '/' || ch == '='
    }

    // ---------------- 字节工具 ----------------

    private fun ByteArray.startsWith(text: String, offset: Int = 0): Boolean {
        if (offset < 0 || offset + text.length > size) return false
        for (i in text.indices) {
            if (this[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }

    private fun indexOf(data: ByteArray, target: ByteArray): Int {
        if (target.isEmpty()) return -1
        outer@ for (i in 0..data.size - target.size) {
            for (j in target.indices) {
                if (data[i + j] != target[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun indexOfZero(data: ByteArray, from: Int): Int? {
        for (i in from until data.size) {
            if (data[i] == 0.toByte()) return i
        }
        return null
    }

    private fun syncSafe(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return 0
        return ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)
    }

    private fun readIntBE(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readIntBE24(data: ByteArray, offset: Int): Int {
        if (offset + 3 > data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 16) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            (data[offset + 2].toInt() and 0xFF)
    }

    private fun readLongBE(data: ByteArray, offset: Int): Long {
        if (offset + 8 > data.size) return 0L
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }
}
