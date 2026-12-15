package com.sanwer.smplayer

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import java.util.Locale
import kotlin.math.abs

/** 主题：跟随系统 / 浅色 / 深色。 */
enum class ThemeMode(val labelRes: Int, val nightMode: Int) {
    SYSTEM(R.string.theme_follow_system, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT(R.string.theme_light, AppCompatDelegate.MODE_NIGHT_NO),
    DARK(R.string.theme_dark, AppCompatDelegate.MODE_NIGHT_YES);
}

/** 强调色预设：每个预设对应一份 ThemeOverlay，Activity 在 setContentView 前叠加。 */
enum class AccentMode(val labelRes: Int, val overlayRes: Int) {
    PURPLE(R.string.accent_purple, R.style.ThemeOverlay_SMPlayer_AccentPurple),
    BLUE(R.string.accent_blue, R.style.ThemeOverlay_SMPlayer_AccentBlue),
    GREEN(R.string.accent_green, R.style.ThemeOverlay_SMPlayer_AccentGreen),
    ORANGE(R.string.accent_orange, R.style.ThemeOverlay_SMPlayer_AccentOrange);
}

/** 歌词配色：跟随强调色，或只用文本色（单色）。 */
enum class LyricPalette(val labelRes: Int) {
    ACCENT(R.string.lyric_palette_accent),
    PLAIN(R.string.lyric_palette_plain)
}

/** 睡眠定时到点行为：只暂停播放，或暂停并退出界面。 */
enum class SleepAction(val labelRes: Int) {
    PAUSE(R.string.sleep_action_pause),
    PAUSE_EXIT(R.string.sleep_action_pause_exit)
}

/** 最近一次单曲歌词偏移的落盘位置：写进 .lrc、仅存本机，或恢复默认。 */
enum class LyricOffsetNote { FILE, LOCAL, RESET }

/** 歌词偏移的展示文案：正值为提前，负值为延后，0 为不偏移。 */
fun lyricOffsetLabel(context: Context, offsetMs: Long): String {
    if (offsetMs == 0L) return context.getString(R.string.lyric_offset_none)
    val seconds = String.format(Locale.US, "%.2f", abs(offsetMs) / 1000.0)
    return if (offsetMs > 0) {
        context.getString(R.string.lyric_offset_early, seconds)
    } else {
        context.getString(R.string.lyric_offset_late, seconds)
    }
}

/**
 * 启动播放模式：恢复上次使用，或每次启动固定为某一种顺序 / 循环组合。
 * shuffle / repeat 为 null 表示"沿用上次保存的模式"。
 */
enum class StartupPlayMode(
    val labelRes: Int,
    val shuffle: ShuffleMode?,
    val repeat: RepeatMode?
) {
    LAST(R.string.startup_mode_last, null, null),
    LIST_LOOP(R.string.startup_mode_list_loop, ShuffleMode.NORMAL, RepeatMode.LIST_LOOP),
    REPEAT_ONE(R.string.startup_mode_repeat_one, ShuffleMode.NORMAL, RepeatMode.REPEAT_ONE),
    SHUFFLE(R.string.startup_mode_shuffle, ShuffleMode.SHUFFLE, RepeatMode.LIST_LOOP)
}

/**
 * 主题里的强调色与派生色：XML 里统一用 ?attr/colorPrimary，
 * 代码里取同一个颜色，避免强调色切换后两处不一致。
 */
object ThemeColors {

    /** 当前主题的强调色（已按强调色预设与深浅色模式解析）。 */
    fun accent(context: Context): Int = MaterialColors.getColor(
        context,
        com.google.android.material.R.attr.colorPrimary,
        ContextCompat.getColor(context, R.color.accent)
    )

    /** 强调色的淡化版本：歌词按钮关闭态、列表「词」标记等次要元素。 */
    fun soft(context: Context): Int =
        ColorUtils.setAlphaComponent(accent(context), 0x66)

    /** 强调色的极淡版本：搜索框与封面占位块的底色。 */
    fun surface(context: Context): Int =
        ColorUtils.setAlphaComponent(accent(context), 0x1F)

