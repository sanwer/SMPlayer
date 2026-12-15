package com.sanwer.smplayer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 搜索的纯逻辑测试：排序规则（分组与作者兜底）、过滤命中方式，
 * 以及「只有最新一次输入的结果可以落地」的请求序号闸门。
 */
class SongSearchTest {

    private val originalLocale: Locale = Locale.getDefault()

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    // ---------------- 排序规则 ----------------

    private fun key(title: String, artist: String, file: String = "") =
        SongSortKey(title = title, artist = artist, fileLabel = file.ifEmpty { "$title.mp3" })

    @Test
    fun titleSortPutsDigitsAndLettersInGroupOrder() {
        val items = listOf(
            key("周杰伦", "周杰伦"),
            key("beta", "B"),
            key("Alpha", "A"),
            key("2 Hearts", "X"),
            key("Believe", "B")
        )
        // 符号/数字在最前，英文按字母且大小写不敏感，中文最后
        val sorted = SongSort.sortByKeys(items, SortMode.TITLE, descending = false) { it }
        assertEquals(
            listOf("2 Hearts", "Alpha", "Believe", "beta", "周杰伦"),
            sorted.map { it.title }
        )
    }

    @Test
    fun titleSortDescendingReversesWholeOrder() {
        val items = listOf(key("beta", "B"), key("Alpha", "A"), key("2 Hearts", "X"))
        val sorted = SongSort.sortByKeys(items, SortMode.TITLE, descending = true) { it }
        assertEquals(listOf("beta", "Alpha", "2 Hearts"), sorted.map { it.title })
    }

    @Test
    fun artistSortKeepsTitleAscendingInsideSameArtist() {
        val items = listOf(
            key("Zebra", "Adele"),
            key("Apple", "Adele"),
            key("Song", "Bruno")
        )
        val sorted = SongSort.sortByKeys(items, SortMode.ARTIST, descending = false) { it }
        assertEquals(listOf("Apple", "Zebra", "Song"), sorted.map { it.title })
    }

    @Test
    fun artistSortDescendingOnlyReversesArtistOrder() {
        val items = listOf(
            key("Zebra", "Adele"),
            key("Apple", "Adele"),
            key("Song", "Bruno")
        )
        val sorted = SongSort.sortByKeys(items, SortMode.ARTIST, descending = true) { it }
        // 作者倒序，但同一作者内部仍按标题升序
        assertEquals(listOf("Song", "Apple", "Zebra"), sorted.map { it.title })
    }

    @Test
    fun fileNameSortUsesFileLabelNotTitle() {
        val items = listOf(
            key(title = "AAA", artist = "X", file = "03-song.mp3"),
            key(title = "ZZZ", artist = "X", file = "01-song.mp3"),
            key(title = "MMM", artist = "X", file = "02-song.mp3")
        )
        val sorted = SongSort.sortByKeys(items, SortMode.FILE_NAME, descending = false) { it }
        assertEquals(listOf("ZZZ", "MMM", "AAA"), sorted.map { it.title })
    }

    @Test
    fun sortingIsStableAndIdempotent() {
        val items = listOf(
            key("同名", "甲"),
            key("同名", "乙"),
            key("Other", "丙")
        )
        val once = SongSort.sortByKeys(items, SortMode.TITLE, descending = false) { it }
        val twice = SongSort.sortByKeys(once, SortMode.TITLE, descending = false) { it }
        assertEquals(once, twice)
    }

    // ---------------- 过滤命中 ----------------

    private fun matches(song: SongSortKey, rawQuery: String): Boolean {
        val query = SongSearchQuery.of(rawQuery) ?: return true
        return SongSearch.matches(
            title = song.title,
            artist = song.artist,
            album = "专辑",
            fileName = song.fileLabel.substringBeforeLast('.'),
            query = query,
            initialsOf = { Pinyin.initials(it) }
        )
    }

    @Test
    fun matchesTitleArtistAlbumAndFileName() {
        val song = SongSortKey("夜曲", "周杰伦", "01-yequ.mp3")
        assertTrue(matches(song, "夜曲"))
        assertTrue(matches(song, "周杰伦"))
        assertTrue(matches(song, "专"))
        assertTrue(matches(song, "yequ"))
        assertFalse(matches(song, "不存在的歌"))
    }

    @Test
    fun initialsQueryMatchesPinyin() {
        val song = SongSortKey("我喜欢你", "某人", "a.mp3")
        assertTrue(matches(song, "wxhn"))
        assertTrue(matches(song, "wx hn"))
        // 带空格时正文匹配仍保留空格，但首字母串去掉空格
        assertFalse(matches(song, "wxhn z"))
    }

    @Test
    fun uppercaseIStillMatchesUnderTurkishLocale() {
        // 土耳其语区域下 "I".lowercase() 是 "ı"：大小写处理必须用 Locale.ROOT
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        val song = SongSortKey("Image", "In Flames", "1.mp3")
        assertTrue(matches(song, "I"))
        assertTrue(matches(song, "IMAGE"))
        assertEquals("i", SongSearchQuery.of("I")?.lower)
    }

    // ---------------- 防抖 / 请求序号 ----------------

    @Test
    fun onlyLatestRequestMayApply() {
        val gate = SearchRequestGate()
        val first = gate.begin()
        val second = gate.begin()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        // 列表被整体替换后，之前所有请求都作废
        gate.invalidate()
        assertFalse(gate.isCurrent(second))
    }

    @Test
    fun finalQueryResultEqualsDirectFilterAfterTypingSequence() {
        val library = listOf(
            SongSortKey("周杰伦 - 晴天", "周杰伦", "qingtian.mp3"),
            SongSortKey("周杰伦 - 夜曲", "周杰伦", "yequ.mp3"),
            SongSortKey("晴天", "五月天", "sunny.mp3"),
            SongSortKey("Zombie", "The Cranberries", "zombie.mp3")
        )
        val queries = listOf("z", "zj", "zjl")
        val gate = SearchRequestGate()
        var committed: List<String>? = null
        for (raw in queries) {
            val token = gate.begin()
            val result = library.filter { matches(it, raw) }.map { it.title }
            // 模拟后台回来时的判定：只有最新一次请求可以落地
            if (gate.isCurrent(token)) committed = result
        }
        val direct = library.filter { matches(it, "zjl") }.map { it.title }
        assertEquals(direct, committed)
        // 与输入历史无关：任何一个过期结果都不应覆盖最终结果
        assertFalse(gate.isCurrent(0))
    }
}
