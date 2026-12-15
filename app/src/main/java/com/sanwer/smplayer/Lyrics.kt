package com.sanwer.smplayer

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 一条歌词：起始时间（毫秒）与歌词文本。 */
data class LyricLine(val timeMs: Long, val text: String)

/**
 * 歌词视图需要的一帧数据：整段歌词、当前句下标，以及当前句的起止时间（用于逐字染色）。
 * 视口固定显示若干行，滚动与渐隐由 [LyricsView] 自行按播放进度处理。
 */
data class LyricFrame(
    val lines: List<LyricLine>,
    val index: Int,
    val startMs: Long,
    val endMs: Long
)

/**
 * 一次歌词解析的结果。
 * [lines] 里的时间是 .lrc / 内嵌歌词的原始时间，不叠加任何偏移，由播放服务统一应用，
 * 保证「本机该曲偏移 > .lrc 的 offset 标签 > 全局偏移」只生效一份。
 */
data class LyricData(val lines: List<LyricLine>, val offsetMs: Long?)

/** 单曲歌词偏移的落盘结果：写入 .lrc、仅存本机，或恢复默认。 */
data class LyricOffsetResult(
    val offsetMs: Long,
    val storedInFile: Boolean,
    val reset: Boolean = false,
    val error: String? = null
)

/** .lrc 偏移写入失败的原因；由界面按 [messageRes] 取本地化文案。 */
enum class LyricFileError(val messageRes: Int) {
    READ(R.string.lyric_error_read),
    EMPTY(R.string.lyric_error_empty),
    NOT_TEXT(R.string.lyric_error_not_text),
    TAG_NOT_FOUND(R.string.lyric_error_tag_not_found),
    BACKUP(R.string.lyric_error_backup),
    REPLACE(R.string.lyric_error_replace),
    PERMISSION(R.string.lyric_error_permission),
    VERIFY(R.string.lyric_error_verify),
    IO(R.string.lyric_error_io)
}

/**
 * 读取与音频同目录、同文件名的 .lrc 歌词。
 * 支持一行多个时间标签、[offset:xx] 偏移以及 UTF-8 / GB18030 编码。
 *
 * .lrc 是非媒体文件：Android 11 起不能用文件路径直接读取共享目录里的它，
 * 这类设备上改走用户授权的「媒体目录」（见 [MediaDirAccess]），
 * 两条通道的行为都收在 [LrcSource] 里。
 */
object Lyrics {

    /** 一份可读写、可删除与改名的 .lrc。 */
    interface LrcSource {
        val name: String

        /** 同一份歌词的稳定标识，用来判断两首歌是否指向同一个 .lrc。 */
        val key: String

        /** 是否依赖文件路径（只有 Android 10 及以下能写）。 */
        val usesFile: Boolean

        fun length(): Long

        fun readBytes(): ByteArray?

        /** 整体替换文件内容；成功返回 null。 */
        fun replaceBytes(bytes: ByteArray): LyricFileError?

        fun delete(): Boolean

        fun renameTo(newName: String): Boolean
    }

    private class FileLrcSource(private val file: File) : LrcSource {
        override val name: String get() = file.name
        override val key: String get() = file.absolutePath
        override val usesFile: Boolean get() = true
        override fun length(): Long = file.length()
        override fun readBytes(): ByteArray? = runCatching { file.readBytes() }.getOrNull()
        override fun replaceBytes(bytes: ByteArray): LyricFileError? = replaceFileBytes(file, bytes)
        override fun delete(): Boolean = runCatching { file.delete() }.getOrDefault(false)
        override fun renameTo(newName: String): Boolean =
            runCatching { file.renameTo(File(file.parentFile, newName)) }.getOrDefault(false)
    }

    private class DocLrcSource(private val context: Context, private var doc: MediaDoc) : LrcSource {
        override val name: String get() = doc.name
        override val key: String get() = doc.uri.toString()
        override val usesFile: Boolean get() = false
        override fun length(): Long = MediaDirAccess.length(context, doc)
        override fun readBytes(): ByteArray? = MediaDirAccess.readBytes(context, doc)
        override fun replaceBytes(bytes: ByteArray): LyricFileError? =
            if (MediaDirAccess.writeBytes(context, doc, bytes)) null else LyricFileError.IO

        override fun delete(): Boolean = MediaDirAccess.delete(context, doc)
        override fun renameTo(newName: String): Boolean {
            val renamed = MediaDirAccess.rename(context, doc, newName) ?: return false
            doc = renamed
            return true
        }
    }

