package com.sanwer.smplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表歌词标记的来源判定：同名 .lrc 恒优先，没有外部文件时才用内嵌歌词
 * （且需「读取内嵌歌词」打开）；两者都没有则不显示标记。
 */
class SongLyricsTest {

    @Test
    fun externalLrcAlwaysWins() {
        assertEquals(
            LyricSourceKind.EXTERNAL,
            lyricSourceKind(hasLrc = true, hasEmbedded = false, embeddedEnabled = false)
        )
        // 同时有 .lrc 与内嵌歌词时仍只用 .lrc，不能标「嵌」
        assertEquals(
            LyricSourceKind.EXTERNAL,
            lyricSourceKind(hasLrc = true, hasEmbedded = true, embeddedEnabled = true)
        )
    }

    @Test
    fun embeddedOnlyWhenNoLrcAndEnabled() {
        assertEquals(
            LyricSourceKind.EMBEDDED,
            lyricSourceKind(hasLrc = false, hasEmbedded = true, embeddedEnabled = true)
        )
        assertEquals(
            LyricSourceKind.NONE,
            lyricSourceKind(hasLrc = false, hasEmbedded = true, embeddedEnabled = false)
        )
    }

    @Test
    fun noLyricsShowsNoBadge() {
        assertEquals(
            LyricSourceKind.NONE,
            lyricSourceKind(hasLrc = false, hasEmbedded = false, embeddedEnabled = true)
        )
        assertEquals(
            LyricSourceKind.NONE,
            lyricSourceKind(hasLrc = false, hasEmbedded = false, embeddedEnabled = false)
        )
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
