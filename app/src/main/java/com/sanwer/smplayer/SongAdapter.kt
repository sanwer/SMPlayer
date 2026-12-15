package com.sanwer.smplayer

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sanwer.smplayer.databinding.ItemSongBinding
import java.util.concurrent.Executors

class SongAdapter(
    private val onClick: (Int) -> Unit,
    private val onLongClick: (Int, View) -> Unit
) :
    ListAdapter<Song, SongAdapter.Holder>(Diff) {

    private var playingId: Long? = null

    /** 单项选中：长按打开行菜单期间保持，菜单关闭即清空；多选接入后改由集合承载。 */
    private var selectedId: Long? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 「读取内嵌歌词」开关快照：关闭时仅内嵌歌词的歌曲不再算「有可用歌词」。 */
    private var embeddedLyricsEnabled = true

    private val artworkInFlight = HashSet<String>()

    /**
     * 列表行最小高度（px）。由界面按可视高度均分成整数行后下发，
     * 0 表示沿用布局里的默认值。用最小高度而不是固定高度：
     * 大字号下行内文字变高时行会跟着长，不会被裁切，只是每屏行数相应减少。
     */
    var rowMinHeightPx: Int = 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemSongBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding, parent.context.applicationContext)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        if (rowMinHeightPx > 0) holder.itemView.minimumHeight = rowMinHeightPx
        val song = getItem(position)
        holder.bind(song, song.id == playingId, song.id == selectedId)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        val song = getItem(position)
        if (payloads.contains(PAYLOAD_ARTWORK)) holder.applyArtwork(song)
        if (payloads.contains(PAYLOAD_LYRICS)) holder.bindLyrics(song)
        if (payloads.contains(PAYLOAD_STATE)) {
            holder.applyState(song.id == playingId, song.id == selectedId)
        }
    }

    fun setPlayingId(id: Long?) {
        if (playingId == id) return
        val previous = playingId
        playingId = id
        notifyStateChanged(previous, id)
    }

    /** 设置页切换「读取内嵌歌词」后刷新标记：只重绑可见行的歌词标记，不动封面。 */
    fun setEmbeddedLyricsEnabled(enabled: Boolean) {
        if (embeddedLyricsEnabled == enabled) return
        embeddedLyricsEnabled = enabled
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount, PAYLOAD_LYRICS)
    }

    /** 单项选中：只影响行底色，不改变播放与队列。 */
    fun setSelectedId(id: Long?) {
        if (selectedId == id) return
        val previous = selectedId
        selectedId = id
        notifyStateChanged(previous, id)
    }

    /** 只重绘受状态影响的两行（旧行与新行），不整表刷新。 */
    private fun notifyStateChanged(oldId: Long?, newId: Long?) {
        val oldPosition = currentList.indexOfFirst { it.id == oldId }
        val newPosition = currentList.indexOfFirst { it.id == newId }
        if (oldPosition >= 0) notifyItemChanged(oldPosition, PAYLOAD_STATE)
        if (newPosition >= 0 && newPosition != oldPosition) {
            notifyItemChanged(newPosition, PAYLOAD_STATE)
        }
    }

    /** 后台读取封面缩略图，读完通知对应行只刷新封面。 */
    private fun requestArtwork(song: Song, context: Context) {
        val key = song.stableKey
        if (!artworkInFlight.add(key)) return
        val path = song.path
        val uri = song.uri
        val maxSize = (ARTWORK_DP * context.resources.displayMetrics.density * 1.5f).toInt()
        artworkExecutor.execute {
            val bitmap = ArtworkReader.readBitmap(context, path, uri, maxSize)
            mainHandler.post {
                artworkInFlight.remove(key)
                if (bitmap != null) artworkCache.put(key, bitmap) else missingArtwork.put(key, true)
                val position = currentList.indexOfFirst { it.stableKey == key }
                if (position >= 0) notifyItemChanged(position, PAYLOAD_ARTWORK)
            }
        }
    }

    inner class Holder(
        private val binding: ItemSongBinding,
        private val context: Context
    ) : RecyclerView.ViewHolder(binding.root) {

        /** 行底色与按压波纹：每个 Holder 一份，绑定时只改填充色，滚动中不再新建 Drawable。 */
        private val rowFill = GradientDrawable()
        private val rowBackground = RippleDrawable(
            ColorStateList.valueOf(
                ColorUtils.setAlphaComponent(
                    ThemeColors.onSurface(binding.root.context),
                    0x1F
                )
            ),
            rowFill,
            null
        )

        init {
            binding.root.background = rowBackground
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onClick(position)
            }
            binding.root.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onLongClick(position, binding.root)
                    true
                } else {
                    false
                }
            }
        }

        fun bind(song: Song, playing: Boolean, selected: Boolean) {
            binding.title.text = song.title
            binding.artist.text = song.artist
            binding.duration.text = formatTime(song.durationMs)
            // 强调色可切换：标记与占位底色都取当前主题色，不能写死资源色
            val themed = binding.root.context
            bindLyrics(song)
            binding.artPlaceholder.backgroundTintList =
                ColorStateList.valueOf(ThemeColors.surface(themed))
            binding.artPlaceholder.backgroundTintMode = PorterDuff.Mode.SRC_IN
            applyArtwork(song)
            applyState(playing, selected)
        }

        /**
         * 歌词标记：「词」= 有同名 .lrc；「嵌」= 没有 .lrc 但文件里有内嵌歌词且读取开关打开；
         * 两者共用一个固定尺寸槽位，因此同一行只可能出现一个标记，位置不随标题宽度变化。
         * 判定与播放页一致（[Lyrics.load] 同样优先 .lrc）。
         */
        fun bindLyrics(song: Song) {
            val themed = binding.root.context
            val badgeColor = ThemeColors.soft(themed)
            when (song.lyricSourceKind(embeddedLyricsEnabled)) {
                LyricSourceKind.EXTERNAL -> {
                    binding.lyricBadge.visibility = View.VISIBLE
                    binding.embeddedBadge.visibility = View.GONE
                }

                LyricSourceKind.EMBEDDED -> {
                    binding.lyricBadge.visibility = View.GONE
                    binding.embeddedBadge.visibility = View.VISIBLE
                }

                LyricSourceKind.NONE -> {
                    binding.lyricBadge.visibility = View.GONE
                    binding.embeddedBadge.visibility = View.GONE
                }
            }
            binding.lyricBadge.setTextColor(badgeColor)
            binding.embeddedBadge.setTextColor(badgeColor)
        }

        /** 有内嵌封面就显示封面；没有则显示"淡色底 + 音符"的占位样式。 */
        fun applyArtwork(song: Song) {
            val key = song.stableKey
            val cached = artworkCache.get(key)
            val hasArtwork = cached != null
            binding.artwork.setImageBitmap(cached)
            binding.artwork.visibility = if (hasArtwork) View.VISIBLE else View.INVISIBLE
            binding.artPlaceholder.visibility = if (hasArtwork) View.INVISIBLE else View.VISIBLE
            binding.indicator.visibility = if (hasArtwork) View.INVISIBLE else View.VISIBLE
            if (!hasArtwork && missingArtwork.get(key) == null) {
                requestArtwork(song, context)
            }
        }

        /**
         * 行状态：封面只做展示，不再描边；状态差异全部落在整行底色上。
         * 播放中 = 强调色淡底 + 标题强调色；单项选中 = 中性淡底；两者叠加取更深一档。
         */
        fun applyState(playing: Boolean, selected: Boolean) {
            val themed = binding.root.context
            rowFill.setColor(ThemeColors.rowFill(themed, playing, selected))
            binding.title.setTextColor(
                if (playing) ThemeColors.accent(themed)
                else ContextCompat.getColor(themed, R.color.song_title)
            )
        }
    }

    companion object {
        /** 行状态（播放中 / 选中）变化：只重绘文字与底色，不重读封面。 */
        const val PAYLOAD_STATE = "state"
        const val PAYLOAD_ARTWORK = "artwork"
        /** 歌词标记变化（仅影响「词」「嵌」两个标记）。 */
        const val PAYLOAD_LYRICS = "lyrics"

        /** 列表封面显示尺寸（dp），缩略图按此尺寸解码。 */
        const val ARTWORK_DP = 40

        /**
         * 封面读取线程：整个进程共用一个串行线程。
         * 每个 Adapter 各建一个的话，界面每次重建（切强调色、夜间模式）都会多留一个线程。
         */
        private val artworkExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "SongArtwork").apply { isDaemon = true }
        }

        /**
         * 内嵌封面缩略图缓存，所有列表实例共享；无封面的歌曲记入 missingArtwork，避免重复读盘。
         * 容量按实际像素占用（KB）计量，而不是按条数，避免大图撑爆内存或小图浪费空间。
         */
        private val artworkCache = object : LruCache<String, Bitmap>(artworkCacheSizeKb()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
        private val missingArtwork = LruCache<String, Boolean>(256)

        /** 缓存清空次数；主界面在 onResume 比对，变化时重新绑定可见行以真正释放旧图。 */
        private var artworkCacheGeneration = 0

        /** 封面缓存上限：堆内存的 1/8，限制在 2–8MB，兼顾滚动命中率与内存占用。 */
        fun artworkCacheSizeKb(): Int {
            val heapKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
            return (heapKb / 8).coerceIn(2 * 1024, 8 * 1024)
        }

        /** 设置页清空封面缓存；正在显示的缩略图由主界面在返回时重新绑定释放。 */
        fun clearArtworkCache() {
            artworkCache.evictAll()
            missingArtwork.evictAll()
            artworkCacheGeneration++
        }

        fun artworkCacheGeneration(): Int = artworkCacheGeneration

        val Diff = object : DiffUtil.ItemCallback<Song>() {
            override fun areItemsTheSame(oldItem: Song, newItem: Song): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Song, newItem: Song): Boolean =
                oldItem == newItem
        }
    }
}
