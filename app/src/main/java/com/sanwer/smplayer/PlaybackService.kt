package com.sanwer.smplayer

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import org.json.JSONArray
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** 顺序播放 / 随机播放。 */
enum class ShuffleMode(val labelRes: Int, val iconRes: Int) {
    NORMAL(R.string.mode_normal, R.drawable.ic_play_sequence),
    SHUFFLE(R.string.mode_shuffle, R.drawable.ic_shuffle);

    fun next(): ShuffleMode = values()[(ordinal + 1) % values().size]
}

/** 列表循环 / 单曲循环。 */
enum class RepeatMode(val labelRes: Int, val iconRes: Int) {
    LIST_LOOP(R.string.mode_list_loop, R.drawable.ic_repeat),
    REPEAT_ONE(R.string.mode_repeat_one, R.drawable.ic_repeat_one);

    fun next(): RepeatMode = values()[(ordinal + 1) % values().size]
}

/**
 * 基于 libVLC 的播放服务。
 *
 * 使用 libVLC 而非 Media3 的原因：原生支持 FLAC / ALAC / APE / WavPack / TTA / DSD 等
 * 常见无损格式，避免出现"能扫描到却播不了"的情况。
 *
 * 音频焦点、耳机拔出暂停、锁屏/通知栏/蓝牙控制、后台播放都在这里统一处理。
 */
class PlaybackService : Service() {

    interface Listener {
        fun onPlaybackStateChanged()
        fun onPlaybackError(message: String)
    }

    inner class LocalBinder : Binder() {
        val service: PlaybackService get() = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val statePrefs by lazy { getSharedPreferences(STATE_PREFS, MODE_PRIVATE) }

    private var libVlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var mediaSession: MediaSessionCompat? = null
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager

    private val queue = ArrayList<Song>()
    private var currentIndex = -1
    private var shuffleMode = ShuffleMode.NORMAL
    private var repeatMode = RepeatMode.LIST_LOOP
    private var hasMedia = false
    private var foregroundStarted = false
    /** 本轮播放是否已就前台启动失败提示过界面，避免连续调用重复暂停。 */
    private var foregroundFailureReported = false
    /** 通知权限缺失的提示只发一次，避免每次进前台都弹。 */
    private var notificationBlockedWarned = false
    private var released = false
    private var pendingSeekMs = 0L
    private var resumeOnFocusGain = false
    private var ducked = false
    /** duck 前的用户原音量，恢复时还原；-1 表示当前没有 duck。 */
    private var volumeBeforeDuck = -1
    private var hasAudioFocus = false
    /** 连续播放失败次数，成功出声后清零；超过上限停止播放。 */
    private var consecutiveErrors = 0
    /** 上次把播放进度写盘的时刻，用于限制写盘频率。 */
    private var lastPersistElapsed = 0L
    /** 正在清除上次播放：此期间与销毁时都不再把状态写回磁盘。 */
    private var clearingSavedState = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    /**
     * 完整播放轨迹链（浏览器前进/后退模型）。
     * 所有"走过"的歌曲 index 顺序存这里，不区分是回退还是前进。
     * 末尾 = 最近走到的，链头 = 最早走到的。
     */
    private val track = ArrayList<Int>()
    /** 当前歌曲在 track 中的下标；-1 表示未进入链。 */
    private var trackPos = -1

    /** 睡眠模式结束的墙上时间（毫秒）；0 表示未启用。 */
    private var sleepEndWall = 0L
    /** 睡眠定时已到点，等当前曲目播完之后再执行到点行为。 */
    private var sleepPendingStop = false
    private val sleepRunnable = Runnable { finishSleepTimer() }

    /** 当前歌曲歌词由服务统一加载，供界面、媒体会话与通知共用。 */
    private var lyricLines: List<LyricLine> = emptyList()
    /** 当前歌曲实际生效的歌词偏移（正值为提前），由本机记录 / .lrc 标签 / 全局设置依次决定。 */
    private var currentLyricOffsetMs = 0L
    private var lyricRequestId = 0L
    /** 后台线程：歌词与封面读取串行执行，销毁时关停，避免每次切歌都新建线程。 */
    private val bgExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PlaybackIO").apply { isDaemon = true }
    }
    /** 上一次写入媒体会话的曲目与时长，避免每秒重复 setMetadata。 */
    private var lastMetadataSongKey: String? = null
    private var lastMetadataDuration = -1L
    /** 上一次写入媒体会话的主标题：歌词换行时它才会变，用来判断是否需要重写元数据。 */
    private var lastMetadataTitle: String? = null
    /** 上一次因歌词换行写元数据的时刻，用于限制最短写入间隔。 */
    private var lastLyricWriteElapsed = 0L
    /** 内嵌封面：曲目变化时异步读取，读完刷新媒体会话与通知。 */
    private var artworkKey: String? = null
    private var artworkBitmap: Bitmap? = null
    /** 上一次写进媒体会话的封面引用：只有它变化时才需要重新写入位图。 */
    private var lastMetadataArtwork: Bitmap? = null
    /** 上一次写进媒体会话的元数据：歌词换行时在它上面只改文本键。 */
    private var lastMetadata: MediaMetadataCompat? = null
    /** 通知已展示的进度百分比（0..100）；-1 表示当前没有进度条。 */
    private var lastNotifiedProgress = -1

    /** 待恢复的上次播放状态；首次拿到非空队列时恢复，保持暂停。 */
    private var stateRestored = false
    private var pendingRestoreKey: String? = null
    private var pendingRestorePosition = 0L
    private var restoredPositionMs = 0L

    var listener: Listener? = null

    // ---------------- 对外状态 ----------------

    val songs: List<Song> get() = queue
    val currentSong: Song? get() = queue.getOrNull(currentIndex)
    val isPlaying: Boolean get() = player?.isPlaying == true
    val shuffle: ShuffleMode get() = shuffleMode
    val repeat: RepeatMode get() = repeatMode
    val positionMs: Long
        get() = if (hasMedia) {
            player?.time?.coerceAtLeast(0L) ?: 0L
        } else {
            restoredPositionMs
        }

    /** 当前歌曲是否已有可用歌词（界面据此提示“没有歌词”）。 */
    val lyricsAvailable: Boolean get() = lyricLines.isNotEmpty()

    /** 当前歌曲实际生效的歌词偏移，供长按调整对话框显示当前值。 */
    val lyricOffsetMs: Long get() = currentLyricOffsetMs

    /** 当前播放位置对应的歌词下标；无歌词或尚未到第一句时为 -1。 */
    private fun lyricIndexAt(positionMs: Long): Int = Lyrics.indexAt(lyricLines, positionMs)

    /** 歌词视图所需的一帧：整段歌词、当前句与起止时间；无歌词或尚未到第一句时为 null。 */
    val lyricFrame: LyricFrame?
        get() {
            val index = lyricIndexAt(positionMs)
            if (index < 0 || index >= lyricLines.size) return null
            val line = lyricLines[index]
            val next = lyricLines.getOrNull(index + 1)
            val endMs = if (next != null) {
                next.timeMs
            } else {
                // 最后一句没有下一句：按前文平均句长收尾，避免整句拖到曲末才染完
                val tail = line.timeMs + averageLineGapMs()
                if (durationMs > 0L) minOf(tail, durationMs) else tail
            }
            return LyricFrame(lyricLines, index, line.timeMs, endMs)
        }

    /** 相邻两句的平均间隔，用于估算最后一句的演唱时长。 */
    private fun averageLineGapMs(): Long {
        if (lyricLines.size < 2) return 5_000L
        var total = 0L
        for (i in 1 until lyricLines.size) {
            total += lyricLines[i].timeMs - lyricLines[i - 1].timeMs
        }
        return (total / (lyricLines.size - 1)).coerceIn(1_000L, 15_000L)
    }

    /**
     * 媒体卡片主标题要用的歌词行：只在开关打开、正在播放且已到第一句之后才返回，
     * 其余情况一律返回 null，由调用方回退到歌名，避免露出空标题。
     */
    private fun activeLyricText(): String? {
        if (!isPlaying || lyricLines.isEmpty()) return null
        if (!AppSettings.lyricNotification(this)) return null
        val index = lyricIndexAt(positionMs)
        if (index !in lyricLines.indices) return null
        // 解析阶段已统一只保留原文（双语行去掉译文），这里直接用
        return lyricLines[index].text.ifEmpty { null }
    }

