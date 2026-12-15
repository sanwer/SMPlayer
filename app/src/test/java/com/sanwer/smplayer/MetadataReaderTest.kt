package com.sanwer.smplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset

/**
 * 标签解析的回归测试：ID3v2 / ID3v1 / FLAC / OGG / MP4 / APE 各格式都能读出
 * 标题、作者、专辑、曲目号与内嵌歌词，扫描模式按 ID3 声明长度读取也不会被
 * 256KB 轻量窗口截断。
 * 运行：`:app:testDebugUnitTest`。
 */
class MetadataReaderTest {

    private val gb18030 = Charset.forName("GB18030")

    @Test
    fun readsId3v2Utf16TextAndLyrics() {
        val frames = ByteArrayOutputStream().apply {
            write(textFrame("TIT2", "夜空中最亮的星", 1))
            write(textFrame("TPE1", "歌手", 1))
            write(textFrame("TALB", "专辑", 1))
            write(textFrame("TRCK", "7", 3))
            write(lyricsFrame("第一句歌词\n第二句歌词"))
        }.toByteArray()
        val file = tempFile(".mp3")
        file.writeBytes(id3v2(frames) + audio())

        val tags = MetadataReader.readFile(file)

        assertEquals("夜空中最亮的星", tags?.title)
        assertEquals("歌手", tags?.artist)
        assertEquals("专辑", tags?.album)
        assertEquals(7, tags?.trackNumber)
        assertEquals("第一句歌词\n第二句歌词", tags?.lyrics)
        file.delete()
    }

    @Test
    fun readsId3v1TailInGb18030() {
        val tail = ByteArray(128)
        "TAG".toByteArray(Charsets.ISO_8859_1).copyInto(tail, 0)
        putField(tail, 3, "夜空中最亮的星".toByteArray(gb18030), 30)
        putField(tail, 33, "歌手".toByteArray(gb18030), 30)
        putField(tail, 63, "专辑".toByteArray(gb18030), 30)
        tail[125] = 0
        tail[126] = 7
        val file = tempFile(".mp3")
        file.writeBytes(audio() + tail)

        val tags = MetadataReader.readFile(file)

        assertEquals("夜空中最亮的星", tags?.title)
        assertEquals("歌手", tags?.artist)
        assertEquals("专辑", tags?.album)
        assertEquals(7, tags?.trackNumber)
        assertNull(tags?.lyrics)
        file.delete()
    }

