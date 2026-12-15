package com.sanwer.smplayer

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * 媒体标签写入器：只修改文件内部的标签，不改动文件名。
 *
 * - MP3：保留原有 ID3v2.2/2.3/2.4 的全部帧（封面等原样保留），只替换
 *   标题/作者/专辑/曲目号；原标签空间够用时原地覆盖，不移动音频数据；
 *   文件末尾存在 ID3v1 时一并更新，避免旧播放器读到过期信息。
 * - FLAC：重写 VORBIS_COMMENT 块，其余元数据块与音频帧原样保留。
 * - M4A/MP4：重建 moov/udta/meta/ilst，保持封面等其它原子；moov 位于 mdat 之前时
 *   同步修正 stco/co64 的块偏移。
 * - OGG Vorbis：重建注释头三个数据包并重新分页，后续音频页只调整页序号与 CRC。
 * - APE / WavPack：只重写文件末尾的 APEv2 标签条目，音频数据不动，封面等其它条目
 *   与 ID3v1 一并保留；原本带标签头的一并改成只留页脚。
 * - 其它格式返回 UNSUPPORTED，并给出可读的原因。
 *
 * 编码：ID3v2.4 与 Vorbis Comment 用 UTF-8，ID3v2.2/2.3 用带 BOM 的 UTF-16，
 * ID3v1 只支持单字节字符集，按 GB18030 写入（再读回时能被正确识别为中文）。
 */
object TagWriter {

    enum class Status { OK, UNSUPPORTED, FAILED }

    /** 写入结果；失败时 [message] 是可直接展示给用户的原因。 */
    data class Result(val status: Status, val message: String? = null) {
        val isOk: Boolean get() = status == Status.OK
    }

    fun write(file: File, title: String, artist: String, album: String, track: Int): Result {
        if (!file.isFile) return Result(Status.FAILED, "文件不存在或已被移动")
        val format = runCatching { detectFormat(file) }.getOrNull()
            ?: return Result(Status.UNSUPPORTED, "暂不支持写入该格式的标签")

        // 写前在同目录留一份可回滚副本：写完校验通过才删除，失败时保留给用户手动恢复
        val backup = File(file.parentFile, file.name + ".bak")
        val backupError = runCatching {
            backup.delete()
            file.copyTo(backup, overwrite = true)
        }.exceptionOrNull()
        if (backupError != null) {
            backup.delete()
            val reason = backupError.message ?: "I/O 错误"
            return Result(Status.FAILED, "无法创建备份，已取消写入：$reason")
        }

        val result = runCatching {
            when (format) {
                Format.MP3 -> writeMp3(file, title, artist, album, track, backup)
                Format.FLAC -> writeFlac(file, title, artist, album, track)
                Format.OGG -> writeOgg(file, title, artist, album, track)
                Format.MP4 -> writeMp4(file, title, artist, album, track)
                Format.APE, Format.WAVPACK -> writeApe(file, title, artist, album, track)
            }
        }.getOrElse { error ->
            val message = when (error) {
                is SecurityException -> "没有写入该文件的权限"
                is java.io.IOException -> "读写文件失败：${error.message ?: "I/O 错误"}"
                else -> error.message ?: "写入失败"
            }
            Result(Status.FAILED, message)
        }

        val verified = result.isOk && verifyWritten(file, format)
        if (verified) {
            backup.delete()
            // 备份清理也要落盘，否则掉电后可能又“复活”一份 .bak
            FileSync.syncDirectory(file.parentFile)
            return result
        }
        val failed = if (result.isOk) Result(Status.FAILED, "写入后校验失败") else result
        // 文件已按备份还原时备份会被删掉，此时不再提示备份位置
        val hint = if (backup.isFile) "原文件已备份为 ${backup.name}" else null
        val reason = failed.message?.takeIf { it.isNotBlank() }
        val message = listOfNotNull(reason, hint).joinToString("；").ifEmpty { null }
        return failed.copy(message = message)
    }

    private enum class Format { MP3, FLAC, OGG, MP4, APE, WAVPACK }

    /** 按文件头判定容器格式；不认识的格式不做写入。 */
    private fun detectFormat(file: File): Format? {
        val head = readHead(file, 12)
        return when {
            head.startsWith("ID3") || looksLikeMpeg(file) -> Format.MP3
            head.startsWith("fLaC") -> Format.FLAC
            head.startsWith("OggS") -> Format.OGG
            head.startsWith("ftyp", 4) -> Format.MP4
            head.startsWith("MAC ") -> Format.APE
            head.startsWith("wvpk") -> Format.WAVPACK
            else -> null
        }
    }

