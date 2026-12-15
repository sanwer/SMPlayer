package com.sanwer.smplayer

import java.io.File
import java.io.OutputStream

/**
 * 经内容流写标签的中间层。
 *
 * Android 11 起应用拿不到共享目录的文件路径写权限，只能经已授权的媒体目录文档
 * 或 MediaStore 写授权逐字节覆盖原文件；而标签写入需要随机读写、还要在格式不支持时
 * 保证原文件不变。这里把流程固定成三步：
 *
 * 1. 把原文件复制到应用缓存（[Source.read]），先留一份原样副本；
 * 2. 在缓存副本上跑 [TagWriter]，所有格式处理与校验逻辑与文件路径写入完全一致；
 * 3. 校验通过后用结果覆盖原文件（[Source.write]）；覆盖失败就用第 1 步的副本还原，
 *    保证不会留下写了一半的音频文件。
 */
object TagWriteBridge {

    /** 一个可以「读出来、整体写回去」的写入目标。 */
    interface Source {
        /** 把目标当前内容写进 [out]，成功返回 true。 */
        fun read(out: OutputStream): Boolean

        /** 用 [file] 的内容整体覆盖目标并确认落盘，成功返回 true。 */
        fun write(file: File): Boolean
    }

    fun write(
        cacheRoot: File,
        source: Source,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): TagWriter.Result {
        val dir = File(cacheRoot, "tagwrite")
        if (!dir.isDirectory && !dir.mkdirs()) {
            return TagWriter.Result(TagWriter.Status.FAILED, "无法创建临时目录")
        }
        val original = File(dir, "original.dat")
        val work = File(dir, "work.dat")
        try {
            val copied = runCatching {
                original.delete()
                val read = original.outputStream().use { source.read(it) }
                // 覆盖失败要靠这份副本还原：先确认它落盘，再动原文件
                read && FileSync.sync(original)
            }.getOrDefault(false)
            if (!copied) {
                return TagWriter.Result(TagWriter.Status.FAILED, "无法读取原文件，已取消写入")
            }
            work.delete()
            if (!runCatching { original.copyTo(work, overwrite = true) }.isSuccess) {
                return TagWriter.Result(TagWriter.Status.FAILED, "无法创建写入副本，已取消写入")
            }

            val result = TagWriter.write(work, title, artist, album, track)
            if (!result.isOk) {
                // 还没覆盖原文件：去掉 TagWriter 里针对缓存副本的备份提示，改说明原文件未动
                val reason = result.message?.substringBefore("；原文件已备份")?.trim().orEmpty()
                val message = if (reason.isEmpty()) "原文件未改动" else "$reason；原文件未改动"
                return TagWriter.Result(result.status, message)
            }

            val written = runCatching { source.write(work) }.getOrDefault(false)
            if (written) return result

            // 覆盖失败：把原样副本写回去，避免留下半截文件
            val restored = runCatching { source.write(original) }.getOrDefault(false)
            val message = if (restored) {
                "写入失败，已还原原文件"
            } else {
                "写入失败，原文件可能已损坏"
            }
            return TagWriter.Result(TagWriter.Status.FAILED, message)
        } finally {
            original.delete()
            work.delete()
            File(dir, work.name + ".bak").delete()
            File(dir, work.name + ".smptmp").delete()
            File(dir, work.name + ".smpbak").delete()
        }
    }
}

