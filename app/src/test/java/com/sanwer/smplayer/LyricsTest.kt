package com.sanwer.smplayer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset

/** 歌词解析、双语原文提取与 offset 标签写入的纯逻辑测试。 */
class LyricsTest {

    // ---------------- 双语歌词只取原文 ----------------

    @Test
    fun primaryTextKeepsPlainLine() {
        assertEquals("夜空中最亮的星", Lyrics.primaryText("夜空中最亮的星"))
    }

    @Test
    fun primaryTextSplitsSpacedSlash() {
        assertEquals("I love you", Lyrics.primaryText("I love you / 我爱你"))
    }

    @Test
    fun primaryTextSplitsBareSlashWhenOneSideIsChinese() {
        assertEquals("我爱你", Lyrics.primaryText("我爱你/ I love you"))
        assertEquals("Hello", Lyrics.primaryText("Hello/你好"))
    }

    @Test
    fun primaryTextKeepsAsciiSlashInsideWord() {
        assertEquals("AC/DC", Lyrics.primaryText("AC/DC"))
        assertEquals("Rock/Pop", Lyrics.primaryText("Rock/Pop"))
    }

    @Test
    fun primaryTextKeepsSlashOnlyLine() {
        assertEquals("/", Lyrics.primaryText("/"))
        assertEquals("/ /", Lyrics.primaryText("/ /"))
        assertEquals("/", Lyrics.primaryText(" / "))
    }

    @Test
    fun primaryTextKeepsTooShortHead() {
        assertEquals("爱/我喜欢你", Lyrics.primaryText("爱/我喜欢你"))
    }

    // ---------------- 解析与 offset 标签 ----------------

    @Test
    fun parseKeepsRawTimeAndReadsOffsetTag() {
        val data = Lyrics.parse("[offset:+500]\n[00:01.00]第一句\n[00:02.50]第二句")
        assertEquals(500L, data.offsetMs)
        assertEquals(2, data.lines.size)
        assertEquals(1_000L, data.lines[0].timeMs)
        assertEquals(2_500L, data.lines[1].timeMs)
    }

    @Test
    fun parseWithoutOffsetReturnsNull() {
        assertNull(Lyrics.parse("[00:01.00]一句").offsetMs)
    }

    @Test
    fun parseKeepsOnlyPrimaryText() {
        val data = Lyrics.parse("[00:01.00]I love you / 我爱你\n[00:02.00]夜空中最亮的星")
        assertEquals("I love you", data.lines[0].text)
        assertEquals("夜空中最亮的星", data.lines[1].text)
    }

    @Test
    fun parseClampsAbsurdOffsetTag() {
        assertEquals(Lyrics.MAX_OFFSET_MS, Lyrics.parse("[offset:999999999]\n[00:01.00]一句").offsetMs)
        assertEquals(-Lyrics.MAX_OFFSET_MS, Lyrics.parse("[offset:-999999999]\n[00:01.00]一句").offsetMs)
    }

    @Test
    fun writeOffsetRefusesBinaryFile() {
        val file = tempFile()
        val binary = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x00, 0x64, 0x10)
        file.writeBytes(binary)
        assertEquals(LyricFileError.NOT_TEXT, Lyrics.writeOffset(file, 500))
        assertArrayEquals(binary, file.readBytes())
    }

    @Test
    fun writeOffsetInsertsAndReplacesWithoutReencoding() {
        val file = tempFile()
        val charset = Charset.forName("GB18030")
        val original = "[ti:测试]\n[00:01.00]第一句\n"
        file.writeBytes(original.toByteArray(charset))

        assertNull(Lyrics.writeOffset(file, 500))
        assertEquals("[offset:+500]\n$original", String(file.readBytes(), charset))

        assertNull(Lyrics.writeOffset(file, -250))
        val replaced = String(file.readBytes(), charset)
        assertEquals("[offset:-250]\n$original", replaced)
        assertEquals(1, Regex("""\[offset:""").findAll(replaced).count())
    }

    @Test
    fun clearOffsetRemovesTagLineAndKeepsOriginalBytes() {
        val file = tempFile()
        val charset = Charset.forName("GB18030")
        val original = "[ar:歌手]\n[00:01.00]第一句\r\n"
        file.writeBytes(original.toByteArray(charset))
        assertNull(Lyrics.writeOffset(file, 1000))
        assertTrue(String(file.readBytes(), charset).contains("[offset:+1000]"))

        assertNull(Lyrics.clearOffset(file))
        assertEquals(original, String(file.readBytes(), charset))
        assertNull(Lyrics.clearOffset(file))
    }

    @Test
    fun writeOffsetKeepsUtf8BomAndChineseText() {
        val file = tempFile()
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val original = "[ti:测试]\n[00:01.00]第一句\n"
        file.writeBytes(bom + original.toByteArray(Charsets.UTF_8))

        assertNull(Lyrics.writeOffset(file, 0))
        val bytes = file.readBytes()
        assertTrue(bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
        assertEquals("[offset:0]\n$original", String(bytes, 3, bytes.size - 3, Charsets.UTF_8))
    }

    @Test
    fun clearOffsetRemovesTagSharingLineWithLyric() {
        val file = tempFile()
        val original = "[00:01.00][offset:+500]第一句\n"
        file.writeBytes(original.toByteArray(Charsets.UTF_8))
        assertNull(Lyrics.clearOffset(file))
        assertEquals("[00:01.00]第一句\n", String(file.readBytes(), Charsets.UTF_8))
    }

    @Test
    fun readOffsetReturnsClampedValueOrNull() {
        val file = tempFile()
        file.writeBytes("[offset:+500]\n[00:01.00]一句\n".toByteArray(Charsets.UTF_8))
        assertEquals(500L, Lyrics.readOffset(file))
        file.writeBytes("[offset:999999]\n".toByteArray(Charsets.UTF_8))
        assertEquals(Lyrics.MAX_OFFSET_MS, Lyrics.readOffset(file))
        file.writeBytes("[00:01.00]一句\n".toByteArray(Charsets.UTF_8))
        assertNull(Lyrics.readOffset(file))
    }

    @Test
    fun writeOffsetSyncFailureKeepsOriginalFile() {
        val file = tempFile()
        val original = "[ti:测试]\n[00:01.00]第一句\n"
        file.writeBytes(original.toByteArray(Charsets.UTF_8))

        FileSync.syncFile = { throw java.io.IOException("simulated fsync failure") }
        try {
            assertEquals(LyricFileError.IO, Lyrics.writeOffset(file, 500))
            assertArrayEquals(
                "落盘失败时歌词文件必须保持原样",
                original.toByteArray(Charsets.UTF_8),
                file.readBytes()
            )
            assertFalse(
                "失败后不能留下临时文件",
                File(file.parentFile, file.name + ".smptmp").exists()
            )
        } finally {
            FileSync.reset()
            file.delete()
        }
    }

    private fun tempFile(): File =
        File.createTempFile("lyrics-test", ".lrc").apply { deleteOnExit() }
}
