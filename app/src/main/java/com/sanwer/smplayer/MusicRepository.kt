package com.sanwer.smplayer

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 扫描范围。relativePath 形如 "Music/周杰伦/"，为空表示整个卷。
 */
data class ScanFilter(
    val volume: String,
    val relativePath: String,
    val label: String
) {
    companion object {
        const val VOLUME_PRIMARY = "external_primary"

        /**
         * 将 SAF 选择的目录 URI 转换为 MediaStore 可比较的卷 + 相对路径。
         */
        fun fromTreeUri(treeUri: Uri): ScanFilter? {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                ?: return null
            val decoded = Uri.decode(docId)
            val colon = decoded.indexOf(':')
            if (colon <= 0) return null

            val rawVolume = decoded.substring(0, colon)
            val subPath = decoded.substring(colon + 1).trim('/')
            val volume = if (rawVolume.equals("primary", ignoreCase = true)) {
                VOLUME_PRIMARY
            } else {
                rawVolume
            }
            val label = when {
                subPath.isEmpty() -> volume
                volume == VOLUME_PRIMARY -> subPath
                else -> "$volume/$subPath"
            }
            return ScanFilter(
                volume = volume,
                relativePath = if (subPath.isEmpty()) "" else "$subPath/",
                label = label
            )
        }
    }
}

/**
 * 通过 MediaStore 读取本机音频，默认扫描全部存储卷，也可只取指定目录。
 * MediaStore 本身维护了全盘音频索引，比自行遍历文件系统更快、更稳定。
 *
 * 扫描分两步：先把游标行快速读完（只做过滤与计数），再按目录批量补标签与歌词探测，
 * 避免每首歌都单独读一次标签、单独探测一次 .lrc 文件。
 */
class MusicRepository(private val context: Context) {

    /** exists() 逐条检查时每隔多少首看一眼取消标志（63 = 每 64 首一次）。 */
    private companion object {
        const val EXIST_CHECK_INTERVAL_MASK = 0x3F

        /** 扫描进度回调节奏：每 10 首一次。 */
        const val PROGRESS_STEP = 10
        const val MIN_SCAN_WORKERS = 2
        const val MAX_SCAN_WORKERS = 4
    }

    /** 游标里的一行原始数据，标签解析放到第二步批量做。 */
    private class Row(
        val collection: Uri,
        val id: Long,
        val rawTitle: String?,
        val rawArtist: String?,
        val rawAlbum: String?,
        val durationMs: Long,
        val displayName: String?,
        val path: String,
        val track: Int
    )

    fun scan(
        filter: ScanFilter?,
        minDurationMs: Long = 0L,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        isActive: () -> Boolean = { true }
    ): List<Song> {
        val rows = ArrayList<Row>(256)
        collectRows(filter, minDurationMs, rows, isActive)
        if (!isActive()) return emptyList()

        val total = rows.size
        onProgress(0, total)
        val out = ArrayList<Song>(total)
        val done = AtomicInteger(0)
        // 按目录分组：同一目录只列一次文件，就能判断每首歌有没有同名 .lrc
        val dirs = rows.groupBy { File(it.path).parent.orEmpty() }.entries.toList()
        try {
            val workers = directoryWorkers(dirs.size)
            if (workers <= 1) {
                for (entry in dirs) {
                    val songs = scanDirectory(entry.key, entry.value, done, total, onProgress, isActive)
                        ?: return emptyList()
                    out.addAll(songs)
                }
            } else {
                // 目录级有限并发：不同目录各读各的文件，低端机只开两个线程；结果按目录顺序
                // 回收，列表顺序与串行扫描完全一致
                val pool = Executors.newFixedThreadPool(workers) { runnable ->
                    Thread(runnable, "smplayer-scan").apply { isDaemon = true }
                }
                try {
                    val tasks = dirs.map { entry ->
                        pool.submit(Callable {
                            scanDirectory(
                                entry.key, entry.value, done, total, onProgress, isActive
                            )
                        })
                    }
                    for (task in tasks) {
                        out.addAll(task.get() ?: return emptyList())
                    }
                } finally {
                    pool.shutdownNow()
                }
            }
        } finally {
            LyricsIndex.flush(context)
        }

        val collator = Collator.getInstance(Locale.CHINA)
        out.sortWith { a, b -> collator.compare(a.title, b.title) }

        // 剔除文件已不存在的失效记录（改名/删除后的残留）。逐条 exists() 放到这里的
        // 扫描线程批量做，不再留给界面线程；取消扫描时按块退出。
        val valid = ArrayList<Song>(out.size)
        for ((index, song) in out.withIndex()) {
            if (index and EXIST_CHECK_INTERVAL_MASK == 0 && !isActive()) return emptyList()
            if (song.path.isEmpty() || File(song.path).exists()) valid.add(song)
        }
        return valid
    }