    /** 常规文字色：只有低透明度底色与按压缩放用到，无需再包一层资源色。 */
    fun onSurface(context: Context): Int = MaterialColors.getColor(
        context,
        com.google.android.material.R.attr.colorOnSurface,
        ContextCompat.getColor(context, R.color.song_title)
    )

    /**
     * 列表行状态底色：强调色低透明度铺满整行，弱到不压文字对比度。
     * 播放中与单项选中叠加时取中间一档，多选预留色见 [rowMultiSelected]。
     */
    fun rowFill(context: Context, playing: Boolean, selected: Boolean): Int = when {
        playing && selected -> ColorUtils.setAlphaComponent(accent(context), 0x29)
        playing -> ColorUtils.setAlphaComponent(accent(context), 0x1A)
        selected -> ColorUtils.setAlphaComponent(onSurface(context), 0x14)
        else -> Color.TRANSPARENT
    }

    /**
     * 多选行底色（多选尚未接入，先定色）：强调色约 18%，与播放中叠加时约 24%。
     * 接入时由行状态统一按「播放中 + 多选 > 仅多选」加深，不再改已定档位。
     */
    fun rowMultiSelected(context: Context): Int =
        ColorUtils.setAlphaComponent(accent(context), 0x2E)
}

/**
 * 应用偏好的唯一入口：主界面、设置页与播放服务共用同一份 SharedPreferences，
 * 保证同一项配置只有一份持久化状态。
 */
object AppSettings {

    private const val PREFS_NAME = "music_player"
    private const val KEY_SORT_MODE = "sort_mode"
    private const val KEY_SORT_DESCENDING = "sort_descending"
    private const val KEY_AUTO_PLAY = "auto_play"
    private const val KEY_REMEMBER_POSITION = "remember_position"
    private const val KEY_HIDDEN_SONGS = "hidden_songs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_SCAN_VOLUME = "filter_volume"
    private const val KEY_SCAN_RELATIVE = "filter_relative_path"
    private const val KEY_SCAN_LABEL = "filter_label"
    private const val KEY_MIN_DURATION = "min_duration_seconds"
    private const val KEY_SHUFFLE = "shuffle_mode"
    private const val KEY_REPEAT = "repeat_mode"
    private const val KEY_LYRICS_ENABLED = "lyrics_enabled"
    private const val KEY_RENAME_TEMPLATE = "rename_template"
    private const val KEY_MEDIA_DIR_TREE = "media_dir_tree_uri"
    private const val KEY_PLAYBACK_LOG = "playback_log"
    private const val KEY_SLEEP_MINUTES = "sleep_minutes"
    private const val KEY_SLEEP_ACTION = "sleep_action"
    private const val KEY_SLEEP_FINISH_TRACK = "sleep_finish_track"
    private const val KEY_PERMISSION_INTRO = "permission_intro_shown"
    private const val KEY_PRIVACY_ACCEPTED = "privacy_accepted"
    private const val KEY_PRIVACY_VERSION = "privacy_accepted_version"
    private const val KEY_NOTIFICATION_PROMPT_TIME = "notification_prompt_time"
    private const val KEY_ACCENT = "accent_mode"
    private const val KEY_LYRIC_TEXT_SIZE = "lyric_text_size_sp"
    private const val KEY_LYRIC_OFFSET = "lyric_offset_ms"
    private const val KEY_SONG_LYRIC_OFFSET = "song_lyric_offset"
    private const val KEY_LYRIC_OFFSET_NOTE = "lyric_offset_note"
    private const val KEY_LYRIC_KARAOKE = "lyric_karaoke"
    private const val KEY_LYRIC_EMBEDDED = "lyric_embedded"
    private const val KEY_LYRIC_PALETTE = "lyric_palette"
    /** 播放服务监听该项变化，开关一改就立即刷新或还原媒体卡片。 */
    const val KEY_LYRIC_NOTIFICATION = "lyric_notification"
    private const val KEY_STARTUP_MODE = "startup_play_mode"
    private const val KEY_AUTO_SKIP_ERRORS = "auto_skip_errors"
    private const val KEY_PAUSE_ON_NOISY = "pause_on_noisy"
    private const val KEY_RESUME_ON_FOCUS = "resume_on_focus_gain"