    /** 主标题：有歌词行时用歌词，否则用歌名。 */
    private fun displayTitle(song: Song): String = activeLyricText() ?: song.title

    /** 副标题：显示歌词时用「歌名 — 歌手」，否则沿用原来的歌手。 */
    private fun displaySubtitle(song: Song): String {
        if (activeLyricText() == null) return song.artist
        if (song.artist.isBlank()) return song.title
        return getString(R.string.notification_lyric_subtitle, song.title, song.artist)
    }

    val durationMs: Long
        get() {
            val length = player?.length ?: 0L
            if (length > 0L) return length
            return currentSong?.durationMs?.coerceAtLeast(0L) ?: 0L
        }

    /**
     * 下一首预览。只在播放状态变化时计算一次并缓存，
     * 避免每次界面刷新都重新随机，导致"下一首"文字来回闪烁。
     */
    private var nextPreviewIndex = -1
    private var previewValid = false
    private var previewAnchorPos = -1
    private var previewAnchorIndex = -1
    val nextSong: Song? get() = queue.getOrNull(nextPreviewIndex)

    /**
     * 重算下一首预览：轨迹链有前进项就沿链，否则按模式随机/顺序只算一次并固定。
     * 当前位置和轨迹指针都没变时不重算（如单曲循环重播、多次状态回调）。
     */
    private fun refreshNextPreview(force: Boolean = false) {
        if (!force && previewValid &&
            trackPos == previewAnchorPos && currentIndex == previewAnchorIndex
        ) return
        previewAnchorPos = trackPos
        previewAnchorIndex = currentIndex
        previewValid = true
        nextPreviewIndex = resolveNextIndex()
    }

    /**
     * 「下一首」的唯一来源：播放卡显示与实际取歌都走这里。
     * 链上有前进项就沿链；否则顺序模式取后一首，随机模式随机取一首
     * （只在预览时算一次，之后固定，避免显示与播放各随机一次）。
     */
    private fun resolveNextIndex(): Int {
        if (queue.isEmpty()) return -1
        if (trackPos >= 0 && trackPos < track.size - 1) return track[trackPos + 1]
        return if (shuffleMode == ShuffleMode.SHUFFLE) {
            randomOtherIndex()
        } else {
            (currentIndex + 1 + queue.size) % queue.size
        }
    }

    /**
     * 前进到「下一首」并返回其下标：链上有前进项就直接前进，
     * 否则把**预览过的**那一首追加到链尾，保证随机模式下点击「下一首」
     * 播的就是播放卡上显示的那一首。
     */
    private fun advanceToNext(): Int {
        if (queue.isEmpty()) return -1
        if (trackPos >= 0 && trackPos < track.size - 1) {
            trackPos++
            return track[trackPos]
        }
        refreshNextPreview()
        val preview = nextPreviewIndex
        val target = if (preview in queue.indices) preview else resolveNextIndex()
        if (target !in queue.indices) return -1
        track.add(target)
        trackPos = track.size - 1
        return target
    }

    /**
     * 上一首预览：严格沿轨迹链前一项，链首返回 null（按钮 disable + 点击失效）。
     */
    val prevSong: Song?
        get() {
            if (trackPos <= 0) return null // 未入链 或 链首
            return queue.getOrNull(track[trackPos - 1])
        }

    /**
     * 上一首是否可用，条件与 [previous] 的行为保持一致：
     * 能回到本曲开头，或轨迹链上还有上一首。
     */
    val canPrevious: Boolean
        get() = currentSong != null &&
            (positionMs > PREVIOUS_RESTART_MS || trackPos > 0)

    // ---------------- 生命周期 ----------------

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager

        libVlc = runCatching {
            LibVLC(
                this,
                arrayListOf(
                    "--no-video",
                    "--no-sub-autodetect-file",
                    "--audio-time-stretch"
                )
            )
        }.getOrNull()
        libVlc?.let { vlc ->
            player = MediaPlayer(vlc).apply { setEventListener(vlcEventListener) }
        }