    /**
     * 扫描一个目录里的全部歌曲：.lrc 列表只列一次，逐首补标签。
     * 返回 null 表示扫描已取消。每首歌只检查一次取消标志。
     */
    private fun scanDirectory(
        dir: String,
        rows: List<Row>,
        done: AtomicInteger,
        total: Int,
        onProgress: (done: Int, total: Int) -> Unit,
        isActive: () -> Boolean
    ): List<Song>? {
        val lrcNames = lrcNamesIn(dir)
        val songs = ArrayList<Song>(rows.size)
        for (row in rows) {
            if (!isActive()) return null
            songs.add(buildSong(row, lrcNames))
            val finished = done.incrementAndGet()
            if (finished % PROGRESS_STEP == 0 || finished == total) onProgress(finished, total)
        }
        return songs
    }

    /**
     * 目录级并发数：目录太少不并发；低端机（核少）只开 2 个，最多 4 个，
     * 避免同时读太多文件把 I/O 挤爆。
     */
    private fun directoryWorkers(dirCount: Int): Int {
        if (dirCount < 2) return 1
        val cores = Runtime.getRuntime().availableProcessors()
        val workers = (cores / 2).coerceIn(MIN_SCAN_WORKERS, MAX_SCAN_WORKERS)
        return minOf(workers, dirCount)
    }

    /** 第一步：只读游标，做范围与时长过滤，尽量不做额外 IO。 */
    private fun collectRows(
        filter: ScanFilter?,
        minDurationMs: Long,
        out: MutableList<Row>,
        isActive: () -> Boolean
    ) {
        val seen = HashSet<String>()
        val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.getExternalVolumeNames(context).toMutableSet().apply {
                if (isEmpty()) add(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
        } else {
            setOf(ScanFilter.VOLUME_PRIMARY)
        }
        for (volume in volumes) {
            if (!isActive()) return
            if (filter != null && !volume.equals(filter.volume, ignoreCase = true)) continue
            queryVolume(volume, filter, minDurationMs, out, seen, isActive)
        }
    }

    private fun queryVolume(
        volume: String,
        filter: ScanFilter?,
        minDurationMs: Long,
        out: MutableList<Row>,
        seen: MutableSet<String>,
        isActive: () -> Boolean
    ) {
        val collection: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(volume)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

        val projection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.TRACK
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.Audio.Media.RELATIVE_PATH)
        }

        var selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        if (minDurationMs > 0L) {
            selection += " AND ${MediaStore.Audio.Media.DURATION} >= $minDurationMs"
        }

        context.contentResolver.query(
            collection,
            projection.toTypedArray(),
            selection,
            null,
            null
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
            val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val pathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                dataCol
            }

            while (cursor.moveToNext()) {
                if (!isActive()) return
                val relativePath = cursor.getString(pathCol)?.replace('\\', '/') ?: ""
                val id = cursor.getLong(idCol)
                val key = "$volume/$id"
                if (!seen.add(key)) continue

                val path = cursor.getString(dataCol).orEmpty()
                if (filter != null) {
                    val allowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        relativePath.isNotEmpty()
                    ) {
                        inFilter(filter, relativePath)
                    } else {
                        inFilterAbsolute(filter, path)
                    }
                    if (!allowed) continue
                }

