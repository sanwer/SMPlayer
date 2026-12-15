package com.sanwer.smplayer

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.RandomAccessFile

/** 从音频标签里读出的信息。 */
data class TrackTags(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val trackNumber: Int = 0,
    /** 内嵌歌词（ID3 USLT / FLAC·OGG LYRICS / M4A ©lyr / APE Lyrics）。 */
    val lyrics: String? = null
)

/**
 * 轻量标签读取器：只解析文件头/尾部，不依赖第三方库。
 * 支持 MP3(ID3v2/v1)、FLAC、M4A(MP4)、OGG/Opus、APE/WavPack。
 *
 * 中文标签常见问题（GBK 被当作 Latin-1、UTF-16 无 BOM 等）在解码阶段一并处理。
 */
object MetadataReader {

    private const val HEAD_LIMIT = 2 * 1024 * 1024
    private const val TAIL_LIMIT = 512 * 1024
    /** 轻量读取的头部上限：MP4/OGG 的标签都在开头，256KB 足够。 */
    private const val LIGHT_HEAD_LIMIT = 256 * 1024

    /** 读取方式：完整、只判断歌词、扫描时读标签（轻量优先）。 */
    private enum class ReadMode { FULL, LYRICS, SCAN }

    fun read(context: Context, path: String, uri: Uri): TrackTags? =
        readInternal(context, path, uri, ReadMode.FULL)

    /**
     * 只判断「有没有内嵌歌词」，供扫描时一次性入库：
     * ID3v2 按标签头里声明的长度精确读取，其余格式读固定小窗口，不整块读 2MB。
     */
    fun hasEmbeddedLyrics(context: Context, path: String, uri: Uri): Boolean =
        readInternal(context, path, uri, ReadMode.LYRICS)?.lyrics != null

    /**
     * 扫描时读标签：默认只读轻量窗口（ID3v2 按标签头声明的长度精确读，其它格式 256KB），
     * 头部已经给出标题/作者/专辑/序号时连尾部 512KB 都不读；
     * 只有轻量窗口被截断又一无所获时，才补读完整首尾。
     */
    fun readForScan(context: Context, path: String, uri: Uri): TrackTags? =
        readInternal(context, path, uri, ReadMode.SCAN)

    private fun readInternal(
        context: Context,
        path: String,
        uri: Uri,
        mode: ReadMode
    ): TrackTags? {
        return runCatching {
            val file = path.takeIf { it.isNotEmpty() }?.let(::File)
            if (file != null && file.isFile && file.canRead()) {
                readFromFile(file, mode)
            } else if (mode == ReadMode.LYRICS) {
                // 没有可读路径时只取开头一段，够判断常见格式的歌词标签
                val head = context.contentResolver.openInputStream(uri)?.use { input ->
                    val buffer = ByteArray(LIGHT_HEAD_LIMIT)
                    var filled = 0
                    while (filled < buffer.size) {
                        val read = input.read(buffer, filled, buffer.size - filled)
                        if (read <= 0) break
                        filled += read
                    }
                    buffer.copyOf(filled)
                } ?: return null
                parse(head, ByteArray(0))
            } else {
                val (head, tail) = readHeadAndTail(context, uri) ?: return null
                parse(head, tail)
            }
        }.getOrNull()
    }

    /**
     * 只按文件路径读标签，不经过 ContentResolver。
     * 扫描与单元测试都走这一条路径，测试覆盖的就是线上用的代码。
     */
    internal fun readFile(file: File, scan: Boolean = false): TrackTags? =
        readFromFile(file, if (scan) ReadMode.SCAN else ReadMode.FULL)

    private fun readFromFile(file: File, mode: ReadMode): TrackTags? {
        if (!file.isFile || !file.canRead()) return null
        val head = readHead(file, mode)
        val main = parseHead(head)
        // 头部标签已齐全时省掉尾部 512KB；文本修复仍要照常做
        if (mode == ReadMode.SCAN && !needsTail(main)) return merge(main, null)
        val merged = merge(main, parseTail(readTail(file)))
        if (mode == ReadMode.SCAN && !merged.hasCoreTags &&
            head.size < file.length() && mayHoldDeeperTags(head)
        ) {
            // 轻量窗口截断且没读到任何标签：这类容器格式的标签可能排在封面之后
            return readFromFile(file, ReadMode.FULL) ?: merged
        }
        return merged
    }

