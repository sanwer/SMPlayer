package com.sanwer.smplayer

import java.text.Normalizer
import java.util.Locale

/**
 * 批量重命名的名字生成规则。
 *
 * 标签里没有标题时，扫描会把现有文件名当成歌名；若文件名已经是「歌手 - 歌名」，
 * 再套一次「歌手 - 歌名」模板就会叠成「歌手 - 歌手 - 歌名」，而且越改越长。
 * 这里在拼模板之前先剥掉歌名开头与歌手重复的前缀，让重复重命名保持收敛。
 */
object RenameNaming {

    /** 单个文件名的上限：ext4 / FAT / 媒体存储普遍限制 255 字节，且按 UTF-8 计算。 */
    const val MAX_FILE_NAME_BYTES = 255

    /**
     * 扩展名之外还要预留的字节：分隔点 1 字节、重名后缀「 (999)」最多 6 字节，
     * 剩下的留给不同文件系统与媒体存储的实现差异。
     */
    private const val RESERVED_BYTES = 12

    /** 扩展名极长时预算会被挤到负数，仍保留一点空间，避免生成空名字。 */
    private const val MIN_NAME_BYTES = 16

    /** 净化结果；[shortened] 表示因为长度上限被缩短，预览与结果提示据此说明。 */
    data class Sanitized(val text: String, val shortened: Boolean)

    /** 空白：含不间断空格与全角空格，避免标签里的全角空格让前缀对不上。 */
    private const val SPACE = "[\\s\\u00a0\\u3000]"

    /** 作为分隔符的连字符：半角、短破折号、长破折号与全角减号。 */
    private const val DASH = "[-–—－]"

    private val LEADING_DASH = Regex("^\\s*-\\s*")
    private val TRAILING_DASH = Regex("\\s*-\\s*$")
    private val DOUBLE_SEPARATOR = Regex("\\s+-\\s+-\\s+")
    private val ILLEGAL_FILE_CHARS = Regex("[\\\\/:*?\"<>|]")
    private val CONTROL_CHARS = Regex("[\\p{Cntrl}]")
    private val SPACES = Regex("\\s+")

    /** 模板占位符；单遍替换，已替换进去的文字不再被当成占位符。 */
    private val PLACEHOLDER = Regex("歌名|歌手|专辑|序号")

    /**
     * 生成名字时可用的字节数：总量扣掉扩展名、分隔点与预留量。
     * 只要名字控制在这个预算内，拼上扩展名和重名后缀后也不会超过文件系统上限。
     */
    fun nameByteBudget(extension: String): Int {
        val reserved = if (extension.isEmpty()) 0 else extension.toByteArray(Charsets.UTF_8).size + 1
        return (MAX_FILE_NAME_BYTES - reserved - RESERVED_BYTES).coerceAtLeast(MIN_NAME_BYTES)
    }

    /** 只要名字，不要「是否缩短」的提示时用这个；[extension] 只用来扣掉扩展名占的字节。 */
    fun sanitizeFileName(name: String, extension: String = ""): String =
        sanitizeName(name, extension).text

    /** 文件名净化：NFC 规范化、替换非法字符、压缩空白，并按字节限制长度。 */
    fun sanitizeName(name: String, extension: String = ""): Sanitized {
        val cleaned = Normalizer.normalize(name, Normalizer.Form.NFC)
            .replace("\uFFFD", "")
            .replace(ILLEGAL_FILE_CHARS, "_")
            .replace(CONTROL_CHARS, "")
            .replace(SPACES, " ")
            .trim()
            .trim('.', ' ')
        val budget = nameByteBudget(extension)
        if (cleaned.toByteArray(Charsets.UTF_8).size <= budget) return Sanitized(cleaned, false)
        return Sanitized(truncateToBytes(cleaned, budget), true)
    }

    /** 按 UTF-8 字节截断：整个码点一起取舍，中文与代理对（emoji）都不会被拆成半个。 */
    private fun truncateToBytes(text: String, maxBytes: Int): String {
        val out = StringBuilder(text.length)
        var used = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            val bytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
            if (used + bytes > maxBytes) break
            out.append(text, index, index + charCount)
            used += bytes
            index += charCount
        }
        // 末尾的空格与点会让文件系统拒绝这个名字
        return out.toString().trimEnd(' ', '.')
    }

    /**
     * 去掉歌名开头重复的歌手前缀，可反复剥离多段重复。
     *
     * 第一次剥离只认连字符至少一侧带空白的写法（`歌手 - 歌名`、`歌手 -歌名`、`歌手- 歌名`），
     * 因此歌名自身的连字符（如 `Love-Me`）不会被误当成「歌手 - 歌名」的分隔符；
     * 已确认过一次「歌手 - 」之后再出现的紧跟写法一律视为重复前缀。
     * 歌手名与歌名相同时没有分隔符可剥，原样保留。
     */
    fun stripArtistPrefix(title: String, artist: String): String {
        var name = title.trim()
        val singer = artist.trim()
        if (singer.isEmpty() || name.isEmpty()) return name
        val spaced = Regex(
            "^" + Regex.escape(singer) +
                "(?:$SPACE+$DASH$SPACE*|$SPACE*$DASH$SPACE+)",
            RegexOption.IGNORE_CASE
        )
        val tight = Regex(
            "^" + Regex.escape(singer) + "$SPACE*$DASH$SPACE*",
            RegexOption.IGNORE_CASE
        )
        var confirmed = false
        while (true) {
            val rest = (if (confirmed) tight else spaced).replaceFirst(name, "").trim()
            // 没匹配到，或剥完只剩「歌手 - 」，都保留原值，避免生成空歌名
            if (rest == name || rest.isEmpty()) return name
            name = rest
            confirmed = true
        }
    }

    /** 按模板拼出目标文件名（不含扩展名）；顺序与占位符含义沿用历史实现。 */
    fun buildName(
        template: String,
        title: String,
        artist: String,
        album: String,
        trackNumber: Int,
        unknownTitle: String,
        unknownArtist: String
    ): String {
        val singer = artist.takeUnless { it == unknownArtist }.orEmpty().trim()
        // 先按歌手前缀收敛标题，再替换模板；两者顺序反了会先叠一次前缀
        val songTitle = stripArtistPrefix(title.ifBlank { unknownTitle }, singer)
        val track = if (trackNumber > 0) {
            // 序号至少补到四位（0001），更长的序号按实际位数输出，不截断
            String.format(Locale.US, "%04d", trackNumber)
        } else {
            ""
        }
        // 单遍替换：歌名里本身含「歌手」等字样时，不会被二次替换成空
        val filled = PLACEHOLDER.replace(template) { match ->
            when (match.value) {
                "歌名" -> songTitle
                "歌手" -> singer
                "专辑" -> album.trim()
                else -> track
            }
        }
        // 占位符为空时会剩下多余的「 - 」：两侧反复去掉，中间连续的分隔符合并成一个
        var result = filled
        while (true) {
            val next = result
                .replace(LEADING_DASH, "")
                .replace(TRAILING_DASH, "")
                .replace(DOUBLE_SEPARATOR, " - ")
            if (next == result) break
            result = next
        }
        return result
            .replace("()", "")
            .replace("( )", "")
            .trim()
    }
}
