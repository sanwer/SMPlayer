package com.sanwer.smplayer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.util.Locale

/** 已授权媒体目录里的一个文档；目前只用来访问同名 .lrc。 */
data class MediaDoc(val uri: Uri, val name: String)

/**
 * 用户授权的「媒体目录」（Storage Access Framework）。
 *
 * Android 11 起应用不能用文件路径读取共享目录里的非媒体文件，同目录同名的 .lrc
 * 歌词因此改为在这个已授权目录内用 [DocumentsContract] 查找与读写；
 * 媒体文件本身仍由 MediaStore / 文件路径访问，不需要全盘权限。
 */
object MediaDirAccess {

    /** 与 Lyrics 保持一致的单份歌词大小上限。 */
    private const val MAX_LRC_BYTES = 8L * 1024 * 1024

    /** 目录内容缓存条目：文件名与 documentId，扫描时同一目录只查一次。 */
    private class DirEntry(val items: List<Pair<String, String>>, val at: Long)

    private val childrenCache = HashMap<String, DirEntry>()

    /** 缓存有效期：用户可能在应用外增删歌词，过一会儿重新查询即可看到。 */
    private const val CACHE_TTL_MS = 10_000L

    /** 授权状态缓存：播放卡每次刷新都会问一次，避免反复跨进程查询。 */
    @Volatile
    private var grantedCache: Boolean? = null

    fun treeUri(context: Context): Uri? = AppSettings.mediaDirTree(context)

    /** 系统设置里改了授权后由界面调用，让下一次查询重新读取。 */
    fun invalidateGrantCache() {
        grantedCache = null
    }