    /** 歌词默认字号（sp），与历史版本一致。 */
    const val DEFAULT_LYRIC_TEXT_SIZE_SP = 18f

    /** 默认最小时长：30 秒，用于过滤铃声、录音与提示音。 */
    const val DEFAULT_MIN_DURATION_SECONDS = 30

    /**
     * 隐私政策版本：正文有实质变化时递增。
     * 已同意旧版本的用户会因版本不足而再次看到首启隐私弹窗。
     */
    const val PRIVACY_POLICY_VERSION = 1

    /**
     * 单曲歌词偏移的上限（毫秒），防止长按调整越走越远。
     * 与 [Lyrics.MAX_OFFSET_MS] 一致：外部 .lrc 的 offset 可能本来就有几十秒，
     * 这里若用更小的值，第一次调整会把已有偏移直接截断，歌词会大幅跳一下。
     */
    const val MAX_SONG_LYRIC_OFFSET_MS = Lyrics.MAX_OFFSET_MS

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 列表排序方式；默认按标题（与原有行为一致）。 */
    fun sortMode(context: Context): SortMode {
        val name = prefs(context).getString(KEY_SORT_MODE, null) ?: return SortMode.TITLE
        return runCatching { SortMode.valueOf(name) }.getOrDefault(SortMode.TITLE)
    }

    fun setSortMode(context: Context, mode: SortMode) {
        prefs(context).edit().putString(KEY_SORT_MODE, mode.name).apply()
    }

    /** 排序方向：默认升序，与原有行为一致。 */
    fun sortDescending(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SORT_DESCENDING, false)

    fun setSortDescending(context: Context, descending: Boolean) {
        prefs(context).edit().putBoolean(KEY_SORT_DESCENDING, descending).apply()
    }

    /** 打开应用后是否自动播放；默认关闭，避免一打开就出声。 */
    fun autoPlay(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_PLAY, false)

    fun setAutoPlay(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_PLAY, enabled).apply()
    }

    /** 是否记住上次播放位置；默认记住，便于续播。 */
    fun rememberPosition(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REMEMBER_POSITION, true)

