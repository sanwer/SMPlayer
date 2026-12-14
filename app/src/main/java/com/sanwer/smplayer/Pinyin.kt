package com.sanwer.smplayer

import java.nio.charset.Charset

/**
 * 汉字转拼音首字母，只用于搜索匹配（不参与排序、不显示）。
 *
 * 依据 GBK 编码中一级汉字（3755 个常用字）按拼音排序的特点，用
 * 「编码 → 首字母」区间查表换算，避免引入第三方拼音库或外挂字典。
 * 二级汉字与生僻字无法按此推算，直接忽略；字母与数字原样保留并转小写。
 */
object Pinyin {

    private val gbk: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()

    /** 各拼音首字母对应的一级汉字起始编码，与 [LETTERS] 一一对应。 */
    private val SECTION_START = intArrayOf(
        0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
        0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
        0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1
    )

    private const val LETTERS = "ABCDEFGHJKLMNOPQRSTWXYZ"

    /** 一级汉字区间的结束编码，其后为按部首排序的二级汉字。 */
    private const val FIRST_LEVEL_END = 0xD7F9

    /** 文本的拼音首字母串（字母/数字原样转小写，其它字符丢弃）。 */
    fun initials(text: String): String {
        if (text.isEmpty()) return ""
        val builder = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ->
                    builder.append(ch.lowercaseChar())

                isHan(ch) -> firstLetterOf(ch)?.let { builder.append(it.lowercaseChar()) }
            }
        }
        return builder.toString()
    }

    private fun isHan(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch in '\uF900'..'\uFAFF'

    private fun firstLetterOf(ch: Char): Char? {
        val charset = gbk ?: return null
        val bytes = runCatching { ch.toString().toByteArray(charset) }.getOrNull() ?: return null
        if (bytes.size != 2) return null
        val code = (bytes[0].toInt() and 0xFF) shl 8 or (bytes[1].toInt() and 0xFF)
        if (code < SECTION_START[0] || code > FIRST_LEVEL_END) return null
        var index = SECTION_START.size - 1
        while (index > 0 && code < SECTION_START[index]) index--
        return LETTERS[index]
    }
}
