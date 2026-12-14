package com.sanwer.smplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表「词」标记的判定：
 * 同名 .lrc 恒可用；内嵌歌词只有「读取内嵌歌词」打开时才算可用，
 * 关闭时仅由「嵌」标记说明文件里确有内嵌歌词。
 */
class SongLyricsTest {

    @Test
    fun lrcAlwaysUsable() {
        assertTrue(lyricsUsable(hasLrc = true, hasEmbedded = false, embeddedEnabled = false))
        assertTrue(lyricsUsable(hasLrc = true, hasEmbedded = true, embeddedEnabled = false))
    }

    @Test
    fun embeddedUsableOnlyWhenEnabled() {
        assertTrue(lyricsUsable(hasLrc = false, hasEmbedded = true, embeddedEnabled = true))
        assertFalse(lyricsUsable(hasLrc = false, hasEmbedded = true, embeddedEnabled = false))
    }

    @Test
    fun noLyricsNeverUsable() {
        assertFalse(lyricsUsable(hasLrc = false, hasEmbedded = false, embeddedEnabled = true))
        assertFalse(lyricsUsable(hasLrc = false, hasEmbedded = false, embeddedEnabled = false))
    }

    @Test
    fun lyricOffsetKeyPrefersPathOverId() {
        // 媒体库重建后 id 可能被重新分配：同一 id、不同路径不能共用一条记录
        assertTrue(
            lyricOffsetKey(42, "/music/a.mp3", 1024, "uri:a") !=
                lyricOffsetKey(42, "/music/b.mp3", 2048, "uri:b")
        )
        // 同一路径与大小、id 变化时仍认得出（路径优先）
        assertEquals(
            lyricOffsetKey(1, "/music/a.mp3", 1024, "uri:a"),
            lyricOffsetKey(99, "/music/a.mp3", 1024, "uri:a")
        )
    }

    @Test
    fun lyricOffsetKeyFallsBackToIdWhenNoPath() {
        assertEquals("id:7", lyricOffsetKey(7, "", 0, "content://x/7"))
        assertEquals("uri:content://x/0", lyricOffsetKey(0, "", 0, "content://x/0"))
    }
}
