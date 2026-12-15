package com.sanwer.smplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun blankNameStaysEmpty() {
        assertEquals("", RenameNaming.sanitizeFileName("   "))
        assertEquals("", RenameNaming.sanitizeFileName("..."))
    }

    // ---------------- 文件名长度：按 UTF-8 字节而不是字数 ----------------

    private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    @Test
    fun pureChineseNameFitsByteLimit() {
        // 120 个汉字约 360 字节，远超文件系统上限；按字节砍后不能出现半个汉字
        val out = RenameNaming.sanitizeName("中".repeat(120), "mp3")
        val budget = RenameNaming.nameByteBudget("mp3")
        assertTrue(out.shortened)
        assertTrue(utf8Length(out.text) <= budget)
        assertFalse(out.text.contains('\uFFFD'))
        assertEquals("中".repeat(budget / 3), out.text)
    }

    @Test
    fun mixedChineseAndLatinCutAtCharBoundary() {
        val raw = "歌".repeat(60) + "L".repeat(40) + "曲".repeat(60)
        val out = RenameNaming.sanitizeName(raw, "flac")
        val budget = RenameNaming.nameByteBudget("flac")
        assertTrue(out.shortened)
        assertTrue(utf8Length(out.text) <= budget)
        // 结果是原名的前缀，且再多一个字就会超出预算：说明没有提前砍也没有砍半个
        assertTrue(raw.startsWith(out.text))
        assertTrue(utf8Length(out.text + "曲") > budget)
    }

    @Test
    fun emojiSurrogatePairNotSplit() {
        // emoji 是代理对（4 字节），截断只能整个保留或整个丢弃
        val out = RenameNaming.sanitizeName("😀".repeat(100), "mp3")
        val budget = RenameNaming.nameByteBudget("mp3")
        assertTrue(out.shortened)
        assertTrue(utf8Length(out.text) <= budget)
        assertEquals(0, out.text.length % 2)
        val chars = out.text.toCharArray()
        var index = 0
        while (index < chars.size) {
            assertTrue(Character.isHighSurrogate(chars[index]))
            assertTrue(Character.isLowSurrogate(chars[index + 1]))
            index += 2
        }
        assertEquals("😀".repeat(budget / 4), out.text)
    }

    @Test
    fun veryLongExtensionLeavesMinimalName() {
        // 扩展名也占字节；长到离谱时仍要留出一个能用的名字，不能生成空串
        val out = RenameNaming.sanitizeName("王菲 - 传奇".repeat(10), "x".repeat(300))
        assertTrue(out.shortened)
        assertTrue(out.text.isNotEmpty())
        assertTrue(utf8Length(out.text) <= RenameNaming.nameByteBudget("x".repeat(300)))
    }

    @Test
    fun exactlyAtByteBudgetKept() {
        val extension = "mp3"
        val budget = RenameNaming.nameByteBudget(extension)
        val exact = "a".repeat(budget)
        val kept = RenameNaming.sanitizeName(exact, extension)
        assertFalse(kept.shortened)
        assertEquals(exact, kept.text)
        // 预算比 255 少掉的正是扩展名、分隔点与重名后缀，所以拼起来仍然安全
        assertTrue(
            utf8Length(kept.text) + 1 + utf8Length(extension) + " (999)".length
                <= RenameNaming.MAX_FILE_NAME_BYTES
        )
    }

    @Test
    fun oneByteOverBudgetShortened() {
        val extension = "mp3"
        val budget = RenameNaming.nameByteBudget(extension)
        val over = RenameNaming.sanitizeName("a".repeat(budget + 1), extension)
        assertTrue(over.shortened)
        assertEquals(budget, utf8Length(over.text))
    }

    @Test
    fun truncatedNameKeepsExtension() {
        val extension = "flac"
        val out = RenameNaming.sanitizeName("长".repeat(200), extension)
        val fileName = "${out.text}.$extension"
        assertTrue(out.shortened)
        assertTrue(fileName.endsWith(".flac"))
        assertTrue(utf8Length(fileName) <= RenameNaming.MAX_FILE_NAME_BYTES)
    }

    @Test
    fun noExtensionUsesFullBudget() {
        val out = RenameNaming.sanitizeName("a".repeat(400))
        assertTrue(out.shortened)
        assertEquals(RenameNaming.nameByteBudget(""), utf8Length(out.text))
    }
}
