package com.sanwer.smplayer

import java.util.Locale

/**
 * 搜索查询的规范化结果：小写正文，以及「纯字母（可含空格）」查询才有的拼音首字母串。
 *
 * 大小写统一按 [Locale.ROOT] 处理：默认区域是土耳其语时，`"I".lowercase()` 会变成 `ı`，
 * 会让含大写 I 的歌名搜不到。
 */
internal class SongSearchQuery private constructor(
    val lower: String,
    val initials: String
) {
    companion object {
        /** 空白查询返回 null，表示不过滤。 */
        fun of(raw: String): SongSearchQuery? {
            if (raw.isBlank()) return null
            val lower = raw.lowercase(Locale.ROOT)
            // 纯字母（可含空格）的查询额外按拼音首字母匹配：wxhn → 我喜欢你
            val initials = if (lower.all { it in 'a'..'z' || it == ' ' }) {
                lower.filter { it in 'a'..'z' }
            } else {
                ""
            }
            return SongSearchQuery(lower, initials)
        }
    }
}

/**
 * 搜索请求序号闸门：后台算完的结果回来时，只有「最新一次」请求可以落地，
 * 早期请求（输入更快时）算完直接丢弃。
 */
internal class SearchRequestGate {
    private var latest = 0

    /** 开始一次新请求，返回它的序号。 */
    fun begin(): Int = ++latest

    /** 该序号的请求是否仍是最新的。 */
    fun isCurrent(token: Int): Boolean = token == latest

    /** 作废所有进行中的请求（列表被整体替换时用）。 */
    fun invalidate() {
        latest++
    }
}

/**
 * 搜索匹配的纯逻辑（不依赖 Android，便于单测）：标题 / 作者 / 专辑 / 文件名包含查询串，
 * 或用拼音首字母开头匹配。
 */
internal object SongSearch {

    fun matches(
        title: String,
        artist: String,
        album: String,
        fileName: String,
        query: SongSearchQuery,
        initialsOf: (String) -> String
    ): Boolean {
        val lower = query.lower
        if (title.lowercase(Locale.ROOT).contains(lower) ||
            artist.lowercase(Locale.ROOT).contains(lower) ||
            album.lowercase(Locale.ROOT).contains(lower) ||
            fileName.lowercase(Locale.ROOT).contains(lower)
        ) {
            return true
        }
        val initials = query.initials
        if (initials.isEmpty()) return false
        return initialsOf(title).startsWith(initials) ||
            initialsOf(artist).startsWith(initials) ||
            initialsOf(album).startsWith(initials)
    }
}
