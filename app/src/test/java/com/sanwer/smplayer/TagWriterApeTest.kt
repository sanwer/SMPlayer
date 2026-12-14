package com.sanwer.smplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * APE / WavPack 的 APEv2 写入回归测试：用「文件头 + 假音频」构造测试文件，
 * 校验尾部标签结构、其它条目保留、重复写入不残留多个页脚。
 * 运行：`:app:testDebugUnitTest`。
 */
class TagWriterApeTest {

    private fun fakeFile(magic: String, extraItems: List<Pair<String, String>> = emptyList()): File {
        val file = File.createTempFile("tagtest", ".bin")
        RandomAccessFile(file, "rw").use { raf ->
            raf.write(magic.toByteArray(Charsets.ISO_8859_1))
            raf.write(ByteArray(4096) { (it % 251).toByte() })
            if (extraItems.isNotEmpty()) {
                val body = ByteArrayOutputStream()
                for ((k, v) in extraItems) {
                    val value = v.toByteArray(Charsets.UTF_8)
                    writeIntLE(body, value.size + 1)
                    writeIntLE(body, 0)
                    body.write(k.toByteArray(Charsets.ISO_8859_1))
                    body.write(0)
                    body.write(value)
                    body.write(0)
                }
                val footer = ByteArrayOutputStream()
                footer.write("APETAGEX".toByteArray(Charsets.ISO_8859_1))
                writeIntLE(footer, 2000)
                writeIntLE(footer, body.size() + 32)
                writeIntLE(footer, extraItems.size)
                writeIntLE(footer, 0)
                footer.write(ByteArray(8))
                body.write(footer.toByteArray())
                raf.write(body.toByteArray())
            }
        }
        file.deleteOnExit()
        return file
    }

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
        out.write((value shr 16) and 0xFF)
        out.write((value shr 24) and 0xFF)
    }

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    /** 解析末尾 APEv2（只含页脚）为键值对，顺便校验长度字段是否自洽。 */
    private fun parseTag(data: ByteArray): Map<String, String> {
        val footerPos = data.size - 32
        assertEquals("APETAGEX", String(data, footerPos, 8, Charsets.ISO_8859_1))
        val tagSize = readIntLE(data, footerPos + 12)
        val count = readIntLE(data, footerPos + 16)
        assertTrue("tagSize 应覆盖整个标签", tagSize == data.size - (footerPos + 32 - tagSize))
        val result = LinkedHashMap<String, String>()
        var pos = footerPos + 32 - tagSize
        for (i in 0 until count) {
            val valueSize = readIntLE(data, pos)
            val keyStart = pos + 8
            var keyEnd = keyStart
            while (data[keyEnd] != 0.toByte()) keyEnd++
            val key = String(data, keyStart, keyEnd - keyStart, Charsets.ISO_8859_1)
            val valueStart = keyEnd + 1
            result[key] = String(data, valueStart, valueSize - 1, Charsets.UTF_8)
            pos = valueStart + valueSize
        }
        return result
    }

    private fun bytesOf(file: File): ByteArray = file.readBytes()

    @Test
    fun writesApeTagToWavPack() {
        val file = fakeFile("wvpk")
        val result = TagWriter.write(file, "标题A", "作者B", "专辑C", 7)
        assertTrue(result.message ?: "", result.isOk)
        assertFalse(File(file.parentFile, file.name + ".bak").exists())
        val data = bytesOf(file)
        assertEquals("wvpk", String(data, 0, 4, Charsets.ISO_8859_1))
        val tag = parseTag(data)
        assertEquals("标题A", tag["Title"])
        assertEquals("作者B", tag["Artist"])
        assertEquals("专辑C", tag["Album"])
        assertEquals("7", tag["Track"])
        file.delete()
    }

    @Test
    fun rewritesApeTagKeepingOtherItems() {
        val file = fakeFile("MAC ", listOf("Custom" to "keep-me", "Title" to "old"))
        val first = TagWriter.write(file, "T1", "", "", 0)
        assertTrue(first.isOk)
        val second = TagWriter.write(file, "T2", "A2", "", 2)
        assertTrue(second.isOk)
        val data = bytesOf(file)
        assertEquals("MAC ", String(data, 0, 4, Charsets.ISO_8859_1))
        val tag = parseTag(data)
        assertEquals("T2", tag["Title"])
        assertEquals("A2", tag["Artist"])
        assertEquals("keep-me", tag["Custom"])
        assertFalse(tag.containsKey("Album"))
        // 整个文件只应有一个 APETAGEX 页脚
        var count = 0
        var index = 0
        val magic = "APETAGEX".toByteArray(Charsets.ISO_8859_1)
        while (index <= data.size - magic.size) {
            var matched = true
            for (j in magic.indices) if (data[index + j] != magic[j]) { matched = false; break }
            if (matched) count++
            index++
        }
        assertEquals(1, count)
        file.delete()
    }
}
