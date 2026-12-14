package com.sanwer.smplayer

import java.io.File
import java.text.Collator
import java.util.Locale

/** 列表排序方式：按标题 / 作者 / 文件名，枚举声明顺序即菜单展示顺序。 */
enum class SortMode(val labelRes: Int) {
    TITLE(R.string.sort_by_title),
    ARTIST(R.string.sort_by_artist),
    FILE_NAME(R.string.sort_by_file_name);
}

/**
 * 中文习惯的曲名排序（参考酷狗、QQ 音乐）：符号与数字在最前，英文按字母其次，
 * 中文按拼音最后；英文不区分大小写和音标，其余文字排在中英文之后。
 */
object SongSort {

    private const val GROUP_SYMBOL = 0
    private const val GROUP_LATIN = 1
    private const val GROUP_HAN = 2
    private const val GROUP_OTHER = 3

    /** 按 [mode] 排序；[descending] 为 true 时整体倒序（含同名时按标题兜底的次序）。 */
    fun sort(list: List<Song>, mode: SortMode, descending: Boolean = false): List<Song> {
        if (list.size < 2) return list
        val collator = Comparators()
        val comparator = Comparator<Song> { a, b ->
            val primary = when (mode) {
                SortMode.FILE_NAME -> collator.compare(fileLabel(a), fileLabel(b))
                SortMode.TITLE -> collator.compare(a.title, b.title)
                SortMode.ARTIST -> collator.compare(a.artist, b.artist)
            }
            if (primary != 0) primary else collator.compare(a.title, b.title)
        }
        return list.sortedWith(if (descending) comparator.reversed() else comparator)
    }

    /** 文件名排序依据：磁盘上的完整文件名，取不到时退回标题。 */
    private fun fileLabel(song: Song): String =
        if (song.path.isEmpty()) song.title else File(song.path).name

    private class Comparators {
        private val pinyin = Collator.getInstance(Locale.CHINA)
        /** 英文按字母比较：忽略大小写、音标和标点强弱。 */
        private val latin = Collator.getInstance(Locale.ROOT).apply {
            strength = Collator.PRIMARY
        }

        fun compare(a: String, b: String): Int {
            val groupA = groupOf(a)
            val groupB = groupOf(b)
            if (groupA != groupB) return groupA.compareTo(groupB)
            val primary = if (groupA == GROUP_HAN) pinyin else latin
            val result = primary.compare(a, b)
            if (result != 0) return result
            // 同组内仍无法区分时（如英文前缀后接中文），用拼音规则兜底
            return pinyin.compare(a, b)
        }

        private fun groupOf(text: String): Int {
            for (ch in text) {
                if (ch.isWhitespace()) continue
                return when {
                    ch in '0'..'9' -> GROUP_SYMBOL
                    ch in 'a'..'z' || ch in 'A'..'Z' -> GROUP_LATIN
                    isHan(ch) -> GROUP_HAN
                    ch.isLetter() -> GROUP_OTHER
                    else -> GROUP_SYMBOL
                }
            }
            return GROUP_SYMBOL
        }

        /** 汉字区段判断，避免依赖 API 24 才有的 UnicodeScript。 */
        private fun isHan(ch: Char): Boolean =
            ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch in '\uF900'..'\uFAFF'
    }
}