    /** 找到这首歌的 .lrc：能直接读文件就用文件，否则到已授权的媒体目录里找。 */
    fun sourceFor(context: Context, song: Song): LrcSource? {
        if (MediaDirAccess.filePathAccess(context)) {
            val file = lrcFileFor(song)
            if (file != null && file.canRead()) return FileLrcSource(file)
        }
        val doc = MediaDirAccess.findLrc(context, song.path) ?: return null
        return DocLrcSource(context.applicationContext, doc)
    }

    /** 常见 .lrc 后缀写法，逐个探测以兼容大小写不一致的文件名。 */
    private val LRC_EXTENSIONS = listOf("lrc", "LRC", "Lrc")

    /** 无时间轴歌词每行的展示间隔。 */
    private const val UNTIMED_STEP_MS = 4000L

    private val TIME_TAG = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    /** 增强型 LRC 的字级时间标签，如 <00:12.34>，展示前要剔除。 */
    private val WORD_TAG = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")
    private val META_TAG = Regex(
        """^\[(ar|ti|al|by|offset|length|re|ve|au|encoding):.*]$""",
        RegexOption.IGNORE_CASE
    )
    /** .lrc 的整体偏移标签；正值表示歌词提前，与 App 内的《歌词偏移》同向。 */
    private val OFFSET_TAG = Regex("""\[offset:\s*([+-]?\d+)]""", RegexOption.IGNORE_CASE)
    /** 去掉歌词开头的“第N句：”标记，N 支持阿拉伯数字与中文数字。 */
    private val VERSE_PREFIX = Regex(
        """^第\s*[0-9０-９零〇一二两三四五六七八九十百千万]+\s*句\s*[:：]\s*"""
    )
    /** 双语歌词的分隔符：优先带空格的 " / "，其次是不带空格的 "/"。 */
    private const val SPACED_SEPARATOR = " / "
    /** 切出的前半段少于这个长度就当成普通斜杠，不当作双语分隔。 */
    private const val MIN_PRIMARY_CHARS = 2

    /**
     * .lrc 允许的最大字节数。正常歌词只有几十 KB，超过这个量级基本不是歌词；
     * 限制读取可以避免异常/损坏文件把整首内容读进内存导致 OOM。
     */
    private const val MAX_LRC_BYTES = 8L * 1024 * 1024

    /**
     * 识别的最大歌词偏移（毫秒）。外部 .lrc 的 offset 标签可能被写坏成极端值，
     * 解析时夹到这个范围，避免整段歌词时间被推到无法显示的位置。
     */
    const val MAX_OFFSET_MS = 60_000L

