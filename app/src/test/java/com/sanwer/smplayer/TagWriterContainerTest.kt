package com.sanwer.smplayer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * OGG / FLAC / MP4 写入的回归测试：写标签只能动元数据，音频区必须逐字节不变。
 *
 * OGG 样本特意把 setup 头的尾部和首个音频包放在同一页、并让第二个音频包跨页，
 * 用来覆盖「头部读取按包结束、但整页剩余段被丢弃」导致的音频丢字节问题。
 * 运行：`:app:testDebugUnitTest`。
 */
class TagWriterContainerTest {

    // ---------------- OGG ----------------

    private fun oggSample(): File {
        val serial = 0x5EED
        val ident = byteArrayOf(1) +
            "vorbis".toByteArray(Charsets.ISO_8859_1) +
            ByteArray(23) { (it + 1).toByte() }
        val comment = byteArrayOf(3) +
            "vorbis".toByteArray(Charsets.ISO_8859_1) +
            vorbisComment("old vendor", listOf("TITLE=old", "ARTIST=old"))
        val setup = byteArrayOf(5) +
            "vorbis".toByteArray(Charsets.ISO_8859_1) +
            ByteArray(600) { (it % 251).toByte() }
        val audioA = ByteArray(700) { (it % 97 + 1).toByte() }
        val audioB = ByteArray(355) { (it % 89 + 7).toByte() }
        val audioC = ByteArray(180) { (it % 53 + 3).toByte() }
        val audioD = ByteArray(300) { (it % 61 + 5).toByte() }

        val pages = ArrayList<ByteArray>()
        pages.add(oggPage(serial, 0, 0x02, 0L, lacingOf(ident.size), ident))
        // 注释头 + setup 头 + 完整音频包 A + 音频包 B 的前 255 字节，全部挤在同一页
        pages.add(
            oggPage(
                serial, 1, 0x00, 1000L,
                lacingOf(comment.size) + lacingOf(setup.size) + lacingOf(audioA.size) + listOf(255),
                comment + setup + audioA + audioB.copyOfRange(0, 255)
            )
        )
        // 续包页：B 的剩余 100 字节 + 完整的 C
        pages.add(
            oggPage(
                serial, 2, 0x01, 2000L,
                listOf(100) + lacingOf(audioC.size),
                audioB.copyOfRange(255, audioB.size) + audioC
            )
        )
        pages.add(oggPage(serial, 3, 0x04, 3000L, lacingOf(audioD.size), audioD))

        val file = File.createTempFile("tagtest", ".ogg")
        file.writeBytes(pages.fold(ByteArray(0)) { acc, page -> acc + page })
        file.deleteOnExit()
        return file
    }

    private fun oggPage(
        serial: Int,
        sequence: Int,
        flags: Int,
        granule: Long,
        lacing: List<Int>,
        data: ByteArray
    ): ByteArray {
        val page = ByteArray(27 + lacing.size + data.size)
        "OggS".toByteArray(Charsets.ISO_8859_1).copyInto(page, 0)
        page[5] = flags.toByte()
        writeLongLE(page, 6, granule)
        writeIntLE(page, 14, serial)
        writeIntLE(page, 18, sequence)
        page[26] = lacing.size.toByte()
        lacing.forEachIndexed { index, value -> page[27 + index] = value.toByte() }
        data.copyInto(page, 27 + lacing.size)
        writeIntLE(page, 22, oggCrc(page))
        return page
    }

    /** 完整包的 lacing 段（255 的整数倍会补一个 0 段收尾）。 */
    private fun lacingOf(size: Int): List<Int> {
        val lacing = ArrayList<Int>()
        var rest = size
        while (rest >= 255) {
            lacing.add(255)
            rest -= 255
        }
        lacing.add(rest)
        return lacing
    }

    private class ParsedPage(val lacing: List<Int>, val data: ByteArray)

    private fun parsePages(data: ByteArray): List<ParsedPage> {
        val pages = ArrayList<ParsedPage>()
        var pos = 0
        while (pos + 27 <= data.size) {
            assertEquals("OggS", String(data, pos, 4, Charsets.ISO_8859_1))
            val segments = data[pos + 26].toInt() and 0xFF
            val lacing = ArrayList<Int>()
            var dataSize = 0
            for (i in 0 until segments) {
                val len = data[pos + 27 + i].toInt() and 0xFF
                lacing.add(len)
                dataSize += len
            }
            val start = pos + 27 + segments
            pages.add(ParsedPage(lacing, data.copyOfRange(start, start + dataSize)))
            pos = start + dataSize
        }
        assertEquals("页数据应恰好铺满整个文件", data.size, pos)
        return pages
    }