    /** 已保存的授权是否仍然有效；系统收回授权时顺手清掉旧记录。 */
    fun isGranted(context: Context): Boolean {
        grantedCache?.let { return it }
        val uri = treeUri(context) ?: run {
            grantedCache = false
            return false
        }
        val held = runCatching {
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission
            }
        }.getOrDefault(false)
        if (!held) AppSettings.setMediaDirTree(context, null)
        grantedCache = held
        return held
    }

    /**
     * 是否还能用文件路径直接读共享目录：Android 10 及以下可以；
     * Android 11 起不再申请全盘权限，只有历史上已授予的旧安装才仍为 true。
     * 不满足时非媒体文件（.lrc）一律走已授权的媒体目录。
     */
    fun filePathAccess(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /**
     * 当前是否必须通过已授权的媒体目录才能读到 .lrc：
     * Android 11 起没有文件路径访问时，文件路径读不了共享目录里的非媒体文件。
     */
    fun needsGrant(context: Context): Boolean {
        if (filePathAccess(context)) return false
        return !isGranted(context)
    }

    /** 保存用户选择的媒体目录；返回是否成功持久化。 */
    fun saveGrant(context: Context, uri: Uri): Boolean {
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        // 个别提供方只给读权限：读不到写权限时退化为只读授权，歌词仍可显示
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, both)
        }.isSuccess || runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }.isSuccess
        if (!taken) return false
        AppSettings.setMediaDirTree(context, uri)
        grantedCache = true
        synchronized(childrenCache) { childrenCache.clear() }
        return true
    }

    /** 按「同目录、同文件名」找 .lrc；后缀大小写不敏感。 */
    fun findLrc(context: Context, audioPath: String): MediaDoc? {
        if (audioPath.isEmpty()) return null
        val dir = File(audioPath).parent.orEmpty()
        if (dir.isEmpty()) return null
        val base = File(audioPath).name.substringBeforeLast('.')
        if (base.isEmpty()) return null
        val target = "$base.lrc"
        val tree = treeUri(context) ?: return null
        val match = children(context, dir).orEmpty().firstOrNull {
            it.first.endsWith(".lrc", ignoreCase = true) && it.first.equals(target, ignoreCase = true)
        } ?: return null
        val uri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(tree, match.second)
        }.getOrNull() ?: return null
        return MediaDoc(uri, match.first)
    }

    /** 按绝对路径在已授权媒体目录里找同名文档（写标签、改名时用）。 */
    fun findDocument(context: Context, path: String): MediaDoc? {
        if (path.isEmpty()) return null
        val file = File(path)
        val dir = file.parent.orEmpty()
        if (dir.isEmpty()) return null
        val tree = treeUri(context) ?: return null
        val match = children(context, dir).orEmpty().firstOrNull {
            it.first.equals(file.name, ignoreCase = true)
        } ?: return null
        val uri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(tree, match.second)
        }.getOrNull() ?: return null
        return MediaDoc(uri, match.first)
    }

    /** 目录内已存在的文件名（小写）；无法访问该目录时返回 null。 */
    fun childNames(context: Context, dirPath: String): Set<String>? {
        val list = children(context, dirPath) ?: return null
        return list.asSequence().map { it.first.lowercase(Locale.ROOT) }.toHashSet()
    }

    /** 把文档内容整体读进 [out]；读完返回 true。 */
    fun copyTo(context: Context, doc: MediaDoc, out: java.io.OutputStream): Boolean = runCatching {
        context.contentResolver.openInputStream(doc.uri)?.use { input ->
            input.copyTo(out)
            true
        } ?: false
    }.onFailure { forgetIfRevoked(context, it) }.getOrDefault(false)

    /** 用 [input] 的内容整体覆盖文档并确认落盘；成功返回 true。 */
    fun copyFrom(context: Context, doc: MediaDoc, input: java.io.InputStream): Boolean = runCatching {
        overwrite(context, doc.uri) { out -> input.copyTo(out) }
        true
    }.onSuccess {
        invalidateChildren()
    }.onFailure { forgetIfRevoked(context, it) }.getOrDefault(false)

    /**
     * 用 [write] 整体覆盖 [uri] 指向的文档，并在关闭前强制刷到存储。
     *
     * 这里不用 openOutputStream 而走 [android.content.ContentResolver.openFileDescriptor]：
     * 提供方包装过的输出流拿不到文件描述符，无法 fsync，掉电或进程被杀时
     * 可能留下「界面提示已写入、磁盘上还是旧内容或半截文件」的结果。
     */
    fun overwrite(context: Context, uri: Uri, write: (java.io.OutputStream) -> Unit) {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "wt")
            ?: throw java.io.IOException("无法打开目标文件")
        // 流负责关闭描述符；fsync 必须在 close 之前，关闭后描述符就失效了
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { out ->
            write(out)
            out.flush()
            descriptor.fileDescriptor.sync()
        }
    }

    /** 目录里所有 .lrc 文件名（小写）；无法访问该目录时返回 null。 */
    fun lrcNames(context: Context, dirPath: String): Set<String>? {
        val list = children(context, dirPath) ?: return null
        return list.asSequence()
            .map { it.first }
            .filter { it.endsWith(".lrc", ignoreCase = true) }
            .map { it.lowercase(Locale.ROOT) }
            .toHashSet()
    }

    fun length(context: Context, doc: MediaDoc): Long = runCatching {
        context.contentResolver.query(doc.uri, arrayOf(Document.COLUMN_SIZE), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else -1L } ?: -1L
    }.getOrDefault(-1L)

    fun readBytes(context: Context, doc: MediaDoc): ByteArray? {
        if (length(context, doc) > MAX_LRC_BYTES) return null
        return runCatching {
            context.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() }
        }.onFailure { forgetIfRevoked(context, it) }.getOrNull()
    }

    fun writeBytes(context: Context, doc: MediaDoc, bytes: ByteArray): Boolean = runCatching {
        overwrite(context, doc.uri) { stream -> stream.write(bytes) }
        true
    }.onFailure { forgetIfRevoked(context, it) }.getOrDefault(false)

    fun delete(context: Context, doc: MediaDoc): Boolean = runCatching {
        DocumentsContract.deleteDocument(context.contentResolver, doc.uri)
    }.onSuccess {
        invalidateChildren()
    }.onFailure { forgetIfRevoked(context, it) }.getOrDefault(false)

    /** 在同一个已授权目录内改名；成功返回改名后的文档。 */
    fun rename(context: Context, doc: MediaDoc, newName: String): MediaDoc? = runCatching {
        val uri = DocumentsContract.renameDocument(context.contentResolver, doc.uri, newName)
        if (uri == null) null else MediaDoc(uri, newName)
    }.onSuccess {
        invalidateChildren()
    }.onFailure { forgetIfRevoked(context, it) }.getOrNull()

    /** 目录内容被本应用改动后清掉缓存，下一次查询拿到最新列表。 */
    private fun invalidateChildren() {
        synchronized(childrenCache) { childrenCache.clear() }
    }

    /** 列出目录内容；无授权、目录不在授权范围内或查询失败都返回 null。 */
    private fun children(context: Context, dirPath: String): List<Pair<String, String>>? {
        val normalized = dirPath.replace('\\', '/').trimEnd('/')
        if (normalized.isEmpty()) return null
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(childrenCache) {
            childrenCache[normalized]?.let { if (now - it.at <= CACHE_TTL_MS) return it.items }
        }
        val uri = childDocumentsUri(context, normalized)
        if (uri == null) return null
        val list = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { cursor ->
                val out = ArrayList<Pair<String, String>>(cursor.count)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0) ?: continue
                    val docId = cursor.getString(1) ?: continue
                    out.add(name to docId)
                }
                out
            }
        }.onFailure { forgetIfRevoked(context, it) }.getOrNull() ?: return null
        synchronized(childrenCache) { childrenCache[normalized] = DirEntry(list, now) }
        return list
    }

    private fun childDocumentsUri(context: Context, dirPath: String): Uri? {
        val tree = treeUri(context) ?: return null
        if (!isGranted(context)) return null
        val docId = docIdForPath(context, dirPath) ?: return null
        if (!insideTree(tree, docId)) return null
        return runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        }.getOrNull()
    }

    /** 目标文档是否落在已授权的媒体目录内。 */
    private fun insideTree(tree: Uri, docId: String): Boolean {
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return false
        val base = treeDocId.trimEnd('/')
        return if (base.endsWith(':')) docId.startsWith(base) else docId == base || docId.startsWith("$base/")
    }

    /** 绝对路径 → SAF documentId，例如 primary:Music/周杰伦/a.mp3 或 1A2B-3C4D:Music/a.mp3。 */
    private fun docIdForPath(context: Context, path: String): String? {
        val normalized = path.replace('\\', '/').trimEnd('/')
        if (normalized.isEmpty()) return null
        val primaryRoot = Environment.getExternalStorageDirectory().absolutePath
            .replace('\\', '/')
            .trimEnd('/')
        relativeUnder(primaryRoot, normalized)?.let {
            // SAF 的卷名是 primary，MediaStore 才用 external_primary
            return "primary:$it"
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        val storage = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return null
        for (volume in storage.storageVolumes) {
            val uuid = volume.uuid ?: continue
            if (uuid == ScanFilter.VOLUME_PRIMARY) continue
            // 可移除存储的挂载路径固定为 /storage/<UUID>，与 MediaStore 的卷名一致
            val relative = relativeUnder("/storage/$uuid", normalized) ?: continue
            return "$uuid:$relative"
        }
        return null
    }

    /** [path] 在 [root] 之下时返回相对路径（不带前导斜杠），否则返回 null。 */
    private fun relativeUnder(root: String, path: String): String? {
        if (path == root) return ""
        if (!path.startsWith("$root/")) return null
        return path.substring(root.length + 1)
    }

    /** 授权被系统收回后清掉旧记录，让界面重新给出「选择媒体目录」入口。 */
    private fun forgetIfRevoked(context: Context, error: Throwable) {
        if (error is SecurityException) {
            AppSettings.setMediaDirTree(context, null)
            grantedCache = false
            synchronized(childrenCache) { childrenCache.clear() }
        }
    }
}