    /** 找到同目录同名的 .lrc 文件，后缀大小写不敏感。 */
    fun lrcFileFor(song: Song): File? {
        val path = song.path
        if (path.isEmpty()) return null
        val audio = File(path)
        val dir = audio.parentFile ?: return null
        val base = audio.name.substringBeforeLast('.', audio.name)
        for (ext in LRC_EXTENSIONS) {
            val file = File(dir, "$base.$ext")
            if (file.isFile) return file
        }
        val target = "$base.lrc"
        return dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(target, true) }
    }

    /**
     * 读取并解析歌词：优先同名 .lrc 文件，其次读音频内嵌歌词
     * （ID3 USLT、FLAC/OGG LYRICS、M4A ©lyr、APE Lyrics）。
     * [includeEmbedded] 为 false 时只读 .lrc，不解析内嵌歌词。
     * 内嵌歌词若没有时间轴，按固定行距铺开展示。
     */
    fun load(context: Context, song: Song, includeEmbedded: Boolean = true): LyricData {
        val source = sourceFor(context, song)
        if (source != null && source.length() <= MAX_LRC_BYTES) {
            val bytes = source.readBytes()
            if (bytes != null && bytes.isNotEmpty()) {
                val parsed = parse(decode(bytes))
                if (parsed.lines.isNotEmpty()) return parsed
            }
        }
        if (!includeEmbedded) return LyricData(emptyList(), null)
        val embedded = runCatching {
            MetadataReader.read(context, song.path, song.uri)?.lyrics
        }.getOrNull()
        if (embedded.isNullOrBlank()) return LyricData(emptyList(), null)
        val parsed = parse(embedded)
        return if (parsed.lines.isNotEmpty()) parsed else parseUntimed(embedded)
    }

    /** 无时间轴歌词：按固定行距铺开，保证歌词视图至少能逐行滚动。 */
    private fun parseUntimed(text: String): LyricData {
        val lines = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return LyricData(emptyList(), null)
        return LyricData(
            lines.mapIndexed { index, line ->
                LyricLine(index * UNTIMED_STEP_MS, primaryText(line))
            },
            null
        )
    }

    fun parse(text: String): LyricData {
        val offset = OFFSET_TAG.find(text)?.groupValues?.get(1)?.toLongOrNull()
            ?.coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)

        val lines = ArrayList<LyricLine>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || META_TAG.matches(line)) return@forEach
            val tags = TIME_TAG.findAll(line).toList()
            if (tags.isEmpty()) return@forEach
            val content = line.substring(tags.last().range.last + 1)
                .replace(WORD_TAG, "")
                .trim()
                .replaceFirst(VERSE_PREFIX, "")
                .let { primaryText(it) }
            tags.forEach { tag ->
                val minute = tag.groupValues[1].toLongOrNull() ?: return@forEach
                val second = tag.groupValues[2].toLongOrNull() ?: return@forEach
                val fraction = tag.groupValues[3]
                val millis = when (fraction.length) {
                    0 -> 0L
                    1 -> fraction.toLong() * 100
                    2 -> fraction.toLong() * 10
                    else -> fraction.take(3).toLong()
                }
                lines.add(LyricLine(minute * 60_000L + second * 1000L + millis, content))
            }
        }
        return LyricData(lines.sortedBy { it.timeMs }, offset)
    }

    /**
     * 双语歌词只取原文：取最左侧第一个 " / "（或 "/"）之前的部分。
     * 解析阶段（[parse] / 无时间轴歌词）统一调用它，播放卡歌词区与媒体卡片都只显示原文。
     * 前半段为空、过短或整行只有斜杠时原样返回；
     * 英文里的普通斜杠（如 AC/DC）两侧都没有中文，也原样返回，避免误切。
     */
    fun primaryText(text: String): String {
        val line = text.trim()
        if (line.isEmpty()) return line
        val spaced = line.indexOf(SPACED_SEPARATOR)
        val index = if (spaced >= 0) spaced else line.indexOf('/')
        if (index <= 0) return line
        val head = line.substring(0, index).trim()
        val tail = line.substring(index + if (spaced >= 0) SPACED_SEPARATOR.length else 1).trim()
        if (head.isEmpty() || tail.isEmpty()) return line
        if (head.length < MIN_PRIMARY_CHARS) return line
        if (head.none { it.isLetterOrDigit() }) return line
        if (spaced < 0 && head.none { it.isCjk() } && tail.none { it.isCjk() }) return line
        return head
    }

    private fun Char.isCjk(): Boolean = this in '\u3400'..'\u9fff' || this in '\uF900'..'\uFAFF'

    /** 当前播放位置对应的歌词下标；-1 表示还没到第一句。 */
    fun indexAt(lines: List<LyricLine>, positionMs: Long): Int {
        var low = 0
        var high = lines.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return found
    }

    /**
     * 把 [offsetMs] 写入 .lrc 的 `[offset:]` 标签：已有标签就替换，没有就插到文件最前面。
     * 全程在字节层面拼接，只改标签本身，其余字节（含 BOM 与原编码）原样保留。
     * 成功返回 null，失败返回错误类型（文案由调用方映射）。
     */
    /** 直接以文件方式写入 offset；[source] 版本支持已授权媒体目录里的 .lrc。 */
    fun writeOffset(file: File, offsetMs: Long): LyricFileError? =
        writeOffset(FileLrcSource(file), offsetMs)

    fun writeOffset(source: LrcSource, offsetMs: Long): LyricFileError? {
        if (source.length() > MAX_LRC_BYTES) return LyricFileError.IO
        val original = source.readBytes() ?: return LyricFileError.READ
        if (original.isEmpty()) return LyricFileError.EMPTY
        val encoding = LrcEncoding.detect(original)
        val body = original.copyOfRange(encoding.bomSize, original.size)
        if (encoding.looksBinary(body)) return LyricFileError.NOT_TEXT
        val text = encoding.decode(body)
        val tag = "[offset:${if (offsetMs > 0) "+" else ""}$offsetMs]"
        val existing = OFFSET_TAG.find(text)
        val updatedBody = if (existing != null) {
            val oldBytes = encoding.encode(existing.value)
            val index = indexOf(body, oldBytes)
            if (index < 0) return LyricFileError.TAG_NOT_FOUND
            body.copyOfRange(0, index) +
                encoding.encode(tag) +
                body.copyOfRange(index + oldBytes.size, body.size)
        } else {
            val newline = encoding.encode(if (text.contains("\r\n")) "\r\n" else "\n")
            encoding.encode(tag) + newline + body
        }
        val error = source.replaceBytes(encoding.bom + updatedBody)
        if (error != null) return error
        val written = source.readBytes() ?: return LyricFileError.READ
        val writtenText = LrcEncoding.detect(written).let { it.decode(written.copyOfRange(it.bomSize, written.size)) }
        return if (OFFSET_TAG.find(writtenText)?.groupValues?.get(1)?.toLongOrNull() == offsetMs) {
            null
        } else {
            LyricFileError.VERIFY
        }
    }

    /**
     * 移除 .lrc 里由本 App 写入的 offset 标签，让该曲回到全局偏移。
     * 标签独占一行时整行删除，与歌词共处一行时只删标签本身；其余字节保持不变。
     */
    fun clearOffset(file: File): LyricFileError? = clearOffset(FileLrcSource(file))

    fun clearOffset(source: LrcSource): LyricFileError? {
        if (source.length() > MAX_LRC_BYTES) return LyricFileError.IO
        val original = source.readBytes() ?: return LyricFileError.READ
        if (original.isEmpty()) return null
        val encoding = LrcEncoding.detect(original)
        val body = original.copyOfRange(encoding.bomSize, original.size)
        if (encoding.looksBinary(body)) return LyricFileError.NOT_TEXT
        val text = encoding.decode(body)
        val match = OFFSET_TAG.find(text) ?: return null
        val tagBytes = encoding.encode(match.value)
        val start = indexOf(body, tagBytes)
        if (start < 0) return LyricFileError.TAG_NOT_FOUND
        val end = start + tagBytes.size
        val newline = encoding.encode(if (text.contains("\r\n")) "\r\n" else "\n")
        val lineStart = lastIndexOf(body, newline, start)?.plus(newline.size) ?: 0
        val lineEnd = indexOf(body, newline, end)?.plus(newline.size) ?: body.size
        val rest = encoding.decode(
            body.copyOfRange(lineStart, start) + body.copyOfRange(end, lineEnd)
        ).trim()
        val updatedBody = if (rest.isEmpty()) {
            body.copyOfRange(0, lineStart) + body.copyOfRange(lineEnd, body.size)
        } else {
            body.copyOfRange(0, start) + body.copyOfRange(end, body.size)
        }
        val error = source.replaceBytes(encoding.bom + updatedBody)
        if (error != null) return error
        val written = source.readBytes() ?: return LyricFileError.READ
        val writtenText = LrcEncoding.detect(written).let { it.decode(written.copyOfRange(it.bomSize, written.size)) }
        return if (OFFSET_TAG.containsMatchIn(writtenText)) LyricFileError.VERIFY else null
    }

    /**
     * 读取 .lrc 里现有的 offset 标签（毫秒，已夹到合法范围）；没有或读不到返回 null。
     * 用于「恢复默认」后把实际生效值回填到调整对话框，避免后续步进基于错误的值。
     */
    fun readOffset(file: File): Long? = readOffset(FileLrcSource(file))

    fun readOffset(source: LrcSource): Long? {
        if (source.length() > MAX_LRC_BYTES) return null
        val bytes = source.readBytes() ?: return null
        if (bytes.isEmpty()) return null
        val encoding = LrcEncoding.detect(bytes)
        val text = encoding.decode(bytes.copyOfRange(encoding.bomSize, bytes.size))
        return OFFSET_TAG.find(text)?.groupValues?.get(1)?.toLongOrNull()
            ?.coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
    }

    /**
     * 原文件留一份 .smpbak，临时文件写成功并落盘后再原子替换；失败回滚并返回错误类型。
     * 与标签写入（TagWriter）保持同一套备份与替换方式。
     */
    private fun replaceFileBytes(file: File, updated: ByteArray): LyricFileError? {
        val dir = file.parentFile ?: return LyricFileError.IO
        val temp = File(dir, file.name + ".smptmp")
        val backup = File(dir, file.name + ".smpbak")
        return try {
            backup.delete()
            temp.delete()
            temp.writeBytes(updated)
            if (!FileSync.sync(temp)) {
                temp.delete()
                return LyricFileError.IO
            }
            if (!file.renameTo(backup)) {
                temp.delete()
                return LyricFileError.BACKUP
            }
            if (!temp.renameTo(file)) {
                backup.renameTo(file)
                temp.delete()
                return LyricFileError.REPLACE
            }
            // rename 也要落盘：目录项没同步就掉电，重启后可能还指向旧歌词
            if (!FileSync.syncDirectory(dir)) {
                file.renameTo(temp)
                backup.renameTo(file)
                temp.delete()
                FileSync.syncDirectory(dir)
                return LyricFileError.REPLACE
            }
            backup.delete()
            FileSync.syncDirectory(dir)
            null
        } catch (error: Exception) {
            temp.delete()
            // 原文件已改名但新文件没就位时把备份换回去，避免歌词文件丢失
            if (backup.isFile && !file.exists()) backup.renameTo(file)
            if (error is SecurityException) LyricFileError.PERMISSION else LyricFileError.IO
        }
    }

    /** 在字节数组中查找子串，用于定位 ASCII 兼容的标签；找不到返回 -1。 */
    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty()) return -1
        val last = haystack.size - needle.size
        for (i in from.coerceAtLeast(0)..last) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return -1
    }

    /** 从 [before] 向前查找子串，找不到返回 null。 */
    private fun lastIndexOf(haystack: ByteArray, needle: ByteArray, before: Int): Int? {
        if (needle.isEmpty()) return null
        val last = minOf(before, haystack.size - needle.size)
        for (i in last downTo 0) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
        }
        return null
    }

    /**
     * .lrc 的原编码信息：BOM 与原样字节都保留，只对需要判断/拼接的片段做解码编码。
     * 有 BOM 时按 BOM 判定；没有 BOM 时优先 UTF-8，失败再按 GB18030（大量歌词仍是 GBK）。
     */
    private class LrcEncoding(private val charset: Charset, val bom: ByteArray) {

        val bomSize: Int get() = bom.size

        private val isUtf16: Boolean
            get() = charset == Charsets.UTF_16LE || charset == Charsets.UTF_16BE

        /**
         * 非 UTF-16 的文本里不该出现 0 字节；出现说明这个 `.lrc` 其实是别的二进制文件，
         * 继续往前面插 offset 标签会直接损坏它，因此拒绝写入。
         */
        fun looksBinary(body: ByteArray): Boolean =
            !isUtf16 && body.any { it == 0.toByte() }

        fun decode(bytes: ByteArray): String = runCatching {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrDefault(String(bytes, charset))

        fun encode(text: String): ByteArray = text.toByteArray(charset)

        companion object {
            fun detect(bytes: ByteArray): LrcEncoding = when {
                bytes.size >= 3 &&
                    bytes[0] == 0xEF.toByte() &&
                    bytes[1] == 0xBB.toByte() &&
                    bytes[2] == 0xBF.toByte() ->
                    LrcEncoding(Charsets.UTF_8, bytes.copyOfRange(0, 3))

                bytes.size >= 2 &&
                    bytes[0] == 0xFF.toByte() &&
                    bytes[1] == 0xFE.toByte() ->
                    LrcEncoding(Charsets.UTF_16LE, bytes.copyOfRange(0, 2))

                bytes.size >= 2 &&
                    bytes[0] == 0xFE.toByte() &&
                    bytes[1] == 0xFF.toByte() ->
                    LrcEncoding(Charsets.UTF_16BE, bytes.copyOfRange(0, 2))

                else -> LrcEncoding(if (isStrictUtf8(bytes)) Charsets.UTF_8 else GB18030, ByteArray(0))
            }

            private fun isStrictUtf8(bytes: ByteArray): Boolean = runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
            }.isSuccess
        }
    }

    private fun decode(bytes: ByteArray): String {
        // UTF-16 歌词靠 BOM 识别，其余按 UTF-8 / GB18030 探测
        if (bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        ) {
            return TextFix.decodeUtf16(bytes)
        }
        val encoding = LrcEncoding.detect(bytes)
        return encoding.decode(bytes.copyOfRange(encoding.bomSize, bytes.size))
    }

    private val GB18030: Charset = Charset.forName("GB18030")
}