    /** 扫描时尾部是否还有必要读：核心标签齐全时尾部只有同样的兜底值。 */
    private fun needsTail(tags: TrackTags): Boolean =
        tags.title == null || tags.artist == null || tags.album == null || tags.trackNumber <= 0

    private val TrackTags.hasCoreTags: Boolean
        get() = title != null || artist != null

    /** 轻量窗口可能截断标签、值得补读完整的容器格式：FLAC / OGG / MP4。 */
    private fun mayHoldDeeperTags(head: ByteArray): Boolean =
        startsWith(head, "fLaC") || startsWith(head, "OggS") || isMp4(head)

    /**
     * 没有可读路径时按文件描述符定位首尾，避免把整首（无损文件可达上百 MB）
     * 一次读进内存；拿不到长度时返回 null，调用方按“读不到标签”处理。
     */
    private fun readHeadAndTail(context: Context, uri: Uri): Pair<ByteArray, ByteArray>? {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            val length = input.channel.size()
            if (length <= 0L) return null
            val headSize = minOf(length, HEAD_LIMIT.toLong()).toInt()
            val head = ByteArray(headSize)
            var read = 0
            while (read < headSize) {
                val count = input.read(head, read, headSize - read)
                if (count <= 0) break
                read += count
            }
            if (read <= 0) return null
            val filledHead = if (read == headSize) head else head.copyOf(read)

            val tailSize = minOf(length, TAIL_LIMIT.toLong()).toInt()
            input.channel.position((length - tailSize).coerceAtLeast(0L))
            val tail = ByteArray(tailSize)
            var tailRead = 0
            while (tailRead < tailSize) {
                val count = input.read(tail, tailRead, tailSize - tailRead)
                if (count <= 0) break
                tailRead += count
            }
            if (tailRead <= 0) return filledHead to ByteArray(0)
            val filledTail = if (tailRead == tailSize) tail else tail.copyOf(tailRead)
            return filledHead to filledTail
        }
    }

    private fun readHead(file: File, mode: ReadMode): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            if (mode == ReadMode.FULL) {
                val size = minOf(length, HEAD_LIMIT.toLong()).toInt()
                val data = ByteArray(size)
                raf.readFully(data)
                return data
            }
            // 先看前 10 字节：ID3v2 头部第 6–9 字节就是整个标签的长度，按需读
            val prefix = ByteArray(minOf(length, 10L).toInt())
            raf.readFully(prefix)
            val wanted = if (prefix.size >= 10 && startsWith(prefix, "ID3")) {
                10 + syncSafe(prefix, 6)
            } else {
                LIGHT_HEAD_LIMIT
            }
            val size = minOf(length, maxOf(wanted, prefix.size).toLong(), HEAD_LIMIT.toLong()).toInt()
            val data = ByteArray(size)
            raf.seek(0)
            raf.readFully(data)
            return data
        }
    }

    private fun readTail(file: File): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            val size = minOf(raf.length(), TAIL_LIMIT.toLong()).toInt()
            val data = ByteArray(size)
            raf.seek(raf.length() - size)
            raf.readFully(data)
            return data
        }
    }

    private fun parse(head: ByteArray, tail: ByteArray): TrackTags =
        merge(parseHead(head), parseTail(tail))

    /** 头部容器里的主标签（ID3v2 / FLAC / OGG / MP4）。 */
    private fun parseHead(head: ByteArray): TrackTags = when {
        startsWith(head, "ID3") -> parseId3v2(head)
        startsWith(head, "fLaC") -> parseFlac(head)
        startsWith(head, "OggS") -> parseOgg(head)
        isMp4(head) -> parseMp4(head)
        else -> TrackTags()
    }

    /** 尾部兜底标签（APE / ID3v1）。 */
    private fun parseTail(tail: ByteArray): TrackTags? =
        parseApeTag(tail) ?: parseId3v1(tail)

    private fun merge(main: TrackTags, fallback: TrackTags?): TrackTags {
        // 标签文本同样经过乱码修复（部分文件的标签是双重误解码的 GBK）
        return TrackTags(
            title = TextFix.fix(main.title ?: fallback?.title),
            artist = TextFix.fix(main.artist ?: fallback?.artist),
            album = TextFix.fix(main.album ?: fallback?.album),
            trackNumber = if (main.trackNumber > 0) main.trackNumber else fallback?.trackNumber ?: 0,
            lyrics = main.lyrics ?: fallback?.lyrics
        )
    }

    // ---------------- MP3 / ID3 ----------------

    private fun parseId3v2(data: ByteArray): TrackTags {
        if (data.size < 10) return TrackTags()
        val version = data[3].toInt() and 0xFF
        val flags = data[5].toInt() and 0xFF
        if (flags and 0x80 != 0) return TrackTags() // 整体 unsynchronisation，极少见
        val tagSize = syncSafe(data, 6)
        var pos = 10
        if (flags and 0x40 != 0) {
            pos += if (version >= 4) {
                syncSafe(data, pos)
            } else {
                readIntBE(data, pos) + 4
            }
        }
        val end = minOf(data.size, 10 + tagSize)

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var track = 0
        var lyrics: String? = null
        val idLength = if (version == 2) 3 else 4
        val headerLength = if (version == 2) 6 else 10

        while (pos + headerLength <= end) {
            val id = String(data, pos, idLength, Charsets.ISO_8859_1)
            if (id[0] == '\u0000' || id.isBlank()) break
            val frameSize = if (version == 2) {
                readIntBE24(data, pos + 3)
            } else if (version >= 4) {
                syncSafe(data, pos + 4)
            } else {
                readIntBE(data, pos + 4)
            }
            if (frameSize <= 0 || pos + headerLength + frameSize > end) break

            val frameData = data.copyOfRange(pos + headerLength, pos + headerLength + frameSize)
            when (id) {
                "TIT2", "TT2" -> title = decodeId3Text(frameData)
                "TPE1", "TP1" -> artist = decodeId3Text(frameData)
                "TALB", "TAL" -> album = decodeId3Text(frameData)
                "TRCK", "TRK" -> track = decodeId3Text(frameData)
                    ?.substringBefore('/')?.trim()?.toIntOrNull() ?: track
                "USLT", "ULT" -> lyrics = decodeId3Lyrics(frameData)
            }
            pos += headerLength + frameSize
        }
        return TrackTags(title, artist, album, track, lyrics)
    }

    /** USLT 帧：编码(1) + 语言(3) + 内容描述（空字符结尾） + 歌词正文。 */
    private fun decodeId3Lyrics(data: ByteArray): String? {
        if (data.size < 5) return null
        val encoding = data[0].toInt() and 0xFF
        var pos = 4
        if (encoding == 1 || encoding == 2) {
            while (pos + 1 < data.size) {
                if (data[pos] == 0.toByte() && data[pos + 1] == 0.toByte()) {
                    pos += 2
                    break
                }
                pos += 2
            }
        } else {
            while (pos < data.size && data[pos] != 0.toByte()) pos++
            pos++
        }
        if (pos >= data.size) return null
        val body = data.copyOfRange(pos, data.size)
        val text = when (encoding) {
            0 -> TextFix.decodeLegacy(body)
            1 -> TextFix.decodeUtf16(body)
            2 -> TextFix.clean(String(body, Charsets.UTF_16BE))
            else -> String(body, Charsets.UTF_8)
        }
        return text.replace("\u0000", "").trim().ifEmpty { null }
    }

    private fun decodeId3Text(data: ByteArray): String? {
        if (data.isEmpty()) return null
        val encoding = data[0].toInt() and 0xFF
        val body = data.copyOfRange(1, data.size)
        val text = when (encoding) {
            0 -> TextFix.decodeLegacy(body)
            1 -> TextFix.decodeUtf16(body)
            2 -> TextFix.clean(String(body, Charsets.UTF_16BE))
            3 -> TextFix.clean(String(body, Charsets.UTF_8))
            else -> TextFix.decodeLegacy(body)
        }
        return TextFix.clean(text).ifEmpty { null }
    }

    private fun parseId3v1(tail: ByteArray): TrackTags? {
        if (tail.size < 128) return null
        val start = tail.size - 128
        if (!startsWith(tail, "TAG", start)) return null
        fun field(offset: Int, length: Int): String? = TextFix
            .clean(TextFix.decodeLegacy(tail.copyOfRange(start + offset, start + offset + length)))
            .ifEmpty { null }

        val track = if (tail[start + 125] == 0.toByte()) tail[start + 126].toInt() and 0xFF else 0
        return TrackTags(
            title = field(3, 30),
            artist = field(33, 30),
            album = field(63, 30),
            trackNumber = track
        )
    }

    // ---------------- FLAC ----------------

    private fun parseFlac(data: ByteArray): TrackTags {
        var pos = 4
        while (pos + 4 <= data.size) {
            val header = data[pos].toInt() and 0xFF
            val last = header and 0x80 != 0
            val type = header and 0x7F
            val length = readIntBE24(data, pos + 1)
            val body = pos + 4
            if (length < 0 || body + length > data.size) break
            if (type == 4) return parseVorbisComment(data, body, body + length)
            pos = body + length
            if (last) break
        }
        return TrackTags()
    }

    // ---------------- OGG / Opus ----------------

    private fun parseOgg(data: ByteArray): TrackTags {
        val vorbisMarker = byteArrayOf(0x03) + "vorbis".toByteArray(Charsets.ISO_8859_1)
        val vorbisIndex = indexOf(data, vorbisMarker, 0)
        if (vorbisIndex >= 0) {
            return parseVorbisComment(data, vorbisIndex + vorbisMarker.size, data.size)
        }
        val opusIndex = indexOf(data, "OpusTags".toByteArray(Charsets.ISO_8859_1), 0)
        if (opusIndex >= 0) {
            return parseVorbisComment(data, opusIndex + 8, data.size)
        }
        return TrackTags()
    }

    private fun parseVorbisComment(data: ByteArray, start: Int, end: Int): TrackTags {
        var pos = start
        if (pos + 4 > end) return TrackTags()
        val vendorLength = readIntLE(data, pos)
        pos += 4 + vendorLength.coerceAtLeast(0)
        if (pos + 4 > end) return TrackTags()
        val count = readIntLE(data, pos)
        pos += 4

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var track = 0
        var lyrics: String? = null
        for (i in 0 until count.coerceIn(0, 1024)) {
            if (pos + 4 > end) break
            val length = readIntLE(data, pos)
            pos += 4
            if (length < 0 || pos + length > end) break
            val entry = String(data, pos, length, Charsets.UTF_8)
            pos += length
            val split = entry.indexOf('=')
            if (split <= 0) continue
            val key = entry.substring(0, split).lowercase()
            if (key == "lyrics" || key == "unsyncedlyrics" || key == "syncedlyrics") {
                entry.substring(split + 1)
                    .replace("\u0000", "")
                    .trim()
                    .ifEmpty { null }
                    ?.let { lyrics = it }
                continue
            }
            val value = TextFix.clean(entry.substring(split + 1)).ifEmpty { null }
            when (key) {
                "title" -> title = value
                "artist" -> artist = value
                "album" -> album = value
                "tracknumber", "track" -> track = value
                    ?.substringBefore('/')?.trim()?.toIntOrNull() ?: track
            }
        }
        return TrackTags(title, artist, album, track, lyrics)
    }

    // ---------------- M4A / MP4 ----------------

    private fun isMp4(data: ByteArray): Boolean =
        data.size >= 12 && startsWith(data, "ftyp", 4)

    private fun parseMp4(data: ByteArray): TrackTags {
        val values = HashMap<String, String>()
        val track = intArrayOf(0)
        walkMp4(data, 0, data.size, 0, values, track)
        return TrackTags(
            title = values["nam"],
            artist = values["ART"],
            album = values["alb"],
            trackNumber = track[0],
            lyrics = values["lyr"]
        )
    }

    private fun walkMp4(
        data: ByteArray,
        start: Int,
        end: Int,
        depth: Int,
        values: MutableMap<String, String>,
        track: IntArray
    ) {
        if (depth > 8) return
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
                "moov", "udta" -> walkMp4(data, bodyStart, bodyEnd, depth + 1, values, track)
                "meta" -> walkMp4(data, bodyStart + 4, bodyEnd, depth + 1, values, track)
                "ilst" -> readIlst(data, bodyStart, bodyEnd, values, track)
            }
            pos = (pos + size).toInt()
        }
    }

    private fun readIlst(
        data: ByteArray,
        start: Int,
        end: Int,
        values: MutableMap<String, String>,
        track: IntArray
    ) {
        var pos = start
        while (pos + 8 <= end) {
            val size = readIntBE(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            if (size < 8 || pos + size > end) return
            val bodyStart = pos + 8
            val bodyEnd = pos + size

            val key = when (type) {
                "\u00A9nam" -> "nam"
                "\u00A9ART" -> "ART"
                "\u00A9alb" -> "alb"
                "\u00A9lyr" -> "lyr"
                "trkn" -> "trkn"
                else -> null
            }
            if (key != null) {
                val valueStart = findDataPayload(data, bodyStart, bodyEnd)
                if (valueStart >= 0) {
                    if (key == "trkn") {
                        if (valueStart + 4 <= bodyEnd) {
                            val number = ((data[valueStart + 2].toInt() and 0xFF) shl 8) or
                                (data[valueStart + 3].toInt() and 0xFF)
                            track[0] = number
                        }
                    } else {
                        val text = TextFix.clean(
                            String(data, valueStart, bodyEnd - valueStart, Charsets.UTF_8)
                        )
                        if (text.isNotEmpty()) values[key] = text
                    }
                }
            }
            pos += size
        }
    }

    /** 返回 data 原子中实际内容（跳过 type/locale 8 字节）的起始偏移。 */
    private fun findDataPayload(data: ByteArray, start: Int, end: Int): Int {
        var pos = start
        while (pos + 8 <= end) {
            val size = readIntBE(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            if (size < 8 || pos + size > end) return -1
            if (type == "data") {
                return (pos + 16).coerceAtMost(end)
            }
            pos += size
        }
        return -1
    }

    // ---------------- APE / WavPack ----------------

    private fun parseApeTag(data: ByteArray): TrackTags? {
        val magic = "APETAGEX".toByteArray(Charsets.ISO_8859_1)
        val footer = lastIndexOf(data, magic)
        if (footer < 0 || footer + 32 > data.size) return null
        val tagSize = readIntLE(data, footer + 12)
        val itemCount = readIntLE(data, footer + 16)
        if (tagSize <= 32 || itemCount <= 0) return null

        val itemsStart = footer + 32 - tagSize
        if (itemsStart < 0) return null

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var track = 0
        var lyrics: String? = null
        var pos = itemsStart
        for (i in 0 until itemCount.coerceAtMost(512)) {
            if (pos + 8 > footer) break
            val valueSize = readIntLE(data, pos)
            pos += 8
            val keyEnd = indexOfZero(data, pos, footer)
            if (keyEnd < 0) break
            val key = String(data, pos, keyEnd - pos, Charsets.ISO_8859_1).lowercase()
            pos = keyEnd + 1
            if (valueSize < 0 || pos + valueSize > data.size) break
            val value = TextFix.clean(
                TextFix.decodeLegacy(data.copyOfRange(pos, pos + valueSize))
            ).ifEmpty { null }
            pos += valueSize
            when (key) {
                "title" -> title = value
                "artist" -> artist = value
                "album" -> album = value
                "lyrics", "unsyncedlyrics" -> lyrics = value
                "track", "tracknumber", "track no" -> track = value
                    ?.substringBefore('/')?.trim()?.toIntOrNull() ?: track
            }
        }
        return TrackTags(title, artist, album, track, lyrics)
    }

    // ---------------- 字节工具 ----------------

    private fun startsWith(data: ByteArray, text: String, offset: Int = 0): Boolean {
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        if (offset < 0 || offset + bytes.size > data.size) return false
        for (i in bytes.indices) {
            if (data[offset + i] != bytes[i]) return false
        }
        return true
    }

    private fun indexOf(data: ByteArray, target: ByteArray, from: Int): Int {
        if (target.isEmpty()) return -1
        for (i in from..data.size - target.size) {
            var matched = true
            for (j in target.indices) {
                if (data[i + j] != target[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun lastIndexOf(data: ByteArray, target: ByteArray): Int {
        if (target.isEmpty()) return -1
        for (i in data.size - target.size downTo 0) {
            var matched = true
            for (j in target.indices) {
                if (data[i + j] != target[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    private fun indexOfZero(data: ByteArray, from: Int, end: Int): Int {
        for (i in from until minOf(end, data.size)) {
            if (data[i] == 0.toByte()) return i
        }
        return -1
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

    private fun readIntLE(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return 0
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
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
