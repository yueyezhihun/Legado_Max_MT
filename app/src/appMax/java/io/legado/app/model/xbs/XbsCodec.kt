package io.legado.app.model.xbs

import java.nio.charset.StandardCharsets

/**
 * 香色闺阁（StandarReader）XBS 书源容器编解码。
 *
 * 算法为 XXTEA(btea)，与 xbsrebuild / yang3yen-xxtea-go 一致；容器格式：
 * 明文先用 0x00 补齐到 4 字节对齐，再在末尾追加一个小端 uint32 的「原始长度」，
 * 然后整体按小端 uint32 分组做 XXTEA 加密。
 *
 * 解密时用尾部的长度字段做完整性校验（payloadLen - 3 <= m <= payloadLen），
 * 校验不过一律抛 [XbsFormatException]，绝不返回半截数据。
 *
 * 纯 Kotlin、无依赖，移植自 xbs-booksource-workflow/tools/scripts/decode_xbs.py，
 * 黄金测试向量见 XbsCodecTest。
 */
object XbsCodec {

    /** 固定 16 字节密钥，按小端分成 4 个 uint32。 */
    private val KEY = intArrayOf(
        0xE8BC87E5.toInt(),
        0xBBE686A4.toInt(),
        0x9187E9BF.toInt(),
        0xE5A1BAE6.toInt()
    )

    private const val DELTA = -0x61C88647 // 0x9E3779B9

    /** XXTEA 至少 2 个字（8 字节）才可逆，这与官方容器的最小尺寸一致。 */
    private const val MIN_SIZE = 8

    fun decodeToString(data: ByteArray): String =
        decode(data).toString(StandardCharsets.UTF_8)

    fun encodeFromString(text: String): ByteArray =
        encode(text.toByteArray(StandardCharsets.UTF_8))

    /**
     * 判断一段字节是不是 `.xbs` 容器。
     *
     * `.xbs` **没有魔数**，所以只能靠「能不能解开」来识别：长度合法 + XXTEA 解开后尾部
     * 长度字段自洽 + 明文首个非空白字节是 `{` 或 `[`。导入侧必须先过这一关再决定走二进制
     * 还是文本通路，否则 `bufferedReader()` 会把二进制按 UTF-8 解成乱码，数据永久损坏。
     */
    fun looksLikeXbs(data: ByteArray): Boolean {
        if (data.size < MIN_SIZE || data.size % 4 != 0) return false
        val plain = runCatching { decode(data) }.getOrNull() ?: return false
        val first = plain.firstOrNull { !isAsciiSpace(it) } ?: return false
        return first == '{'.code.toByte() || first == '['.code.toByte()
    }

    /**
     * .xbs 字节流 -> 明文 JSON 字节。
     */
    fun decode(data: ByteArray): ByteArray {
        if (data.size < MIN_SIZE || data.size % 4 != 0) {
            throw XbsFormatException("不是合法的 XBS 容器：长度 ${data.size}")
        }
        val words = bytesToWords(data)
        bteaDecrypt(words)
        val out = wordsToBytes(words, data.size)
        val payloadLen = data.size - 4
        val declared = readUInt32LE(out, payloadLen)
        // 长度字段必须落在「补齐后的长度 - 3」到「补齐后的长度」之间
        if (declared < payloadLen - 3 || declared > payloadLen) {
            throw XbsFormatException(
                "XBS 解密校验失败：declared=$declared, payloadLen=$payloadLen"
            )
        }
        return out.copyOf(declared)
    }

    /**
     * 明文 JSON 字节 -> .xbs 字节流。
     */
    fun encode(plain: ByteArray): ByteArray {
        val pad = (4 - plain.size % 4) % 4
        // 最少也要凑够 2 个字（明文 + 长度字段），否则 XXTEA 不可逆
        require(plain.size + pad + 4 >= MIN_SIZE) { "XBS 明文过短，无法封装" }
        val padded = ByteArray(plain.size + pad + 4)
        plain.copyInto(padded)
        writeUInt32LE(padded, plain.size + pad, plain.size)
        val words = bytesToWords(padded)
        bteaEncrypt(words)
        return wordsToBytes(words, padded.size)
    }

    private fun isAsciiSpace(byte: Byte): Boolean =
        byte == ' '.code.toByte() || byte == '\n'.code.toByte() ||
                byte == '\r'.code.toByte() || byte == '\t'.code.toByte()

    private fun bteaEncrypt(v: IntArray) {
        val n = v.size
        val rounds = 6 + 52 / n
        var sum = 0
        var z = v[n - 1]
        repeat(rounds) {
            sum += DELTA
            val e = (sum ushr 2) and 3
            var p = 0
            while (p < n - 1) {
                val y = v[p + 1]
                v[p] = v[p] + mx(y, z, p, e, sum)
                z = v[p]
                p++
            }
            val y = v[0]
            v[n - 1] = v[n - 1] + mx(y, z, n - 1, e, sum)
            z = v[n - 1]
        }
    }

    private fun bteaDecrypt(v: IntArray) {
        val n = v.size
        val rounds = 6 + 52 / n
        var sum = rounds * DELTA
        var y = v[0]
        repeat(rounds) {
            val e = (sum ushr 2) and 3
            var p = n - 1
            while (p > 0) {
                val z = v[p - 1]
                v[p] = v[p] - mx(y, z, p, e, sum)
                y = v[p]
                p--
            }
            val z = v[n - 1]
            v[0] = v[0] - mx(y, z, 0, e, sum)
            y = v[0]
            sum -= DELTA
        }
    }

    private fun mx(y: Int, z: Int, p: Int, e: Int, sum: Int): Int {
        val a = (z ushr 5) xor (y shl 2)
        val b = (y ushr 3) xor (z shl 4)
        return (a + b) xor ((sum xor y) + (KEY[(p and 3) xor e] xor z))
    }

    private fun bytesToWords(data: ByteArray): IntArray {
        val out = IntArray(data.size / 4)
        for (i in data.indices) {
            out[i shr 2] = out[i shr 2] or ((data[i].toInt() and 0xFF) shl ((i and 3) shl 3))
        }
        return out
    }

    private fun wordsToBytes(words: IntArray, length: Int): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            out[i] = (words[i shr 2] ushr ((i and 3) shl 3)).toByte()
        }
        return out
    }

    private fun readUInt32LE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or
                ((data[offset + 2].toInt() and 0xFF) shl 16) or
                ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeUInt32LE(data: ByteArray, offset: Int, value: Int) {
        data[offset] = value.toByte()
        data[offset + 1] = (value ushr 8).toByte()
        data[offset + 2] = (value ushr 16).toByte()
        data[offset + 3] = (value ushr 24).toByte()
    }
}

/** `.xbs` 容器格式错误：长度不合法，或解密后尾部长度字段不自洽。 */
class XbsFormatException(message: String) : IllegalArgumentException(message)
