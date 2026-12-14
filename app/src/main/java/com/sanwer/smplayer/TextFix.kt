package com.sanwer.smplayer

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 文本编码修复工具。
 *
 * 覆盖常见的三种中文乱码来源：
 * 1. UTF-8 字节被当作 Latin-1 / CP1252 解码，例如 "æœˆäº®"；
 * 2. GBK/GB18030 字节被当作 Latin-1 解码，例如 "Ò¹Çú"；
 * 3. UTF-8 字节被当作 GBK 解码，例如 "鏂囦欢"。
 *
 * 只有在“修复后明显更像正常文本”时才替换原文，避免误伤正常的外文名称。
 */
object TextFix {

    private val GB18030: Charset =
        runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.ISO_8859_1)
    private val BIG5: Charset =
        runCatching { Charset.forName("Big5") }.getOrDefault(Charsets.ISO_8859_1)
    private val CP1252: Charset =
        runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
    /** 韩文代码页（GBK 字节被韩国系统按 CP949 解码后的乱码修复用）。 */
    private val CP949: Charset = runCatching { Charset.forName("x-windows-949") }
        .getOrElse { runCatching { Charset.forName("EUC-KR") }.getOrDefault(Charsets.ISO_8859_1) }

    private val CJK_RANGE = '\u3400'..'\u9fff'

    /** CP1252 中 0x80..0x9F 区间的字符到字节的反向表。 */
    private val cp1252Bytes: Map<Char, Int> by lazy {
        (0x80..0x9F).mapNotNull { value ->
            val text = String(byteArrayOf(value.toByte()), CP1252)
            val ch = text.singleOrNull()
            if (ch == null || ch == '\uFFFD') null else ch to value
        }.toMap()
    }

    /** 判断原始字符串是否可能是乱码。 */
    fun isBroken(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (text.contains('\uFFFD') || text.contains("锟斤拷")) return true
        if (text.any { it in CJK_RANGE }) return false
        // 没有中文却含有高位字符：可能是被当作 Latin-1 读取的 GBK/UTF-8 字节
        return text.any { it.code >= 0x80 }
    }

    /** 修复乱码；无法识别时返回 null（交由调用方回退到文件名）。 */
    fun fix(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.none { it.code >= 0x80 }) return text
        // 双重误解码（GBK 字节 → Latin-1 → 又被当作 GBK 读取）优先处理
        deepFix(text)?.let { return it }
        // GBK 字节被按韩文 CP949 解码（形如 “루唱轎-증隸錄”）
        koreanFix(text)?.let { return it }
        if (!isBroken(text)) return text

        val rawBytes = toLegacyBytes(text) ?: return text
        var best = text
        var bestScore = score(text)

        // 1. 严格 UTF-8 解码成功，基本可确定是 UTF-8 字节被当成 Latin-1/CP1252 读取
        decodeStrict(rawBytes, Charsets.UTF_8)?.let { decoded ->
            val cleaned = clean(decoded)
            if (cleaned.isNotEmpty() && cleaned != text) {
                val candidateScore = score(cleaned)
                if (candidateScore > bestScore) {
                    best = cleaned
                    bestScore = candidateScore
                }
            }
        }

        // 2. 再按 GB18030 / Big5 尝试。
        //    要求解出的汉字数量与原始高位字节数量匹配，避免把正常外文名称误判成乱码。
        val highCount = text.count { it.code >= 0x80 }
        for (charset in listOf(GB18030, BIG5)) {
            val decoded = decodeStrict(rawBytes, charset)?.let { clean(it) } ?: continue
            if (decoded.isEmpty()) continue
            val cjkCount = decoded.count { it in CJK_RANGE }
            val plausible = cjkCount >= 2 || (cjkCount >= 1 && highCount >= 4)
            if (!plausible) continue
            val candidateScore = score(decoded)
            if (candidateScore > bestScore) {
                best = decoded
                bestScore = candidateScore
            }
        }

        return best
    }

    /** 把标签里的原始字节解码为文本：优先 UTF-8，其次 GB18030，最后 Latin-1。 */
    fun decodeLegacy(bytes: ByteArray): String {
        decodeStrict(bytes, Charsets.UTF_8)?.let { decoded ->
            if (decoded.any { it.code >= 0x80 }) return clean(decoded)
        }
        decodeStrict(bytes, GB18030)?.let { decoded ->
            if (decoded.any { it.code >= 0x80 } && !decoded.contains('\uFFFD')) {
                return clean(decoded)
            }
        }
        return clean(String(bytes, Charsets.ISO_8859_1))
    }

    /** 解码 UTF-16（自动识别 BOM，无 BOM 时默认小端）。 */
    fun decodeUtf16(bytes: ByteArray): String {
        if (bytes.size < 2) return ""
        val start: Int
        val charset: Charset
        when {
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> {
                start = 2
                charset = Charsets.UTF_16LE
            }

            bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> {
                start = 2
                charset = Charsets.UTF_16BE
            }

            else -> {
                start = 0
                charset = Charsets.UTF_16LE
            }
        }
        val body = if (start == 0) bytes else bytes.copyOfRange(start, bytes.size)
        return clean(String(body, charset))
    }

    /** 去掉字符串里的 NUL 与首尾空白。 */
    fun clean(text: String): String =
        text.replace("\u0000", "").trim()

    /**
     * 双重误解码修复：GBK 字节先被当作 Latin-1，再被当作 GBK 读取。
     * 典型结果形如 “脳卯脨脗禄冒”（实际应为 “最新火爆”）。
     * 仅当整条链路严格可逆且结果含中文时才替换，避免误伤正常文本。
     */
    private fun deepFix(text: String): String? {
        // 1) 当前文本按 GBK 还原字节，再严格按 UTF-8 解码
        val bytes = encodeStrict(text, GB18030) ?: return null
        val stage1 = decodeStrict(bytes, Charsets.UTF_8) ?: return null
        // 结果必须整体落在 Latin-1 区，且含高位字符（典型的字节被当成 Latin-1 的形态）
        if (stage1.isEmpty() || stage1.any { it.code > 0xFF }) return null
        if (stage1.none { it.code in 0x80..0xFF }) return null

        // 2) 再按 Latin-1 还原字节，用 GB18030 解码
        val stage2 = decodeStrict(stage1.toByteArray(Charsets.ISO_8859_1), GB18030) ?: return null
        if (stage2.isEmpty() || stage2.contains('\uFFFD')) return null
        if (stage2.none { it in CJK_RANGE }) return null
        if (stage2.any { it.code in 0x80..0xFF }) return null
        return clean(stage2)
    }

    /**
     * 韩文误解码修复：GBK 字节被按 CP949/EUC-KR 读取，
     * 典型结果形如 “루唱轎-증隸錄”（实际应为 “风筝误-刘珂矣”）。
     */
    private fun koreanFix(text: String): String? {
        if (text.none { it.code in 0xAC00..0xD7A3 || it.code in 0x3130..0x318F }) return null
        val bytes = encodeStrict(text, CP949) ?: return null
        val decoded = decodeStrict(bytes, GB18030) ?: return null
        if (decoded.isEmpty() || decoded.contains('\uFFFD')) return null
        if (decoded.none { it in CJK_RANGE }) return null
        if (decoded.any { it.code in 0xAC00..0xD7A3 }) return null
        return clean(decoded)
    }

    private fun encodeStrict(text: String, charset: Charset): ByteArray? {
        return try {
            val encoder = charset.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val buffer = encoder.encode(java.nio.CharBuffer.wrap(text))
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } catch (error: CharacterCodingException) {
            null
        }
    }

    private fun toLegacyBytes(text: String): ByteArray? {        val out = ByteArray(text.length)
        var size = 0
        for (ch in text) {
            val code = ch.code
            val value = when {
                code <= 0xFF -> code
                else -> cp1252Bytes[ch] ?: return null
            }
            out[size++] = value.toByte()
        }
        return out.copyOf(size)
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            null
        }
    }

    /** 文本“可读性”评分，越高越像正常文本。 */
    private fun score(text: String): Int {
        var score = 0
        for (ch in text) {
            val code = ch.code
            score += when {
                ch == '\uFFFD' -> -60
                code < 0x20 -> -30
                ch in CJK_RANGE -> 3
                ch in '\u3000'..'\u303f' -> 2
                ch in '\uff01'..'\uff60' -> 2
                code in 0x80..0x24f -> -1
                code == 0x20AC || code == 0x2122 -> -1
                else -> 0
            }
        }
        return score
    }
}