                out.add(
                    Row(
                        collection = collection,
                        id = id,
                        rawTitle = cursor.getString(titleCol),
                        rawArtist = cursor.getString(artistCol),
                        rawAlbum = cursor.getString(albumCol),
                        durationMs = cursor.getLong(durationCol).coerceAtLeast(0L),
                        displayName = cursor.getString(nameCol)?.substringBeforeLast('.'),
                        path = path,
                        track = cursor.getInt(trackCol)
                    )
                )
            }
        }
    }

    /** 第二步：补齐真实标签与歌词标记（只在必要时读文件头）。 */
    private fun buildSong(row: Row, lrcNames: Set<String>): Song {
        var title = TextFix.fix(row.rawTitle)
        var artist = TextFix.fix(row.rawArtist)
        var album = TextFix.fix(row.rawAlbum).orEmpty()
        var track = row.track

        val titleUnknown = title == null || title == MediaStore.UNKNOWN_STRING
        val artistUnknown = artist == null || artist == MediaStore.UNKNOWN_STRING
        val needTags = titleUnknown || TextFix.isBroken(row.rawTitle) ||
            artistUnknown || TextFix.isBroken(row.rawArtist) || TextFix.isBroken(row.rawAlbum)
        val uri = ContentUris.withAppendedId(row.collection, row.id)
        // 同一首歌的两处校正共用一次标签读取：MIUI 几乎每首都会把缺失专辑兜底成
        // 文件夹名（"Music"），旧实现对每首歌都要再读一次 2MB 文件头
        var cachedTags: TrackTags? = null
        fun readTags(): TrackTags? =
            cachedTags ?: MetadataReader.readForScan(context, row.path, uri).also { cachedTags = it }
        if (needTags) {
            val tags = readTags()
            if (tags != null) {
                if (titleUnknown || TextFix.isBroken(row.rawTitle)) {
                    tags.title?.let { title = it }
                }
                if (artistUnknown || TextFix.isBroken(row.rawArtist)) {
                    tags.artist?.let { artist = it }
                }
                if (album.isEmpty() || TextFix.isBroken(row.rawAlbum)) {
                    tags.album?.let { album = it }
                }
                if (track <= 0) track = tags.trackNumber
            }
        }

        // MIUI/HyperOS 等系统会把文件所在文件夹名当作缺失专辑的兜底值（歌曲都在
        // Music/ 下时就全部显示 "Music"），这不是文件内的真实标签。若专辑恰好
        // 等于所在文件夹名，核对真实标签：真实为空就当作没有专辑。
        if (album.isNotEmpty()) {
            val folderName = File(row.path).parentFile?.name
            if (!folderName.isNullOrEmpty() && album.equals(folderName, ignoreCase = true)) {
                val real = readTags()
                if (real?.album.isNullOrBlank()) album = ""
            }
        }

        val finalTitle = title?.takeUnless { it == MediaStore.UNKNOWN_STRING }
            ?: TextFix.fix(row.displayName)
            ?: context.getString(R.string.unknown_title)
        val finalArtist = artist?.takeUnless { it == MediaStore.UNKNOWN_STRING }
            ?: context.getString(R.string.unknown_artist)

        return Song(
            id = row.id,
            title = finalTitle,
            artist = finalArtist,
            album = album,
            durationMs = row.durationMs,
            uri = uri,
            path = row.path,
            trackNumber = track.coerceAtLeast(0),
            hasLyrics = hasLrcFile(row.path, lrcNames),
            hasEmbeddedLyrics = LyricsIndex.hasEmbeddedLyrics(context, row.path, uri)
        )
    }

    /** 目录内的 .lrc 文件名集合（小写），用于批量判断歌词文件是否存在。 */
    private fun lrcNamesIn(dirPath: String): Set<String> {
        if (dirPath.isEmpty()) return emptySet()
        if (MediaDirAccess.filePathAccess(context)) {
            val dir = File(dirPath)
            val names = if (dir.isDirectory) dir.list() else null
            if (!names.isNullOrEmpty()) {
                return names.asSequence()
                    .filter { it.endsWith(".lrc", ignoreCase = true) }
                    .map { it.lowercase(Locale.ROOT) }
                    .toHashSet()
            }
        }
        // 没有文件路径访问权限（Android 11+ 且未授权媒体目录）时，
        // 改从用户授权的媒体目录里列同一目录
        return MediaDirAccess.lrcNames(context, dirPath) ?: emptySet()
    }

    private fun hasLrcFile(path: String, lrcNames: Set<String>): Boolean {
        if (path.isEmpty() || lrcNames.isEmpty()) return false
        val name = File(path).name.substringBeforeLast('.')
        return lrcNames.contains("$name.lrc".lowercase(Locale.ROOT))
    }

    private fun inFilter(filter: ScanFilter, pathValue: String): Boolean {
        if (filter.relativePath.isEmpty()) return true
        val target = filter.relativePath.trim('/')
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relative = pathValue.trim('/')
            relative == target || relative.startsWith("$target/")
        } else {
            inFilterAbsolute(filter, pathValue)
        }
    }

    private fun inFilterAbsolute(filter: ScanFilter, absolutePath: String): Boolean {
        val root = if (filter.volume == ScanFilter.VOLUME_PRIMARY) {
            Environment.getExternalStorageDirectory().absolutePath
        } else {
            "/storage/${filter.volume}"
        }
        val dir = File(root, filter.relativePath).absolutePath
        return absolutePath.replace('\\', '/').startsWith("$dir/")
    }
}

