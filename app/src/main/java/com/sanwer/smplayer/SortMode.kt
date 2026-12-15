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
 * 排序用到的三个字段。与 [Song] 解耦，便于单测在不构造 Song（依赖 Uri）的情况下验证顺序。
 */
internal data class SongSortKey(
    val title: String,
    val artist: String,
    val fileLabel: String
)

/**
 * 中文习惯的曲名排序（参考酷狗、QQ 音乐）：符号与数字在最前，英文按字母其次，
 * 中文按拼音最后；英文不区分大小写和音标，其余文字排在中英文之后。
 */
object SongSort {

    private const val GROUP_SYMBOL = 0
    private const val GROUP_LATIN = 1
    private const val GROUP_HAN = 2
    private const val GROUP_OTHER = 3

    /**
     * 按 [mode] 排序；[descending] 为 true 时整体倒序（含同名时按标题兜底的次序）。
     * 作者排序的倒序只反转作者之间的顺序，同一作者内部始终按标题升序。
     */
    fun sort(list: List<Song>, mode: SortMode, descending: Boolean = false): List<Song> =
        sortByKeys(list, mode, descending) {
            SongSortKey(title = it.title, artist = it.artist, fileLabel = fileLabel(it))
        }

    /**
     * 排序的实现主体：先取出每项的排序字段再比较，避免每次比较都新建 File、
     * 也避免 Collator 反复创建。升序/降序规则与 [sort] 完全一致。
     */
    internal fun <T> sortByKeys(
        items: List<T>,
        mode: SortMode,
        descending: Boolean,
        keyOf: (T) -> SongSortKey
    ): List<T> {
        if (items.size < 2) return items
        val keyed = items.map { Keyed(it, keyOf(it)) }
        val comparator: Comparator<Keyed<T>> = if (mode == SortMode.ARTIST) {
            Comparator { a, b ->
                val byArtist = Collators.compare(a.key.artist, b.key.artist).let {
                    if (descending) -it else it
                }
                if (byArtist != 0) byArtist else Collators.compare(a.key.title, b.key.title)
            }
        } else {
            val base = Comparator<Keyed<T>> { a, b ->
                val primary = when (mode) {
                    SortMode.FILE_NAME -> Collators.compare(a.key.fileLabel, b.key.fileLabel)
                    SortMode.TITLE -> Collators.compare(a.key.title, b.key.title)
                    // 作者排序在上面的分支里处理，这里不会用到
                    SortMode.ARTIST -> Collators.compare(a.key.artist, b.key.artist)
                }
                if (primary != 0) primary else Collators.compare(a.key.title, b.key.title)
            }
            if (descending) base.reversed() else base
        }
        return keyed.sortedWith(comparator).map { it.item }
    }

    private class Keyed<T>(val item: T, val key: SongSortKey)

    /** 文件名排序依据：磁盘上的完整文件名，取不到时退回标题。 */
    private fun fileLabel(song: Song): String =
        if (song.path.isEmpty()) song.title else File(song.path).name

    /**
     * 排序规则用到的 Collator 单例。Collator 不保证线程安全，所以每个线程各持一份，
     * 但不再每次排序都重新创建（搜索输入频繁触发排序时这一步开销明显）。
     */
    private object Collators {
        private val pinyin = object : ThreadLocal<Collator>() {
            override fun initialValue(): Collator = Collator.getInstance(Locale.CHINA)
        }
        /** 英文按字母比较：忽略大小写、音标和标点强弱。 */
        private val latin = object : ThreadLocal<Collator>() {
            override fun initialValue(): Collator =
                Collator.getInstance(Locale.ROOT).apply { strength = Collator.PRIMARY }
        }

        fun compare(a: String, b: String): Int {
            val groupA = groupOf(a)
            val groupB = groupOf(b)
            if (groupA != groupB) return groupA.compareTo(groupB)
            val primary = if (groupA == GROUP_HAN) pinyinCollator() else latinCollator()
            val result = primary.compare(a, b)
            if (result != 0) return result
            // 同组内仍无法区分时（如英文前缀后接中文），用拼音规则兜底
            return pinyinCollator().compare(a, b)
        }

        /** 当前线程的拼音 Collator（首次使用时创建，之后复用）。 */
        private fun pinyinCollator(): Collator =
            pinyin.get() ?: Collator.getInstance(Locale.CHINA)

        /** 当前线程的英文 Collator：忽略大小写、音标与标点强弱。 */
        private fun latinCollator(): Collator =
            latin.get() ?: Collator.getInstance(Locale.ROOT).apply { strength = Collator.PRIMARY }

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