        setupMediaSession()
        createNotificationChannel()
        pendingRestoreKey = statePrefs.getString(KEY_LAST_SONG, null)
        // 关闭“记住播放位置”后只恢复上次曲目，进度从头开始
        pendingRestorePosition = if (AppSettings.rememberPosition(this)) {
            statePrefs.getLong(KEY_LAST_POSITION, 0L)
        } else {
            0L
        }
        restoreQueueSnapshot()
        restoreSleepState()
        // 启动播放模式：固定模式直接生效，否则沿用上次保存的顺序与循环
        val startup = AppSettings.startupPlayMode(this)
        shuffleMode = startup.shuffle ?: AppSettings.shuffleMode(this)
        repeatMode = startup.repeat ?: AppSettings.repeatMode(this)

        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // 开关在设置页改动后要立即生效：打开就换上当前歌词行，关闭就还原歌名与歌手
        AppSettings.prefs(this)
            .registerOnSharedPreferenceChangeListener(lyricNotificationListener)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> toggle()
            ACTION_PREVIOUS -> previous()
            ACTION_NEXT -> next()
            ACTION_STOP -> stopPlayback()
            ACTION_CLEAR_STATE -> clearSavedState()
        }
        // 停止与清除命令都会立即退出，不要再用空队列重建一条「未在播放」通知
        if (intent?.action != ACTION_STOP && intent?.action != ACTION_CLEAR_STATE) {
            startForegroundSafely()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        persistPlaybackState()
        abandonAudioFocus()
        released = true
        lyricRequestId++
        listener = null
        bgExecutor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(noisyReceiver) }
        AppSettings.prefs(this)
            .unregisterOnSharedPreferenceChangeListener(lyricNotificationListener)
        releaseWakeLock()

        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null

        player?.setEventListener(null)
        player?.release()
        player = null
        libVlc?.release()
        libVlc = null

        if (foregroundStarted) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        super.onDestroy()
    }

    // ---------------- 播放控制 ----------------

    fun setQueue(newQueue: List<Song>) {
        persistPlaybackState()
        // 按稳定 key 识别当前曲目，路径为空的曲目也能对上
        val currentKey = currentSong?.stableKey
        val wasPlaying = isPlaying
        queue.clear()
        queue.addAll(newQueue)
        track.clear()
        trackPos = -1
        persistQueueSnapshot()

        if (queue.isEmpty()) {
            player?.stop()
            hasMedia = false
            currentIndex = -1
            restoredPositionMs = 0L
            loadLyrics(null)
            nextPreviewIndex = -1
            releaseWakeLock()
            stopSessionTicker()
            notifyStateChanged()
            updateSessionState()
            // 队列空：先把通知撤掉，再退回后台状态
            updateNotification()
            if (foregroundStarted) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            // 没有队列也就没有可继续的服务：退出前台后一起停掉已启动的服务实例，
            // 避免留下一个既不播放也不在前台的空服务（绑定方仍可继续使用）
            stopSelf()
            return
        }

        if (restorePendingState()) return

        val keep = if (currentKey != null) {
            queue.indexOfFirst { it.stableKey == currentKey }
        } else {
            -1
        }
        if (keep >= 0) {
            currentIndex = keep
            appendTrack(keep)
            refreshNextPreview(force = true)
            notifyStateChanged()
            updateSessionState()
            updateNotification()
            return
        }

        currentIndex = 0
        restoredPositionMs = 0L
        appendTrack(0)
        refreshNextPreview(force = true)
        if (wasPlaying) {
            playAt(0)
        } else {
            loadLyrics(queue[0])
            player?.stop()
            hasMedia = false
            notifyStateChanged()
            updateSessionState()
            updateNotification()
        }
    }

    /**
     * 从队列里移除一首歌：若正是当前曲目，则顺延到下一首继续播放，不清空队列。
     * 队列空时才真正停止。
     */
    fun removeFromQueue(song: Song) {
        val index = queue.indexOfFirst { it.stableKey == song.stableKey }
        if (index < 0) return
        val currentKey = currentSong?.stableKey
        val wasCurrent = currentKey == song.stableKey
        val wasPlaying = isPlaying
        val oldCurrentIndex = currentIndex

        queue.removeAt(index)
        // 轨迹链同步收缩：去掉被移除项，后面的下标整体前移
        track.removeAll { it == index }
        for (i in track.indices) {
            if (track[i] > index) track[i] = track[i] - 1
        }

        if (queue.isEmpty()) {
            persistQueueSnapshot()
            stopPlayback()
            return
        }

        if (wasCurrent) {
            // 顺延到被删位置上的下一首；删的是末尾则回退到新的末尾
            currentIndex = index.coerceAtMost(queue.size - 1)
            track.clear()
            trackPos = -1
            appendTrack(currentIndex)
            restoredPositionMs = 0L
            persistQueueSnapshot()
            if (wasPlaying) {
                playAt(currentIndex)
            } else {
                hasMedia = false
                loadLyrics(currentSong)
                player?.stop()
                refreshNextPreview(force = true)
                updateSessionState()
                updateNotification()
                notifyStateChanged()
            }
            return
        }

        if (oldCurrentIndex > index) currentIndex = oldCurrentIndex - 1
        trackPos = track.lastIndexOf(currentIndex)
        if (trackPos < 0) {
            track.clear()
            appendTrack(currentIndex)
        }
        persistQueueSnapshot()
        refreshNextPreview(force = true)
        updateSessionState()
        updateNotification()
        notifyStateChanged()
    }

    /**
     * 队列编辑：playNext 为 true 时把这首歌放/移到当前曲目之后，否则放到队尾。
     * 已在队列里的歌会被移动位置，不会重复添加。
     * 返回 false 表示位置没有任何变化（例如它本来就是下一首）。
     */
    fun addToQueue(song: Song, playNext: Boolean): Boolean {
        val existing = queue.indexOfFirst { it.stableKey == song.stableKey }
        val afterCurrent = playNext && currentIndex in queue.indices
        val target = if (afterCurrent) currentIndex + 1 else queue.size
        if (existing == currentIndex) return false
        if (afterCurrent && existing == currentIndex + 1) return false
        if (!afterCurrent && existing == queue.size - 1) return false

        val currentKey = currentSong?.stableKey
        if (existing >= 0) {
            val item = queue.removeAt(existing)
            val at = (if (target > existing) target - 1 else target).coerceIn(0, queue.size)
            queue.add(at, item)
        } else {
            queue.add(target.coerceIn(0, queue.size), song)
        }

        // 顺序变了：当前曲目按稳定 key 重新定位，轨迹链重置到当前曲目
        if (currentKey == null) {
            currentIndex = 0
            hasMedia = false
            player?.stop()
            loadLyrics(queue.firstOrNull())
        } else {
            currentIndex = queue.indexOfFirst { it.stableKey == currentKey }
        }
        track.clear()
        trackPos = -1
        if (currentIndex >= 0) {
            track.add(currentIndex)
            trackPos = 0
            // 「下一首播放」= 用户显式指定的下一首：直接作为链的前进项，
            // 随机模式下也优先播放，且与播放卡显示（同一个 nextPreviewIndex）一致
            if (playNext) {
                val inserted = queue.indexOfFirst { it.stableKey == song.stableKey }
                if (inserted >= 0 && inserted != currentIndex) track.add(inserted)
            }
        }

        persistQueueSnapshot()
        refreshNextPreview(force = true)
        updateSessionState()
        updateNotification()
        notifyStateChanged()
        return true
    }

    /**
     * 把 index 追加到轨迹链末尾。
     * 指针在中间时**不动** track 数据，仅移动指针。
     * 绝不截断 —— 给 setQueue、初始化等内部恢复场景用。
     */
    private fun appendTrack(index: Int) {
        if (trackPos < 0) {
            track.add(index)
            trackPos = 0
        } else if (trackPos == track.size - 1 && track[trackPos] != index) {
            track.add(index)
            trackPos = track.size - 1
        } else if (trackPos < track.size - 1) {
            // 指针在链中间：只移动指针，**不动** track 数据（上一首场景绝不截断）
            trackPos = track.indexOf(index).coerceAtLeast(0)
        }
    }

    /**
     * 用户主动"新开一页"：截断当前位置之后的所有前进项，再把 index 追加到链尾。
     * 仅 jumpToIndex（手动点列表项）调用。
     */
    private fun truncateAndAppendTrack(index: Int) {
        if (trackPos < 0) {
            track.add(index)
            trackPos = 0
            return
        }
        if (trackPos < track.size - 1) {
            track.subList(trackPos + 1, track.size).clear()
        }
        if (track.isEmpty() || track.last() != index) {
            track.add(index)
            trackPos = track.size - 1
        }
    }

    /**
     * 播放指定 queue 下标。不维护轨迹链，链的维护由调用方决定。
     */
    fun playAt(index: Int) {
        if (queue.isEmpty()) return
        val newIndex = index.coerceIn(0, queue.size - 1)
        currentIndex = newIndex
        startCurrent(0L)
    }

    /**
     * 用户主动"跳到"某首（点列表项 / 手动跳转）。
     * 截断轨迹链中当前位置之后的所有"前进项"，
     * 然后把目标 index 追加进去（浏览器后退后新开链接的语义）。
     */
    fun jumpToIndex(index: Int) {
        if (queue.isEmpty()) return
        val newIndex = index.coerceIn(0, queue.size - 1)
        truncateAndAppendTrack(newIndex)
        currentIndex = newIndex
        startCurrent(0L)
    }

    fun play() {
        if (queue.isEmpty()) return
        if (currentIndex < 0 || currentIndex >= queue.size) {
            playAt(0)
            return
        }
        if (!hasMedia) {
            startCurrent(restoredPositionMs)
            return
        }
        val target = player ?: return
        // 拿不到音频焦点就不要进入播放状态，避免与其他应用抢声音
        if (!requestAudioFocus()) {
            listener?.onPlaybackError(getString(R.string.audio_focus_failed))
            notifyStateChanged()
            return
        }
        target.play()
        acquireWakeLock()
        startForegroundSafely()
        startSessionTicker()
        armStallWatchdog()
        updateSessionState()
        updateNotification()
        notifyStateChanged()
    }

    fun pause() {
        // 睡眠定时已到点、正在等本曲播完时，用户主动暂停也应该执行到点行为：
        // 暂停后不会再有 EndReached 事件，否则定时会永远停在「等待本曲结束」
        if (sleepPendingStop) {
            applySleepAction()
            return
        }
        persistPlaybackState()
        mainHandler.removeCallbacks(stallWatchdog)
        player?.let { if (it.isPlaying) it.pause() }
        abandonAudioFocus()
        releaseWakeLock()
        stopSessionTicker()
        updateSessionState()
        updateNotification()
        notifyStateChanged()
    }

    /** 把当前进度立即写盘（暂停、切曲、离开界面等时机）。 */
    fun persistNow() {
        persistPlaybackState()
    }

    fun toggle() {
        if (isPlaying) pause() else play()
    }

    fun next(userInitiated: Boolean = true) {
        if (queue.isEmpty()) return
        // 单曲循环自动播完 → 不算"下一首"，直接重播当前
        if (!userInitiated && repeatMode == RepeatMode.REPEAT_ONE) {
            playAt(currentIndex)
            return
        }
        // 与播放卡显示的「下一首」走同一条解析路径，随机模式下不会各取一首
        val target = advanceToNext()
        if (target >= 0) playAt(target)
    }

    /** 上一首统一规则：播放超过 3 秒先回到本曲开头，否则回到轨迹链上一首。 */
    fun previous() {
        if (queue.isEmpty()) return
        if (positionMs > PREVIOUS_RESTART_MS) {
            seekTo(0L)
            return
        }
        if (trackPos <= 0) return
        trackPos--
        currentIndex = track[trackPos]
        startCurrent(0L)
    }

    fun seekTo(position: Long) {
        // 取消尚未执行的恢复进度回调，避免用户手动拖动后被旧位置覆盖
        mainHandler.removeCallbacks(applySeek)
        pendingSeekMs = 0L
        if (!hasMedia) {
            val duration = durationMs
            restoredPositionMs = if (duration > 0L) {
                position.coerceIn(0L, duration)
            } else {
                position.coerceAtLeast(0L)
            }
            persistPlaybackState()
            updateSessionState()
            notifyStateChanged()
            return
        }
        player?.time = position.coerceAtLeast(0L)
        persistPlaybackState()
        updateSessionState()
        notifyStateChanged()
    }

    fun setShuffle(mode: ShuffleMode) {
        shuffleMode = mode
        refreshNextPreview(force = true)
        updateSessionState()
        notifyStateChanged()
    }

    fun setRepeat(mode: RepeatMode) {
        repeatMode = mode
        refreshNextPreview()
        updateSessionState()
        notifyStateChanged()
    }

    // ---------------- 睡眠模式 ----------------

    /** 睡眠定时剩余分钟数（向上取整）；0 表示未启用。 */
    val sleepRemainingMinutes: Long
        get() {
            if (sleepEndWall <= 0L) return 0L
            val left = sleepEndWall - System.currentTimeMillis()
            return if (left <= 0L) 0L else (left + 59_999L) / 60_000L
        }

    /** 睡眠定时已到点、正在等当前曲目播完。 */
    val sleepWaitingTrackEnd: Boolean
        get() = sleepPendingStop

    /** 设置睡眠定时：到点按设置的行为暂停播放，或暂停并退出界面。 */
    fun setSleepTimer(minutes: Int) {
        if (minutes <= 0) {
            cancelSleepTimer()
            return
        }
        sleepPendingStop = false
        sleepEndWall = System.currentTimeMillis() + minutes * 60_000L
        scheduleSleepTimer()
        persistSleepState()
        notifyStateChanged()
    }

    fun cancelSleepTimer() {
        mainHandler.removeCallbacks(sleepRunnable)
        sleepEndWall = 0L
        sleepPendingStop = false
        persistSleepState()
        notifyStateChanged()
    }

    /** 挂起到点回调；按墙上时钟重算，进程重启后也能按剩余时间续上。 */
    private fun scheduleSleepTimer() {
        mainHandler.removeCallbacks(sleepRunnable)
        if (sleepPendingStop) return
        val left = sleepEndWall - System.currentTimeMillis()
        if (left <= 0L) {
            finishSleepTimer()
            return
        }
        mainHandler.postDelayed(sleepRunnable, left)
    }

    private fun finishSleepTimer() {
        // 开启「播完当前曲目后停止」且正在播放时，先记标记，等这首播完再执行
        if (AppSettings.sleepFinishTrack(this) && hasMedia && isPlaying) {
            sleepPendingStop = true
            persistSleepState()
            notifyStateChanged()
            return
        }
        applySleepAction()
    }

    /** 执行睡眠到点行为：只暂停，或暂停并通知界面退出。 */
    private fun applySleepAction() {
        sleepEndWall = 0L
        sleepPendingStop = false
        persistSleepState()
        when (AppSettings.sleepAction(this)) {
            SleepAction.PAUSE -> pause()
            SleepAction.PAUSE_EXIT -> {
                sendBroadcast(Intent(ACTION_SLEEP_FINISHED).setPackage(packageName))
                stopPlayback()
            }
        }
    }

    /** 睡眠定时用墙上时钟存盘，服务重建后按剩余时间恢复；已过期则直接丢弃。 */
    private fun persistSleepState() {
        if (clearingSavedState) return
        statePrefs.edit()
            .putLong(KEY_SLEEP_END_WALL, sleepEndWall)
            .putBoolean(KEY_SLEEP_PENDING_STOP, sleepPendingStop)
            .apply()
    }

    private fun restoreSleepState() {
        sleepPendingStop = statePrefs.getBoolean(KEY_SLEEP_PENDING_STOP, false)
        val endWall = statePrefs.getLong(KEY_SLEEP_END_WALL, 0L)
        if (sleepPendingStop) {
            // 进程被杀时正等本曲播完：重启后并没有「正在播的曲目」，
            // 这个标记永远等不到 EndReached，直接清掉，避免菜单一直显示「等待本曲结束」。
            // 定时时间若其实还没到（写盘顺序导致的极端情况），按剩余时间继续计时。
            sleepPendingStop = false
            if (endWall > System.currentTimeMillis()) {
                sleepEndWall = endWall
                scheduleSleepTimer()
            } else {
                sleepEndWall = 0L
            }
            persistSleepState()
            return
        }
        if (endWall <= System.currentTimeMillis()) {
            // 未启用，或到点期间进程已被回收：启动时不再补触发，避免突然暂停
            sleepEndWall = 0L
            persistSleepState()
            return
        }
        sleepEndWall = endWall
        scheduleSleepTimer()
    }

    fun stopPlayback() {
        persistPlaybackState()
        // 停止即代表本次播放结束，睡眠定时不再跨重启保留
        mainHandler.removeCallbacks(sleepRunnable)
        sleepEndWall = 0L
        sleepPendingStop = false
        persistSleepState()
        mainHandler.removeCallbacks(stallWatchdog)
        player?.stop()
        abandonAudioFocus()
        hasMedia = false
        currentIndex = -1
        restoredPositionMs = 0L
        loadLyrics(null)
        nextPreviewIndex = -1
        previewValid = false
        track.clear()
        trackPos = -1
        releaseWakeLock()
        stopSessionTicker()
        updateSessionState()
        updateNotification()
        notifyStateChanged()
        if (foregroundStarted) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelf()
    }

    /**
     * 清除上次播放：停止播放并丢弃队列快照与进度，下次启动不恢复任何内容。
     * 由设置页「清除上次播放」触发；服务随后自行退出，监听方回到空白状态。
     */
    fun clearSavedState() {
        clearingSavedState = true
        statePrefs.edit().clear().apply()
        stopPlayback()
        queue.clear()
        currentIndex = -1
        // 清空完成后恢复落盘：服务可能还被界面绑定使用，
        // 若一直保持 true，之后重新播放的状态都不会再写回磁盘
        clearingSavedState = false
        notifyStateChanged()
    }

    // ---------------- 内部实现 ----------------

    /** 保存当前曲目与进度，供进程被杀或下次启动时恢复。 */
    private fun persistPlaybackState() {
        // 清除上次播放期间（含服务销毁回调）绝不把旧状态写回磁盘
        if (clearingSavedState) return
        val song = currentSong ?: return
        lastPersistElapsed = SystemClock.elapsedRealtime()
        val editor = statePrefs.edit().putString(KEY_LAST_SONG, song.stableKey)
        if (AppSettings.rememberPosition(this)) {
            editor.putLong(KEY_LAST_POSITION, positionMs)
        } else {
            editor.remove(KEY_LAST_POSITION)
        }
        editor.apply()
    }

    /** 播放中按固定间隔落盘，避免每秒写一次 SharedPreferences。 */
    private fun persistPlaybackStateThrottled() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPersistElapsed < PERSIST_INTERVAL_MS) return
        persistPlaybackState()
    }

    /** 队列落盘：进程被回收后重建服务时按此恢复，不会只剩一首歌。 */
    private fun persistQueueSnapshot() {
        val editor = statePrefs.edit()
        if (queue.isEmpty()) {
            editor.remove(KEY_QUEUE)
        } else {
            editor.putString(KEY_QUEUE, QueueCodec.encode(queue))
        }
        editor.apply()
    }

    /**
     * 从磁盘恢复队列并定位上次曲目；只保留文件仍在的条目（对账）。
     * 恢复后保持暂停，不自动出声。
     */
    private fun restoreQueueSnapshot() {
        val json = statePrefs.getString(KEY_QUEUE, null) ?: return
        val restored = QueueCodec.decode(json)
            .filter { it.path.isEmpty() || File(it.path).exists() }
        if (restored.isEmpty()) return
        queue.clear()
        queue.addAll(restored)

        val index = pendingRestoreKey?.let { key ->
            queue.indexOfFirst { it.stableKey == key }
        } ?: -1
        if (index < 0) return

        currentIndex = index
        val songDuration = queue[index].durationMs
        restoredPositionMs = if (songDuration > 0L) {
            pendingRestorePosition.coerceIn(0L, songDuration)
        } else {
            pendingRestorePosition.coerceAtLeast(0L)
        }
        pendingRestorePosition = 0L
        appendTrack(index)
        refreshNextPreview(force = true)
        // 已按快照恢复，后续 setQueue 不再重复“恢复上次曲目”的流程
        stateRestored = true
        loadLyrics(queue[index])
        updateSessionState()
    }

    /** 首次拿到队列时恢复上次曲目与进度，保持暂停，不自动播放。 */
    private fun restorePendingState(): Boolean {
        if (stateRestored) return false
        stateRestored = true
        val key = pendingRestoreKey ?: return false
        val index = queue.indexOfFirst { it.stableKey == key }
        pendingRestoreKey = null
        if (index < 0) {
            pendingRestorePosition = 0L
            return false
        }

        currentIndex = index
        val duration = queue[index].durationMs
        restoredPositionMs = if (duration > 0L) {
            pendingRestorePosition.coerceIn(0L, duration)
        } else {
            pendingRestorePosition.coerceAtLeast(0L)
        }
        pendingRestorePosition = 0L
        appendTrack(index)
        refreshNextPreview(force = true)
        loadLyrics(queue[index])
        notifyStateChanged()
        updateSessionState()
        updateNotification()
        return true
    }

    /**
     * 重新扫描后同步队列里的曲目信息（标题/专辑/歌词标记等），
     * 不动队列顺序、当前曲目与轨迹链。曲目集合或顺序不同时不要用它。
     */
    fun updateQueueSongs(songs: List<Song>) {
        if (songs.size != queue.size) return
        // 先整体校验曲目集合与顺序，避免中途发现不一致时已经改了一半
        if (queue.indices.any { queue[it].stableKey != songs[it].stableKey }) return
        var changed = false
        for (index in queue.indices) {
            val incoming = songs[index]
            if (queue[index] != incoming) {
                queue[index] = incoming
                changed = true
            }
        }
        if (!changed) return
        persistQueueSnapshot()
        lastMetadataSongKey = null
        updateSessionState()
        updateNotification()
        notifyStateChanged()
    }

    /** 后台读取歌词，旧请求结果不会覆盖新歌曲。 */
    /** 歌词文件变化（如删除同名歌词）后重新加载当前曲目的歌词。 */
    fun reloadLyrics() {
        loadLyrics(currentSong)
    }

    /**
     * 标签写入成功后同步队列里的这首歌：播放卡片、媒体会话与通知都跟着更新，
     * 不再显示修改前的旧标题。
     */
    fun updateSongTags(key: String, title: String, artist: String, album: String, track: Int) {
        var changed = false
        for (index in queue.indices) {
            val song = queue[index]
            if (song.stableKey != key) continue
            queue[index] = song.copy(
                title = title,
                artist = artist,
                album = album,
                trackNumber = track
            )
            changed = true
        }
        if (!changed) return
        persistQueueSnapshot()
        lastMetadataSongKey = null
        updateSessionState()
        updateNotification()
        notifyStateChanged()
    }

    private fun loadLyrics(song: Song?) {
        lyricRequestId++
        val requestId = lyricRequestId
        lyricLines = emptyList()
        currentLyricOffsetMs = 0L
        if (song == null) return
        // 单线程串行读歌词：连续切歌时不会堆出一串线程，旧结果由 requestId 丢弃
        runCatching {
            bgExecutor.execute {
                // 设置页的歌词选项在加载时生效：是否读内嵌歌词 + 全局时间偏移；
                // 偏好读取放在后台线程，避免切歌瞬间在主线程读 XML
                val includeEmbedded = AppSettings.lyricEmbedded(this)
                val globalOffset = AppSettings.lyricOffsetMs(this)
                val storedOffset = AppSettings.songLyricOffset(this, song.lyricOffsetKey)
                val loaded = runCatching {
                    Lyrics.load(this, song, includeEmbedded)
                }.getOrDefault(LyricData(emptyList(), null))
                // 读取顺序：本机该曲偏移 > .lrc 的 offset 标签 > 全局偏移；
                // 只应用其中一份，避免写入文件后两处叠加。
                // 外部歌词的 offset 可能被写坏成极端值，统一夹到可显示范围
                val effectiveOffset = (storedOffset ?: loaded.offsetMs ?: globalOffset)
                    .coerceIn(-Lyrics.MAX_OFFSET_MS, Lyrics.MAX_OFFSET_MS)
                mainHandler.post {
                    if (released || requestId != lyricRequestId) return@post
                    currentLyricOffsetMs = effectiveOffset
                    lyricLines = loaded.lines
                        .filter { it.text.isNotEmpty() }
                        // 正值 = 歌词提前：把每句时间点往前挪
                        .map { it.copy(timeMs = it.timeMs - effectiveOffset) }
                    updateSessionState()
                    updateNotification()
                    notifyStateChanged()
                }
            }
        }
    }

    /**
     * 调整或清除某首歌的歌词偏移。
     * 优先写入同目录同名 .lrc 的 offset 标签；没有 .lrc、不可写或没有写权限时，
     * 退化为按歌曲稳定标识存在本机。完成后重新加载歌词并回调结果。
     * [offsetMs] 为 null 表示恢复默认（清除该曲偏移，回到全局值）。
     */
    fun changeSongLyricOffset(song: Song, offsetMs: Long?, onDone: (LyricOffsetResult) -> Unit) {
        // 调整步进已由界面限制，这里再兜底一次范围，防止调用方传入越界值
        val target = offsetMs?.coerceIn(
            -AppSettings.MAX_SONG_LYRIC_OFFSET_MS,
            AppSettings.MAX_SONG_LYRIC_OFFSET_MS
        )
        runCatching {
            bgExecutor.execute {
                val songKey = song.lyricOffsetKey
                // .lrc 可能是文件路径（Android 10 及以下）也可能是用户授权媒体目录里的文档
                val source = Lyrics.sourceFor(this, song)
                var failure: LyricFileError? = null
                var storedInFile = false
                if (source != null) {
                    failure = if (target == null) {
                        Lyrics.clearOffset(source)
                    } else {
                        Lyrics.writeOffset(source, target)
                    }
                    storedInFile = failure == null
                }
                if (storedInFile) {
                    // 偏移已经写进歌词文件，App 内不再保存，避免读取时重复应用
                    AppSettings.clearSongLyricOffset(this, songKey)
                } else if (target != null) {
                    AppSettings.setSongLyricOffset(this, songKey, target)
                } else {
                    AppSettings.clearSongLyricOffset(this, songKey)
                }
                AppSettings.setLyricOffsetNote(
                    this,
                    when {
                        target == null -> LyricOffsetNote.RESET
                        storedInFile -> LyricOffsetNote.FILE
                        else -> LyricOffsetNote.LOCAL
                    }
                )
                val result = LyricOffsetResult(
                    // 恢复默认时回填实际生效的偏移（文件里的标签优先，其次全局），
                    // 否则对话框显示 0 而歌词却按全局偏移移动，后续「提前/延后」会基于错误基准
                    offsetMs = target ?: source?.let { Lyrics.readOffset(it) }
                        ?: AppSettings.lyricOffsetMs(this),
                    storedInFile = storedInFile,
                    reset = target == null,
                    // 失败文案统一放 strings.xml，Lyrics 只返回错误类型
                    error = failure?.let { getString(it.messageRes) }
                )
                mainHandler.post {
                    if (released) return@post
                    loadLyrics(currentSong)
                    runCatching { onDone(result) }
                }
            }
        }
    }

    private fun startCurrent(startMs: Long) {
        val song = currentSong ?: return
        logPlayback("start: song=${song.title} path=${song.path} index=$currentIndex")
        // 上一次恢复进度的延时回调若还没执行，先撤掉：否则快速切歌时
        // 会把上一首的恢复位置写进新曲目
        mainHandler.removeCallbacks(applySeek)
        pendingSeekMs = 0L
        restoredPositionMs = 0L
        loadLyrics(song)
        val vlc = libVlc
        val target = player
        if (vlc == null || target == null) {
            listener?.onPlaybackError(getString(R.string.play_error, "VLC 初始化失败"))
            return
        }
        // 拿不到音频焦点：不进入播放态，只更新状态让界面回到暂停
        if (!requestAudioFocus()) {
            logPlayback("audio focus denied: song=${song.title}")
            target.stop()
            hasMedia = false
            stopSessionTicker()
            updateSessionState()
            updateNotification()
            notifyStateChanged()
            listener?.onPlaybackError(getString(R.string.audio_focus_failed))
            return
        }

        target.stop()
        val media = if (song.path.isNotEmpty()) {
            Media(vlc, song.path)
        } else {
            Media(vlc, song.uri)
        }
        media.setHWDecoderEnabled(false, false)
        media.addOption(":no-video")
        target.media = media
        media.release()
        hasMedia = true
        target.play()
        // 切曲是明确的落盘时机，不必等节流
        persistPlaybackState()
        // 打不开的文件不会回调错误，只会停在 0 秒；用看门狗兜底
        armStallWatchdog()

        if (startMs > 0L) {
            pendingSeekMs = startMs
            mainHandler.postDelayed(applySeek, 300L)
        }

        acquireWakeLock()
        startForegroundSafely()
        startSessionTicker()
        refreshNextPreview()
        updateSessionState()
        updateNotification()
        notifyStateChanged()
    }

    private fun handleTrackEnded() {
        if (queue.isEmpty() || released) return
        // 睡眠「播完当前曲目停」：本曲结束即执行到点行为，不再续播
        if (sleepPendingStop) {
            applySleepAction()
            return
        }
        if (repeatMode == RepeatMode.REPEAT_ONE) {
            playAt(currentIndex.coerceAtLeast(0))
        } else {
            next(userInitiated = false)
        }
    }

    /** 解码失败：按设置自动跳下一首；关闭自动跳过时立即停止并说明原因。 */
    private fun handlePlaybackError() {
        if (released) return
        consecutiveErrors++
        val song = currentSong
        if (!AppSettings.autoSkipErrors(this)) {
            val reason = song?.let { describePlaybackError(it) }
                ?: getString(R.string.error_decode_failed)
            logPlayback("playback stop: auto skip disabled, song=${song?.title} reason=$reason")
            consecutiveErrors = 0
            listener?.onPlaybackError(getString(R.string.play_error_manual_stop, reason))
            stopPlayback()
            return
        }
        if (song == null || queue.size <= 1 || consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            logPlayback(
                "playback stop: song=${song?.title} queue=${queue.size} errors=$consecutiveErrors"
            )
            val count = consecutiveErrors.coerceAtLeast(1)
            consecutiveErrors = 0
            listener?.onPlaybackError(getString(R.string.play_error_stop, count))
            stopPlayback()
            return
        }
        val reason = describePlaybackError(song)
        logPlayback(
            "playback error: song=${song.title} path=${song.path} reason=$reason " +
                "errors=$consecutiveErrors"
        )
        listener?.onPlaybackError(getString(R.string.play_error_skipped, song.title, reason))
        skipBrokenTrack()
        notifyStateChanged()
    }

    /** 常见失败原因映射：文件缺失 / 空文件 / 不支持的扩展名 / 解码失败。 */
    private fun describePlaybackError(song: Song): String {
        if (song.path.isNotEmpty()) {
            val file = File(song.path)
            if (!file.exists()) return getString(R.string.error_file_missing)
            if (file.length() <= 0L) return getString(R.string.error_file_empty)
            val extension = file.extension.lowercase()
            if (extension.isNotEmpty() && extension !in SUPPORTED_EXTENSIONS) {
                return getString(R.string.error_format_unsupported)
            }
        }
        return getString(R.string.error_decode_failed)
    }

    /** 播放日志开关打开时才写 logcat，便于在设备上排查具体某个文件的问题。 */
    private fun logPlayback(message: String) {
        if (!AppSettings.playbackLog(this)) return
        Log.i(TAG, message)
    }

    /** 跳过出错的曲目：沿轨迹链前进，不绕回队首；与「下一首」同源，随机模式也不跳票。 */
    private fun skipBrokenTrack() {
        val target = advanceToNext()
        if (target >= 0) playAt(target)
    }

    /**
     * 播放卡住兜底：某些损坏文件既不出声也不回调错误，进度和时长都为 0。
     * 这种情况按解码失败处理，走自动跳过流程。
     */
    private val stallWatchdog = Runnable {
        if (released || !hasMedia) return@Runnable
        if (positionMs <= 0L && durationMs <= 0L) {
            logPlayback("stall detected: song=${currentSong?.title} after ${STALL_TIMEOUT_MS}ms")
            handlePlaybackError()
        }
    }

    private fun armStallWatchdog() {
        mainHandler.removeCallbacks(stallWatchdog)
        mainHandler.postDelayed(stallWatchdog, STALL_TIMEOUT_MS)
    }

    private fun randomOtherIndex(): Int {
        if (queue.size <= 1) return 0
        var candidate: Int
        do {
            candidate = (0 until queue.size).random()
        } while (candidate == currentIndex)
        return candidate
    }

    private fun notifyStateChanged() {
        if (released) return
        listener?.onPlaybackStateChanged()
    }

    // ---------------- VLC 回调 ----------------

    private val vlcEventListener = MediaPlayer.EventListener { event ->
        when (event.type) {
            MediaPlayer.Event.EndReached -> mainHandler.post { handleTrackEnded() }
            MediaPlayer.Event.EncounteredError -> mainHandler.post { handlePlaybackError() }

            MediaPlayer.Event.Playing -> mainHandler.post {
                if (released) return@post
                consecutiveErrors = 0
                startSessionTicker()
                updateSessionState()
                updateNotification()
                notifyStateChanged()
            }

            MediaPlayer.Event.Paused,
            MediaPlayer.Event.Stopped -> mainHandler.post {
                if (released) return@post
                stopSessionTicker()
                updateSessionState()
                notifyStateChanged()
            }

            // 只是拿到了时长，不代表播放停止：旧实现把它和 Paused 放一起，
            // 时长确定后会话定时器被永久停掉，通知与锁屏进度从这一刻起不再更新
            MediaPlayer.Event.LengthChanged -> mainHandler.post {
                if (released) return@post
                if (isPlaying) startSessionTicker()
                updateSessionState()
                notifyStateChanged()
            }
        }
    }

    private val applySeek = Runnable {
        val position = pendingSeekMs
        pendingSeekMs = 0L
        if (position > 0L && hasMedia) {
            player?.time = position
            persistPlaybackState()
            updateSessionState()
            notifyStateChanged()
        }
    }

    // ---------------- 音频焦点 / 耳机拔出 ----------------

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                pause()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnFocusGain = isPlaying && AppSettings.resumeOnFocusGain(this)
                pause()
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck()

            AudioManager.AUDIOFOCUS_GAIN -> {
                unduck()
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    play()
                }
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = audioFocusRequest ?: AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .build()
                .also { audioFocusRequest = it }
            audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        hasAudioFocus = granted
        return granted
    }

    /** 暂停 / 停止 / 销毁时归还音频焦点，避免长期占用导致其他应用无声。 */
    private fun abandonAudioFocus() {
        unduck()
        if (!hasAudioFocus) return
        hasAudioFocus = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let {
                runCatching { audioManager.abandonAudioFocusRequest(it) }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { audioManager.abandonAudioFocus(audioFocusListener) }
        }
    }

    /** duck：记住用户原音量后压低，恢复时还原原值而不是写死的音量。 */
    private fun duck() {
        val target = player ?: return
        if (ducked) return
        volumeBeforeDuck = target.volume
        ducked = true
        target.volume = volumeBeforeDuck * DUCK_VOLUME_PERCENT / 100
    }

    private fun unduck() {
        if (!ducked) return
        ducked = false
        val original = volumeBeforeDuck
        volumeBeforeDuck = -1
        if (original >= 0) player?.volume = original
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            if (AppSettings.pauseOnNoisy(this@PlaybackService) && isPlaying) {
                pause()
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SMPlayer:Playback"
            ).apply { setReferenceCounted(false) }
        }
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    // ---------------- 媒体会话 ----------------

    private fun setupMediaSession() {
        val session = MediaSessionCompat(this, "SMPlayer")
        session.setFlags(
            MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
        )
        session.setCallback(sessionCallback)
        session.isActive = true
        mediaSession = session
    }

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPlay() = play()
        override fun onPause() = pause()
        override fun onStop() = stopPlayback()
        override fun onSkipToNext() = next()
        override fun onSkipToPrevious() = previous()
        override fun onSeekTo(pos: Long) = seekTo(pos)

        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            @Suppress("DEPRECATION")
            val keyEvent = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    KeyEvent.KEYCODE_HEADSETHOOK -> toggle()

                    KeyEvent.KEYCODE_MEDIA_PLAY -> play()
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> pause()
                    KeyEvent.KEYCODE_MEDIA_NEXT -> next()
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> previous()
                    else -> return super.onMediaButtonEvent(mediaButtonIntent)
                }
                return true
            }
            return super.onMediaButtonEvent(mediaButtonIntent)
        }
    }

    private fun updateSessionState() {
        val session = mediaSession ?: return
        val song = currentSong
        val duration = if (song != null) durationMs else 0L
        val songKey = song?.stableKey
        requestArtwork(song)
        val title = song?.let { displayTitle(it) }
        // 封面只在引用变化（换歌、读到/清掉封面）时才需要重新写一遍
        val artworkChanged = artworkBitmap !== lastMetadataArtwork

        // 只在曲目、时长、封面或主标题（歌词行）变化时写元数据，
        // 避免每秒重复 setMetadata 触发系统媒体卡片重建。
        if (songKey != lastMetadataSongKey ||
            duration != lastMetadataDuration ||
            title != lastMetadataTitle ||
            artworkChanged
        ) {
            // 同一首歌里只有歌词换行时，在上一份元数据副本上改文本键，
            // 不再把封面位图重新塞进新 metadata：大图跨进程传输是逐行刷新的主要开销。
            val textOnly = !artworkChanged && song != null &&
                songKey == lastMetadataSongKey && duration == lastMetadataDuration
            lastMetadataSongKey = songKey
            lastMetadataDuration = duration
            lastMetadataTitle = title
            lastMetadataArtwork = artworkBitmap

            val existing = if (textOnly) lastMetadata else null
            val builder = if (existing != null) {
                MediaMetadataCompat.Builder(existing)
            } else {
                MediaMetadataCompat.Builder()
            }
            if (song != null) {
                val subtitle = displaySubtitle(song)
                builder
                    // 固定 mediaId：同一会话内不因换歌换 ID，系统媒体卡片按更新而不是重新加载
                    .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, MEDIA_ID)
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
                    .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.album)
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration)
                // 只写 ALBUM_ART：系统媒体卡片与锁屏读的就是这个键，
                // 再写一份 ART 只是让同一张位图跨进程多传一遍。
                if (existing == null) {
                    artworkBitmap?.let { builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) }
                }
            }
            val built = builder.build()
            lastMetadata = built
            session.setMetadata(built)
            updateNotification()
        }

        val state = when {
            isPlaying -> PlaybackStateCompat.STATE_PLAYING
            song != null -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_NONE
        }
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_SEEK_TO or
                        PlaybackStateCompat.ACTION_STOP
                )
                .setState(state, positionMs, if (isPlaying) 1f else 0f)
                .build()
        )
        refreshNotificationProgress()
    }

    /**
     * 通知进度条只在百分比变化时重建通知：
     * 有 1s 的会话定时器兜底，但没必要每秒都发一条新通知。
     */
    private fun refreshNotificationProgress() {
        if (!foregroundStarted || currentSong == null) return
        val percent = notificationProgress()
        if (percent < 0 || percent == lastNotifiedProgress) return
        updateNotification()
    }

    /** 通知里的播放进度（0..100）；时长未知时返回 -1，表示不显示进度条。 */
    private fun notificationProgress(): Int {
        val duration = durationMs
        if (duration <= 0L) return -1
        return (positionMs * 100 / duration).toInt().coerceIn(0, 100)
    }

    private val sessionTicker = object : Runnable {
        override fun run() {
            if (!isPlaying || released) return
            // 唤醒锁带 10 分钟超时，播放中每秒续期：超过 10 分钟的长曲目
            // 不会在中途因锁到期而随系统休眠停住
            acquireWakeLock()
            persistPlaybackStateThrottled()
            updateSessionState()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private fun startSessionTicker() {
        mainHandler.removeCallbacks(sessionTicker)
        if (isPlaying) mainHandler.postDelayed(sessionTicker, 1000L)
        syncLyricTicker()
    }

    private fun stopSessionTicker() {
        mainHandler.removeCallbacks(sessionTicker)
        stopLyricTicker()
    }

    /**
     * 通知栏歌词节拍器：每 [LYRIC_TICK_MS] 看一次当前歌词行，
     * 只有换行（且距上次写入超过 [LYRIC_MIN_WRITE_MS]）才真正重写元数据。
     * 开关关闭或暂停时不再排队，彻底停止更新。
     */
    private val lyricTicker = object : Runnable {
        override fun run() {
            if (released || !isPlaying) return
            refreshLyricTitle()
            if (released || !isPlaying || !AppSettings.lyricNotification(this@PlaybackService)) return
            mainHandler.postDelayed(this, LYRIC_TICK_MS)
        }
    }

    private fun syncLyricTicker() {
        mainHandler.removeCallbacks(lyricTicker)
        if (released || !isPlaying || !AppSettings.lyricNotification(this)) return
        mainHandler.postDelayed(lyricTicker, LYRIC_TICK_MS)
    }

    private fun stopLyricTicker() {
        mainHandler.removeCallbacks(lyricTicker)
    }

    /** 主标题与上次写入的不同才更新，同一行内不做任何写入。 */
    private fun refreshLyricTitle() {
        val song = currentSong ?: return
        if (displayTitle(song) == lastMetadataTitle) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastLyricWriteElapsed < LYRIC_MIN_WRITE_MS) return
        lastLyricWriteElapsed = now
        updateSessionState()
    }

    private val lyricNotificationListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AppSettings.KEY_LYRIC_NOTIFICATION) {
                mainHandler.post { onLyricNotificationSettingChanged() }
            }
        }

    /**
     * 设置页切换开关后立即生效：
     * 打开就换上当前歌词行，关闭就还原歌名与歌手，并停掉节拍器。
     */
    private fun onLyricNotificationSettingChanged() {
        if (released) return
        lastMetadataTitle = null
        updateSessionState()
        syncLyricTicker()
    }

    // ---------------- 通知 ----------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * 进入前台。每次收到启动命令都重新调用 startForeground：
     * Android 8+ 要求 startForegroundService 后 5 秒内必须 startForeground，
     * 重复调用是幂等的，同时能刷新通知（MIUI 上避免后台被杀）。
     *
     * 失败不能吞掉：服务若以为自己在前台、实际没进前台，会被系统直接回收，
     * 表现为「放着放着突然没声、通知也消失」。所以失败一律记录并反馈界面，
     * 同时暂停播放，不留下一个「以为在前台其实不是」的服务。
     */
    private fun startForegroundSafely() {
        if (released) return
        val notificationBlocked = !canPostNotifications()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
            )
            foregroundStarted = true
            foregroundFailureReported = false
            lastNotifiedProgress = notificationProgress()
            if (notificationBlocked && !notificationBlockedWarned) {
                notificationBlockedWarned = true
                Log.w(TAG, "startForeground: notification permission missing, notification hidden")
                listener?.onPlaybackError(getString(R.string.foreground_notification_hidden))
            }
        } catch (error: Exception) {
            // 已经进入前台时刷新通知失败：原来的前台通知仍然有效，
            // 不改变状态也不打断播放，只留日志。
            if (foregroundStarted) {
                Log.w(TAG, "startForeground refresh failed: error=${error.javaClass.simpleName}", error)
                return
            }
            foregroundStarted = false
            val reasonRes = describeForegroundFailure(error)
            Log.e(
                TAG,
                "startForeground failed: reason=${getString(reasonRes)} " +
                    "error=${error.javaClass.simpleName}(${error.message}) " +
                    "type=mediaPlayback sdk=${Build.VERSION.SDK_INT} " +
                    "notificationPermission=${if (notificationBlocked) "missing" else "granted"}",
                error
            )
            // 同一轮播放只处理一次：避免 onStartCommand 与 play() 连续调用时重复暂停/提示
            if (foregroundFailureReported) return
            foregroundFailureReported = true
            listener?.onPlaybackError(getString(reasonRes))
            // 放到调用方之后执行：play()/startCurrent() 里还有收尾动作，
            // 先把它们走完再暂停，避免看门狗、节拍器被重新排上
            mainHandler.post { pauseAfterForegroundFailure() }
        }
    }

    /** 通知权限是否允许展示播放通知；Android 13 以下默认允许。 */
    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 前台启动失败的常见原因：
     * 缺少前台服务权限（SecurityException）、服务类型不被接受
     * （Missing/InvalidForegroundServiceType）、后台启动限制
     * （ForegroundServiceStartNotAllowedException，省电策略或后台限制触发）。
     * 这些异常类只在较新系统上存在，这里按类名判断，避免低版本加载失败。
     */
    private fun describeForegroundFailure(error: Exception): Int {
        val name = error.javaClass.simpleName
        return when {
            error is SecurityException -> R.string.foreground_failed_permission_denied
            name == "ForegroundServiceStartNotAllowedException" ->
                R.string.foreground_failed_background_restricted
            name == "MissingForegroundServiceTypeException" ||
                name == "InvalidForegroundServiceTypeException" -> R.string.foreground_failed_type_mismatch
            else -> R.string.foreground_failed_unknown
        }
    }

    /**
     * 前台状态已丢失：暂停播放而不是继续偷偷放音。
     * 暂停会顺带保存进度并撤掉节拍器/唤醒锁，界面仍可从暂停处恢复；
     * 用户再次点播放时会重新尝试进入前台。
     */
    private fun pauseAfterForegroundFailure() {
        if (released) return
        if (currentSong == null) {
            // 没有可播放内容：不在后台留一个非前台的空服务实例
            stopSelf()
            return
        }
        pause()
    }

    private fun updateNotification() {
        if (released) return
        // 队列为空（没有当前曲目）时移除通知，避免残留一条点了没反应的通知
        if (currentSong == null) {
            runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }
            lastNotifiedProgress = -1
            return
        }
        if (!foregroundStarted) return
        if (!canPostNotifications()) return
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        }
        lastNotifiedProgress = notificationProgress()
    }

    /** 读取内嵌封面：曲目变化时读一次，读完再刷新媒体会话与通知。 */
    private fun requestArtwork(song: Song?) {
        val key = song?.stableKey
        if (key == artworkKey) return
        artworkKey = key
        artworkBitmap = null
        if (song == null) return
        val path = song.path
        val uri = song.uri
        runCatching {
            bgExecutor.execute {
                val bytes = ArtworkReader.read(this, path, uri)
                val bitmap = bytes?.let { decodeArtwork(it) }
                mainHandler.post {
                    if (released || artworkKey != key) return@post
                    artworkBitmap = bitmap
                    // 封面引用变化会触发一次完整元数据写入，无需再清空曲目缓存
                    updateSessionState()
                }
            }
        }
    }

    /**
     * 封面解码：最长边压到 [ARTWORK_MAX_PX] 以内，无透明通道时用 RGB_565。
     * 320px RGB_565 约 200KB，而原来 720px ARGB_8888 约 2MB；
     * 这张图要同时进媒体元数据与通知 largeIcon，都会跨进程传一遍，体积必须压住。
     */
    private fun decodeArtwork(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        // 解码器只认 2 的幂的采样率，先取最接近目标且不把图缩到目标以下的档位
        while (longest / (sample * 2) >= ARTWORK_MAX_PX) sample *= 2
        val hasAlpha = bounds.outMimeType == "image/png" || bounds.outMimeType == "image/webp"
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (hasAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val decoded = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }.getOrNull() ?: return null
        val decodedLongest = maxOf(decoded.width, decoded.height)
        if (decodedLongest <= ARTWORK_MAX_PX) return decoded
        // 降采样后仍超出上限（如 1000px 只降到 500px）：再等比缩到目标尺寸
        val scale = ARTWORK_MAX_PX.toFloat() / decodedLongest
        val width = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val height = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = runCatching {
            Bitmap.createScaledBitmap(decoded, width, height, true)
        }.getOrNull() ?: return decoded
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun buildNotification(): Notification {
        val song = currentSong
        val playing = isPlaying
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(song?.let { displayTitle(it) } ?: getString(R.string.not_playing))
            .setContentText(song?.let { displaySubtitle(it) }.orEmpty())
            .setContentIntent(openAppIntent())
            // 复用缓存的位图引用，不重新解码/缩放；系统更新通知时不会复制像素
            .setLargeIcon(artworkBitmap)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setShowWhen(false)

        // 进度条：只在能拿到时长时显示，未知时长不画（避免卡在 0）
        val percent = notificationProgress()
        if (percent >= 0) builder.setProgress(100, percent, false)

        // 上一首不可用时不显示该按钮，避免点了没反应
        val compact = ArrayList<Int>()
        if (canPrevious) {
            compact.add(compact.size)
            builder.addAction(
                R.drawable.ic_skip_previous,
                getString(R.string.previous),
                serviceAction(ACTION_PREVIOUS)
            )
        }
        compact.add(compact.size)
        builder.addAction(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            getString(if (playing) R.string.pause else R.string.play),
            serviceAction(ACTION_TOGGLE)
        )
        compact.add(compact.size)
        builder.addAction(
            R.drawable.ic_skip_next,
            getString(R.string.next),
            serviceAction(ACTION_NEXT)
        )
        compact.add(compact.size)
        builder.addAction(
            R.drawable.ic_stop,
            getString(R.string.notification_stop),
            serviceAction(ACTION_STOP)
        )

        val style = MediaStyle()
            .setShowActionsInCompactView(*compact.take(3).toIntArray())
        mediaSession?.let { style.setMediaSession(it.sessionToken) }
        builder.setStyle(style)
        return builder.build()
    }

    private fun serviceAction(action: String): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 1001
        /** 媒体元数据固定 ID：同一播放会话内不随歌曲变化，系统媒体卡片只做更新。 */
        private const val MEDIA_ID = "smplayer-media"
        const val ACTION_SLEEP_FINISHED = "com.sanwer.smplayer.action.SLEEP_FINISHED"
        const val ACTION_TOGGLE = "com.sanwer.smplayer.action.TOGGLE"
        const val ACTION_PREVIOUS = "com.sanwer.smplayer.action.PREVIOUS"
        const val ACTION_NEXT = "com.sanwer.smplayer.action.NEXT"
        const val ACTION_STOP = "com.sanwer.smplayer.action.STOP"
        /** 清除上次播放（队列快照与进度），由设置页触发。 */
        const val ACTION_CLEAR_STATE = "com.sanwer.smplayer.action.CLEAR_STATE"
        const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val TAG = "SMPlayerPlayback"
        /** 可识别的音频扩展名；其它扩展名直接按“不支持的格式”提示。 */
        private val SUPPORTED_EXTENSIONS = setOf(
            "mp3", "flac", "ape", "alac", "m4a", "m4b", "aac", "ogg", "oga", "opus",
            "wav", "aiff", "aif", "tta", "dsf", "dff", "wv", "mpc", "wma", "mp2", "ac3"
        )
        /** 播放中写盘间隔（毫秒）；暂停、切曲、离开界面时另有一次立即写盘。 */
        private const val PERSIST_INTERVAL_MS = 7000L
        /** 通知栏歌词的检查间隔（毫秒）：只做一次二分查找，不写任何东西。 */
        private const val LYRIC_TICK_MS = 200L
        /** 通知栏歌词两次写入媒体卡片的最短间隔，防止短句连发时刷爆系统通知。 */
        private const val LYRIC_MIN_WRITE_MS = 300L
        /** 封面缩略图最长边（像素）：通知与锁屏都不需要更大的图。 */
        private const val ARTWORK_MAX_PX = 320
        /** duck 时压低到的音量百分比（相对用户原音量）。 */
        private const val DUCK_VOLUME_PERCENT = 20
        /** 连续播放失败达到该次数就停止播放。 */
        private const val MAX_CONSECUTIVE_ERRORS = 3
        /** 起播后多久仍无进度就判定为打不开（毫秒）。 */
        private const val STALL_TIMEOUT_MS = 3500L
        /** 上一首：播放超过该位置先回到本曲开头。 */
        private const val PREVIOUS_RESTART_MS = 3000L
        private const val STATE_PREFS = "playback_state"
        private const val KEY_LAST_SONG = "last_song"
        private const val KEY_LAST_POSITION = "last_position"
        private const val KEY_QUEUE = "queue"
        private const val KEY_SLEEP_END_WALL = "sleep_end_wall"
        private const val KEY_SLEEP_PENDING_STOP = "sleep_pending_stop"
    }
}

