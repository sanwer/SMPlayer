package com.sanwer.smplayer

import org.junit.Assert.assertEquals
import org.junit.Test

/** 批量重命名的名字生成测试：重点是重复歌手前缀的收敛。 */
class RenameNamingTest {

    private val template = "歌手 - 歌名"

    private fun name(title: String, artist: String, album: String = "", track: Int = 0): String =
        RenameNaming.buildName(
            template = template,
            title = title,
            artist = artist,
            album = album,
            trackNumber = track,
            unknownTitle = "未知歌曲",
            unknownArtist = "未知歌手"
        )

    // ---------------- 重复歌手前缀 ----------------

    @Test
    fun duplicatePrefixRemoved() {
        assertEquals("传奇", RenameNaming.stripArtistPrefix("王菲 - 王菲 - 传奇", "王菲"))
    }

    @Test
    fun missingSpaceAroundDashStillRemoved() {
        assertEquals("传奇", RenameNaming.stripArtistPrefix("王菲 -王菲 -传奇", "王菲"))
        assertEquals("传奇", RenameNaming.stripArtistPrefix("王菲- 王菲-传奇", "王菲"))
        assertEquals("传奇", RenameNaming.stripArtistPrefix("王菲　—　王菲 –传奇", "王菲"))
    }

    @Test
    fun repeatedPrefixesAllRemoved() {
        assertEquals("传奇", RenameNaming.stripArtistPrefix("王菲 - 王菲 -王菲 - 传奇", "王菲"))
    }

    @Test
    fun correctNameStaysConverged() {
        // 已经是正确名字的文件再次批量重命名，结果不应变化
        assertEquals("王菲 - 传奇", name("王菲 - 传奇", "王菲"))
        var current = "王菲 - 传奇"
        repeat(3) { current = name(current, "王菲") }
        assertEquals("王菲 - 传奇", current)
    }

    // ---------------- 不误伤 ----------------

    @Test
    fun hyphenInsideTitleKept() {
        // 歌名自身的连字符两侧没有空白，不能被当成歌手前缀分隔符
        assertEquals("Love-Me", RenameNaming.stripArtistPrefix("Love-Me", "Love"))
        // 看起来像重复前缀，但它是歌名本身，只能原样拼一次
        assertEquals("Love - Love-Me", name("Love-Me", "Love"))
    }

    @Test
    fun titleSameAsArtistKept() {
        assertEquals("王菲", RenameNaming.stripArtistPrefix("王菲", "王菲"))
        assertEquals("王菲 - 王菲", name("王菲", "王菲"))
    }

    @Test
    fun titleWithTrailingHyphenPartKept() {
        // 只剥开头重复的歌手，歌名里后面的连字符段保留
        assertEquals("王菲 - 传奇 - Live", name("王菲 - 传奇 - Live", "王菲"))
    }

    @Test
    fun blankArtistKeepsTitle() {
        assertEquals("传奇", RenameNaming.stripArtistPrefix("传奇", ""))
        assertEquals("传奇", name("传奇", ""))
    }

    @Test
    fun unknownArtistNotStripped() {
        // 「未知歌手」是占位文案，不当作真实歌手参与去重
        assertEquals("未知歌手 - 传奇", name("未知歌手 - 传奇", "未知歌手"))
    }

    @Test
    fun latinArtistMatchesIgnoringCase() {
        assertEquals("Yesterday", RenameNaming.stripArtistPrefix("beatles - BEATLES - Yesterday", "Beatles"))
    }

    // ---------------- 模板其它占位符 ----------------

    @Test
    fun albumAndTrackStillReplaced() {
        val text = RenameNaming.buildName(
            template = "序号 歌手 - 歌名 (专辑)",
            title = "传奇",
            artist = "王菲",
            album = "传奇",
            trackNumber = 3,
            unknownTitle = "未知歌曲",
            unknownArtist = "未知歌手"
        )
        assertEquals("0003 王菲 - 传奇 (传奇)", text)
    }

    @Test
    fun trackNumberPaddedToFourDigits() {
        val text = RenameNaming.buildName(
            template = "序号. 歌名",
            title = "传奇",
            artist = "王菲",
            album = "",
            trackNumber = 12,
            unknownTitle = "未知歌曲",
            unknownArtist = "未知歌手"
        )
        assertEquals("0012. 传奇", text)
        // 超过四位自然增长，不截断
        val longTrack = RenameNaming.buildName(
            template = "序号. 歌名",
            title = "传奇",
            artist = "王菲",
            album = "",
            trackNumber = 12345,
            unknownTitle = "未知歌曲",
            unknownArtist = "未知歌手"
        )
        assertEquals("12345. 传奇", longTrack)
    }

    @Test
    fun emptyPlaceholderSectionsTrimmed() {
        assertEquals("传奇", name("传奇", ""))
        val noAlbum = RenameNaming.buildName(
            template = "歌手 - 歌名 (专辑)",
            title = "传奇",
            artist = "王菲",
            album = "",
            trackNumber = 0,
            unknownTitle = "未知歌曲",
            unknownArtist = "未知歌手"
        )
        assertEquals("王菲 - 传奇", noAlbum)
    }

    @Test
    fun missingFieldsLeaveNoDanglingSeparators() {
        assertEquals(
            "传奇",
            RenameNaming.buildName(
                template = "专辑 - 序号 - 歌名",
                title = "传奇",
                artist = "王菲",
                album = "",
                trackNumber = 0,
                unknownTitle = "未知歌曲",
                unknownArtist = "未知歌手"
            )
        )
        assertEquals(
            "王菲 - 传奇",
            RenameNaming.buildName(
                template = "歌手 - 专辑 - 歌名",
                title = "传奇",
                artist = "王菲",
                album = "",
                trackNumber = 0,
                unknownTitle = "未知歌曲",
                unknownArtist = "未知歌手"
            )
        )
    }

    // ---------------- 文件名净化 ----------------

    @Test
    fun illegalCharactersReplaced() {
        assertEquals("王菲_传奇_", RenameNaming.sanitizeFileName("王菲/传奇\\"))
        assertEquals("a_b_c_d_e_f_g_h_", RenameNaming.sanitizeFileName("a/b:c*d?e\"f<g>h|"))
    }

    @Test
    fun spacesCollapsedAndTrimmed() {
        assertEquals("王菲 - 传奇", RenameNaming.sanitizeFileName("  王菲    -   传奇  "))
        assertEquals("传奇", RenameNaming.sanitizeFileName("传奇... "))
    }

    @Test
    fun longNameTruncated() {
        val long = "长".repeat(RenameNaming.MAX_FILE_NAME_LENGTH + 30)
        assertEquals(
            RenameNaming.MAX_FILE_NAME_LENGTH,
            RenameNaming.sanitizeFileName(long).length
        )
    }

    @Test
    fun blankNameStaysEmpty() {
        assertEquals("", RenameNaming.sanitizeFileName("   "))
        assertEquals("", RenameNaming.sanitizeFileName("..."))
    }
}