    /**
     * 写完后的校验：文件仍在、非空，格式头没有变化；
     * OGG 另外逐页校验结构和 CRC，避免写入过程把页写坏后仍然被当成成功。
     */
    private fun verifyWritten(file: File, format: Format): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        if (!runCatching { detectFormat(file) == format }.getOrDefault(false)) return false
        if (format != Format.OGG) return true
        return runCatching { oggPageStats(file).let { it.valid && it.pages > 0 } }.getOrDefault(false)
    }

    // ---------------- MP3 / ID3 ----------------

    private class Id3Frame(val id: String, val flags: Int, val data: ByteArray)

    private fun writeMp3(
        file: File,
        title: String,
        artist: String,
        album: String,
        track: Int,
        backup: File
    ): Result {
        val length = file.length()
        val tag = readId3v2(file)
        if (tag == null && hasId3Header(file)) {
            // 文件以 ID3 开头却解析不出标签（长度字段越界 / 版本异常）：
            // 继续写会把旧标签当音频原样复制进新文件，得到「双标签」，直接拒绝
            return Result(Status.FAILED, "ID3 标签结构异常，已取消写入")
        }
        val version = tag?.first?.takeIf { it in 2..4 } ?: 3
        val region = tag?.second ?: 0
        val frames = tag?.third ?: emptyList()
        val oldV1 = readId3v1(file)
        val audioStart = region.toLong()
        val audioEnd = length - if (oldV1 != null) 128 else 0
        if (audioEnd < audioStart) return Result(Status.FAILED, "标签长度超出文件范围，已取消写入")

        val newTag = buildId3v2(version, frames, title, artist, album, track)
        val newV1 = oldV1?.let { buildId3v1(it, title, artist, album, track) }

        if (tag != null && newTag.size <= region) {
            // 原地覆盖，音频数据不动，文件身份不变。
            // 用零字节补齐到原标签区长度后，标签头的长度必须把这段空白算进去，
            // 否则播放器会把音频起点算到空白之前。
            val padded = region - 10
            newTag[6] = ((padded shr 21) and 0x7F).toByte()
            newTag[7] = ((padded shr 14) and 0x7F).toByte()
            newTag[8] = ((padded shr 7) and 0x7F).toByte()
            newTag[9] = (padded and 0x7F).toByte()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0)
                raf.write(newTag)
                raf.write(ByteArray(region - newTag.size))
                if (newV1 != null) {
                    raf.seek(raf.length() - 128)
                    raf.write(newV1)
                }
            }
            if (!FileSync.sync(file) || !FileSync.syncDirectory(file.parentFile)) {
                // 原地写入已经改了原文件：落盘失败时用写前备份换回去，不能算成功
                val restored = restoreOriginal(backup, file)
                val message = if (restored) "写入后落盘失败，已还原原文件" else "写入后落盘失败"
                return Result(Status.FAILED, message)
            }
            return Result(Status.OK)
        }

        // 需要改变标签区长度：重写到临时文件后再替换
        val temp = tempFileFor(file)
        try {
            RandomAccessFile(file, "r").use { src ->
                RandomAccessFile(temp, "rw").use { dst ->
                    dst.setLength(0)
                    dst.write(newTag)
                    src.seek(audioStart)
                    copyRange(src, dst, audioEnd - audioStart)
                    newV1?.let { dst.write(it) }
                }
            }
            if (!FileSync.sync(temp)) {
                temp.delete()
                return Result(Status.FAILED, "写入后落盘失败，原文件未改动")
            }
            replaceFile(file, temp)
            return Result(Status.OK)
        } catch (error: Exception) {
            temp.delete()
            return Result(Status.FAILED, error.message)
        }
    }

    /** 解析头部 ID3v2 标签：版本、标签区总长度、全部帧。 */
    private fun readId3v2(file: File): Triple<Int, Int, List<Id3Frame>>? {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 10) return null
            val header = ByteArray(10)
            raf.readFully(header)
            if (!header.startsWith("ID3")) return null
            val version = header[3].toInt() and 0xFF
            if (version !in 2..4) return null
            val flags = header[5].toInt() and 0xFF
            val size = syncSafe(header, 6)
            if (size <= 0) return Triple(version, 10, emptyList())
            val region = 10 + size
            if (raf.length() < region) return null
            val body = ByteArray(size)
            raf.seek(10)
            raf.readFully(body)
            return Triple(version, region, parseFrames(body, version, flags))
        }
    }

    private fun parseFrames(body: ByteArray, version: Int, tagFlags: Int): List<Id3Frame> {
        val frames = ArrayList<Id3Frame>()
        val idLength = if (version == 2) 3 else 4
        val headerLength = if (version == 2) 6 else 10
        var pos = 0
        if (version >= 3 && tagFlags and 0x40 != 0) {
            pos = if (version >= 4) syncSafe(body, 0) else readIntBE(body, 0) + 4
        }
        while (pos + headerLength <= body.size) {
            val id = String(body, pos, idLength, Charsets.ISO_8859_1)
            if (id[0] == '\u0000' || !id.all { it.isLetterOrDigit() }) break
            val frameSize = when {
                version == 2 -> readIntBE24(body, pos + 3)
                version >= 4 -> syncSafe(body, pos + 4)
                else -> readIntBE(body, pos + 4)
            }
            if (frameSize <= 0 || pos + headerLength + frameSize > body.size) break
            val flags = if (version == 2) {
                0
            } else {
                ((body[pos + 8].toInt() and 0xFF) shl 8) or (body[pos + 9].toInt() and 0xFF)
            }
            frames.add(
                Id3Frame(id, flags, body.copyOfRange(pos + headerLength, pos + headerLength + frameSize))
            )
            pos += headerLength + frameSize
        }
        return frames
    }

    private fun buildId3v2(
        version: Int,
        frames: List<Id3Frame>,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray {
        val ids = if (version == 2) {
            listOf("TT2", "TP1", "TAL", "TRK")
        } else {
            listOf("TIT2", "TPE1", "TALB", "TRCK")
        }
        val values = listOf(title, artist, album, if (track > 0) track.toString() else "")
        val replaced = ids.toHashSet()

        val out = ArrayList<Id3Frame>()
        for (frame in frames) if (frame.id !in replaced) out.add(frame)
        ids.forEachIndexed { index, id ->
            val value = values[index].trim()
            if (value.isNotEmpty()) out.add(Id3Frame(id, 0, encodeTextFrame(version, value)))
        }

        val body = ByteArrayOutputStream()
        for (frame in out) {
            body.write(frame.id.toByteArray(Charsets.ISO_8859_1))
            val size = frame.data.size
            when {
                version == 2 -> {
                    body.write((size shr 16) and 0xFF)
                    body.write((size shr 8) and 0xFF)
                    body.write(size and 0xFF)
                }

                version >= 4 -> {
                    body.write((size shr 21) and 0x7F)
                    body.write((size shr 14) and 0x7F)
                    body.write((size shr 7) and 0x7F)
                    body.write(size and 0x7F)
                    body.write((frame.flags shr 8) and 0xFF)
                    body.write(frame.flags and 0xFF)
                }

                else -> {
                    body.write((size shr 24) and 0xFF)
                    body.write((size shr 16) and 0xFF)
                    body.write((size shr 8) and 0xFF)
                    body.write(size and 0xFF)
                    body.write((frame.flags shr 8) and 0xFF)
                    body.write(frame.flags and 0xFF)
                }
            }
            body.write(frame.data)
        }

        val content = body.toByteArray()
        val header = ByteArray(10)
        "ID3".toByteArray(Charsets.ISO_8859_1).copyInto(header)
        header[3] = version.toByte()
        header[4] = 0
        header[5] = 0
        header[6] = ((content.size shr 21) and 0x7F).toByte()
        header[7] = ((content.size shr 14) and 0x7F).toByte()
        header[8] = ((content.size shr 7) and 0x7F).toByte()
        header[9] = (content.size and 0x7F).toByte()

        val result = ByteArray(10 + content.size)
        header.copyInto(result)
        content.copyInto(result, 10)
        return result
    }

    /** 文本帧：v2.4 用 UTF-8，v2.2/v2.3 用带 BOM 的 UTF-16。 */
    private fun encodeTextFrame(version: Int, text: String): ByteArray {
        if (version >= 4) {
            val raw = text.toByteArray(Charsets.UTF_8)
            val out = ByteArray(1 + raw.size)
            out[0] = 3
            raw.copyInto(out, 1)
            return out
        }
        val raw = text.toByteArray(Charsets.UTF_16LE)
        val out = ByteArray(3 + raw.size)
        out[0] = 1
        out[1] = 0xFF.toByte()
        out[2] = 0xFE.toByte()
        raw.copyInto(out, 3)
        return out
    }

    private fun readId3v1(file: File): ByteArray? {
        val length = file.length()
        if (length < 128) return null
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(length - 128)
            val block = ByteArray(128)
            raf.readFully(block)
            return if (block.startsWith("TAG")) block else null
        }
    }

    /** ID3v1 字段最长 30 字节，按 GB18030 截断且不切断多字节字符。 */
    private fun buildId3v1(
        old: ByteArray,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray {
        val block = ByteArray(128)
        old.copyInto(block)
        "TAG".toByteArray(Charsets.ISO_8859_1).copyInto(block, 0)
        encodeV1Field(title).copyInto(block, 3)
        encodeV1Field(artist).copyInto(block, 33)
        encodeV1Field(album).copyInto(block, 63)
        block[125] = 0
        block[126] = track.coerceIn(0, 255).toByte()
        return block
    }

    private fun encodeV1Field(text: String): ByteArray {
        val out = ByteArray(30)
        val bytes = encodeLegacy(text)
        bytes.copyInto(out, 0, 0, minOf(bytes.size, 30))
        return out
    }

    private fun encodeLegacy(text: String): ByteArray {
        for (charset in LEGACY_CHARSETS) {
            val encoded = runCatching { text.toByteArray(charset) }.getOrNull() ?: continue
            if (String(encoded, charset) == text) return encoded
        }
        return text.map { if (it.code <= 0xFF) it else '?' }.joinToString("").toByteArray(Charsets.ISO_8859_1)
    }

    // ---------------- FLAC ----------------

    private class FlacBlock(val type: Int, val data: ByteArray)

    private fun writeFlac(
        file: File,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): Result {
        val temp = tempFileFor(file)
        try {
            RandomAccessFile(file, "r").use { src ->
                val blocks = ArrayList<FlacBlock>()
                if (!src.readMagic()) return Result(Status.UNSUPPORTED)
                var last = false
                while (!last) {
                    val head = ByteArray(4)
                    src.readFully(head)
                    last = (head[0].toInt() and 0x80) != 0
                    val type = head[0].toInt() and 0x7F
                    val size = ((head[1].toInt() and 0xFF) shl 16) or
                        ((head[2].toInt() and 0xFF) shl 8) or
                        (head[3].toInt() and 0xFF)
                    if (size < 0 || src.filePointer + size > src.length()) return Result(Status.FAILED)
                    val data = ByteArray(size)
                    src.readFully(data)
                    blocks.add(FlacBlock(type, data))
                }
                val audioStart = src.filePointer
                val index = blocks.indexOfFirst { it.type == 4 }
                val comment = buildVorbisComment(
                    if (index >= 0) blocks[index].data else null,
                    title,
                    artist,
                    album,
                    track
                )
                if (index >= 0) {
                    blocks[index] = FlacBlock(4, comment)
                } else {
                    blocks.add(1.coerceAtMost(blocks.size), FlacBlock(4, comment))
                }

                RandomAccessFile(temp, "rw").use { dst ->
                    dst.setLength(0)
                    dst.write("fLaC".toByteArray(Charsets.ISO_8859_1))
                    blocks.forEachIndexed { i, block ->
                        dst.write((if (i == blocks.size - 1) 0x80 else 0) or block.type)
                        dst.write((block.data.size shr 16) and 0xFF)
                        dst.write((block.data.size shr 8) and 0xFF)
                        dst.write(block.data.size and 0xFF)
                        dst.write(block.data)
                    }
                    src.seek(audioStart)
                    copyRange(src, dst, src.length() - audioStart)
                }
            }
            if (!FileSync.sync(temp)) {
                temp.delete()
                return Result(Status.FAILED, "写入后落盘失败，原文件未改动")
            }
            replaceFile(file, temp)
            return Result(Status.OK)
        } catch (error: Exception) {
            temp.delete()
            return Result(Status.FAILED, error.message)
        }
    }

    private fun buildVorbisComment(
        old: ByteArray?,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray {
        var vendor = "SMPlayer"
        val entries = ArrayList<String>()
        if (old != null && old.size >= 8) {
            runCatching {
                var pos = 0
                val vendorSize = readIntLE(old, pos)
                pos += 4
                if (vendorSize in 0..old.size - 4) {
                    if (vendorSize > 0) vendor = String(old, pos, vendorSize, Charsets.UTF_8)
                    pos += vendorSize
                    if (pos + 4 <= old.size) {
                        val count = readIntLE(old, pos)
                        pos += 4
                        for (i in 0 until count.coerceIn(0, 4096)) {
                            if (pos + 4 > old.size) break
                            val length = readIntLE(old, pos)
                            pos += 4
                            if (length < 0 || pos + length > old.size) break
                            entries.add(String(old, pos, length, Charsets.UTF_8))
                            pos += length
                        }
                    }
                }
            }
        }
        val replaced = setOf("title", "artist", "album", "tracknumber")
        val kept = entries.filter { entry ->
            entry.substringBefore('=', "").lowercase() !in replaced
        }
        val added = ArrayList<String>()
        if (title.isNotBlank()) added.add("TITLE=$title")
        if (artist.isNotBlank()) added.add("ARTIST=$artist")
        if (album.isNotBlank()) added.add("ALBUM=$album")
        if (track > 0) added.add("TRACKNUMBER=$track")

        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        val all = kept + added
        val out = ByteArrayOutputStream()
        writeIntLE(out, vendorBytes.size)
        out.write(vendorBytes)
        writeIntLE(out, all.size)
        for (entry in all) {
            val bytes = entry.toByteArray(Charsets.UTF_8)
            writeIntLE(out, bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    // ---------------- M4A / MP4 ----------------

    private class AtomInfo(val type: String, val start: Int, val size: Int)

    private fun writeMp4(
        file: File,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): Result {
        val atoms = readTopLevelAtoms(file)
        val moov = atoms.firstOrNull { it.type == "moov" }
            ?: return Result(Status.FAILED, "文件结构异常：未找到 moov 原子")
        val mdat = atoms.firstOrNull { it.type == "mdat" }
            ?: return Result(Status.FAILED, "文件结构异常：未找到 mdat 原子")
        if (moov.size > MAX_MP4_MOOV) return Result(Status.FAILED, "moov 体积过大，暂不支持写入")

        val moovBytes = ByteArray(moov.size.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(moov.offset)
            raf.readFully(moovBytes)
        }
        val rebuilt = rebuildMoov(moovBytes, title, artist, album, track)
            ?: return Result(Status.FAILED, "无法解析 moov 结构，文件可能已损坏")
        val delta = (rebuilt.size - moovBytes.size).toLong()
        // moov 在 mdat 之前时，moov 变大/变小会让音频数据整体位移，需要修正块偏移
        if (delta != 0L && moov.offset < mdat.offset) {
            patchChunkOffsets(rebuilt, delta)
        }
        val newMoov = rebuilt

        val temp = tempFileFor(file)
        try {
            RandomAccessFile(file, "r").use { src ->
                RandomAccessFile(temp, "rw").use { dst ->
                    dst.setLength(0)
                    for (atom in atoms) {
                        if (atom.offset > dst.filePointer) {
                            src.seek(dst.filePointer)
                            copyRange(src, dst, atom.offset - dst.filePointer)
                        }
                        if (atom.type == "moov") {
                            dst.write(newMoov)
                        } else {
                            src.seek(atom.offset)
                            copyRange(src, dst, atom.size)
                        }
                    }
                    val end = src.length()
                    if (end > dst.filePointer) {
                        src.seek(dst.filePointer)
                        copyRange(src, dst, end - dst.filePointer)
                    }
                }
            }
            if (!FileSync.sync(temp)) {
                temp.delete()
                return Result(Status.FAILED, "写入后落盘失败，原文件未改动")
            }
            replaceFile(file, temp)
            return Result(Status.OK)
        } catch (error: Exception) {
            temp.delete()
            return Result(Status.FAILED, error.message ?: "写入 M4A 标签失败")
        }
    }

    private class Mp4Atom(val type: String, val offset: Long, val size: Long)

    private fun readTopLevelAtoms(file: File): List<Mp4Atom> {
        val atoms = ArrayList<Mp4Atom>()
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            var pos = 0L
            while (pos + 8 <= length) {
                raf.seek(pos)
                val head = ByteArray(8)
                raf.readFully(head)
                var size = readIntBE(head, 0).toLong() and 0xFFFFFFFFL
                val type = String(head, 4, 4, Charsets.ISO_8859_1)
                var headerSize = 8L
                if (size == 1L) {
                    val big = ByteArray(8)
                    raf.readFully(big)
                    size = readLongBE(big, 0)
                    headerSize = 16L
                } else if (size == 0L) {
                    size = length - pos
                }
                if (size < headerSize || pos + size > length) break
                atoms.add(Mp4Atom(type, pos, size))
                pos += size
            }
        }
        return atoms
    }

    private fun parseAtoms(data: ByteArray, from: Int, to: Int): List<AtomInfo> {
        val list = ArrayList<AtomInfo>()
        var pos = from
        while (pos + 8 <= to) {
            var size = readIntBE(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1) {
                size = readLongBE(data, pos + 8).toInt()
                header = 16
            } else if (size == 0) {
                size = to - pos
            }
            if (size < header || pos + size > to) break
            list.add(AtomInfo(type, pos, size))
            pos += size
        }
        return list
    }

    private fun rebuildMoov(
        moov: ByteArray,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray? {
        if (moov.size < 8) return null
        val children = parseAtoms(moov, 8, moov.size)
        val udta = children.firstOrNull { it.type == "udta" }
        val udtaBytes = udta?.let { moov.copyOfRange(it.start, it.start + it.size) }
        val newUdta = rebuildUdta(udtaBytes, title, artist, album, track) ?: return null

        val out = ByteArrayOutputStream()
        writeIntBE(out, 0)
        out.write("moov".toByteArray(Charsets.ISO_8859_1))
        for (child in children) {
            if (child.type == "udta") {
                out.write(newUdta)
            } else {
                out.write(moov, child.start, child.size)
            }
        }
        if (udta == null) out.write(newUdta)
        return out.toByteArray().withAtomSize()
    }

    private fun rebuildUdta(
        udta: ByteArray?,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray? {
        val children = if (udta != null && udta.size >= 8) parseAtoms(udta, 8, udta.size) else emptyList()
        val meta = children.firstOrNull { it.type == "meta" }
        val metaBytes = meta?.let { udta!!.copyOfRange(it.start, it.start + it.size) }
        val newMeta = rebuildMeta(metaBytes, title, artist, album, track) ?: return null

        val out = ByteArrayOutputStream()
        writeIntBE(out, 0)
        out.write("udta".toByteArray(Charsets.ISO_8859_1))
        for (child in children) {
            when (child.type) {
                "meta" -> out.write(newMeta)
                // 旧式直挂 udta 的标签丢弃，避免与 meta/ilst 里的新值重复
                "\u00A9nam", "\u00A9ART", "\u00A9alb", "trkn" -> Unit
                else -> out.write(udta!!, child.start, child.size)
            }
        }
        if (meta == null) out.write(newMeta)
        return out.toByteArray().withAtomSize()
    }

    private fun rebuildMeta(
        meta: ByteArray?,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray? {
        // meta 是 fullbox：8 字节头 + 4 字节 version/flags
        val children = if (meta != null && meta.size >= 12) parseAtoms(meta, 12, meta.size) else emptyList()
        val ilst = children.firstOrNull { it.type == "ilst" }
        val ilstBytes = ilst?.let { meta!!.copyOfRange(it.start, it.start + it.size) }
        val newIlst = rebuildIlst(ilstBytes, title, artist, album, track)

        val out = ByteArrayOutputStream()
        writeIntBE(out, 0)
        out.write("meta".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(0, 0, 0, 0))
        for (child in children) {
            if (child.type == "ilst") out.write(newIlst) else out.write(meta!!, child.start, child.size)
        }
        if (ilst == null) {
            out.write(MP4_HANDLER_ATOM)
            out.write(newIlst)
        }
        return out.toByteArray().withAtomSize()
    }

    private fun rebuildIlst(
        ilst: ByteArray?,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray {
        val children = if (ilst != null && ilst.size >= 8) parseAtoms(ilst, 8, ilst.size) else emptyList()
        val out = ByteArrayOutputStream()
        writeIntBE(out, 0)
        out.write("ilst".toByteArray(Charsets.ISO_8859_1))
        for (child in children) {
            // 已知标签稍后统一重写，其余（封面、歌词、音量等）原样保留
            if (child.type in MP4_REWRITTEN_TAGS) continue
            out.write(ilst!!, child.start, child.size)
        }
        if (title.isNotBlank()) out.write(mp4TextItem("\u00A9nam", title))
        if (artist.isNotBlank()) out.write(mp4TextItem("\u00A9ART", artist))
        if (album.isNotBlank()) out.write(mp4TextItem("\u00A9alb", album))
        if (track > 0) out.write(mp4TrackItem(track))
        return out.toByteArray().withAtomSize()
    }

    private fun mp4TextItem(type: String, value: String): ByteArray {
        val payload = value.toByteArray(Charsets.UTF_8)
        val data = ByteArrayOutputStream()
        writeIntBE(data, 8 + 8 + payload.size)
        data.write("data".toByteArray(Charsets.ISO_8859_1))
        writeIntBE(data, 1) // 1 = UTF-8 文本
        writeIntBE(data, 0) // 语言/国家
        data.write(payload)
        val body = data.toByteArray()

        val out = ByteArrayOutputStream()
        writeIntBE(out, 8 + body.size)
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun mp4TrackItem(track: Int): ByteArray {
        val payload = byteArrayOf(
            0, 0,
            ((track shr 8) and 0xFF).toByte(), (track and 0xFF).toByte(),
            0, 0, 0, 0
        )
        val data = ByteArrayOutputStream()
        writeIntBE(data, 8 + 8 + payload.size)
        data.write("data".toByteArray(Charsets.ISO_8859_1))
        writeIntBE(data, 0) // 0 = 二进制
        writeIntBE(data, 0)
        data.write(payload)
        val body = data.toByteArray()

        val out = ByteArrayOutputStream()
        writeIntBE(out, 8 + body.size)
        out.write("trkn".toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    /** 把 mdat 位移后的偏移量补回 stco/co64。 */
    private fun patchChunkOffsets(moov: ByteArray, delta: Long) {
        patchOffsetsIn(moov, 8, moov.size, delta)
    }

    private fun patchOffsetsIn(data: ByteArray, from: Int, to: Int, delta: Long) {
        for (atom in parseAtoms(data, from, to)) {
            when (atom.type) {
                "stco" -> {
                    val countPos = atom.start + 8 + 4
                    val count = readIntBE(data, countPos)
                    for (i in 0 until count) {
                        val pos = atom.start + 8 + 8 + i * 4
                        if (pos + 4 > atom.start + atom.size) break
                        val value = readIntBE(data, pos).toLong() and 0xFFFFFFFFL
                        writeIntBE(data, pos, (value + delta).coerceIn(0L, 0xFFFFFFFFL).toInt())
                    }
                }

                "co64" -> {
                    val countPos = atom.start + 8 + 4
                    val count = readIntBE(data, countPos)
                    for (i in 0 until count) {
                        val pos = atom.start + 8 + 8 + i * 8
                        if (pos + 8 > atom.start + atom.size) break
                        val value = readLongBE(data, pos)
                        writeLongBE(data, pos, (value + delta).coerceAtLeast(0L))
                    }
                }

                "trak", "mdia", "minf", "stbl", "edts", "dinf", "udta" ->
                    patchOffsetsIn(data, atom.start + 8, atom.start + atom.size, delta)
            }
        }
    }

    // ---------------- OGG Vorbis ----------------

    private fun writeOgg(
        file: File,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): Result {
        val temp = tempFileFor(file)
        RandomAccessFile(file, "r").use { src ->
            var pos = 0L
            val packets = ArrayList<ByteArray>()
            val packet = ByteArrayOutputStream()
            var serial = 0
            var headerPages = 0
            // 第 3 个包读完时同一页里还没消费的段与数据：属于后续音频包，
            // 必须接到新头部的后面，不能像原来那样整页跳过。
            var tail: OggTail? = null
            while (packets.size < 3 && pos + 27 <= src.length()) {
                src.seek(pos)
                val head = ByteArray(27)
                src.readFully(head)
                if (!head.startsWith("OggS")) {
                    return Result(Status.FAILED, "文件结构异常：不是有效的 Ogg 文件")
                }
                val segments = head[26].toInt() and 0xFF
                val lacing = ByteArray(segments)
                src.readFully(lacing)
                val dataSize = lacing.sumOf { it.toInt() and 0xFF }
                val data = ByteArray(dataSize)
                src.readFully(data)
                serial = readIntLE(head, 14)

                var offset = 0
                var cut = -1
                for (i in 0 until segments) {
                    val len = lacing[i].toInt() and 0xFF
                    packet.write(data, offset, len)
                    offset += len
                    if (len < 255) {
                        packets.add(packet.toByteArray())
                        packet.reset()
                        if (packets.size == 3) {
                            cut = i
                            break
                        }
                    }
                }
                if (cut >= 0 && cut + 1 < segments) {
                    // 切点之后的 lacing 段与数据整体保留：它们从新包边界开始，
                    // 拼成的新页紧跟 setup 头，字节一一对应不丢。
                    tail = OggTail(
                        lacing.copyOfRange(cut + 1, segments),
                        data.copyOfRange(offset, dataSize),
                        head[5].toInt() and 0xFF,
                        readLongLE(head, 6)
                    )
                }
                pos += 27L + segments + dataSize
                headerPages++
            }
            if (packets.size < 3) return Result(Status.FAILED, "Ogg 头部信息不完整，无法写入")
            val ident = packets[0]
            if (ident.size < 7 || String(ident, 1, 6, Charsets.ISO_8859_1) != "vorbis") {
                return Result(Status.UNSUPPORTED, "该 Ogg 文件不是 Vorbis 编码，暂不支持写入标签")
            }
            val comment = packets[1]
            val setup = packets[2]
            val oldComment = if (comment.size > 7) comment.copyOfRange(7, comment.size) else null
            val commentBody = buildVorbisComment(oldComment, title, artist, album, track)
            val newComment = ByteArray(7 + commentBody.size + 1)
            newComment[0] = 3
            "vorbis".toByteArray(Charsets.ISO_8859_1).copyInto(newComment, 1)
            commentBody.copyInto(newComment, 7)
            newComment[newComment.size - 1] = 1 // 注释头结尾的 framing bit

            val headerPageBytes = ArrayList<ByteArray>()
            headerPageBytes.add(oggPage(ident, serial, 0, 0x02, 0L) ?: return Result(Status.FAILED, "Ogg 头部分页失败"))
            headerPageBytes.add(oggPage(newComment, serial, 1, 0x00, 0L) ?: return Result(Status.FAILED, "歌词/标签过长，Ogg 分页失败"))
            headerPageBytes.add(oggPage(setup, serial, 2, 0x00, 0L) ?: return Result(Status.FAILED, "Ogg 头部分页失败"))

            // 尾部剩余段单独成页：它从新包开始，所以 continued/BOS 位清零，只保留 EOS；
            // 页内没有完整包时 granule 按规范写 -1，否则沿用原页（最后一个完整包没变）。
            val tailPage = tail?.let { remaining ->
                val granule =
                    if (remaining.lacing.any { (it.toInt() and 0xFF) < 255 }) remaining.granule else -1L
                oggPageFromLacing(
                    remaining.lacing,
                    remaining.data,
                    serial,
                    headerPageBytes.size,
                    remaining.flags and 0x04,
                    granule
                )
            }
            val newPagesBeforeAudio = headerPageBytes.size + (if (tailPage != null) 1 else 0)
            val seqDelta = newPagesBeforeAudio - headerPages
            // 写前记录原始页数与数据量，写完用它判断音频页有没有被截断
            val original = oggPageStats(file)
            try {
                RandomAccessFile(temp, "rw").use { dst ->
                    dst.setLength(0)
                    for (page in headerPageBytes) dst.write(page)
                    tailPage?.let { dst.write(it) }
                    while (pos + 27 <= src.length()) {
                        src.seek(pos)
                        val head = ByteArray(27)
                        src.readFully(head)
                        if (!head.startsWith("OggS")) break
                        val segments = head[26].toInt() and 0xFF
                        val lacing = ByteArray(segments)
                        src.readFully(lacing)
                        val dataSize = lacing.sumOf { it.toInt() and 0xFF }
                        val data = ByteArray(dataSize)
                        src.readFully(data)

                        val page = ByteArray(27 + segments + dataSize)
                        head.copyInto(page, 0)
                        writeIntLE(page, 18, readIntLE(head, 18) + seqDelta)
                        writeIntLE(page, 22, 0)
                        lacing.copyInto(page, 27)
                        data.copyInto(page, 27 + segments)
                        writeIntLE(page, 22, oggCrc(page))
                        dst.write(page)
                        pos += 27L + segments + dataSize
                    }
                }
                if (!FileSync.sync(temp)) {
                    temp.delete()
                    return Result(Status.FAILED, "写入后落盘失败，原文件未改动")
                }
                val written = oggPageStats(temp)
                val expectedPages = newPagesBeforeAudio + (original.pages - headerPages)
                val dataIntact = written.dataBytes - newComment.size == original.dataBytes - comment.size
                if (!written.valid || written.pages != expectedPages || !dataIntact) {
                    temp.delete()
                    return Result(Status.FAILED, "写入后校验失败：Ogg 音频数据不完整")
                }
            } catch (error: Exception) {
                temp.delete()
                return Result(Status.FAILED, error.message ?: "写入 OGG 标签失败")
            }
        }
        // 源文件句柄必须先关闭：Windows 上句柄未释放时重命名会被拒绝
        return try {
            replaceFile(file, temp)
            Result(Status.OK)
        } catch (error: Exception) {
            temp.delete()
            Result(Status.FAILED, error.message ?: "写入 OGG 标签失败")
        }
    }

    /** 头部页里尚未消费的尾部（段、数据、页标志与 granule）。 */
    private class OggTail(
        val lacing: ByteArray,
        val data: ByteArray,
        val flags: Int,
        val granule: Long
    )

    /** 一页 Ogg 的结构统计：页数、数据字节数，以及逐页 CRC 是否正确。 */
    private class OggStats(val pages: Int, val dataBytes: Long, val valid: Boolean)

    /** 顺序扫描整个 Ogg 文件，统计页数与数据量并校验每页 CRC。 */
    private fun oggPageStats(file: File): OggStats {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            var pos = 0L
            var pages = 0
            var dataBytes = 0L
            while (pos + 27 <= length) {
                raf.seek(pos)
                val head = ByteArray(27)
                raf.readFully(head)
                if (!head.startsWith("OggS")) return OggStats(pages, dataBytes, false)
                val segments = head[26].toInt() and 0xFF
                val lacing = ByteArray(segments)
                raf.readFully(lacing)
                val dataSize = lacing.sumOf { it.toInt() and 0xFF }
                val pageSize = 27 + segments + dataSize
                if (pos + pageSize > length) return OggStats(pages, dataBytes, false)
                val page = ByteArray(pageSize)
                raf.seek(pos)
                raf.readFully(page)
                val stored = readIntLE(page, 22)
                writeIntLE(page, 22, 0)
                if (oggCrc(page) != stored) return OggStats(pages, dataBytes, false)
                pages++
                dataBytes += dataSize
                pos += pageSize
            }
            return OggStats(pages, dataBytes, pos == length)
        }
    }

    /** 按给定的 lacing 段与数据封一页（用于把原页剩下的段原样搬出来）。 */
    private fun oggPageFromLacing(
        lacing: ByteArray,
        data: ByteArray,
        serial: Int,
        sequence: Int,
        headerType: Int,
        granule: Long
    ): ByteArray {
        val page = ByteArray(27 + lacing.size + data.size)
        "OggS".toByteArray(Charsets.ISO_8859_1).copyInto(page, 0)
        page[4] = 0
        page[5] = headerType.toByte()
        writeLongLE(page, 6, granule)
        writeIntLE(page, 14, serial)
        writeIntLE(page, 18, sequence)
        page[26] = lacing.size.toByte()
        lacing.copyInto(page, 27)
        data.copyInto(page, 27 + lacing.size)
        writeIntLE(page, 22, oggCrc(page))
        return page
    }

    /** 把单个 Vorbis 数据包封成一个 Ogg 页；包过大（超过 255 段）时返回 null。 */
    private fun oggPage(
        packet: ByteArray,
        serial: Int,
        sequence: Int,
        headerType: Int,
        granule: Long
    ): ByteArray? {
        val lacing = ArrayList<Byte>()
        var offset = 0
        while (packet.size - offset >= 255) {
            lacing.add(255.toByte())
            offset += 255
        }
        lacing.add((packet.size - offset).toByte())
        if (lacing.size > 255) return null

        val page = ByteArray(27 + lacing.size + packet.size)
        "OggS".toByteArray(Charsets.ISO_8859_1).copyInto(page, 0)
        page[4] = 0
        page[5] = headerType.toByte()
        writeLongLE(page, 6, granule)
        writeIntLE(page, 14, serial)
        writeIntLE(page, 18, sequence)
        page[26] = lacing.size.toByte()
        for (i in lacing.indices) page[27 + i] = lacing[i]
        packet.copyInto(page, 27 + lacing.size)
        writeIntLE(page, 22, oggCrc(page))
        return page
    }

    private fun oggCrc(data: ByteArray): Int {
        var crc = 0
        for (byte in data) {
            crc = (crc shl 8) xor OGG_CRC_TABLE[((crc ushr 24) xor (byte.toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    // ---------------- APE / WavPack（尾部署名 APEv2 标签） ----------------

    /** 解析出来的尾部 APEv2 结构；没有标签时 [items] 为空。 */
    private class ApeTag(
        /** 标签之前的结束位置（即音频区末尾），新标签从这里开始写。 */
        val audioEnd: Long,
        /** 文件末尾是否跟着 128 字节 ID3v1（原样保留）。 */
        val hasId3v1: Boolean,
        /** 原标签里不涉及本次修改的条目（原样字节）。 */
        val items: List<ByteArray>
    )

    /**
     * APE 与 WavPack 都用文件末尾的 APEv2 标签：音频数据不动，只重写尾部的
     * 标签条目（保留封面等其它字段），再按需保留 ID3v1。
     */
    private fun writeApe(
        file: File,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): Result {
        val tag = readApeTag(file)
        val newTag = buildApeTag(tag.items, title, artist, album, track)
        val id3v1 = if (tag.hasId3v1) readRange(file, tag.audioEnd, 128L) else null
        val temp = tempFileFor(file)
        try {
            RandomAccessFile(file, "r").use { src ->
                RandomAccessFile(temp, "rw").use { dst ->
                    dst.setLength(0)
                    src.seek(0)
                    copyRange(src, dst, tag.audioEnd)
                    dst.write(newTag)
                    id3v1?.let { dst.write(it) }
                }
            }
            if (!FileSync.sync(temp)) {
                temp.delete()
                return Result(Status.FAILED, "写入后落盘失败，原文件未改动")
            }
            replaceFile(file, temp)
            return Result(Status.OK)
        } catch (error: Exception) {
            temp.delete()
            return Result(Status.FAILED, error.message)
        }
    }

    /** 读取文件末尾的 APEv2 标签（含可选的标签头）与 ID3v1 位置。 */
    private fun readApeTag(file: File): ApeTag {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            var end = length
            var hasId3v1 = false
            if (length >= 128) {
                val v1 = ByteArray(3)
                raf.seek(length - 128)
                raf.readFully(v1)
                if (v1.startsWith("TAG")) {
                    hasId3v1 = true
                    end = length - 128
                }
            }
            val footerPos = end - 32
            if (footerPos < 0) return ApeTag(end, hasId3v1, emptyList())

            val footer = ByteArray(32)
            raf.seek(footerPos)
            raf.readFully(footer)
            if (!footer.startsWith("APETAGEX")) return ApeTag(end, hasId3v1, emptyList())

            val tagSize = readIntLE(footer, 12)
            val itemCount = readIntLE(footer, 16)
            val flags = readIntLE(footer, 20)
            val hasHeader = flags and 0x80000000.toInt() != 0
            // tagSize 不含可选的标签头，所以条目区起点是「页脚位置 - tagSize + 32」
            val itemsStart = footerPos + 32 - tagSize
            val headerSize = if (hasHeader) 32 else 0
            if (tagSize < 32 || itemsStart - headerSize < 0) {
                return ApeTag(end - headerSize, hasId3v1, emptyList())
            }
            val itemsBytes = ByteArray(tagSize - 32)
            raf.seek(itemsStart)
            raf.readFully(itemsBytes)
            return ApeTag(itemsStart - headerSize, hasId3v1, splitApeItems(itemsBytes, itemCount))
        }
    }

    /** 拆出 APEv2 条目，丢掉会被本次写入替换的字段，其余保留原始字节。 */
    private fun splitApeItems(data: ByteArray, itemCount: Int): List<ByteArray> {
        val kept = ArrayList<ByteArray>(itemCount)
        var pos = 0
        for (i in 0 until itemCount.coerceAtMost(1024)) {
            if (pos + 8 > data.size) break
            val valueSize = readIntLE(data, pos)
            val keyStart = pos + 8
            val keyEnd = indexOfZero(data, keyStart)
            if (keyEnd < 0 || valueSize < 0) break
            val next = keyEnd + 1 + valueSize
            if (next > data.size) break
            val key = String(data, keyStart, keyEnd - keyStart, Charsets.ISO_8859_1).lowercase()
            if (key !in APE_MANAGED_KEYS) {
                kept.add(data.copyOfRange(pos, next))
            }
            pos = next
        }
        return kept
    }

    /** 组装新的 APEv2 标签：保留的条目 + 本次修改的四个字段，只有页脚没有标签头。 */
    private fun buildApeTag(
        kept: List<ByteArray>,
        title: String,
        artist: String,
        album: String,
        track: Int
    ): ByteArray {
        val items = ArrayList<ByteArray>(kept.size + 4)
        items.addAll(kept)
        apeItem("Title", title)?.let(items::add)
        apeItem("Artist", artist)?.let(items::add)
        apeItem("Album", album)?.let(items::add)
        apeItem("Track", if (track > 0) track.toString() else "")?.let(items::add)

        val body = ByteArrayOutputStream()
        items.forEach { body.write(it) }
        val tagSize = body.size() + 32
        val footer = ByteArrayOutputStream()
        footer.write("APETAGEX".toByteArray(Charsets.ISO_8859_1))
        writeIntLE(footer, 2000)
        writeIntLE(footer, tagSize)
        writeIntLE(footer, items.size)
        writeIntLE(footer, 0)
        footer.write(ByteArray(8))
        body.write(footer.toByteArray())
        return body.toByteArray()
    }

    /** 一条 UTF-8 文本条目：值长度、条目标志、以 0 结尾的键、以 0 结尾的值。 */
    private fun apeItem(key: String, value: String): ByteArray? {
        val text = value.trim()
        if (text.isEmpty()) return null
        val valueBytes = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        writeIntLE(out, valueBytes.size + 1)
        writeIntLE(out, 0)
        out.write(key.toByteArray(Charsets.ISO_8859_1))
        out.write(0)
        out.write(valueBytes)
        out.write(0)
        return out.toByteArray()
    }

    /** 从指定位置读取固定长度的字节（用于取出文件末尾的 ID3v1）。 */
    private fun readRange(file: File, offset: Long, size: Long): ByteArray? {
        if (offset < 0L) return null
        return RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < offset + size) return null
            val bytes = ByteArray(size.toInt())
            raf.seek(offset)
            raf.readFully(bytes)
            bytes
        }
    }

    // ---------------- 文件工具 ----------------

    private fun readHead(file: File, size: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            val bytes = ByteArray(minOf(size.toLong(), raf.length()).toInt())
            raf.readFully(bytes)
            return bytes
        }
    }

    /** 文件是否以 ID3v2 标签头开头（用于识别“有头但解析失败”的异常文件）。 */
    private fun hasId3Header(file: File): Boolean = readHead(file, 3).startsWith("ID3")

    private fun looksLikeMpeg(file: File): Boolean {
        val head = readHead(file, 3)
        return head.size >= 3 && (head[0].toInt() and 0xFF) == 0xFF &&
            (head[1].toInt() and 0xE0) == 0xE0
    }

    private fun RandomAccessFile.readMagic(): Boolean {
        val magic = ByteArray(4)
        readFully(magic)
        return magic.startsWith("fLaC")
    }

    private fun copyRange(src: RandomAccessFile, dst: RandomAccessFile, count: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = count
        while (remaining > 0) {
            val read = src.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) break
            dst.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun tempFileFor(target: File): File =
        File(target.parentFile, target.name + ".smptmp").also { it.delete() }

    private fun replaceFile(target: File, temp: File) {
        val backup = File(target.parentFile, target.name + ".smpbak")
        backup.delete()
        require(target.renameTo(backup)) { "无法备份原文件" }
        if (!temp.renameTo(target)) {
            backup.renameTo(target)
            error("无法写入目标文件")
        }
        // rename 本身也要落盘：目录项没同步就掉电，重启后可能还指向旧文件
        if (!FileSync.syncDirectory(target.parentFile)) {
            target.renameTo(temp)
            backup.renameTo(target)
            FileSync.syncDirectory(target.parentFile)
            error("落盘失败，已还原原文件")
        }
        backup.delete()
        FileSync.syncDirectory(target.parentFile)
    }

    /** 用写前备份把 [target] 换回原内容；还原并落盘都成功才返回 true。 */
    private fun restoreOriginal(backup: File, target: File): Boolean {
        val copied = runCatching { backup.copyTo(target, overwrite = true) }.isSuccess
        if (!copied) return false
        val durable = FileSync.sync(target) && FileSync.syncDirectory(target.parentFile)
        if (durable) backup.delete()
        return durable
    }

    private fun ByteArray.startsWith(text: String): Boolean = size >= text.length &&
        String(this, 0, text.length, Charsets.ISO_8859_1) == text

    private fun ByteArray.startsWith(text: String, offset: Int): Boolean =
        size >= offset + text.length &&
            String(this, offset, text.length, Charsets.ISO_8859_1) == text

    /** 刷新原子头部的 4 字节长度字段（原子总长度，含头）。 */
    private fun ByteArray.withAtomSize(): ByteArray {
        val size = this.size
        this[0] = ((size shr 24) and 0xFF).toByte()
        this[1] = ((size shr 16) and 0xFF).toByte()
        this[2] = ((size shr 8) and 0xFF).toByte()
        this[3] = (size and 0xFF).toByte()
        return this
    }

    private fun writeIntBE(out: ByteArrayOutputStream, value: Int) {
        out.write((value shr 24) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeIntBE(data: ByteArray, offset: Int, value: Int) {
        if (offset + 4 > data.size) return
        data[offset] = ((value shr 24) and 0xFF).toByte()
        data[offset + 1] = ((value shr 16) and 0xFF).toByte()
        data[offset + 2] = ((value shr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeIntLE(data: ByteArray, offset: Int, value: Int) {
        if (offset + 4 > data.size) return
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value shr 8) and 0xFF).toByte()
        data[offset + 2] = ((value shr 16) and 0xFF).toByte()
        data[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeLongBE(data: ByteArray, offset: Int, value: Long) {
        if (offset + 8 > data.size) return
        for (i in 0 until 8) {
            data[offset + i] = ((value shr (56 - i * 8)) and 0xFF).toByte()
        }
    }

    private fun writeLongLE(data: ByteArray, offset: Int, value: Long) {
        if (offset + 8 > data.size) return
        for (i in 0 until 8) {
            data[offset + i] = ((value shr (i * 8)) and 0xFF).toByte()
        }
    }

    private fun readLongBE(data: ByteArray, offset: Int): Long {
        if (offset + 8 > data.size) return 0L
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun readLongLE(data: ByteArray, offset: Int): Long {
        if (offset + 8 > data.size) return 0L
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun syncSafe(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return 0
        return ((data[offset].toInt() and 0x7F) shl 21) or
            ((data[offset + 1].toInt() and 0x7F) shl 14) or
            ((data[offset + 2].toInt() and 0x7F) shl 7) or
            (data[offset + 3].toInt() and 0x7F)
    }

    private fun readIntBE(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readIntBE24(data: ByteArray, offset: Int): Int {
        if (offset + 3 > data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 16) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            (data[offset + 2].toInt() and 0xFF)
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return 0
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }

    /** 从 [from] 起找第一个 0 字节（APEv2 的键与值都以 0 结尾）。 */
    private fun indexOfZero(data: ByteArray, from: Int): Int {
        for (i in from until data.size) {
            if (data[i] == 0.toByte()) return i
        }
        return -1
    }

    /** 会被本次写入替换的 APEv2 字段（不区分大小写），其余条目原样保留。 */
    private val APE_MANAGED_KEYS = setOf("title", "artist", "album", "track", "tracknumber")

    private val LEGACY_CHARSETS: List<Charset> = listOfNotNull(
        runCatching { Charset.forName("GB18030") }.getOrNull(),
        Charsets.ISO_8859_1
    )

    /** mp4 里会被重写的标签原子，其余原子（封面、歌词等）原样保留。 */
    private val MP4_REWRITTEN_TAGS = setOf("\u00A9nam", "\u00A9ART", "\u00A9alb", "trkn")

    /** meta 原子缺省需要的手柄原子（hdlr: mdir/appl）。 */
    private val MP4_HANDLER_ATOM: ByteArray = ByteArray(33).also { atom ->
        "hdlr".toByteArray(Charsets.ISO_8859_1).copyInto(atom, 4)
        writeIntBE(atom, 0, atom.size)
        "mdir".toByteArray(Charsets.ISO_8859_1).copyInto(atom, 16)
        "appl".toByteArray(Charsets.ISO_8859_1).copyInto(atom, 20)
    }

    /** moov 单个原子大小上限，超过就认为文件异常。 */
    private const val MAX_MP4_MOOV = 16 * 1024 * 1024

    /** Ogg 的 CRC32 查找表（生成多项式 0x04c11db7，无反射、无收尾异或）。 */
    private val OGG_CRC_TABLE = IntArray(256).also { table ->
        for (index in 0 until 256) {
            var value = index shl 24
            for (bit in 0 until 8) {
                value = if (value and Int.MIN_VALUE != 0) {
                    (value shl 1) xor 0x04c11db7
                } else {
                    value shl 1
                }
            }
            table[index] = value
        }
    }
}

/**
 * 写用户文件后的强制落盘。
 *
 * 文件写完到替换/校验之间必须确认已落到存储：否则掉电或进程被杀时，
 * 可能出现「界面提示写入成功、磁盘上还是旧内容或半截文件」的情况。
 * 文件同步失败按写入失败处理；目录同步只用于让 rename 结果持久化，
 * 平台不支持对目录 fsync（例如 Windows 拒绝打开目录）时按成功处理，
 * 避免把正常写入误判为失败。
 */
internal object FileSync {

    /** 单文件落盘；测试可替换以模拟 sync 失败。 */
    var syncFile: (File) -> Unit = ::syncFileImpl

    /** 目录落盘；测试可替换以模拟 rename 未持久化。 */
    var syncDir: (File) -> Boolean = ::syncDirImpl

    /** 成功返回 true；[syncFile] 抛异常即视为失败。 */
    fun sync(file: File): Boolean = runCatching { syncFile(file) }.isSuccess

    fun syncDirectory(dir: File?): Boolean =
        dir == null || runCatching { syncDir(dir) }.getOrDefault(false)

    /** 恢复默认实现（测试收尾用）。 */
    fun reset() {
        syncFile = ::syncFileImpl
        syncDir = ::syncDirImpl
    }

    private fun syncFileImpl(file: File) {
        RandomAccessFile(file, "rw").use { it.fd.sync() }
    }

    private fun syncDirImpl(dir: File): Boolean =
        try {
            FileInputStream(dir).use { it.fd.sync() }
            true
        } catch (error: FileNotFoundException) {
            // 平台或文件系统不允许打开目录做 fsync：无法再验证，按成功处理
            true
        }
}