    /** 按 lacing 把整页数据还原成数据包序列（含跨页续包）。 */
    private fun packetsOf(data: ByteArray): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        val current = ByteArrayOutputStream()
        for (page in parsePages(data)) {
            var offset = 0
            for (len in page.lacing) {
                current.write(page.data, offset, len)
                offset += len
                if (len < 255) {
                    packets.add(current.toByteArray())
                    current.reset()
                }
            }
        }
        return packets
    }

    @Test
    fun writesOggTagKeepingAudioPackets() {
        val file = oggSample()
        val before = packetsOf(file.readBytes())
        assertEquals("样本应为 ident/comment/setup + 4 个音频包", 7, before.size)

        val result = TagWriter.write(file, "标题", "作者", "专辑", 5)

        assertTrue(result.message ?: "", result.isOk)
        assertFalse(File(file.parentFile, file.name + ".bak").exists())
        val after = packetsOf(file.readBytes())
        assertEquals("写标签不应改变包的数量", before.size, after.size)
        assertArrayEquals("ident 头应原样保留", before[0], after[0])
        assertArrayEquals("setup 头应原样保留", before[2], after[2])
        assertTrue("注释头应写入新标签", String(after[1], Charsets.UTF_8).contains("TITLE=标题"))
        // 关键断言：setup 尾与音频包同页时，音频包必须逐字节一致
        for (index in 3 until before.size) {
            assertArrayEquals("音频包 #$index 不应丢字节", before[index], after[index])
        }
        file.delete()
    }

    // ---------------- FLAC ----------------

    private fun flacSample(): Pair<File, ByteArray> {
        val audio = ByteArray(4096) { (it % 233 + 1).toByte() }
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
        out.write(0x00) // STREAMINFO，非最后一个块
        writeIntBE24(out, 34)
        out.write(ByteArray(34))
        val comment = vorbisComment("old vendor", listOf("TITLE=old"))
        out.write(0x84) // VORBIS_COMMENT，最后一个元数据块
        writeIntBE24(out, comment.size)
        out.write(comment)
        out.write(audio)

        val file = File.createTempFile("tagtest", ".flac")
        file.writeBytes(out.toByteArray())
        file.deleteOnExit()
        return file to audio
    }

    @Test
    fun writesFlacTagKeepingAudio() {
        val (file, audio) = flacSample()
        val result = TagWriter.write(file, "标题", "作者", "专辑", 2)

        assertTrue(result.message ?: "", result.isOk)
        assertFalse(File(file.parentFile, file.name + ".bak").exists())
        val data = file.readBytes()
        assertEquals("fLaC", String(data, 0, 4, Charsets.ISO_8859_1))
        assertArrayEquals(
            "FLAC 音频区应逐字节不变",
            audio,
            data.copyOfRange(data.size - audio.size, data.size)
        )
        assertTrue("VORBIS_COMMENT 应写入新标签", String(data, Charsets.UTF_8).contains("TITLE=标题"))
        file.delete()
    }

    // ---------------- MP4 ----------------

    private fun mp4Sample(): Pair<File, ByteArray> {
        val audio = ByteArray(5000) { (it % 197 + 11).toByte() }
        val out = ByteArrayOutputStream()
        writeIntBE(out, 24) // ftyp
        out.write("ftyp".toByteArray(Charsets.ISO_8859_1))
        out.write("M4A ".toByteArray(Charsets.ISO_8859_1))
        writeIntBE(out, 0)
        out.write("mp42isom".toByteArray(Charsets.ISO_8859_1))
        writeIntBE(out, 8) // moov（空壳，写标签时补 udta/meta/ilst）
        out.write("moov".toByteArray(Charsets.ISO_8859_1))
        writeIntBE(out, 8 + audio.size) // mdat
        out.write("mdat".toByteArray(Charsets.ISO_8859_1))
        out.write(audio)

        val file = File.createTempFile("tagtest", ".m4a")
        file.writeBytes(out.toByteArray())
        file.deleteOnExit()
        return file to audio
    }

    private fun mdatPayload(data: ByteArray): ByteArray {
        var pos = 0
        while (pos + 8 <= data.size) {
            val size = readIntBE(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            if (type == "mdat") return data.copyOfRange(pos + 8, pos + size)
            pos += size
        }
        throw AssertionError("没有找到 mdat 原子")
    }

    @Test
    fun writesMp4TagKeepingAudio() {
        val (file, audio) = mp4Sample()
        val result = TagWriter.write(file, "标题", "作者", "专辑", 4)

        assertTrue(result.message ?: "", result.isOk)
        assertFalse(File(file.parentFile, file.name + ".bak").exists())
        val data = file.readBytes()
        assertArrayEquals("MP4 音频区应逐字节不变", audio, mdatPayload(data))
        assertTrue("ilst 应写入新标签", String(data, Charsets.UTF_8).contains("标题"))
        file.delete()
    }

    // ---------------- 字节工具 ----------------

    private fun vorbisComment(vendor: String, entries: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        writeIntLE(out, vendorBytes.size)
        out.write(vendorBytes)
        writeIntLE(out, entries.size)
        for (entry in entries) {
            val bytes = entry.toByteArray(Charsets.UTF_8)
            writeIntLE(out, bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun writeIntBE(out: ByteArrayOutputStream, value: Int) {
        out.write((value shr 24) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeIntBE24(out: ByteArrayOutputStream, value: Int) {
        out.write((value shr 16) and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeIntLE(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value shr 8) and 0xFF).toByte()
        data[offset + 2] = ((value shr 16) and 0xFF).toByte()
        data[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }

    private fun writeLongLE(data: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) data[offset + i] = ((value shr (i * 8)) and 0xFF).toByte()
    }

    private fun readIntBE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun oggCrc(data: ByteArray): Int {
        var crc = 0
        for (byte in data) {
            crc = (crc shl 8) xor OGG_CRC_TABLE[((crc ushr 24) xor (byte.toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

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
