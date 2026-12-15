package com.sanwer.smplayer

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.ColorDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.SimpleAdapter
import android.widget.TextView
import android.widget.Toast
import android.widget.PopupWindow
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.sanwer.smplayer.databinding.ActivityMainBinding
import com.sanwer.smplayer.databinding.DialogPrivacyConsentBinding
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: SongAdapter

    /** 原始扫描列表（未过滤），用于搜索恢复。 */
    private var allSongs: List<Song> = emptyList()
    /** 当前展示列表（可能被搜索过滤）。 */
    private var songs: List<Song> = emptyList()
    /** 播放队列：与展示列表解耦，搜索/排序都不会改变它。 */
    private var queueSongs: List<Song> = emptyList()
    private var service: PlaybackService? = null
    private var bound = false
    private var scanning = false
    /** 当前扫描任务；取消扫描时直接取消它。 */
    private var scanJob: Job? = null
    private var permissionRequested = false
    private var userSeeking = false
    private var currentSearch: String = ""
    /** 拼音首字母缓存：文本 → 首字母串，避免每次输入都重算整张列表。后台过滤线程也会读写。 */
    private val initialsCache = ConcurrentHashMap<String, String>()

    /** 搜索请求序号：后台算完后只认最新一次，早先的结果直接丢弃。 */
    private val searchGate = SearchRequestGate()
    /** 正在后台计算的搜索；新输入到来时取消旧的。 */
    private var searchJob: Job? = null
    /** 输入停顿后才真正过滤：连续输入期间只保留最后一次。 */
    private val searchDebounce = Runnable { applySearch() }

    /** 时间行与上/下一首标签的最近内容，宽度变化后按新宽度重新适配。 */
    private var labelCurrent: Song? = null
    private var labelPrev: Song? = null
    private var labelNext: Song? = null

    /** 被"从列表移除"的歌曲（稳定 key），持久化保存，重新扫描与重启后仍然隐藏。 */
    private val hiddenSongs = HashSet<String>()

    private var pendingWriteAction: (() -> Unit)? = null
    /** 授权媒体目录后要继续执行的动作（重命名等写操作）。 */
    private var pendingDirAction: (() -> Unit)? = null
    /** 系统写授权通过后要继续的标签写入。 */
    private var pendingTagWrite: (() -> Unit)? = null
    private var pendingDeleteSong: Song? = null
    /** 上一次显示的睡眠剩余分钟数，用于避免菜单标题频繁刷新。 */
    private var lastSleepMinutes = -1L
    /** 通知权限提示每次进程只弹一次，避免反复打扰。 */
    private var notificationPromptShown = false

    /** 扫描范围弹窗中显示当前目录的视图；弹窗关闭后置空。 */
    private var scanDirLabelView: TextView? = null

    private val repository by lazy { MusicRepository(this) }
    /** 歌词显示开关；默认关闭，关闭后只影响播放卡片，列表里的“词”标记照旧。 */
    private var lyricsEnabled = false
    /** 列表排序方式，默认按标题（与历史行为一致）。 */
    private var sortMode = SortMode.TITLE
    private var sortDescending = false
    /** 本次打开应用是否还需自动播放（仅冷启动时生效，回到前台不重复触发）。 */
    private var autoPlayPending = false

    /** 是否已同意当前版本隐私政策；未同意时权限、扫描与播放服务全部不启动。 */
    private var privacyAccepted = false
    /** 已应用的强调色；设置页改成别的配色后，回到本页重建一次界面。 */
    private var accentMode = AccentMode.PURPLE
    /** 歌词设置快照：只有变化时才重配视图或重读歌词。 */
    private var lyricSizeSp = AppSettings.DEFAULT_LYRIC_TEXT_SIZE_SP
    private var lyricOffsetMs = 0L
    private var lyricEmbedded = true
    private var lyricKaraoke = true
    private var lyricPalette = LyricPalette.ACCENT
    /** 最近一次扫描进度，用于状态行显示「当前/总数」。 */
    private var scanDone = 0
    private var scanTotal = 0
    /** 上次绑定时封面缓存的代次；设置页清空缓存后返回，需要重新绑定可见行。 */
    private var artworkCacheGeneration = 0
    /** 是否已经历过首次 onResume；用于区分冷启动与从其它页面返回。 */
    private var resumedOnce = false
    private val handler = Handler(Looper.getMainLooper())

    /** 目标行高：按它把列表可视高度分成整数行。52dp 在本机（411×855dp）正好落到 12 行。 */
    private val targetRowHeightPx by lazy {
        (TARGET_ROW_HEIGHT_DP * resources.displayMetrics.density).toInt()
    }
    /** 程序触发的整行吸附正在进行：紧随其后的 IDLE 不再吸附一次，避免来回抖。 */
    private var snappingList = false
    /** 行高同步已排队，避免同一次布局里重复 post。 */
    private var rowSyncPending = false

    /** 播放中每 250ms 刷新进度与歌词；暂停时立刻停下，界面改由状态回调驱动。 */
    private val progressTicker = object : Runnable {
        override fun run() {
            val s = service
            if (s?.isPlaying == true) {
                updateProgress()
                updateSleepMenuTitle()
                handler.postDelayed(this, PROGRESS_INTERVAL_MS)
                return
            }
            // 暂停：只保留睡眠倒计时的低频刷新，避免空转刷新界面
            updateSleepMenuTitle()
            if ((s?.sleepRemainingMinutes ?: 0L) > 0L) {
                handler.postDelayed(this, SLEEP_TITLE_INTERVAL_MS)
            }
        }
    }

    /** 按当前播放状态启停进度刷新。 */
    private fun syncProgressTicker() {
        handler.removeCallbacks(progressTicker)
        val s = service
        if (s?.isPlaying == true || (s?.sleepRemainingMinutes ?: 0L) > 0L) {
            handler.post(progressTicker)
        }
    }

    private val sleepReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PlaybackService.ACTION_SLEEP_FINISHED) {
                finishAffinity()
            }
        }
    }

    private val playbackListener = object : PlaybackService.Listener {
        override fun onPlaybackStateChanged() {
            renderState()
            updateProgress()
            updateSleepMenuTitle()
            syncProgressTicker()
        }

        override fun onPlaybackError(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? PlaybackService.LocalBinder ?: return
            val connected = local.service
            service = connected
            connected.listener = playbackListener

            if (songs.isEmpty() && connected.songs.isNotEmpty()) {
                allSongs = connected.songs
                queueSongs = connected.songs
                cancelPendingSearch()
                songs = applyFilter(allSongs, currentSearch)
                adapter.submitList(songs)
                updateEmptyState()
                updateListMeta()
            }
            connected.setShuffle(savedShuffle())
            connected.setRepeat(savedRepeat())
            // 还没扫出列表时不要用空队列覆盖服务恢复出来的队列
            if (songs.isNotEmpty()) syncPlaylist()
            renderState()
            updateProgress()
            syncProgressTicker()
            maybeAutoPlay()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.listener = null
            service = null
            renderState()
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasAudioPermission()) {
                startScan()
                maybePromptNotificationPermission()
            } else {
                updateEmptyState()
            }
        }

    private val writePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingWriteAction
            pendingWriteAction = null
            if (granted) {
                action?.invoke()
            } else {
                Toast.makeText(this, R.string.rename_need_permission, Toast.LENGTH_LONG).show()
            }
        }

    private val tagWriteConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val action = pendingTagWrite
            pendingTagWrite = null
            if (result.resultCode == RESULT_OK) {
                action?.invoke()
            } else {
                Toast.makeText(this, R.string.media_info_write_denied, Toast.LENGTH_LONG).show()
            }
        }

    private val deleteRequestLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            val target = pendingDeleteSong
            pendingDeleteSong = null
            if (result.resultCode == RESULT_OK) {
                target?.let {
                    deleteLyricsBeside(it)
                    dropFromList(it)
                }
                startScan(fromUser = false)
            }
        }

    private val directoryPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@registerForActivityResult
            // 选中的目录同时也是「媒体目录」授权：同名 .lrc 之后都从这里读
            MediaDirAccess.saveGrant(this, uri)
            val filter = ScanFilter.fromTreeUri(uri)
            if (filter == null) {
                Toast.makeText(this, R.string.dir_invalid, Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            // 范围选择只写这一处状态；是否立即扫描由调用方决定
            AppSettings.setScanFilter(this, filter)
            clearHiddenSongs()
            val labelView = scanDirLabelView
            if (labelView != null) {
                labelView.text = currentDirText()
            } else {
                startScan()
            }
        }

    /** 选择「媒体目录」：Android 11 起 .lrc 这类非媒体文件只能经授权目录访问。 */
    private val mediaDirPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val action = pendingDirAction
            pendingDirAction = null
            if (uri == null) return@registerForActivityResult
            if (!MediaDirAccess.saveGrant(this, uri)) {
                Toast.makeText(this, R.string.media_dir_grant_failed, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            Toast.makeText(this, R.string.media_dir_granted, Toast.LENGTH_SHORT).show()
            refreshLyricsAvailability()
            action?.invoke()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 强调色是主题叠加，必须在解析布局前应用
        theme.applyStyle(AppSettings.accentMode(this).overlayRes, true)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = SongAdapter(
            onClick = { position -> playFromList(position) },
            onLongClick = { position, row -> showSongMenu(position, row) }
        )
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        binding.list.setHasFixedSize(true)
        // 行内局部刷新（封面、播放状态、歌词标记）只带 payload，本来就不需要「变化动画」；
        // 留着它会让每次刷新都新建一个 ViewHolder 做交叉淡入淡出，滚动时行内内容看起来忽上忽下。
        (binding.list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.listScrollBar.attach(binding.list)
        setupListRowFit()
        artworkCacheGeneration = SongAdapter.artworkCacheGeneration()

        setupToolbar()
        setupControls()
        privacyAccepted = AppSettings.privacyAccepted(this)
        lyricsEnabled = AppSettings.lyricsEnabled(this)
        sortMode = AppSettings.sortMode(this)
        sortDescending = AppSettings.sortDescending(this)
        if (privacyAccepted) hiddenSongs.addAll(AppSettings.hiddenSongs(this))
        if (privacyAccepted) autoPlayPending = AppSettings.autoPlay(this)
        accentMode = AppSettings.accentMode(this)
        lyricSizeSp = AppSettings.lyricTextSizeSp(this)
        lyricOffsetMs = AppSettings.lyricOffsetMs(this)
        lyricEmbedded = AppSettings.lyricEmbedded(this)
        adapter.setEmbeddedLyricsEnabled(lyricEmbedded)
        lyricKaraoke = AppSettings.lyricKaraoke(this)
        lyricPalette = AppSettings.lyricPalette(this)
        applyAccentColors()
        applyLyricSettings()
        // 长按歌词区按曲调整偏移：每档 0.5 秒，有 .lrc 时写入文件
        binding.lyricArea.setOnLongClickListener {
            showLyricOffsetDialog()
            true
        }
        // 未授权媒体目录时，歌词区的提示本身就是入口
        binding.lyricHint.setOnClickListener { mediaDirPicker.launch(null) }
        updateSortMenuItem()
        updateEmptyState()
        updateListMeta()
        // 宽度确定后重新适配一次，避免首帧按未知宽度显示过长文本；只做一次，不长期占用布局回调
        binding.root.doOnPreDraw { refreshSongLabels() }

        if (!privacyAccepted) {
            showPrivacyConsentDialog()
        } else {
            startPlaybackAndScan()
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            sleepReceiver,
            IntentFilter(PlaybackService.ACTION_SLEEP_FINISHED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        syncProgressTicker()
        // 未同意隐私政策前不绑定播放服务，避免恢复播放队列与播放记录
        if (!privacyAccepted) return
        bindPlaybackService()
        if (hasAudioPermission()) maybePromptNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        // 强调色变化只能靠重建界面生效；先重建再跳过本次刷新
        if (AppSettings.accentMode(this) != accentMode) {
            recreate()
            return
        }
        if (!privacyAccepted) return
        // 设置页撤回隐私同意后，回到主界面立即恢复未同意状态
        if (privacyAccepted && !AppSettings.privacyAccepted(this)) {
            recreate()
            return
        }
        refreshLyricSettings()
        // 系统设置里可能已收回媒体目录授权，回到前台重新确认一次
        MediaDirAccess.invalidateGrantCache()
        updateLyricHint()
        // 设置页可能清空了封面缓存：重新绑定可见行，让旧缩略图真正释放并按需重读
        val cacheGeneration = SongAdapter.artworkCacheGeneration()
        if (cacheGeneration != artworkCacheGeneration) {
            artworkCacheGeneration = cacheGeneration
            adapter.notifyDataSetChanged()
        }
        // 首次 onResume 的扫描由首帧后的任务负责；之后返回界面时才补扫刚授权的场景
        val firstResume = !resumedOnce
        resumedOnce = true
        if (!firstResume && songs.isEmpty() && !scanning && hasAudioPermission()) {
            updateEmptyState()
            startScan(fromUser = false)
        }
    }

    override fun onStop() {
        super.onStop()
        service?.persistNow()
        handler.removeCallbacks(progressTicker)
        runCatching { unregisterReceiver(sleepReceiver) }
        service?.listener = null
        if (bound) {
            runCatching { unbindService(serviceConnection) }
            bound = false
        }
        service = null
    }

    override fun onDestroy() {
        // 界面销毁后没人消费扫描结果：置 false 让扫描循环尽快退出，
        // 否则每 10 首 post 一次进度、并持有 Activity 直到整轮扫完
        scanning = false
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------- 列表行高与整行吸附 ----------------

    /**
     * 注册行高同步与整行吸附：列表尺寸、数据变化时重算行高；
     * 翻页/松手（IDLE）与滚动条拖动结束（直接 scrollBy，不产生状态变化）时对齐行首。
     */
    private fun setupListRowFit() {
        binding.list.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) scheduleRowSync()
        }
        binding.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                when (newState) {
                    // 吸附动画被手指打断：清掉标记，这次滚动的松手照常吸附
                    RecyclerView.SCROLL_STATE_DRAGGING -> snappingList = false
                    RecyclerView.SCROLL_STATE_IDLE ->
                        if (snappingList) snappingList = false else snapListToRow()
                }
            }
        })
        binding.listScrollBar.onScrollEnd = { snapListToRow() }
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() = scheduleRowSync()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = scheduleRowSync()
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = scheduleRowSync()
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = scheduleRowSync()
            override fun onItemRangeMoved(from: Int, to: Int, count: Int) = scheduleRowSync()
        })
    }

    /** 行高变化要等这次布局结束再改行高，避免在布局过程中改动行尺寸。 */
    private fun scheduleRowSync() {
        if (rowSyncPending) return
        rowSyncPending = true
        binding.list.post {
            rowSyncPending = false
            if (isFinishing || isDestroyed) return@post
            syncListRowHeight()
        }
    }

    /**
     * 把列表可视高度均分成整数行：以目标行高为准算出完整行数，
     * 再把高度均分给这些行，余量留作底部内边距（列表 clipToPadding，滚动到底也只露整行）。
     * 行高以「最小高度」下发给行布局：系统字号调大时文字变高、行会跟着长，
     * 只减少每屏完整行数，不截断文字。
     */
    private fun syncListRowHeight() {
        val rv = binding.list
        val usable = rv.height - rv.paddingTop
        if (usable <= 0) return
        val rows = (usable / targetRowHeightPx).coerceAtLeast(1)
        val rowHeight = usable / rows
        val bottom = usable - rowHeight * rows
        if (adapter.rowMinHeightPx != rowHeight) {
            adapter.rowMinHeightPx = rowHeight
            if (adapter.itemCount > 0) adapter.notifyItemRangeChanged(0, adapter.itemCount)
        }
        if (rv.paddingBottom != bottom) {
            rv.setPadding(rv.paddingLeft, rv.paddingTop, rv.paddingRight, bottom)
        }
        if (rv.scrollState == RecyclerView.SCROLL_STATE_IDLE) snapListToRow()
    }

    /**
     * 把列表对齐到整行行首：顶部露出不足半行就回吸到本行行首，露出超过半行就吸到下一行行首。
     * 没有偏移、列表不可继续滚动（到顶/到底/不够一屏）时不动，不会跳回顶部。
     */
    private fun snapListToRow() {
        val rv = binding.list
        if (rv.isComputingLayout) return
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val row = lm.findViewByPosition(first) ?: return
        val rowHeight = row.height
        if (rowHeight <= 0) return
        val offset = row.top - rv.paddingTop
        val snapForward = offset <= -rowHeight / 2
        var dy = if (snapForward) rowHeight + offset else offset
        if (dy != 0 && !rv.canScrollVertically(dy)) {
            // 已到列表两端：反向吸附，宁可退半行，也不把半行留在顶部
            dy = if (snapForward) offset else rowHeight + offset
        }
        if (dy == 0 || !rv.canScrollVertically(dy)) return
        // 标记为程序化吸附：动画结束后的 IDLE 不再触发一次，避免来回抖动
        snappingList = true
        rv.smoothScrollBy(0, dy)
    }

    /** 搜索框底色跟随强调色（XML 里是固定色，运行时改成强调色的极淡版本）。 */
    private fun applyAccentColors() {
        binding.searchBar.backgroundTintList = ColorStateList.valueOf(ThemeColors.surface(this))
        binding.searchBar.backgroundTintMode = PorterDuff.Mode.SRC_IN
    }

    /** 按设置页选项配置歌词区：字号、配色与逐字染色开关。 */
    private fun applyLyricSettings() {
        val textColor = ContextCompat.getColor(this, R.color.song_title)
        val sung = if (lyricPalette == LyricPalette.PLAIN) textColor else ThemeColors.accent(this)
        binding.lyricArea.configure(
            sung = sung,
            unsung = textColor,
            preview = ContextCompat.getColor(this, R.color.lyric_preview),
            karaoke = lyricKaraoke,
            sizeSp = lyricSizeSp
        )
    }

    /** 从设置页返回时同步歌词选项；时间偏移与内嵌开关需要让服务重新读一次歌词。 */
    private fun refreshLyricSettings() {
        val enabled = AppSettings.lyricsEnabled(this)
        if (enabled != lyricsEnabled) {
            lyricsEnabled = enabled
            renderState()
            if (enabled) notifyLyricsUnavailable()
        }
        val size = AppSettings.lyricTextSizeSp(this)
        val karaoke = AppSettings.lyricKaraoke(this)
        val palette = AppSettings.lyricPalette(this)
        if (size != lyricSizeSp || karaoke != lyricKaraoke || palette != lyricPalette) {
            lyricSizeSp = size
            lyricKaraoke = karaoke
            lyricPalette = palette
            applyLyricSettings()
        }
        val offset = AppSettings.lyricOffsetMs(this)
        val embedded = AppSettings.lyricEmbedded(this)
        if (offset != lyricOffsetMs || embedded != lyricEmbedded) {
            lyricOffsetMs = offset
            lyricEmbedded = embedded
            // 列表「词」标记依赖读取开关：关闭后仅内嵌歌词的歌曲不再显示「词」
            adapter.setEmbeddedLyricsEnabled(embedded)
            service?.reloadLyrics()
        }
    }

    /**
     * 长按歌词区：按曲调整歌词偏移，每档 0.5 秒并显示当前值。
     * 有同名 .lrc 时写入其 offset 标签，没有或不可写时只在本机按歌曲记忆。
     */
    private fun showLyricOffsetDialog() {
        val s = service
        val song = s?.currentSong
        if (s == null || song == null) {
            Toast.makeText(this, R.string.not_playing, Toast.LENGTH_SHORT).show()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_lyric_offset, null)
        val valueView = view.findViewById<TextView>(R.id.lyricOffsetCurrent)
        val earlier = view.findViewById<View>(R.id.lyricOffsetEarlier)
        val later = view.findViewById<View>(R.id.lyricOffsetLater)
        val reset = view.findViewById<View>(R.id.lyricOffsetReset)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.lyric_offset_dialog_title)
            .setView(view)
            .setNegativeButton(R.string.rename_cancel, null)
            .create()

        var offset = s.lyricOffsetMs
        var busy = false
        fun render() {
            valueView.text = lyricOffsetLabel(this, offset)
        }
        fun setActionsEnabled(enabled: Boolean) {
            earlier.isEnabled = enabled
            later.isEnabled = enabled
            reset.isEnabled = enabled
        }
        fun apply(target: Long?) {
            if (busy) return
            busy = true
            setActionsEnabled(false)
            s.changeSongLyricOffset(song, target) { result ->
                busy = false
                if (isFinishing || isDestroyed) return@changeSongLyricOffset
                setActionsEnabled(true)
                offset = result.offsetMs
                render()
                val message = when {
                    // 失败优先于「已恢复默认」：清除标签失败时不能报成功
                    result.error != null -> getString(
                        R.string.lyric_offset_saved_local_failed,
                        lyricOffsetLabel(this, result.offsetMs),
                        result.error
                    )

                    result.reset -> getString(R.string.lyric_offset_reset_done)
                    result.storedInFile ->
                        getString(R.string.lyric_offset_saved_file, lyricOffsetLabel(this, result.offsetMs))

                    else ->
                        getString(R.string.lyric_offset_saved_local, lyricOffsetLabel(this, result.offsetMs))
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
        earlier.setOnClickListener {
            offset = (offset + LYRIC_OFFSET_STEP_MS)
                .coerceAtMost(AppSettings.MAX_SONG_LYRIC_OFFSET_MS)
            render()
            apply(offset)
        }
        later.setOnClickListener {
            offset = (offset - LYRIC_OFFSET_STEP_MS)
                .coerceAtLeast(-AppSettings.MAX_SONG_LYRIC_OFFSET_MS)
            render()
            apply(offset)
        }
        reset.setOnClickListener { apply(null) }
        render()
        dialog.show()
    }

    private fun setupToolbar() {
        binding.toolbar.inflateMenu(R.menu.main_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_privacy) {
                startActivity(Intent(this, PrivacyActivity::class.java))
                return@setOnMenuItemClickListener true
            }
            // 未同意隐私政策时只保留关于与退出，其余入口先引导阅读政策
            if (!privacyAccepted &&
                item.itemId != R.id.action_about &&
                item.itemId != R.id.action_exit_app
            ) {
                showPrivacyConsentDialog()
                return@setOnMenuItemClickListener true
            }
            when (item.itemId) {
                R.id.action_jump_current -> {
                    jumpToCurrentSong()
                    true
                }

                R.id.action_sort -> {
                    showSortDialog()
                    true
                }

                R.id.action_rescan -> {
                    // 扫描与选范围合并成一个入口：先选范围，点「确定」即开始扫描
                    showScanScopeDialog()
                    true
                }

                R.id.action_cancel_scan -> {
                    cancelScan()
                    true
                }

                R.id.action_rename_batch -> {
                    showRenameDialog()
                    true
                }

                R.id.action_sleep_mode -> {
                    showSleepDialog()
                    true
                }

                R.id.action_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }

                R.id.action_about -> {
                    startActivity(Intent(this, AboutActivity::class.java))
                    true
                }

                R.id.action_exit_app -> {
                    exitApp()
                    true
                }

                else -> false
            }
        }

        // 搜索框
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                binding.searchClear.visibility =
                    if (text.isEmpty()) View.GONE else View.VISIBLE
                currentSearch = text.trim()
                // 清空搜索要立刻生效（清空后往往紧接着定位当前歌曲），其余输入等停顿
                if (currentSearch.isEmpty()) {
                    applySearch()
                } else {
                    scheduleSearch()
                }
            }
        })
        binding.searchInput.setOnEditorActionListener { _: TextView?, actionId: Int, _: KeyEvent? ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                applySearch()
                true
            } else false
        }
        binding.searchClear.setOnClickListener { binding.searchInput.setText("") }
    }

    /** 输入停顿 [SEARCH_DEBOUNCE_MS] 后再过滤，连续输入不会每次都排一遍全库。 */
    private fun scheduleSearch() {
        handler.removeCallbacks(searchDebounce)
        handler.postDelayed(searchDebounce, SEARCH_DEBOUNCE_MS)
    }

    /**
     * 按当前搜索词在后台过滤并排序，序号最新的那次才更新列表；
     * 旧请求（输入更快时）算完但结果直接丢弃。
     */
    private fun applySearch(scrollToTop: Boolean = false) {
        handler.removeCallbacks(searchDebounce)
        val snapshot = allSongs
        val query = currentSearch
        val mode = sortMode
        val descending = sortDescending
        val seq = searchGate.begin()
        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                applyFilter(snapshot, query, mode, descending)
            }
            if (!searchGate.isCurrent(seq) || isFinishing || isDestroyed) return@launch
            showList(result, scrollToTop)
        }
    }

    /**
     * 立即在主线程重算列表：清空搜索后紧接着定位等必须马上拿到结果的场合，
     * 同时作废还没回来的后台搜索。
     */
    private fun showSongsNow() {
        cancelPendingSearch()
        showList(applyFilter(allSongs, currentSearch), scrollToTop = false)
    }

    /** 作废尚未落地的搜索：直接改写 [allSongs] 或需要立即同步结果前调用。 */
    private fun cancelPendingSearch() {
        handler.removeCallbacks(searchDebounce)
        searchJob?.cancel()
        searchJob = null
        searchGate.invalidate()
    }

    private fun showList(list: List<Song>, scrollToTop: Boolean) {
        songs = list
        if (scrollToTop) {
            // 列表重排后 RecyclerView 会跟着原首项跑到另一头，等差异计算完成再回顶部
            adapter.submitList(songs) { binding.list.scrollToPosition(0) }
        } else {
            adapter.submitList(songs)
        }
        updateEmptyState()
        updateListMeta()
        renderState()
    }

    /** 顶部排序按钮：弹出单选菜单，字段与升降序成对列出，当前项带选中标记。 */
    private fun showSortDialog() {
        val entries = SortMode.values().flatMap { mode -> listOf(mode to false, mode to true) }
        val labels = entries.map { (mode, desc) -> sortLabel(mode, desc) }.toTypedArray()
        val checked = entries.indexOfFirst { it.first == sortMode && it.second == sortDescending }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_sort)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                entries.getOrNull(which)?.let { (mode, desc) -> applySortMode(mode, desc) }
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    /** 排序菜单里的一项：字段 + 方向，如「标题（降序）」。 */
    private fun sortLabel(mode: SortMode, descending: Boolean): String = getString(
        R.string.sort_order_item,
        getString(mode.labelRes),
        getString(if (descending) R.string.sort_desc else R.string.sort_asc)
    )

    private fun applySortMode(mode: SortMode, descending: Boolean) {
        if (mode == sortMode && descending == sortDescending) return
        sortMode = mode
        sortDescending = descending
        AppSettings.setSortMode(this, mode)
        AppSettings.setSortDescending(this, descending)
        updateSortMenuItem()
        // 只影响展示顺序，不打断正在使用的播放队列
        applySearch(scrollToTop = true)
    }

    /** 排序按钮的标题（图标操作项的可读名称）跟随当前排序方式与方向。 */
    private fun updateSortMenuItem() {
        val item = binding.toolbar.menu.findItem(R.id.action_sort) ?: return
        item.title = getString(R.string.sort_current, sortLabel(sortMode, sortDescending))
    }

    private fun setupControls() {
        binding.btnPlay.setOnClickListener {
            val s = service ?: return@setOnClickListener
            if (songs.isEmpty()) return@setOnClickListener
            if (s.isPlaying) {
                s.pause()
            } else {
                ensurePlaybackService()
                s.play()
            }
        }
        binding.btnNext.setOnClickListener {
            val s = service ?: return@setOnClickListener
            if (songs.isEmpty()) return@setOnClickListener
            ensurePlaybackService()
            s.next()
        }
        binding.btnPrev.setOnClickListener {
            val s = service ?: return@setOnClickListener
            if (songs.isEmpty()) return@setOnClickListener
            ensurePlaybackService()
            s.previous()
        }
        binding.btnShuffle.setOnClickListener {
            val s = service ?: return@setOnClickListener
            val mode = s.shuffle.next()
            s.setShuffle(mode)
            AppSettings.setShuffleMode(this, mode)
            Toast.makeText(this, mode.labelRes, Toast.LENGTH_SHORT).show()
            renderState()
        }
        binding.btnRepeat.setOnClickListener {
            val s = service ?: return@setOnClickListener
            val mode = s.repeat.next()
            s.setRepeat(mode)
            AppSettings.setRepeatMode(this, mode)
            Toast.makeText(this, mode.labelRes, Toast.LENGTH_SHORT).show()
            renderState()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.timeCurrent.text = formatTime(progress.toLong())
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                userSeeking = false
                service?.seekTo(seekBar.progress.toLong())
            }
        })

        binding.emptyAction.setOnClickListener { onEmptyActionClick() }
    }

    /**
     * 绑定播放服务：服务创建时会恢复上次曲目、队列与睡眠状态，
     * 因此未同意隐私政策前不能调用。
     */
    private fun bindPlaybackService() {
        if (bound) return
        val intent = Intent(this, PlaybackService::class.java)
        runCatching { bindService(intent, serviceConnection, BIND_AUTO_CREATE) }
        bound = true
    }

    /** 首启隐私弹窗：标题、简要说明、完整政策入口与「同意并继续 / 不同意」。 */
    private fun showPrivacyConsentDialog() {
        val view = DialogPrivacyConsentBinding.inflate(layoutInflater)
        view.privacyPolicyLink.setOnClickListener {
            startActivity(Intent(this, PrivacyActivity::class.java))
        }
        MaterialAlertDialogBuilder(this)
            .setView(view.root)
            .setPositiveButton(R.string.privacy_agree) { _, _ -> onPrivacyAccepted() }
            .setNegativeButton(R.string.privacy_disagree, null)
            .show()
    }

    /** 记录同意结果与政策版本，再进入原有的初始化、权限申请与扫描流程。 */
    private fun onPrivacyAccepted() {
        if (privacyAccepted) return
        privacyAccepted = true
        AppSettings.setPrivacyAccepted(this)
        // 同意后才读取隐藏列表与自动播放等播放侧记录
        hiddenSongs.addAll(AppSettings.hiddenSongs(this))
        autoPlayPending = AppSettings.autoPlay(this)
        startPlaybackAndScan()
        updateEmptyState()
    }

    /** 同意后的正常启动路径：绑定播放服务、按现有分场景逻辑申请权限并自动首扫。 */
    private fun startPlaybackAndScan() {
        bindPlaybackService()
        if (hasAudioPermission()) {
            // 首扫放到首帧之后再触发，扫描与标签读取全部在 IO 线程，不阻塞进入界面
            binding.list.post {
                if (!isFinishing && !isDestroyed) {
                    // 首屏自动扫描不弹结果提示，避免每次启动都打扰
                    startScan(fromUser = false)
                }
            }
            maybePromptNotificationPermission()
        } else {
            // 首次使用先说明权限用途，避免直接弹系统弹窗
            requestPermissionsWithIntro()
        }
    }

    private fun ensurePlaybackService() {
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, PlaybackService::class.java)
            )
        }
    }

    /**
     * 扫描媒体库。[fromUser] 为 true 表示用户主动触发，扫描结束会提示找到的数量。
     * 扫描过程中显示「当前/总数」进度，并可从菜单取消。
     */
    private fun startScan(fromUser: Boolean = true) {
        if (!privacyAccepted) return
        if (scanning) return
        if (!hasAudioPermission()) {
            updateEmptyState()
            requestPermissions()
            return
        }
        scanning = true
        binding.scanProgress.visibility = View.VISIBLE
        binding.scanProgress.isIndeterminate = true
        binding.scanProgress.max = 1
        binding.scanProgress.progress = 0
        scanDone = 0
        scanTotal = 0
        updateScanMenu()
        updateListMeta()
        updateEmptyState()

        scanJob = lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    // 偏好读取（首次访问要读 XML）也放到 IO 线程，主线程只负责界面
                    val filter = AppSettings.scanFilter(this@MainActivity)
                    val minDurationMs = AppSettings.minDurationMs(this@MainActivity)
                    repository.scan(
                        filter = filter,
                        minDurationMs = minDurationMs,
                        onProgress = { done, total ->
                            handler.post { updateScanProgress(done, total) }
                        },
                        // 取消扫描后仓库尽快从循环里退出，不再继续读标签
                        isActive = { scanning }
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                finishScanWithError(error)
                return@launch
            }

            if (isFinishing || isDestroyed) return@launch
            finishScan(result, fromUser)
        }
    }

    /** 扫描进度：状态行显示「当前/总数」，进度条同步。 */
    private fun updateScanProgress(done: Int, total: Int) {
        if (!scanning) return
        // 目录级并发扫描的进度回调可能乱序到达，倒退的数字不显示
        if (done < scanDone) return
        scanDone = done
        scanTotal = total
        binding.scanProgress.isIndeterminate = total <= 0
        if (total > 0) {
            binding.scanProgress.max = total
            binding.scanProgress.progress = done
        }
        updateListMeta()
    }

    private fun finishScan(result: List<Song>, fromUser: Boolean) {
        // 已被取消：不要用中途结果覆盖当前列表
        if (!scanning) return
        scanning = false
        scanJob = null
        // 列表即将整体换掉：还在后台跑的搜索结果不能盖回来
        cancelPendingSearch()
        // 上次列表的拼音首字母缓存随本次扫描一起过期，避免长期累积
        initialsCache.clear()
        hideScanProgress()
        // 失效文件（改名/删除后的残留）已在扫描线程里剔除，这里只处理隐藏列表
        allSongs = if (hiddenSongs.isEmpty()) {
            result
        } else {
            result.filterNot { it.stableKey in hiddenSongs }
        }
        songs = applyFilter(allSongs, currentSearch)
        adapter.submitList(songs)
        rebuildQueue()
        syncPlaylist()
        updateEmptyState()
        updateListMeta()
        renderState()
        maybeAutoPlay()
        if (fromUser) {
            Toast.makeText(
                this,
                getString(R.string.scan_finished, allSongs.size),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun finishScanWithError(error: Exception) {
        scanning = false
        scanJob = null
        hideScanProgress()
        updateEmptyState()
        Toast.makeText(
            this,
            getString(
                R.string.scan_failed,
                error.message ?: error.javaClass.simpleName
            ),
            Toast.LENGTH_LONG
        ).show()
    }

    /** 取消扫描：立即收起进度并保留当前列表。 */
    private fun cancelScan() {
        if (!scanning) return
        scanning = false
        scanJob?.cancel()
        scanJob = null
        hideScanProgress()
        updateEmptyState()
        Toast.makeText(this, R.string.scan_cancelled, Toast.LENGTH_SHORT).show()
    }

    private fun hideScanProgress() {
        binding.scanProgress.visibility = View.GONE
        binding.scanProgress.isIndeterminate = true
        scanDone = 0
        scanTotal = 0
        updateScanMenu()
        updateListMeta()
    }

    /**
     * 列表状态行：扫描中显示「当前/总数」，扫描结束显示「共 N 首」，
     * 搜索时同时给出匹配数量，空列表则隐藏。
     */
    private fun updateListMeta() {
        val text = when {
            scanning && scanTotal > 0 -> getString(R.string.scan_progress, scanDone, scanTotal)
            scanning -> getString(R.string.scanning)
            allSongs.isEmpty() -> null
            currentSearch.isNotEmpty() ->
                getString(R.string.list_meta_search, songs.size, allSongs.size)

            else -> getString(R.string.list_meta_total, allSongs.size)
        }
        binding.listMeta.visibility = if (text == null) View.GONE else View.VISIBLE
        if (text != null && binding.listMeta.text.toString() != text) {
            binding.listMeta.text = text
        }
    }

    /** 扫描期间才出现「取消扫描」，「重新扫描」在扫描中禁用。 */
    private fun updateScanMenu() {
        binding.toolbar.menu.findItem(R.id.action_cancel_scan)?.isVisible = scanning
        binding.toolbar.menu.findItem(R.id.action_rescan)?.isEnabled = !scanning
    }

    // ---------------- 媒体库刷新 ----------------
    // 不做变化监听，改为每次启动 App 后在后台自动扫描一次（见 onCreate），
    // 需要时用户也可以从菜单手动「重新扫描」。少了观察者与数量对账，逻辑更容易预期。

    /**
     * 过滤 + 排序（纯计算，可在后台线程调用）：[mode]/[descending] 由调用方在主线程取好后传入，
     * 避免后台读到刚被改写的字段。
     */
    private fun applyFilter(
        list: List<Song>,
        query: String,
        mode: SortMode = sortMode,
        descending: Boolean = sortDescending
    ): List<Song> {
        val parsed = SongSearchQuery.of(query)
        val filtered = if (parsed == null) {
            list
        } else {
            list.filter { song ->
                SongSearch.matches(
                    title = song.title,
                    artist = song.artist,
                    album = song.album,
                    fileName = fileNameOf(song),
                    query = parsed,
                    initialsOf = ::initialsOf
                )
            }
        }
        return SongSort.sort(filtered, mode, descending)
    }

    /** 首字母换算有字符串编码开销，按文本缓存一份，避免每次输入都重算整张列表。 */
    private fun initialsOf(text: String): String {
        if (text.isEmpty()) return ""
        return initialsCache.getOrPut(text) { Pinyin.initials(text) }
    }

    /** 文件名（不含扩展名），用于按文件名搜索。 */
    private fun fileNameOf(song: Song): String =
        if (song.path.isEmpty()) "" else File(song.path).name.substringBeforeLast('.')

    /**
     * 重建播放队列：保留原有顺序与正在播放的上下文，新扫到的歌追加到末尾，
     * 已删除的歌自动剔除。切换排序或搜索都不会走到这里。
     */
    private fun rebuildQueue() {
        val previous = service?.songs?.takeIf { it.isNotEmpty() } ?: queueSongs
        if (previous.isEmpty()) {
            queueSongs = SongSort.sort(allSongs, sortMode, sortDescending)
            return
        }
        val byKey = allSongs.associateBy { it.stableKey }
        val kept = previous.mapNotNull { byKey[it.stableKey] }
        val keptKeys = kept.mapTo(HashSet()) { it.stableKey }
        val added = SongSort.sort(allSongs.filterNot { it.stableKey in keptKeys }, sortMode, sortDescending)
        queueSongs = kept + added
    }

    private fun syncPlaylist() {
        val s = service ?: return
        if (playlistMatches(s)) {
            // 曲目集合与顺序没变，但重新扫描可能更新了标题/专辑/歌词标记：
            // 同步进队列，避免播放卡与通知一直显示改名前的旧标签
            if (s.songs != queueSongs) s.updateQueueSongs(queueSongs)
            return
        }
        s.setQueue(queueSongs)
    }

    private fun playlistMatches(s: PlaybackService): Boolean {
        if (s.songs.size != queueSongs.size) return false
        return queueSongs.indices.all { s.songs[it].stableKey == queueSongs[it].stableKey }
    }

    private fun playFromList(position: Int) {
        val s = service ?: return
        val song = adapter.currentList.getOrNull(position) ?: return
        if (!playlistMatches(s)) s.setQueue(queueSongs)
        val index = s.songs.indexOfFirst { it.stableKey == song.stableKey }
        if (index < 0) return
        ensurePlaybackService()
        s.jumpToIndex(index)
    }

    /** 滚动到当前正在播放的歌曲位置；若被搜索过滤掉则先清空搜索。 */
    private fun jumpToCurrentSong() {
        val targetKey = service?.currentSong?.stableKey
        if (targetKey == null) {
            Toast.makeText(this, R.string.not_playing, Toast.LENGTH_SHORT).show()
            return
        }
        var position = adapter.currentList.indexOfFirst { it.stableKey == targetKey }
        if (position < 0 && currentSearch.isNotEmpty()) {
            binding.searchInput.setText("")
            // 清空搜索后要马上拿到完整列表来定位，不能等后台过滤结果
            showSongsNow()
            position = songs.indexOfFirst { it.stableKey == targetKey }
        }
        if (position < 0) {
            Toast.makeText(this, R.string.not_playing, Toast.LENGTH_SHORT).show()
            return
        }
        binding.list.scrollToPosition(position)
        binding.listScrollBar.post { binding.listScrollBar.sync() }
    }

    // ---------------- 睡眠模式 / 退出 ----------------

    /** 刷新菜单里的睡眠倒计时（无倒计时时显示纯文字）。 */
    private fun updateSleepMenuTitle() {
        val s = service
        val remaining = s?.sleepRemainingMinutes ?: 0L
        val waiting = s?.sleepWaitingTrackEnd == true
        // 等待当前曲目结束时没有分钟数，用 -1 与之区分
        val snapshot = if (waiting) -1L else remaining
        if (snapshot == lastSleepMinutes) return
        lastSleepMinutes = snapshot
        val item = binding.toolbar.menu.findItem(R.id.action_sleep_mode) ?: return
        item.title = when {
            waiting -> getString(R.string.sleep_menu_waiting_track_end)
            remaining > 0L -> getString(R.string.sleep_menu_remaining, remaining)
            else -> getString(R.string.action_sleep_mode)
        }
    }

    /**
     * 睡眠模式：预设 15/30/45/60 分钟，也可直接输入自定义分钟数；
     * 记住上次使用的时长，下次打开默认填回。
     */
    private fun showSleepDialog() {
        val s = service
        val view = layoutInflater.inflate(R.layout.dialog_sleep_timer, null)
        val input = view.findViewById<TextInputEditText>(R.id.sleepMinutes)
        val presets = view.findViewById<MaterialButtonToggleGroup>(R.id.sleepPresets)
        val finishTrack = view.findViewById<MaterialCheckBox>(R.id.sleepFinishTrack)
        finishTrack.isChecked = AppSettings.sleepFinishTrack(this)
        val presetValues = listOf(15, 30, 45, 60)
        val presetIds = listOf(
            R.id.sleepPreset15,
            R.id.sleepPreset30,
            R.id.sleepPreset45,
            R.id.sleepPreset60
        )

        val running = (s?.sleepRemainingMinutes ?: 0L) > 0L
        // 定时已到点、正在等当前曲目播完时也能从这里关闭
        val waiting = s?.sleepWaitingTrackEnd == true
        val remembered = if (running) {
            s!!.sleepRemainingMinutes.toInt()
        } else {
            AppSettings.sleepMinutes(this).takeIf { it > 0 } ?: DEFAULT_SLEEP_MINUTES
        }

        fun current(): Int = input.text?.toString()?.toIntOrNull() ?: remembered
        // 切换预设与手动输入互相联动，避免两边各自修改时不断互相触发
        var syncing = false
        fun apply(value: Int) {
            syncing = true
            input.setText(value.coerceIn(1, 999).toString())
            input.setSelection(input.text?.length ?: 0)
            syncing = false
        }
        fun syncPresetSelection() {
            val index = presetValues.indexOf(current())
            syncing = true
            if (index >= 0) {
                presets.check(presetIds[index])
            } else {
                presets.clearChecked()
            }
            syncing = false
        }

        apply(remembered)
        syncPresetSelection()

        presets.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || syncing) return@addOnButtonCheckedListener
            val index = presetIds.indexOf(checkedId)
            if (index >= 0) apply(presetValues[index])
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!syncing) syncPresetSelection()
            }
        })

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sleep_dialog_title)
            .setView(view)
            .setPositiveButton(R.string.sleep_start, null)
            .setNegativeButton(R.string.sleep_cancel, null)
        if (running || waiting) {
            builder.setNeutralButton(R.string.sleep_off) { _, _ ->
                s?.cancelSleepTimer()
                lastSleepMinutes = -1L
                updateSleepMenuTitle()
            }
        }

        val dialog = builder.create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val target = service
            if (target == null) {
                Toast.makeText(this, R.string.service_unavailable, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val minutes = current().coerceIn(1, 999)
            val waitTrackEnd = finishTrack.isChecked
            AppSettings.setSleepMinutes(this, minutes)
            AppSettings.setSleepFinishTrack(this, waitTrackEnd)
            target.setSleepTimer(minutes)
            lastSleepMinutes = -1L
            updateSleepMenuTitle()
            val message = when {
                waitTrackEnd -> getString(R.string.sleep_scheduled_finish_track, minutes)
                AppSettings.sleepAction(this) == SleepAction.PAUSE ->
                    getString(R.string.sleep_scheduled_pause, minutes)

                else -> getString(R.string.sleep_scheduled, minutes)
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
    }

    /** 退出应用：停止播放并关闭界面。 */
    private fun exitApp() {
        service?.stopPlayback()
        runCatching { stopService(Intent(this, PlaybackService::class.java)) }
        finishAffinity()
    }

    /** 设置了“打开应用自动播放”时，在列表与服务都就绪后开始播放一次。 */
    private fun maybeAutoPlay() {
        if (!autoPlayPending) return
        val s = service ?: return
        if (songs.isEmpty()) return
        autoPlayPending = false
        if (!s.isPlaying) {
            ensurePlaybackService()
            s.play()
        }
    }

    /** 启动时固定模式优先，否则沿用上次保存的顺序与循环。 */
    private fun savedShuffle(): ShuffleMode =
        AppSettings.startupPlayMode(this).shuffle ?: AppSettings.shuffleMode(this)

    private fun savedRepeat(): RepeatMode =
        AppSettings.startupPlayMode(this).repeat ?: AppSettings.repeatMode(this)

    private fun renderState() {
        val s = service
        val song = s?.currentSong
        val playing = s?.isPlaying == true
        val hasItems = songs.isNotEmpty()

        bindPlaybackText(song, s?.lyricFrame, s?.positionMs ?: 0L)
        binding.btnPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        binding.btnPlay.contentDescription = getString(if (playing) R.string.pause else R.string.play)
        binding.btnPlay.isEnabled = hasItems
        binding.btnPrev.isEnabled = hasItems && (s?.canPrevious == true)
        binding.btnNext.isEnabled = hasItems
        binding.seekBar.isEnabled = hasItems
        binding.btnShuffle.isEnabled = s != null
        binding.btnRepeat.isEnabled = s != null

        val shuffle = s?.shuffle ?: savedShuffle()
        binding.btnShuffle.setImageResource(shuffle.iconRes)
        binding.btnShuffle.contentDescription = getString(shuffle.labelRes)
        binding.btnShuffle.imageTintList = tint(
            shuffle == ShuffleMode.SHUFFLE
        )

        val repeat = s?.repeat ?: savedRepeat()
        binding.btnRepeat.setImageResource(repeat.iconRes)
        binding.btnRepeat.contentDescription = getString(repeat.labelRes)
        binding.btnRepeat.imageTintList = tint(repeat == RepeatMode.REPEAT_ONE)

        adapter.setPlayingId(song?.id)

        // 上下一首（没变就不重新测量文字宽度，避免每次进度刷新都重排）
        val newPrev = s?.prevSong
        val newNext = s?.nextSong
        if (newPrev != labelPrev || newNext != labelNext) {
            labelPrev = newPrev
            labelNext = newNext
            refreshSongLabels()
        }

        if (!userSeeking) {
            val duration = s?.durationMs ?: song?.durationMs ?: 0L
            applyProgress(s?.positionMs ?: 0L, duration)
        }
    }

    /** 模式按钮色调：激活为强调色，未激活为常规文本色。 */
    private fun tint(active: Boolean): ColorStateList = ColorStateList.valueOf(
        if (active) ThemeColors.accent(this) else ContextCompat.getColor(this, R.color.song_title)
    )

    private fun applyProgress(positionMs: Long, durationMs: Long) {
        val max = durationMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        binding.seekBar.max = max
        binding.seekBar.progress = positionMs.coerceIn(0L, max.toLong()).toInt()
        binding.timeCurrent.text = formatTime(positionMs)
        binding.timeTotal.text = formatTime(durationMs)
    }

    private fun updateProgress() {
        val s = service ?: return
        if (userSeeking) return
        // 上一首的可用性随播放位置变化（超过 3 秒可回到开头）
        binding.btnPrev.isEnabled = s.currentSong != null && s.canPrevious
        bindPlaybackText(s.currentSong, s.lyricFrame, s.positionMs)
        val duration = s.durationMs
        if (duration > 0L) applyProgress(s.positionMs, duration)
    }

    /** 开启歌词显示但当前歌曲没有歌词时给出提示，避免只看到按钮变色。 */
    private fun notifyLyricsUnavailable() {
        val s = service
        when {
            s?.currentSong == null ->
                Toast.makeText(this, R.string.not_playing, Toast.LENGTH_SHORT).show()

            !s.lyricsAvailable ->
                Toast.makeText(this, R.string.lyric_none_hint, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 曲名与作者固定在进度条下方居中显示；有歌词时交给 [LyricsView]：
     * 视口固定四行，整段歌词按播放进度像素级滚动，当前句逐字染色。
     */
    private fun bindPlaybackText(song: Song?, frame: LyricFrame?, positionMs: Long) {
        // 曲目变化时才重新适配标题宽度；进度刷新不触发文字测量
        if (song != labelCurrent) {
            labelCurrent = song
            refreshSongLabels()
        }
        updateLyricHint()
        if (!lyricsEnabled || frame == null) {
            binding.lyricArea.clear()
            binding.lyricArea.visibility = View.GONE
            return
        }
        binding.lyricArea.visibility = View.VISIBLE
        binding.lyricArea.bind(frame.lines, frame.index, frame.startMs, frame.endMs, positionMs)
    }

    /**
     * 歌词开关打开、当前歌曲又拿不到歌词，同时还没授权「媒体目录」时，
     * 在歌词区显示「选择媒体目录」入口（Android 11 起 .lrc 只能经授权目录读取）。
     */
    private fun updateLyricHint() {
        val s = service
        val show = lyricsEnabled && s?.currentSong != null && !s.lyricsAvailable &&
            MediaDirAccess.needsGrant(this)
        val target = if (show) View.VISIBLE else View.GONE
        if (binding.lyricHint.visibility != target) binding.lyricHint.visibility = target
    }

    /** 授权变化后重新判断每首歌有没有同名 .lrc，并让播放卡重读歌词。 */
    private fun refreshLyricsAvailability() {
        service?.reloadLyrics()
        val snapshot = allSongs
        if (snapshot.isEmpty()) {
            renderState()
            return
        }
        lifecycleScope.launch {
            val updated = withContext(Dispatchers.IO) {
                snapshot.map { it.copy(hasLyrics = Lyrics.sourceFor(this@MainActivity, it) != null) }
            }
            if (isFinishing || isDestroyed) return@launch
            allSongs = updated
            showSongsNow()
        }
    }

    /** 时间行与上/下一首标签统一按可用宽度适配。 */
    private fun refreshSongLabels() {
        binding.prevIcon.visibility = if (labelPrev != null) View.VISIBLE else View.GONE
        binding.nextIcon.visibility = if (labelNext != null) View.VISIBLE else View.GONE
        fitSongLabel(binding.songLine, "", labelCurrent, getString(R.string.not_playing))
        balanceBottomLabels()
        fitSongLabel(binding.prevSong, "", labelPrev, null)
        fitSongLabel(binding.nextSong, "", labelNext, null)
    }

    /**
     * 上/下一首默认等宽，一长一短时长的会被截断。只有一侧有内容时独占整行；
     * 两侧完整文本合计放得下时按所需宽度分配，让两边都完整显示；否则各占一半。
     */
    private fun balanceBottomLabels() {
        val row = binding.prevBox.parent as? ViewGroup ?: return
        val gap = (binding.nextBox.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.marginStart ?: 0
        val space = row.width - row.paddingStart - row.paddingEnd - gap
        if (space <= 0) return

        val hasPrev = labelPrev != null
        val hasNext = labelNext != null
        val prevNeed = labelNeedWidth(binding.prevSong, "", labelPrev)
        val nextNeed = labelNeedWidth(binding.nextSong, "", labelNext)
        val (prevWeight, nextWeight) = when {
            !hasPrev && !hasNext -> 1f to 1f
            !hasPrev -> 0f to 1f
            !hasNext -> 1f to 0f
            prevNeed + nextNeed <= space -> prevNeed to nextNeed
            else -> 1f to 1f
        }
        setLabelWeight(binding.prevBox, prevWeight)
        setLabelWeight(binding.nextBox, nextWeight)
    }

    private fun setLabelWeight(view: View, weight: Float) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.weight == weight) return
        lp.weight = weight
        view.layoutParams = lp
    }

    /** 该标签完整显示所需的宽度（含前面的小图标）。 */
    private fun labelNeedWidth(view: TextView, prefix: String, song: Song?): Float =
        if (song == null) 0f
        else view.paint.measureText(fullLabel(prefix, song)) + labelIconExtra

    /** 上一首/下一首图标占用的宽度：12dp 图标 + 4dp 间距。 */
    private val labelIconExtra: Int
        get() = (16 * resources.displayMetrics.density).toInt()

    /**
     * 「歌曲名 - 作者」放得下就完整显示；放不下退化为只显示歌曲名；
     * 仍放不下则保留歌曲名开头能显示的字并加省略号。
     */
    private fun fitSongLabel(view: TextView, prefix: String, song: Song?, placeholder: String?) {
        if (song == null) {
            setLabelText(view, placeholder.orEmpty())
            return
        }
        val available = view.width - view.paddingStart - view.paddingEnd
        val paint = view.paint
        val title = song.title
        val full = fullLabel(prefix, song)
        val text = when {
            available <= 0 -> full
            paint.measureText(full) <= available -> full
            paint.measureText(prefix + title) <= available -> prefix + title
            else -> {
                val ellipsis = "…"
                val budget = available - paint.measureText(prefix + ellipsis)
                val count = if (budget <= 0f) 0 else paint.breakText(title, true, budget, null)
                if (count <= 0) prefix + ellipsis
                else prefix + title.substring(0, count).trimEnd() + ellipsis
            }
        }
        setLabelText(view, text)
    }

    private fun fullLabel(prefix: String, song: Song): String =
        if (song.artist.isBlank()) prefix + song.title
        else prefix + getString(R.string.song_line, song.title, song.artist)

    private fun setLabelText(view: TextView, text: String) {
        if (view.text.toString() != text) view.text = text
    }

    private fun updateEmptyState() {
        val empty = songs.isEmpty()
        binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        if (!empty) return

        binding.emptyIcon.visibility = if (scanning) View.GONE else View.VISIBLE
        when {
            // 未同意隐私政策：界面照常可用，但不提示授权、不触发扫描
            !privacyAccepted -> {
                binding.emptyTitle.setText(R.string.privacy_gate_title)
                binding.emptyHint.setText(R.string.privacy_gate_hint)
                binding.emptyAction.setText(R.string.privacy_gate_action)
                binding.emptyAction.visibility = View.VISIBLE
            }

            scanning -> {
                binding.emptyTitle.setText(R.string.scanning)
                binding.emptyHint.text = ""
                binding.emptyAction.visibility = View.GONE
            }

            !hasAudioPermission() -> {
                binding.emptyTitle.setText(R.string.permission_title)
                binding.emptyHint.setText(R.string.permission_hint)
                binding.emptyAction.setText(R.string.grant_permission)
                binding.emptyAction.visibility = View.VISIBLE
            }

            // 搜索没有命中：说明总数与关键词，并提供清除入口
            currentSearch.isNotEmpty() && allSongs.isNotEmpty() -> {
                binding.emptyTitle.setText(R.string.search_no_result_title)
                binding.emptyHint.text =
                    getString(R.string.search_no_result_hint, allSongs.size, currentSearch)
                binding.emptyAction.setText(R.string.search_clear)
                binding.emptyAction.visibility = View.VISIBLE
            }

            else -> {
                binding.emptyTitle.setText(R.string.empty_title)
                binding.emptyHint.setText(R.string.empty_hint)
                binding.emptyAction.setText(R.string.action_rescan)
                binding.emptyAction.visibility = View.VISIBLE
            }
        }
    }

    private fun onEmptyActionClick() {
        if (!privacyAccepted) {
            showPrivacyConsentDialog()
            return
        }
        if (!hasAudioPermission()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                permissionRequested &&
                !shouldShowRequestPermissionRationale(audioPermission())
            ) {
                openAppSettings()
            } else {
                requestPermissions()
            }
            return
        }
        if (currentSearch.isNotEmpty() && allSongs.isNotEmpty()) {
            binding.searchInput.setText("")
            return
        }
        startScan()
    }

    private fun requestPermissions() {
        val permissions = mutableListOf(audioPermission())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionRequested = true
        permissionLauncher.launch(permissions.toTypedArray())
    }

    /** 首次使用先说明权限用途再申请，只说明一次；之后直接走系统权限弹窗。 */
    private fun requestPermissionsWithIntro() {
        if (AppSettings.permissionIntroShown(this)) {
            requestPermissions()
            return
        }
        AppSettings.setPermissionIntroShown(this, true)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.permission_intro_title)
            .setMessage(R.string.permission_intro_message)
            .setPositiveButton(R.string.permission_intro_grant) { _, _ -> requestPermissions() }
            .setNegativeButton(R.string.permission_intro_later, null)
            .show()
    }

    private fun audioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, audioPermission()) ==
            PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }
    }

    /** 通知权限（Android 13+ 才需要）。 */
    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    /** 通知权限被拒时给出明确提示，并提供一键跳转系统设置的入口；48 小时内不重复提示。 */
    private fun maybePromptNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (hasNotificationPermission() || notificationPromptShown) return
        if (!AppSettings.notificationPromptAllowed(this)) return
        notificationPromptShown = true
        AppSettings.markNotificationPrompt(this)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.notification_permission_title)
            .setMessage(R.string.notification_permission_message)
            .setPositiveButton(R.string.notification_permission_open) { _, _ ->
                openNotificationSettings()
            }
            .setNegativeButton(R.string.delete_cancel, null)
            .show()
    }

    /** 跳到本应用的通知设置页；个别系统没有该页面时退回应用详情页。 */
    private fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            openAppSettings()
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        if (!runCatching { startActivity(intent) }.isSuccess) openAppSettings()
    }

    // ---------------- 长按菜单 ----------------

    /** 长按歌曲：菜单锚定在被长按的那一行上，下方放不下时翻到行上方。 */
    private fun showSongMenu(position: Int, anchor: View) {
        val song = adapter.currentList.getOrNull(position) ?: return
        // 菜单打开期间把该行标为「单项选中」，关闭即恢复，只改行底色
        adapter.setSelectedId(song.id)
        val content = layoutInflater.inflate(R.layout.view_song_menu, null)
        val popup = PopupWindow(
            content,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            elevation = 8f * resources.displayMetrics.density
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setOnDismissListener { adapter.setSelectedId(null) }
        }
        content.findViewById<View>(R.id.menuPlayNext).setOnClickListener {
            popup.dismiss()
            addToQueue(song, playNext = true)
        }
        content.findViewById<View>(R.id.menuEnqueue).setOnClickListener {
            popup.dismiss()
            addToQueue(song, playNext = false)
        }
        content.findViewById<View>(R.id.menuMediaInfo).setOnClickListener {
            popup.dismiss()
            // 等菜单窗口完全收起再弹对话框，避免被同一次触摸的抬手事件立即关掉
            binding.root.post { showMediaInfo(song) }
        }
        content.findViewById<View>(R.id.menuRemove).setOnClickListener {
            popup.dismiss()
            removeFromList(song)
        }
        content.findViewById<View>(R.id.menuDeleteLyric).apply {
            visibility = if (song.hasLyrics) View.VISIBLE else View.GONE
            setOnClickListener {
                popup.dismiss()
                deleteLyrics(song)
            }
        }
        content.findViewById<View>(R.id.menuDelete).setOnClickListener {
            popup.dismiss()
            confirmDelete(song)
        }
        val location = popupLocation(anchor, content)
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, location[0], location[1])
    }

    /**
     * 菜单落点（屏幕坐标）：水平与行的左边缘对齐、右侧放不下时整体左移；
     * 垂直优先贴在行下方，下方空间不足则翻到行上方，都放不下时夹在屏幕内。
     */
    private fun popupLocation(anchor: View, content: View): IntArray {
        // 菜单是 wrap_content 的，先按内容量一次，才能算它会不会出屏
        content.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val metrics = resources.displayMetrics
        val margin = (8 * metrics.density).toInt()
        val screen = IntArray(2)
        anchor.getLocationOnScreen(screen)
        val width = content.measuredWidth
        val height = content.measuredHeight
        val x = (screen[0] + margin)
            .coerceAtMost(metrics.widthPixels - margin - width)
            .coerceAtLeast(margin)
        val below = screen[1] + anchor.height
        val above = screen[1] - height
        val y = when {
            below + height <= metrics.heightPixels - margin -> below
            above >= margin -> above
            else -> (metrics.heightPixels - margin - height).coerceAtLeast(margin)
        }
        return intArrayOf(x, y)
    }

    /** 队列编辑：把这首歌插到下一首或队尾，不动正在播放的内容。 */
    private fun addToQueue(song: Song, playNext: Boolean) {
        val s = service ?: return
        ensurePlaybackService()
        // 队列还没建立时先按当前列表建一次，避免加入后队列里只剩这一首
        if (s.songs.isEmpty() && queueSongs.isNotEmpty()) s.setQueue(queueSongs)
        val added = s.addToQueue(song, playNext)
        val message = when {
            !added -> R.string.queue_duplicate
            playNext -> R.string.queue_play_next_done
            else -> R.string.queue_add_done
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        // 本地队列跟随服务，避免下次同步列表时把刚加入的曲目覆盖掉
        if (added) queueSongs = s.songs.toList()
    }

    /** 查看/编辑媒体标签：只改文件内的标签，不改文件名。 */
    private fun showMediaInfo(song: Song) {
        val file = song.path.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        // 标签读取最多要读 2MB 文件头与 512KB 文件尾，放到 IO 线程：主线程只负责弹对话框
        lifecycleScope.launch {
            val tags = withContext(Dispatchers.IO) {
                if (file == null) {
                    null
                } else {
                    MetadataReader.read(this@MainActivity, song.path, song.uri)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            showMediaInfoDialog(song, file, tags)
        }
    }

    private fun showMediaInfoDialog(song: Song, file: File?, tags: TrackTags?) {
        val view = layoutInflater.inflate(R.layout.dialog_media_info, null)
        val inputTitle = view.findViewById<TextInputEditText>(R.id.inputTitle)
        val inputArtist = view.findViewById<TextInputEditText>(R.id.inputArtist)
        val inputAlbum = view.findViewById<TextInputEditText>(R.id.inputAlbum)
        val inputTrack = view.findViewById<TextInputEditText>(R.id.inputTrack)
        val inputs = listOf(inputTitle, inputArtist, inputAlbum, inputTrack)
        val hint = view.findViewById<TextView>(R.id.infoHint)

        // 以文件内真实标签为准填充：媒体库（尤其 MIUI/HyperOS）会把缺失专辑兜底成所在
        // 文件夹名（如 "Music"）、缺失作者兜底成 "未知"，这些不是真实标签。若直接拿来
        // 预填，用户一点保存就会把这些值写进文件。这里读真实标签，没有就留空。
        val originalTitle = tags?.title?.takeIf { it.isNotBlank() } ?: song.title
        val originalArtist = tags?.artist.orEmpty()
        val originalAlbum = tags?.album.orEmpty()
        val originalTrack = (tags?.trackNumber ?: 0).let { if (it > 0) it.toString() else "" }
        inputTitle.setText(originalTitle)
        inputArtist.setText(originalArtist)
        inputAlbum.setText(originalAlbum)
        inputTrack.setText(originalTrack)

        val summary = view.findViewById<TextView>(R.id.infoSummary)
        summary.text = getString(
            R.string.media_info_summary,
            file?.extension?.uppercase(Locale.getDefault()).orEmpty().ifEmpty { "-" },
            file?.let { Formatter.formatFileSize(this, it.length()) } ?: "-",
            formatTime(song.durationMs)
        )
        view.findViewById<TextView>(R.id.infoPath).text = getString(
            R.string.media_info_path,
            song.path.ifEmpty { song.uri.toString() }
        )
        if (file == null) {
            // 找不到文件时只能查看，不允许编辑
            inputs.forEach { it.isEnabled = false }
            hint.setText(R.string.media_info_no_file)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.media_info_title)
            .setView(view)
            .setPositiveButton(R.string.media_info_save, null)
            .setNegativeButton(R.string.media_info_close, null)
            .create()
        dialog.show()

        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton.isEnabled = false
        // 只有内容真的改动过才允许保存，避免误触把原标签重写一遍
        fun textOf(input: TextInputEditText): String = input.text?.toString()?.trim().orEmpty()
        fun changed(): Boolean =
            textOf(inputTitle) != originalTitle.trim() ||
                textOf(inputArtist) != originalArtist.trim() ||
                textOf(inputAlbum) != originalAlbum.trim() ||
                textOf(inputTrack) != originalTrack

        inputs.forEach { input ->
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    saveButton.isEnabled = file != null && changed()
                }
            })
        }

        saveButton.setOnClickListener {
            val target = file ?: return@setOnClickListener
            val title = textOf(inputTitle)
            val artist = textOf(inputArtist)
            val album = textOf(inputAlbum)
            val track = textOf(inputTrack).toIntOrNull() ?: 0
            if (title.isEmpty()) {
                Toast.makeText(this, R.string.media_info_title_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // 标签直接写进文件、覆盖后不可撤销：保存前二次确认，并列出将要改动的字段
            val fields = mutableListOf<String>()
            if (title != originalTitle.trim()) fields.add(getString(R.string.media_info_label_title))
            if (artist != originalArtist.trim()) fields.add(getString(R.string.media_info_label_artist))
            if (album != originalAlbum.trim()) fields.add(getString(R.string.media_info_label_album))
            if (textOf(inputTrack) != originalTrack) {
                fields.add(getString(R.string.media_info_label_track))
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.media_info_confirm_title)
                .setMessage(getString(R.string.media_info_confirm_message, fields.joinToString("、")))
                .setNegativeButton(R.string.rename_cancel, null)
                .setPositiveButton(R.string.media_info_confirm_ok) { _, _ ->
                    saveButton.isEnabled = false
                    saveTags(song, target, title, artist, album, track) { result ->
                        if (isFinishing || isDestroyed) return@saveTags
                        if (result.isOk) {
                            dialog.dismiss()
                            applyTagChange(song, title, artist, album, track)
                            Toast.makeText(
                                this@MainActivity,
                                R.string.media_info_saved,
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            saveButton.isEnabled = changed()
                            val reason = result.message
                            val message = when {
                                reason != null -> reason
                                result.status == TagWriter.Status.UNSUPPORTED ->
                                    getString(R.string.media_info_unsupported)

                                else -> getString(R.string.media_info_save_failed)
                            }
                            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .show()
        }
    }

    /**
     * 写入标签并按版本选择通道：
     * Android 10 及以下直接改文件；11 起优先经已授权的媒体目录文档，
     * 否则先向系统申请这张媒体条目的写授权，再经内容流覆盖。
     * 结果一定会在主线程回调，[onDone] 负责关对话框或提示失败原因。
     */
    private fun saveTags(
        song: Song,
        file: File,
        title: String,
        artist: String,
        album: String,
        track: Int,
        onDone: (TagWriter.Result) -> Unit
    ) {
        if (hasWriteAccess()) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    TagWriter.write(file, title, artist, album, track)
                }
                onDone(result)
            }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // 写权限被拒绝：先申请，拿到权限后重走一遍
            requestWriteAccess { saveTags(song, file, title, artist, album, track, onDone) }
            return
        }
        val doc = MediaDirAccess.findDocument(this, song.path)
        if (doc != null) {
            writeTagsThrough(doc, song, title, artist, album, track, onDone)
            return
        }
        val request = runCatching {
            MediaStore.createWriteRequest(contentResolver, listOf(song.uri))
        }.getOrNull()
        if (request == null) {
            onDone(
                TagWriter.Result(
                    TagWriter.Status.FAILED,
                    getString(R.string.media_info_need_media_dir)
                )
            )
            return
        }
        pendingTagWrite = {
            writeTagsThrough(null, song, title, artist, album, track, onDone)
        }
        runCatching {
            tagWriteConsentLauncher.launch(
                IntentSenderRequest.Builder(request.intentSender).build()
            )
        }.onFailure {
            pendingTagWrite = null
            onDone(
                TagWriter.Result(
                    TagWriter.Status.FAILED,
                    getString(R.string.media_info_write_denied)
                )
            )
        }
    }

    /** 经内容流写标签：[doc] 为空时走 MediaStore 内容地址（系统写授权已通过）。 */
    private fun writeTagsThrough(
        doc: MediaDoc?,
        song: Song,
        title: String,
        artist: String,
        album: String,
        track: Int,
        onDone: (TagWriter.Result) -> Unit
    ) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val source = object : TagWriteBridge.Source {
                    override fun read(out: java.io.OutputStream): Boolean =
                        if (doc != null) {
                            MediaDirAccess.copyTo(this@MainActivity, doc, out)
                        } else {
                            runCatching {
                                contentResolver.openInputStream(song.uri)?.use { input ->
                                    input.copyTo(out)
                                    true
                                } ?: false
                            }.getOrDefault(false)
                        }

                    override fun write(file: File): Boolean =
                        if (doc != null) {
                            runCatching {
                                file.inputStream().use {
                                    MediaDirAccess.copyFrom(this@MainActivity, doc, it)
                                }
                            }.getOrDefault(false)
                        } else {
                            runCatching {
                                MediaDirAccess.overwrite(this@MainActivity, song.uri) { out ->
                                    file.inputStream().use { it.copyTo(out) }
                                }
                                true
                            }.getOrDefault(false)
                        }
                }
                TagWriteBridge.write(cacheDir, source, title, artist, album, track)
            }
            if (result.isOk) syncMediaStoreRow(song, title, artist, album, track)
            onDone(result)
        }
    }

    /** 文件内容已改：尽量把媒体库条目的标签一起更新，重启后列表才不会显示旧值。 */
    private fun syncMediaStoreRow(
        song: Song,
        title: String,
        artist: String,
        album: String,
        track: Int
    ) {
        runCatching {
            val values = android.content.ContentValues().apply {
                put(MediaStore.Audio.Media.TITLE, title)
                put(MediaStore.Audio.Media.ARTIST, artist)
                put(MediaStore.Audio.Media.ALBUM, album)
                if (track > 0) put(MediaStore.Audio.Media.TRACK, track)
            }
            contentResolver.update(song.uri, values, null, null)
        }
    }

    /** 写盘成功后同步列表、播放队列与通知里的歌曲信息，并让媒体库重新索引该文件。 */
    private fun applyTagChange(song: Song, title: String, artist: String, album: String, track: Int) {
        val key = song.stableKey
        fun updated(item: Song): Song = if (item.stableKey == key) {
            item.copy(title = title, artist = artist, album = album, trackNumber = track)
        } else {
            item
        }
        allSongs = allSongs.map(::updated)
        queueSongs = queueSongs.map(::updated)
        applySearch()
        // 队列里的同一首歌也要更新：否则播放卡片和通知仍显示旧标题
        service?.updateSongTags(key, title, artist, album, track)
        updateListMeta()
        renderState()
        if (song.path.isNotEmpty()) {
            MediaScannerConnection.scanFile(this, arrayOf(song.path), null, null)
        }
    }

    /** 移出列表：持久保存，重启后仍然隐藏（重新扫描也会被过滤掉）。 */
    private fun removeFromList(song: Song) {
        hiddenSongs.add(song.stableKey)
        AppSettings.setHiddenSongs(this, hiddenSongs)
        dropFromList(song)
    }

    /** 扫描范围变更时清空隐藏列表，让新范围里的歌曲全部可见。 */
    private fun clearHiddenSongs() {
        if (hiddenSongs.isEmpty()) return
        hiddenSongs.clear()
        AppSettings.setHiddenSongs(this, hiddenSongs)
    }

    /** 删除歌词前先确认，避免长按菜单误触。 */
    private fun deleteLyrics(song: Song) {
        val source = Lyrics.sourceFor(this, song)
        if (source == null) {
            Toast.makeText(this, R.string.lyric_missing, Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.lyric_delete_confirm_title)
            .setMessage(getString(R.string.lyric_delete_confirm_message, source.name))
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.delete_ok) { _, _ -> performDeleteLyrics(song, source) }
            .show()
    }

    private fun performDeleteLyrics(song: Song, source: Lyrics.LrcSource) {
        // 走文件路径删除时仍需要写权限；已授权媒体目录里的文档不需要
        if (source.usesFile && !hasWriteAccess()) {
            requestWriteAccess { performDeleteLyrics(song, source) }
            return
        }
        val deleted = source.delete()
        if (!deleted) {
            Toast.makeText(this, R.string.lyric_delete_failed, Toast.LENGTH_LONG).show()
            return
        }
        allSongs = allSongs.map {
            if (it.stableKey == song.stableKey) it.copy(hasLyrics = false) else it
        }
        applySearch()
        service?.reloadLyrics()
        Toast.makeText(this, R.string.lyric_deleted, Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(song: Song) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(getString(R.string.confirm_delete_message, song.title))
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.delete_ok) { _, _ -> deleteSong(song) }
            .show()
    }

    private fun deleteSong(song: Song) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val request = runCatching {
                MediaStore.createDeleteRequest(contentResolver, listOf(song.uri))
            }.getOrNull()
            if (request != null) {
                pendingDeleteSong = song
                runCatching {
                    deleteRequestLauncher.launch(
                        IntentSenderRequest.Builder(request.intentSender).build()
                    )
                }.onFailure {
                    pendingDeleteSong = null
                    deleteByFile(song)
                }
            } else {
                deleteByFile(song)
            }
        } else if (deleteViaMediaStore(song)) {
            // 已通过 MediaStore 删除，无需文件路径写权限
        } else if (hasWriteAccess()) {
            deleteByFile(song)
        } else {
            requestWriteAccess { deleteSong(song) }
        }
    }

    /** Android 10 起可直接通过 MediaStore 删除音乐条目，这条路径不需要文件路径写权限。 */
    private fun deleteViaMediaStore(song: Song): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val removed = runCatching { contentResolver.delete(song.uri, null, null) }
            .getOrDefault(0)
        if (removed <= 0) return false
        deleteLyricsBeside(song)
        dropFromList(song)
        return true
    }

    private fun deleteByFile(song: Song) {
        if (song.path.isEmpty()) {
            Toast.makeText(
                this,
                getString(R.string.delete_failed, song.title),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val file = File(song.path)
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        if (deleted) {
            deleteLyricsBeside(song)
            MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), null, null)
            dropFromList(song)
        } else {
            Toast.makeText(
                this,
                getString(R.string.delete_failed, song.title),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * 删除媒体文件时一并删除对应的 .lrc，查找规则与歌词读取一致（同目录同文件名）。
     * 同名的另一首音频也指向这份歌词时保留，避免误删别人的歌词；
     * 没有歌词或删除失败都只跳过，不影响媒体文件的删除结果。
     */
    private fun deleteLyricsBeside(song: Song) {
        val source = Lyrics.sourceFor(this, song) ?: return
        val shared = allSongs.any {
            it.stableKey != song.stableKey && Lyrics.sourceFor(this, it)?.key == source.key
        }
        if (shared) return
        source.delete()
    }

    /** 从列表移除（文件删除或移出列表共用）：同步队列并刷新界面。 */
    private fun dropFromList(song: Song) {
        allSongs = allSongs.filterNot { it.stableKey == song.stableKey }
        queueSongs = queueSongs.filterNot { it.stableKey == song.stableKey }
        applySearch()

        // 移除当前歌曲时保留其余队列并顺延播放，不再清空队列
        service?.removeFromQueue(song)
        renderState()
    }

    // ---------------- 扫描范围 ----------------

    private fun currentDirText(): String {
        val label = AppSettings.scanFilter(this)?.label
        return if (label.isNullOrEmpty()) {
            getString(R.string.scan_scope_no_dir)
        } else {
            getString(R.string.scan_scope_current, label)
        }
    }

    /** 扫描范围弹窗只负责编辑范围，确认后统一触发一次扫描。 */
    private fun showScanScopeDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_scan_scope, null)
        val radioFull = view.findViewById<RadioButton>(R.id.radioFullDisk)
        val radioSpecific = view.findViewById<RadioButton>(R.id.radioSpecific)
        val dirLabel = view.findViewById<TextView>(R.id.dirCurrent)

        val hasCustomDir = AppSettings.scanFilter(this) != null
        if (hasCustomDir) {
            radioSpecific.isChecked = true
        } else {
            radioFull.isChecked = true
        }

        fun refreshDirRow() {
            val specific = radioSpecific.isChecked
            dirLabel.isEnabled = specific
            dirLabel.alpha = if (specific) 1f else 0.4f
            dirLabel.text = currentDirText()
        }
        refreshDirRow()

        radioFull.setOnCheckedChangeListener { _, _ -> refreshDirRow() }
        radioSpecific.setOnCheckedChangeListener { _, checked ->
            refreshDirRow()
            if (checked && AppSettings.scanFilter(this) == null) {
                directoryPicker.launch(null)
            }
        }
        dirLabel.setOnClickListener { directoryPicker.launch(null) }

        scanDirLabelView = dirLabel
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_scan)
            .setView(view)
            .setPositiveButton(R.string.action_confirm, null)
            .setNegativeButton(R.string.rename_cancel, null)
            .setOnDismissListener { scanDirLabelView = null }
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            when {
                radioFull.isChecked -> {
                    AppSettings.setScanFilter(this, null)
                    clearHiddenSongs()
                    dialog.dismiss()
                    startScan()
                }

                AppSettings.scanFilter(this) != null -> {
                    clearHiddenSongs()
                    dialog.dismiss()
                    startScan()
                }

                else -> {
                    Toast.makeText(this, R.string.scan_scope_need_dir, Toast.LENGTH_SHORT).show()
                    directoryPicker.launch(null)
                }
            }
        }
    }

    // ---------------- 批量重命名 ----------------

    /** 一次改名成功：原文件名与新文件名的对照，供用户核对。 */
    private data class RenameSuccess(val originalName: String, val newName: String)

    /** 一次改名失败：原文件名与用户能看懂的原因。 */
    private data class RenameFailure(val originalName: String, val reason: String)

    /** 批量改名结果：成功对照、失败明细，以及本来就符合格式、无需改动的数量。 */
    private data class RenameReport(
        val successes: List<RenameSuccess> = emptyList(),
        val failures: List<RenameFailure> = emptyList(),
        val unchanged: Int = 0
    ) {
        val changed: Int get() = successes.size
        val failed: Int get() = failures.size
    }

    private fun showRenameDialog() {
        // 批量命名作用于整个媒体列表，不受搜索过滤影响
        if (allSongs.isEmpty()) return
        // Android 11 起没有文件路径写权限，重命名需要已授权的媒体目录
        if (!hasWriteAccess() && !MediaDirAccess.isGranted(this)) {
            requestWriteAccess { showRenameDialog() }
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_rename_template, null)
        val input = view.findViewById<TextInputEditText>(R.id.renameTemplateInput)
        val preset = view.findViewById<MaterialAutoCompleteTextView>(R.id.renameTemplatePreset)
        val preview = view.findViewById<TextView>(R.id.renameTemplatePreview)
        input.setText(
            AppSettings.renameTemplate(this).ifEmpty { DEFAULT_RENAME_TEMPLATE }
        )

        // 常用格式下拉：选中只是把格式填进输入框，最终仍以输入框内容为准
        val presets = resources.getStringArray(R.array.rename_template_presets).toList()
        preset.setSimpleItems(presets.toTypedArray())
        preset.setOnItemClickListener { _, _, position, _ ->
            input.setText(presets[position])
            input.setSelection(input.text?.length ?: 0)
        }

        // 逐字刷新代价随曲库增长，输入停下来再算预览
        val refreshPreview = Runnable {
            renderRenamePreview(preview, input.text?.toString().orEmpty())
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(refreshPreview)
                handler.postDelayed(refreshPreview, PREVIEW_DEBOUNCE_MS)
            }
        })
        refreshPreview.run()

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_template_title)
            .setView(view)
            .setPositiveButton(R.string.rename_template_confirm, null)
            .setNegativeButton(R.string.rename_cancel, null)
            .create()
        dialog.setOnDismissListener { handler.removeCallbacks(refreshPreview) }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val template = input.text?.toString()?.trim().orEmpty()
            if (!hasRenameToken(template)) {
                Toast.makeText(this, R.string.rename_template_invalid, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AppSettings.setRenameTemplate(this, template)
            dialog.dismiss()
            startRename(template)
        }
    }

    private fun hasRenameToken(template: String): Boolean =
        TEMPLATE_TOKENS.any { template.contains(it) }

    /** 预览前几首的目标名，并把空名字、缺字段、同目录重名与超长一并提示出来。 */
    private fun renderRenamePreview(view: TextView, template: String) {
        if (allSongs.isEmpty()) {
            view.text = ""
            return
        }
        if (!hasRenameToken(template)) {
            view.text = getString(R.string.rename_preview_invalid)
            return
        }
        val unknownTitle = getString(R.string.unknown_title)
        val unknownArtist = getString(R.string.unknown_artist)
        val samples = ArrayList<String>(PREVIEW_SAMPLE_COUNT)
        val seen = HashMap<String, Int>()
        var blank = 0
        var missingAlbum = 0
        var missingTrack = 0
        var trimmed = 0
        var conflicts = 0
        for (song in allSongs) {
            val raw = applyTemplate(song, template, unknownTitle, unknownArtist)
            val extension = File(song.path).extension
            val sanitized = RenameNaming.sanitizeName(raw, extension)
            val name = sanitized.text
            if (name.isEmpty()) {
                blank++
                continue
            }
            if (sanitized.shortened) trimmed++
            if (template.contains("专辑") && song.album.isBlank()) missingAlbum++
            if (template.contains("序号") && song.trackNumber <= 0) missingTrack++
            // 只有同目录、同扩展名的目标才会互相覆盖；renameSongs 会给第二首起加 (2)
            val key = File(song.path).parent.orEmpty() + "/" + name + "." +
                extension.lowercase(Locale.ROOT)
            val count = (seen[key] ?: 0) + 1
            seen[key] = count
            if (count == 2) conflicts++
            if (samples.size < PREVIEW_SAMPLE_COUNT) samples.add(name)
        }
        val lines = ArrayList<String>(5)
        if (samples.isNotEmpty()) {
            lines.add(getString(R.string.rename_preview_sample, samples.joinToString(" · ")))
        }
        if (conflicts > 0) lines.add(getString(R.string.rename_preview_conflict, conflicts))
        if (blank > 0) lines.add(getString(R.string.rename_preview_blank, blank))
        if (missingAlbum > 0) lines.add(getString(R.string.rename_preview_no_album, missingAlbum))
        if (missingTrack > 0) lines.add(getString(R.string.rename_preview_no_track, missingTrack))
        if (trimmed > 0) lines.add(getString(R.string.rename_preview_trimmed, trimmed))
        view.text = lines.joinToString("\n")
    }

    private fun startRename(template: String) {
        val targets = allSongs
        if (targets.isEmpty()) return
        service?.stopPlayback()
        // 批量改名前给确定进度，几千首也不会看起来卡住
        binding.scanProgress.visibility = View.VISIBLE
        binding.scanProgress.isIndeterminate = false
        binding.scanProgress.max = targets.size
        binding.scanProgress.progress = 0

        val unknownTitle = getString(R.string.unknown_title)
        val unknownArtist = getString(R.string.unknown_artist)

        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                renameSongs(targets, template, unknownTitle, unknownArtist) { done ->
                    handler.post {
                        if (!isFinishing && !isDestroyed) binding.scanProgress.progress = done
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            binding.scanProgress.visibility = View.GONE
            binding.scanProgress.isIndeterminate = true
            showRenameReport(report)
            // 媒体库已刷新完成，立即重新扫描（会剔除失效文件并重建播放队列）
            startScan(fromUser = false)
        }
    }

    /** 改名结果：失败的逐条列出原名与原因，成功的给出原名到新名的对照。 */
    private fun showRenameReport(report: RenameReport) {
        if (report.changed == 0 && report.failed == 0) {
            Toast.makeText(this, R.string.rename_result_all_same, Toast.LENGTH_SHORT).show()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_rename_result, null)
        val summary = view.findViewById<TextView>(R.id.renameResultSummary)
        val list = view.findViewById<ListView>(R.id.renameResultList)
        val summaryText = getString(R.string.rename_result_summary, report.changed, report.failed)
        summary.text = if (report.unchanged > 0) {
            summaryText + "\n" + getString(R.string.rename_result_unchanged, report.unchanged)
        } else {
            summaryText
        }
        // 先列失败项，用户最需要看的是哪些没改成、为什么
        val rows = ArrayList<Map<String, String>>(report.failed + report.changed)
        for (failure in report.failures) {
            rows.add(
                mapOf(
                    "name" to failure.originalName,
                    "detail" to getString(R.string.rename_result_failure, failure.reason)
                )
            )
        }
        for (success in report.successes) {
            rows.add(
                mapOf(
                    "name" to success.originalName,
                    "detail" to getString(R.string.rename_result_success, success.newName)
                )
            )
        }
        list.adapter = SimpleAdapter(
            this,
            rows,
            android.R.layout.simple_list_item_2,
            arrayOf("name", "detail"),
            intArrayOf(android.R.id.text1, android.R.id.text2)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_result_title)
            .setView(view)
            .setPositiveButton(R.string.action_confirm, null)
            .show()
    }

    private fun renameSongs(
        list: List<Song>,
        template: String,
        unknownTitle: String,
        unknownArtist: String,
        onProgress: (Int) -> Unit = {}
    ): RenameReport {
        val successes = ArrayList<RenameSuccess>()
        val failures = ArrayList<RenameFailure>()
        var unchanged = 0
        val renamedPairs = ArrayList<Pair<String, String>>()
        // 没有文件路径写权限时改名走已授权的媒体目录，目录列表按目录缓存
        val pathWritable = hasWriteAccess()
        val dirNames = HashMap<String, Set<String>>()

        for ((index, song) in list.withIndex()) {
            // 每 5 首上报一次进度，避免几千首时刷屏主线程
            if (index % 5 == 0 || index == list.lastIndex) onProgress(index + 1)
            if (song.path.isEmpty()) {
                failures.add(RenameFailure(song.title, getString(R.string.rename_reason_no_path)))
                continue
            }
            val source = File(song.path)
            if (pathWritable && !source.isFile) {
                failures.add(
                    RenameFailure(source.name, getString(R.string.rename_reason_missing_file))
                )
                continue
            }
            val extension = source.extension
            val base = RenameNaming.sanitizeFileName(
                applyTemplate(song, template, unknownTitle, unknownArtist),
                extension
            )
            if (base.isEmpty()) {
                failures.add(
                    RenameFailure(source.name, getString(R.string.rename_reason_invalid_name))
                )
                continue
            }
            val targetName = if (extension.isEmpty()) base else "$base.$extension"
            if (source.name == targetName) {
                unchanged++
                continue
            }
            // 先定位同名 .lrc：音频改名之后就按原文件名找不到了
            val lyric = Lyrics.sourceFor(this, song)
            if (!pathWritable) {
                val dir = source.parent.orEmpty()
                val names = dirNames[dir]
                    ?: MediaDirAccess.childNames(this, dir)?.also { dirNames[dir] = it }
                if (names == null) {
                    failures.add(
                        RenameFailure(source.name, getString(R.string.rename_reason_no_access))
                    )
                    continue
                }
                val uniqueName = uniqueMediaName(names, base, extension)
                if (uniqueName == null) {
                    failures.add(
                        RenameFailure(source.name, getString(R.string.rename_reason_duplicate))
                    )
                    continue
                }
                val doc = MediaDirAccess.findDocument(this, song.path)
                if (doc == null) {
                    failures.add(
                        RenameFailure(source.name, getString(R.string.rename_reason_missing_file))
                    )
                    continue
                }
                val renamedDoc = MediaDirAccess.rename(this, doc, uniqueName)
                    .also { dirNames.remove(dir) }
                if (renamedDoc == null) {
                    failures.add(
                        RenameFailure(source.name, getString(R.string.rename_reason_denied))
                    )
                    continue
                }
                val newPath = File(dir, renamedDoc.name).absolutePath
                renamedPairs.add(song.path to newPath)
                if (lyric != null) {
                    val lrcName = renamedDoc.name.substringBeforeLast('.') + ".lrc"
                    if (!names.contains(lrcName.lowercase(Locale.ROOT))) {
                        lyric.renameTo(lrcName)
                    }
                }
                successes.add(RenameSuccess(source.name, renamedDoc.name))
                continue
            }
            val target = uniqueTarget(source.parentFile, base, extension)
            if (target == null) {
                failures.add(
                    RenameFailure(source.name, getString(R.string.rename_reason_duplicate))
                )
                continue
            }
            val renamed = runCatching { source.renameTo(target) }.getOrDefault(false)
            if (renamed) {
                renamedPairs.add(source.absolutePath to target.absolutePath)
                // 同名 .lrc 跟着音频一起改名：旧实现只改音频，改完歌词文件名对不上，
                // 列表里的「词」标记与播放卡歌词都会变成“没有歌词”
                if (lyric != null) {
                    val lrcName = target.name.substringBeforeLast('.') + ".lrc"
                    if (!File(target.parentFile, lrcName).exists()) {
                        lyric.renameTo(lrcName)
                    }
                }
                successes.add(RenameSuccess(source.name, target.name))
            } else {
                failures.add(RenameFailure(source.name, renameFailureReason(source, target)))
            }
        }

        if (renamedPairs.isNotEmpty()) {
            // 同步等待媒体库刷新完成，避免随后重新扫描拿到改名前的旧路径
            scanPathsAndWait(renamedPairs.flatMap { listOf(it.first, it.second) })
        }

        return RenameReport(successes, failures, unchanged)
    }

    /** 改名失败时系统只回一个 false，这里按现场情况给出用户能看懂的原因。 */
    private fun renameFailureReason(source: File, target: File): String = when {
        target.exists() -> getString(R.string.rename_reason_exists)
        source.parentFile?.canWrite() == false -> getString(R.string.rename_reason_readonly)
        else -> getString(R.string.rename_reason_denied)
    }

    /** 通知媒体库刷新指定路径，并等待扫描完成（最多 5 秒）。 */
    private fun scanPathsAndWait(paths: List<String>) {
        if (paths.isEmpty()) return
        val latch = CountDownLatch(paths.size)
        val queued = runCatching {
            MediaScannerConnection.scanFile(
                applicationContext,
                paths.toTypedArray(),
                null
            ) { _, _ -> latch.countDown() }
        }.isSuccess
        if (!queued) return
        runCatching { latch.await(5, TimeUnit.SECONDS) }
    }

    private fun applyTemplate(
        song: Song,
        template: String,
        unknownTitle: String,
        unknownArtist: String
    ): String = RenameNaming.buildName(
        template = template,
        title = song.title,
        artist = song.artist,
        album = song.album,
        trackNumber = song.trackNumber,
        unknownTitle = unknownTitle,
        unknownArtist = unknownArtist
    )

    private fun uniqueTarget(dir: File?, base: String, extension: String): File? {
        if (dir == null) return null
        fun fileFor(name: String): File =
            File(dir, if (extension.isEmpty()) name else "$name.$extension")

        var candidate = fileFor(base)
        var index = 2
        while (candidate.exists()) {
            if (index > 999) return null
            candidate = fileFor("$base ($index)")
            index++
        }
        return candidate
    }

    /** 无文件路径访问时的重名检查：用已授权目录里的文件名（小写）判重。 */
    private fun uniqueMediaName(names: Set<String>, base: String, extension: String): String? {
        val suffix = if (extension.isEmpty()) "" else ".$extension"
        var candidate = base
        var index = 2
        while (names.contains("$candidate$suffix".lowercase(Locale.ROOT))) {
            if (index > 999) return null
            candidate = "$base ($index)"
            index++
        }
        return "$candidate$suffix"
    }

    // ---------------- 文件写权限 ----------------

    /** 能否用文件路径直接写共享目录：Android 10 及以下靠写权限，11 起系统不再提供。 */
    private fun hasWriteAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * 需要写共享目录时先确保拿到写入通道：
     * Android 10 及以下申请写权限，11 起改为授权媒体目录（写标签另有系统写授权）。
     */
    private fun requestWriteAccess(action: () -> Unit) {
        pendingWriteAction = action
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        pendingDirAction = {
            val pending = pendingWriteAction
            pendingWriteAction = null
            pending?.invoke()
        }
        Toast.makeText(this, R.string.media_dir_needed_write, Toast.LENGTH_SHORT).show()
        mediaDirPicker.launch(null)
    }

    private companion object {
        const val DEFAULT_RENAME_TEMPLATE = "歌手 - 歌名"
        const val PROGRESS_INTERVAL_MS = 250L
        /** 暂停但睡眠倒计时仍在跑时，标题刷新的低频间隔。 */
        const val SLEEP_TITLE_INTERVAL_MS = 30_000L
        /** 首次使用睡眠模式时的默认时长（分钟）。 */
        const val DEFAULT_SLEEP_MINUTES = 30

        /** 列表行高目标（dp）：把可视高度按它分成整数行，行高本身不低于 48dp 的点击区要求。 */
        const val TARGET_ROW_HEIGHT_DP = 52f

        /** 长按歌词区调整偏移的步进（毫秒）。 */
        const val LYRIC_OFFSET_STEP_MS = 500L

        /** 命名格式预览：示例取前几首，输入停顿后再刷新。 */
        const val PREVIEW_SAMPLE_COUNT = 3
        const val PREVIEW_DEBOUNCE_MS = 250L

        /** 搜索框输入停顿多久后才真正过滤。 */
        const val SEARCH_DEBOUNCE_MS = 250L

        val TEMPLATE_TOKENS = listOf("歌名", "歌手", "专辑", "序号")
    }
}