/**
 * 内嵌歌词索引：扫描时探测一次并落盘，列表只读 `Song.hasEmbeddedLyrics`，
 * 滚动时不再逐首读文件；下次启动扫描直接命中，不做重复 IO。
 *
 * 缓存键带上文件大小与修改时间，文件被替换或标签被改写后自动失效；
 * 索引条数超过上限时丢弃「没有歌词」的旧记录，避免无限增长。
 */
private object LyricsIndex {

    private const val PREFS_NAME = "lyrics_index"
    private const val KEY_WITH = "with_lyrics"
    private const val KEY_WITHOUT = "without_lyrics"
    private const val MAX_ENTRIES = 4096

    private var loaded = false
    private val withLyrics = HashSet<String>()
    private val withoutLyrics = HashSet<String>()
    private var dirty = false

    /**
     * 扫描时按目录并发补歌词标记，缓存本身要加锁；读文件放在锁外，
     * 不同目录的探测仍然可以并行。
     */
    fun hasEmbeddedLyrics(context: Context, path: String, uri: Uri): Boolean {
        val key = cacheKey(path)
        if (key != null) {
            synchronized(this) {
                load(context)
                if (withLyrics.contains(key)) return true
                if (withoutLyrics.contains(key)) return false
            }
        } else {
            synchronized(this) { load(context) }
        }
        val found = MetadataReader.hasEmbeddedLyrics(context, path, uri)
        if (key != null) {
            synchronized(this) {
                if (found) withLyrics.add(key) else withoutLyrics.add(key)
                dirty = true
            }
        }
        return found
    }

    /** 扫描结束时统一落盘，避免每首歌都写一次偏好。 */
    @Synchronized
    fun flush(context: Context) {
        if (!dirty) return
        prune(withoutLyrics)
        prune(withLyrics)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_WITH, HashSet(withLyrics))
            .putStringSet(KEY_WITHOUT, HashSet(withoutLyrics))
            .apply()
        dirty = false
    }

    /**
     * 超过上限时先丢掉文件已不存在的记录（改名/删除后的残留），仍然超限就整体清空。
     * 两个集合都要限制：只清「没有歌词」的话，反复改名会让「有歌词」集合无限增长。
     */
    private fun prune(keys: MutableSet<String>) {
        if (keys.size <= MAX_ENTRIES) return
        keys.retainAll { key -> File(key.substringBefore('|')).isFile }
        if (keys.size > MAX_ENTRIES) keys.clear()
    }

    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getStringSet(KEY_WITH, null)?.let { withLyrics.addAll(it) }
        prefs.getStringSet(KEY_WITHOUT, null)?.let { withoutLyrics.addAll(it) }
    }

    private fun cacheKey(path: String): String? {
        val file = path.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile } ?: return null
        return "${file.absolutePath}|${file.length()}|${file.lastModified()}"
    }
}