/**
 * 播放队列的磁盘格式：只存重建列表和播放所需的字段。
 * 稳定标识（路径或 content URI）由 [Song.stableKey] 派生，用于恢复后与媒体库对账。
 */
private object QueueCodec {

    fun encode(list: List<Song>): String {
        val array = JSONArray()
        for (song in list) {
            array.put(
                JSONObject()
                    .put("id", song.id)
                    .put("title", song.title)
                    .put("artist", song.artist)
                    .put("album", song.album)
                    .put("duration", song.durationMs)
                    .put("uri", song.uri.toString())
                    .put("path", song.path)
                    .put("track", song.trackNumber)
                    .put("lyrics", song.hasLyrics)
                    .put("embeddedLyrics", song.hasEmbeddedLyrics)
            )
        }
        return array.toString()
    }

    fun decode(json: String): List<Song> = runCatching {
        val array = JSONArray(json)
        val out = ArrayList<Song>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val uri = item.optString("uri")
            if (uri.isEmpty()) continue
            out.add(
                Song(
                    id = item.optLong("id"),
                    title = item.optString("title"),
                    artist = item.optString("artist"),
                    album = item.optString("album"),
                    durationMs = item.optLong("duration"),
                    uri = Uri.parse(uri),
                    path = item.optString("path"),
                    trackNumber = item.optInt("track"),
                    hasLyrics = item.optBoolean("lyrics"),
                    hasEmbeddedLyrics = item.optBoolean("embeddedLyrics")
                )
            )
        }
        out
    }.getOrDefault(emptyList())
}