    fun setRememberPosition(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REMEMBER_POSITION, enabled).apply()
    }

    /** 被"从列表移除"的歌曲（稳定 key），重启后仍然保持隐藏。 */
    fun hiddenSongs(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_HIDDEN_SONGS, null)?.toHashSet() ?: HashSet()

    fun setHiddenSongs(context: Context, keys: Set<String>) {
        prefs(context).edit().putStringSet(KEY_HIDDEN_SONGS, HashSet(keys)).apply()
    }

    /** 主题模式；默认跟随系统。 */
    fun themeMode(context: Context): ThemeMode {
        val name = prefs(context).getString(KEY_THEME_MODE, null) ?: return ThemeMode.SYSTEM
        return runCatching { ThemeMode.valueOf(name) }.getOrDefault(ThemeMode.SYSTEM)
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    /** 把已保存的主题应用到全局（Application 启动时调用一次）。 */
    fun applyTheme(context: Context) {
        AppCompatDelegate.setDefaultNightMode(themeMode(context).nightMode)
    }

    // ---------------- 扫描范围 ----------------

    /** 扫描范围：null 表示全盘。读写只经过 AppSettings，弹窗只负责编辑。 */
    fun scanFilter(context: Context): ScanFilter? {
        val volume = prefs(context).getString(KEY_SCAN_VOLUME, null) ?: return null
        return ScanFilter(
            volume = volume,
            relativePath = prefs(context).getString(KEY_SCAN_RELATIVE, "").orEmpty(),
            label = prefs(context).getString(KEY_SCAN_LABEL, "").orEmpty()
        )
    }

    fun setScanFilter(context: Context, filter: ScanFilter?) {
        val editor = prefs(context).edit()
        if (filter == null) {
            editor.remove(KEY_SCAN_VOLUME)
                .remove(KEY_SCAN_RELATIVE)
                .remove(KEY_SCAN_LABEL)
        } else {
            editor.putString(KEY_SCAN_VOLUME, filter.volume)
                .putString(KEY_SCAN_RELATIVE, filter.relativePath)
                .putString(KEY_SCAN_LABEL, filter.label)
        }
        editor.apply()
    }

    // ---------------- 扫描过滤 ----------------

    /**
     * 用户授权的「媒体目录」树 URI（SAF）。
     * Android 11 起无法再用文件路径读取共享目录里的非媒体文件，
     * 同名 .lrc 歌词改为在这个已授权目录里查找与读写。
     */
    fun mediaDirTree(context: Context): Uri? =
        prefs(context).getString(KEY_MEDIA_DIR_TREE, null)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun setMediaDirTree(context: Context, uri: Uri?) {
        prefs(context).edit().apply {
            if (uri == null) remove(KEY_MEDIA_DIR_TREE) else putString(KEY_MEDIA_DIR_TREE, uri.toString())
        }.apply()
    }

    fun minDurationSeconds(context: Context): Int =
        prefs(context).getInt(KEY_MIN_DURATION, DEFAULT_MIN_DURATION_SECONDS)

    fun minDurationMs(context: Context): Long = minDurationSeconds(context) * 1000L

    fun setMinDurationSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_MIN_DURATION, seconds.coerceAtLeast(0)).apply()
    }

    // ---------------- 播放 ----------------

    fun shuffleMode(context: Context): ShuffleMode {
        val name = prefs(context).getString(KEY_SHUFFLE, null) ?: return ShuffleMode.NORMAL
        return runCatching { ShuffleMode.valueOf(name) }.getOrDefault(ShuffleMode.NORMAL)
    }

    fun setShuffleMode(context: Context, mode: ShuffleMode) {
        prefs(context).edit().putString(KEY_SHUFFLE, mode.name).apply()
    }

    fun repeatMode(context: Context): RepeatMode {
        val name = prefs(context).getString(KEY_REPEAT, null) ?: return RepeatMode.LIST_LOOP
        return runCatching { RepeatMode.valueOf(name) }.getOrDefault(RepeatMode.LIST_LOOP)
    }

    fun setRepeatMode(context: Context, mode: RepeatMode) {
        prefs(context).edit().putString(KEY_REPEAT, mode.name).apply()
    }

    /** 启动播放模式；默认沿用上次使用的顺序与循环。 */
    fun startupPlayMode(context: Context): StartupPlayMode {
        val name = prefs(context).getString(KEY_STARTUP_MODE, null) ?: return StartupPlayMode.LAST
        return runCatching { StartupPlayMode.valueOf(name) }.getOrDefault(StartupPlayMode.LAST)
    }

    fun setStartupPlayMode(context: Context, mode: StartupPlayMode) {
        prefs(context).edit().putString(KEY_STARTUP_MODE, mode.name).apply()
    }

    /** 播放出错是否自动跳下一首；关闭时出错即停止并提示原因。 */
    fun autoSkipErrors(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SKIP_ERRORS, true)

    fun setAutoSkipErrors(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SKIP_ERRORS, enabled).apply()
    }

    /** 拔出耳机 / 断开蓝牙时是否暂停。 */
    fun pauseOnNoisy(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSE_ON_NOISY, true)

    fun setPauseOnNoisy(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAUSE_ON_NOISY, enabled).apply()
    }

    /** 音频焦点被短暂打断后是否自动续播。 */
    fun resumeOnFocusGain(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RESUME_ON_FOCUS, true)

    fun setResumeOnFocusGain(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESUME_ON_FOCUS, enabled).apply()
    }

    fun lyricsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LYRICS_ENABLED, false)

    fun setLyricsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LYRICS_ENABLED, enabled).apply()
    }

    // ---------------- 歌词显示 ----------------

    /** 歌词字号（sp），默认 18。 */
    fun lyricTextSizeSp(context: Context): Float =
        prefs(context).getFloat(KEY_LYRIC_TEXT_SIZE, DEFAULT_LYRIC_TEXT_SIZE_SP)

    fun setLyricTextSizeSp(context: Context, sizeSp: Float) {
        prefs(context).edit().putFloat(KEY_LYRIC_TEXT_SIZE, sizeSp.coerceIn(12f, 32f)).apply()
    }

    /** 全局歌词偏移（毫秒）：正值让歌词提前出现，负值延后。 */
    fun lyricOffsetMs(context: Context): Long =
        prefs(context).getLong(KEY_LYRIC_OFFSET, 0L)

    fun setLyricOffsetMs(context: Context, offsetMs: Long) {
        prefs(context).edit().putLong(KEY_LYRIC_OFFSET, offsetMs.coerceIn(-3_000L, 3_000L)).apply()
    }

    /**
     * 按歌曲稳定标识单独记住的歌词偏移；没有记录返回 null（与“记录为 0”区分）。
     * 只有 .lrc 不可写时才落到这里，写进歌词文件后不再重复保存。
     */
    fun songLyricOffset(context: Context, songKey: String): Long? {
        val prefs = prefs(context)
        val key = "$KEY_SONG_LYRIC_OFFSET:$songKey"
        if (!prefs.contains(key)) return null
        return prefs.getLong(key, 0L)
    }

    fun setSongLyricOffset(context: Context, songKey: String, offsetMs: Long) {
        prefs(context).edit()
            .putLong(
                "$KEY_SONG_LYRIC_OFFSET:$songKey",
                offsetMs.coerceIn(-MAX_SONG_LYRIC_OFFSET_MS, MAX_SONG_LYRIC_OFFSET_MS)
            )
            .apply()
    }

    fun clearSongLyricOffset(context: Context, songKey: String) {
        prefs(context).edit().remove("$KEY_SONG_LYRIC_OFFSET:$songKey").apply()
    }

    /** 最近一次单曲偏移的落盘位置，设置页据此说明「写入歌词文件」还是「仅本机」。 */
    fun lyricOffsetNote(context: Context): LyricOffsetNote? {
        val name = prefs(context).getString(KEY_LYRIC_OFFSET_NOTE, null) ?: return null
        return runCatching { LyricOffsetNote.valueOf(name) }.getOrNull()
    }

    fun setLyricOffsetNote(context: Context, note: LyricOffsetNote) {
        prefs(context).edit().putString(KEY_LYRIC_OFFSET_NOTE, note.name).apply()
    }

    /** 是否按演唱进度逐字染色当前句。 */
    fun lyricKaraoke(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LYRIC_KARAOKE, true)

    fun setLyricKaraoke(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LYRIC_KARAOKE, enabled).apply()
    }

    /** 是否在没有 .lrc 时读取音频内嵌歌词。 */
    fun lyricEmbedded(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LYRIC_EMBEDDED, true)

    fun setLyricEmbedded(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LYRIC_EMBEDDED, enabled).apply()
    }

    fun lyricPalette(context: Context): LyricPalette {
        val name = prefs(context).getString(KEY_LYRIC_PALETTE, null) ?: return LyricPalette.ACCENT
        return runCatching { LyricPalette.valueOf(name) }.getOrDefault(LyricPalette.ACCENT)
    }

    fun setLyricPalette(context: Context, palette: LyricPalette) {
        prefs(context).edit().putString(KEY_LYRIC_PALETTE, palette.name).apply()
    }

    /** 通知栏与锁屏媒体卡片的主标题是否跟随歌词；默认关闭。 */
    fun lyricNotification(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LYRIC_NOTIFICATION, false)

    fun setLyricNotification(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LYRIC_NOTIFICATION, enabled).apply()
    }

    // ---------------- 外观 ----------------

    /** 强调色预设，默认紫色（与历史版本一致）。 */
    fun accentMode(context: Context): AccentMode {
        val name = prefs(context).getString(KEY_ACCENT, null) ?: return AccentMode.PURPLE
        return runCatching { AccentMode.valueOf(name) }.getOrDefault(AccentMode.PURPLE)
    }

    fun setAccentMode(context: Context, mode: AccentMode) {
        prefs(context).edit().putString(KEY_ACCENT, mode.name).apply()
    }

    /** 播放日志开关：排查解码问题时把关键事件写入 logcat。 */
    fun playbackLog(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PLAYBACK_LOG, false)

    fun setPlaybackLog(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PLAYBACK_LOG, enabled).apply()
    }

    // ---------------- 其它 ----------------

    fun renameTemplate(context: Context): String =
        prefs(context).getString(KEY_RENAME_TEMPLATE, null).orEmpty()

    fun setRenameTemplate(context: Context, template: String) {
        prefs(context).edit().putString(KEY_RENAME_TEMPLATE, template).apply()
    }

    /** 上次使用的睡眠时长（分钟），0 表示没有记录。 */
    fun sleepMinutes(context: Context): Int = prefs(context).getInt(KEY_SLEEP_MINUTES, 0)

    fun setSleepMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_SLEEP_MINUTES, minutes.coerceAtLeast(0)).apply()
    }

    /** 睡眠到点行为；默认「暂停并退出界面」，与历史行为一致。 */
    fun sleepAction(context: Context): SleepAction {
        val name = prefs(context).getString(KEY_SLEEP_ACTION, null) ?: return SleepAction.PAUSE_EXIT
        return runCatching { SleepAction.valueOf(name) }.getOrDefault(SleepAction.PAUSE_EXIT)
    }

    fun setSleepAction(context: Context, action: SleepAction) {
        prefs(context).edit().putString(KEY_SLEEP_ACTION, action.name).apply()
    }

    /** 到点后是否等当前曲目播完再执行；默认关闭，即到点立即执行。 */
    fun sleepFinishTrack(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SLEEP_FINISH_TRACK, false)

    fun setSleepFinishTrack(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SLEEP_FINISH_TRACK, enabled).apply()
    }

    /** 首次使用是否已经看过权限用途说明，只弹一次。 */
    fun permissionIntroShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PERMISSION_INTRO, false)

    fun setPermissionIntroShown(context: Context, shown: Boolean) {
        prefs(context).edit().putBoolean(KEY_PERMISSION_INTRO, shown).apply()
    }

    // ---------------- 隐私同意 ----------------

    /** 是否已同意当前版本的隐私政策；版本提高后旧同意不再算数。 */
    fun privacyAccepted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PRIVACY_ACCEPTED, false) &&
            prefs(context).getInt(KEY_PRIVACY_VERSION, 0) >= PRIVACY_POLICY_VERSION

    /** 记录同意结果与政策版本，之后启动不再重复弹窗。 */
    fun setPrivacyAccepted(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_PRIVACY_ACCEPTED, true)
            .putInt(KEY_PRIVACY_VERSION, PRIVACY_POLICY_VERSION)
            .apply()
    }

    /** 撤回同意：清除同意结果与版本，下次启动会重新弹窗。 */
    fun clearPrivacyAccepted(context: Context) {
        prefs(context).edit()
            .remove(KEY_PRIVACY_ACCEPTED)
            .remove(KEY_PRIVACY_VERSION)
            .apply()
    }

    // ---------------- 通知权限提示 ----------------

    /** 通知权限提示的最小间隔：48 小时内只提示一次。 */
    const val NOTIFICATION_PROMPT_INTERVAL_MS = 48L * 60 * 60 * 1000

    /** 距上次提示已超过 48 小时（或从未提示过）时才允许再次提示。 */
    fun notificationPromptAllowed(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val last = prefs(context).getLong(KEY_NOTIFICATION_PROMPT_TIME, 0L)
        return last <= 0L || now - last >= NOTIFICATION_PROMPT_INTERVAL_MS
    }

    /** 记录本次提示时间，48 小时内不再重复。 */
    fun markNotificationPrompt(context: Context, now: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_NOTIFICATION_PROMPT_TIME, now).apply()
    }
}
