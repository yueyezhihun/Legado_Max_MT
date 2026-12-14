package io.legado.app.model.xbs.net

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 香色的响应体解码（对位 iOS `XBSTextDecoder`，`Core/XBSKernel/Text/XBSText.swift:50-116`）。
 *
 * 真实算法只有两级，**没有 Content-Type 嗅探，也没有 HTML meta 嗅探**：
 *
 * 1. 有显式 [encoding] 就只按它解（解不了就失败，不回落）；
 * 2. 没显式编码：先 UTF-8，失败再 GB18030；
 * 3. 前两步都失败：丢掉非法的 UTF-8 字节序列，再解一次。
 *
 * 为什么不能直接用 `String(bytes, charset)`：
 * JDK 的 `String(ByteArray, Charset)` 永不抛错，非法字节会被静默替换成 U+FFFD，
 * 于是「UTF-8 解不了 → 回退 GB18030」这条主链就失效了。而语料里没有任何一个源配
 * `responseEncode`（6 份真实源 0 次），GBK / GB2312 站点**全靠这条回退**，
 * 写错不会崩，只会让整站变乱码。所以这里一律用 [decodeStrict] 的严格解码器。
 *
 * 语义上也别"优化"：合法 UTF-8 永远先赢；Big5 / Shift-JIS 页面会被 GB18030 成功解成乱码，
 * 这是原生行为（GB18030 几乎接受任意字节），加嗅探会让同一份源在两端产出不同文本。
 */
object XbsTextDecoder {

    /** GB18030。iOS 用 `String.Encoding(rawValue: 0x8000_0632)` 表示它。 */
    val GB18030: Charset = Charset.forName("GB18030")

    private val UTF8: Charset = Charsets.UTF_8

    /**
     * 解码响应字节。
     *
     * @param encoding 书源里的 `NSStringEncoding` 数值（`responseEncode`），0 表示没配。
     *   **必须是 `Long`**：`2147485234` 比 `Int.MAX_VALUE` 大 1，用 `Int` 接会在解析入口
     *   直接溢出（Kotlin 里这个字面量天生是 `Long`）。
     * @return 文本；`null` 表示按原生算法彻底解不出来，调用方应报「响应无法解码为文本」。
     */
    fun decode(bytes: ByteArray, encoding: Long = 0L): String? {
        decodeOnce(bytes, encoding)?.let { return it }
        // 第二阶段：只剥掉非法的 UTF-8 序列，不影响真 GBK 字节以外的内容。
        return decodeOnce(discardingInvalidUtf8(bytes), encoding)
    }

    private fun decodeOnce(bytes: ByteArray, encoding: Long): String? {
        if (encoding != 0L) {
            val charset = stringEncoding(encoding) ?: return null
            return decodeStrict(bytes, charset)
        }
        return decodeStrict(bytes, UTF8) ?: decodeStrict(bytes, GB18030)
    }

    /**
     * 严格解码：遇到非法输入返回 `null` 而不是 U+FFFD。
     *
     * 公开给单测与 T2 的请求参数编码用，内核里只经 [decode] 调用。
     */
    fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }

    /**
     * 书源里的 `NSStringEncoding` 数值 → [Charset]；认不出返回 `null`（交由调用方走兜底链）。
     *
     * 两个值必须映射到 GB18030，不能直接按数值找 charset：
     * - `0x80000630`（文档写作 gb2312）是 GB 2312-80，真实语料里 GBK 站点全写这个；
     * - `0x80000632` 是 iOS 侧的 GB18030 本身；
     * - `2147485234` 与 `0x80000632` 是同一个数（十进制写法在源里更常见）。
     *
     * `4` 是 `NSUTF8StringEncoding`，iOS 的 `XBSTransport` 也把 `0` 与 `4` 同样当 UTF-8。
     */
    fun stringEncoding(raw: Long): Charset? = when (raw) {
        0L, 4L -> UTF8
        0x8000_0630, 0x8000_0632 -> GB18030
        else -> null
    }

    /**
     * 字符集名（契约里的 `responseCharset` / `charset`）→ [Charset]；空或认不出返回 `null`。
     *
     * `GB2312` / `GBK` 一律走 GB18030 超集：语料里 GBK 站点写的字符集名五花八门，
     * 而 GB18030 解 GBK / GB2312 字节的结果与它们完全一致。
     */
    fun charsetByName(name: String?): Charset? {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals("GB2312", ignoreCase = true) || trimmed.equals("GBK", ignoreCase = true)) {
            return GB18030
        }
        return runCatching { Charset.forName(trimmed) }.getOrNull()
    }

    /**
     * 丢掉非法的 UTF-8 字节序列，逐字节「跳 1 字节后重新同步」。
     *
     * 这是原生 `discardingInvalidUTF8` 的逐行移植（`XBSText.swift:83-115`），刻意不用
     * `CharsetDecoder.onMalformedInput(IGNORE)`：IGNORE 按「非法序列长度」整段跳过，
     * 与原生「跳 1 字节重试」在畸形边界上结果不同。另外这条约束对应 iconv 的
     * `ICONV_SET_DISCARD_ILSEQ`，语义是**丢弃**而不是替换成 U+FFFD。
     */
    fun discardingInvalidUtf8(bytes: ByteArray): ByteArray {
        val output = ByteArray(bytes.size)
        var out = 0
        var index = 0
        while (index < bytes.size) {
            val lead = bytes[index].toInt() and 0xFF
            if (lead <= 0x7F) {
                output[out++] = lead.toByte()
                index++
                continue
            }
            val length: Int
            val minimum: Int
            when (lead) {
                in 0xC2..0xDF -> {
                    length = 2
                    minimum = 0x80
                }
                in 0xE0..0xEF -> {
                    length = 3
                    minimum = 0x800
                }
                in 0xF0..0xF4 -> {
                    length = 4
                    minimum = 0x1_0000
                }
                else -> {
                    // 0x80..0xC1 是裸的续字节或过长编码的引导字节，丢掉。
                    index++
                    continue
                }
            }
            if (index + length > bytes.size) {
                index++
                continue
            }
            var scalar = lead and (0xFF shr (length + 1))
            var valid = true
            var offset = 1
            while (offset < length) {
                val byte = bytes[index + offset].toInt() and 0xFF
                if (byte and 0xC0 != 0x80) {
                    valid = false
                    break
                }
                scalar = (scalar shl 6) or (byte and 0x3F)
                offset++
            }
            if (valid && scalar >= minimum && scalar <= 0x10FFFF && scalar !in 0xD800..0xDFFF) {
                for (i in 0 until length) {
                    output[out++] = bytes[index + i]
                }
                index += length
            } else {
                index++
            }
        }
        return output.copyOf(out)
    }
}
