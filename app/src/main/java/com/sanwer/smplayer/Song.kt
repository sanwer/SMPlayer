package com.sanwer.smplayer

import android.net.Uri
import java.io.File
import java.util.Locale

/**
 * 列表中的一首歌曲，数据来自 MediaStore，path 用于播放与重命名。
 */
data class Song(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val uri: Uri,
    val path: String = "",
    val trackNumber: Int = 0,
    /** 同目录同名 .lrc 是否存在。 */
    val hasLyrics: Boolean = false,
    /** 文件内是否带内嵌歌词：扫描时探测并落盘，列表只读这个标记，滚动不读文件。 */
    val hasEmbeddedLyrics: Boolean = false
)

/** 列表标记与播放页共用的歌词来源：外部 .lrc 优先，其次内嵌歌词。 */
enum class LyricSourceKind { NONE, EXTERNAL, EMBEDDED }

/**
 * 歌词来源判定（纯逻辑，便于单测）：同名 .lrc 恒优先；
 * 没有外部文件时，只有「读取内嵌歌词」打开才算有内嵌来源。
 * 播放页与列表标记都按它判定，避免标「词」却显示内嵌内容。
 */
fun lyricSourceKind(
    hasLrc: Boolean,
    hasEmbedded: Boolean,
    embeddedEnabled: Boolean
): LyricSourceKind = when {
    hasLrc -> LyricSourceKind.EXTERNAL
    hasEmbedded && embeddedEnabled -> LyricSourceKind.EMBEDDED
    else -> LyricSourceKind.NONE
}

fun Song.lyricSourceKind(embeddedEnabled: Boolean): LyricSourceKind =
    lyricSourceKind(hasLyrics, hasEmbeddedLyrics, embeddedEnabled)

/** 扫描后仍然稳定的唯一标识：优先文件路径，其次 content URI。 */
val Song.stableKey: String
    get() = if (path.isNotEmpty()) path else uri.toString()

/**
 * 单曲歌词偏移的持久化键。
 * 优先「文件路径 + 大小」：MediaStore ID 在同一次安装内通常稳定，但媒体库重建后会重新分配，
 * 只按 ID 记录可能把上一首歌的偏移套到另一首上；路径 + 大小可以避免这种错配。
 * 文件被改名/移动后认不出旧记录（只影响本机记忆，写进 .lrc 的偏移不受影响）。
 */
fun lyricOffsetKey(id: Long, path: String, size: Long, uri: String): String = when {
    path.isNotEmpty() -> "path:$path|$size"
    id > 0L -> "id:$id"
    else -> "uri:$uri"
}

val Song.lyricOffsetKey: String
    get() {
        val size = if (path.isNotEmpty()) {
            runCatching { File(path).length() }.getOrDefault(0L)
        } else {
            0L
        }
        return lyricOffsetKey(id, path, size, uri.toString())
    }

fun formatTime(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = totalSeconds % 3600 / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
