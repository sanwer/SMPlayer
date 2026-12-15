package com.sanwer.smplayer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * MP3 写入的异常路径回归测试：
 * ① 正常的无标签 MP3 写入后音频数据必须原样保留；
 * ② 文件以 ID3 开头但标签长度字段越界时拒绝写入（否则会把旧标签当音频复制成双标签）；
 * ③ 落盘（fsync）失败不能算成功：原地写入要用备份换回原文件，临时文件写入不能动原文件。
 * 运行：`:app:testDebugUnitTest`。
 */
class TagWriterMp3Test {

    private fun audioBytes(): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte()) +
            ByteArray(2048) { (it % 97).toByte() }

    private fun mpegFile(): File {
        val file = File.createTempFile("tagtest", ".mp3")
        file.writeBytes(audioBytes())
        file.deleteOnExit()
        return file
    }

    @Test
    fun writesTagAndKeepsAudio() {
        val file = mpegFile()
        val audio = file.readBytes()
        val result = TagWriter.write(file, "标题", "作者", "专辑", 3)
        assertTrue(result.message ?: "", result.isOk)
        val data = file.readBytes()
        assertTrue("应在文件头写入 ID3v2", String(data, 0, 3, Charsets.ISO_8859_1) == "ID3")
        // 原音频数据应不丢字节地跟在标签后面
        assertArrayEquals(audio, data.copyOfRange(data.size - audio.size, data.size))
        assertFalse(File(file.parentFile, file.name + ".bak").exists())
        file.delete()
    }

    @Test
    fun refusesCorruptId3Header() {
        val file = File.createTempFile("tagtest", ".mp3")
        RandomAccessFile(file, "rw").use { raf ->
            raf.write("ID3".toByteArray(Charsets.ISO_8859_1))
            raf.write(byteArrayOf(3, 0, 0)) // 版本 2.3，无标志位
            // 同步安全整数写法声明 0x0FFFFFFF 字节的标签区，远超文件实际长度
            raf.write(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F))
            raf.write(audioBytes())
        }
        file.deleteOnExit()
        val before = file.readBytes()

        val result = TagWriter.write(file, "T", "A", "", 0)

        assertFalse(result.isOk)
        assertTrue(result.message.orEmpty().contains("ID3"))
        assertArrayEquals("拒绝写入时文件内容必须保持不变", before, file.readBytes())
        File(file.parentFile, file.name + ".bak").delete()
        file.delete()
    }

    @Test
    fun syncFailureDuringInPlaceWriteRestoresOriginal() {
        val file = mpegFile()
        // 先正常写一次，做出「标签区够大」的文件，第二次才会走原地覆盖分支
        val first = TagWriter.write(file, "标题", "作者", "专辑", 1)
        assertTrue(first.message ?: "", first.isOk)
        val before = file.readBytes()

        FileSync.syncFile = { throw IOException("simulated fsync failure") }
        try {
            val result = TagWriter.write(file, "T", "A", "", 2)
            assertFalse("落盘失败不能返回成功", result.isOk)
            assertTrue(result.message.orEmpty().contains("落盘失败"))
            assertArrayEquals("原地写入落盘失败必须换回原内容", before, file.readBytes())
        } finally {
            FileSync.reset()
            File(file.parentFile, file.name + ".bak").delete()
            file.delete()
        }
    }

    @Test
    fun syncFailureDuringTempWriteLeavesOriginalUntouched() {
        val file = mpegFile()
        val before = file.readBytes()

        FileSync.syncFile = { throw IOException("simulated fsync failure") }
        try {
            val result = TagWriter.write(file, "标题", "作者", "专辑", 3)
            assertFalse("落盘失败不能返回成功", result.isOk)
            assertTrue(result.message.orEmpty().contains("原文件未改动"))
            assertArrayEquals("临时文件写入失败时原文件必须保持不变", before, file.readBytes())
            assertFalse(
                "失败后不能留下临时文件",
                File(file.parentFile, file.name + ".smptmp").exists()
            )
        } finally {
            FileSync.reset()
            File(file.parentFile, file.name + ".bak").delete()
            file.delete()
        }
    }
}