    @Test
    fun readsFlacVorbisComment() {
        val comment = vorbisComment(
            listOf(
                "TITLE=标题",
                "ARTIST=作者",
                "ALBUM=专辑",
                "TRACKNUMBER=3",
                "LYRICS=第一句"
            )
        )
        val out = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(Charsets.ISO_8859_1))
            write(0x84) // VORBIS_COMMENT，且是最后一个元数据块
            write(intBE24(comment.size))
            write(comment)
            write(ByteArray(1024))
        }
        val file = tempFile(".flac")
        file.writeBytes(out.toByteArray())

        val tags = MetadataReader.readFile(file)

        assertEquals("标题", tags?.title)
        assertEquals("作者", tags?.artist)
        assertEquals("专辑", tags?.album)
        assertEquals(3, tags?.trackNumber)
        assertEquals("第一句", tags?.lyrics)
        file.delete()
    }

    @Test
    fun readsOggVorbisComment() {
        val comment = vorbisComment(listOf("TITLE=标题", "ARTIST=作者"))
        val out = ByteArrayOutputStream().apply {
            write("OggS".toByteArray(Charsets.ISO_8859_1))
            write(ByteArray(200))
            write(byteArrayOf(0x03))
            write("vorbis".toByteArray(Charsets.ISO_8859_1))
            write(comment)
        }
        val file = tempFile(".ogg")
        file.writeBytes(out.toByteArray())

        val tags = MetadataReader.readFile(file)

        assertEquals("标题", tags?.title)
        assertEquals("作者", tags?.artist)
        file.delete()
    }

    @Test
    fun readsMp4Ilst() {
        val ilst = box(
            "ilst",
            ilstItem("\u00A9nam", "标题".toByteArray(Charsets.UTF_8)) +
                ilstItem("\u00A9ART", "作者".toByteArray(Charsets.UTF_8)) +
                ilstItem("\u00A9alb", "专辑".toByteArray(Charsets.UTF_8)) +
                ilstItem("\u00A9lyr", "第一句".toByteArray(Charsets.UTF_8)) +
                ilstItem("trkn", byteArrayOf(0, 0, 0, 4, 0, 1))
        )
        val meta = box("meta", intBE(0) + ilst)
        val moov = box("moov", box("udta", meta))
        val ftyp = box("ftyp", "M4A ".toByteArray(Charsets.ISO_8859_1) + intBE(0) +
            "mp42isom".toByteArray(Charsets.ISO_8859_1))
        val file = tempFile(".m4a")
        file.writeBytes(ftyp + moov + box("mdat", ByteArray(256)))

        val tags = MetadataReader.readFile(file)

        assertEquals("标题", tags?.title)
        assertEquals("作者", tags?.artist)
        assertEquals("专辑", tags?.album)
        assertEquals(4, tags?.trackNumber)
        assertEquals("第一句", tags?.lyrics)
        file.delete()
    }

    @Test
    fun readsApeTagAtTail() {
        val items = apeItem("Title", "标题".toByteArray(Charsets.UTF_8)) +
            apeItem("Artist", "作者".toByteArray(Charsets.UTF_8)) +
            apeItem("Track", "5".toByteArray(Charsets.UTF_8))
        val footer = ByteArray(32)
        "APETAGEX".toByteArray(Charsets.ISO_8859_1).copyInto(footer, 0)
        putIntLE(footer, 8, 2000) // 版本
        putIntLE(footer, 12, items.size + footer.size) // 标签总长（含页脚）
        putIntLE(footer, 16, 3) // 条目数
        val file = tempFile(".ape")
        file.writeBytes(audio() + items + footer)

        val tags = MetadataReader.readFile(file)

        assertEquals("标题", tags?.title)
        assertEquals("作者", tags?.artist)
        assertEquals(5, tags?.trackNumber)
        file.delete()
    }

    @Test
    fun scanModeReadsId3TagLongerThanLightWindow() {
        // 300KB 的 PRIV 帧把标题挤到 256KB 轻量窗口之外：按标签头声明长度读取才能看到
        val bigFrame = frame("PRIV", ByteArray(300 * 1024) { (it % 251).toByte() })
        val frames = bigFrame + textFrame("TIT2", "标题", 3)
        val file = tempFile(".mp3")
        file.writeBytes(id3v2(frames) + ByteArray(512))

        assertEquals("标题", MetadataReader.readFile(file, scan = true)?.title)
        assertEquals("标题", MetadataReader.readFile(file)?.title)
        file.delete()
    }

    // ---------------- ID3 ----------------

    private fun id3v2(frames: ByteArray): ByteArray =
        "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(3, 0, 0) + syncSafe(frames.size) + frames

    private fun frame(id: String, data: ByteArray): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + intBE(data.size) + byteArrayOf(0, 0) + data

    /** [encoding] 1 为带 BOM 的 UTF-16LE，3 为 UTF-8。 */
    private fun textFrame(id: String, text: String, encoding: Int): ByteArray =
        frame(id, byteArrayOf(encoding.toByte()) + encoded(text, encoding))

    /** USLT：编码(1) + 语言(3) + UTF-16 空描述 + 正文。 */
    private fun lyricsFrame(text: String): ByteArray = frame(
        "USLT",
        byteArrayOf(1) + "chi".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0) + encoded(text, 1)
    )

    private fun encoded(text: String, encoding: Int): ByteArray =
        if (encoding == 1) {
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        } else {
            text.toByteArray(Charsets.UTF_8)
        }

    private fun audio(): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte()) + ByteArray(512)

    // ---------------- 容器样本 ----------------

    private fun vorbisComment(entries: List<String>): ByteArray {
        val vendor = "test".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(intLE(vendor.size))
        out.write(vendor)
        out.write(intLE(entries.size))
        for (entry in entries) {
            val bytes = entry.toByteArray(Charsets.UTF_8)
            out.write(intLE(bytes.size))
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun box(type: String, body: ByteArray): ByteArray =
        intBE(8 + body.size) + type.toByteArray(Charsets.ISO_8859_1) + body

    /** ilst 条目：data 原子前 8 字节是 type 与 locale，解析时跳过。 */
    private fun ilstItem(type: String, value: ByteArray): ByteArray =
        box(type, box("data", intBE(1) + intBE(0) + value))

    private fun apeItem(key: String, value: ByteArray): ByteArray =
        intLE(value.size) + intLE(0) +
            key.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + value

    private fun putField(target: ByteArray, offset: Int, value: ByteArray, size: Int) {
        value.copyInto(target, offset, 0, minOf(value.size, size))
    }

    // ---------------- 字节工具 ----------------

    private fun syncSafe(value: Int): ByteArray = byteArrayOf(
        ((value shr 21) and 0x7F).toByte(),
        ((value shr 14) and 0x7F).toByte(),
        ((value shr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte()
    )

    private fun intBE(value: Int): ByteArray = byteArrayOf(
        ((value shr 24) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    private fun intBE24(value: Int): ByteArray = byteArrayOf(
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    private fun intLE(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )

    private fun putIntLE(target: ByteArray, offset: Int, value: Int) {
        intLE(value).copyInto(target, offset)
    }

    private fun tempFile(suffix: String): File =
        File.createTempFile("metadata-test", suffix).apply { deleteOnExit() }
}
