package io.legado.app.model.xbs.js

/**
 * Base64（标准字母表 + `=` 补齐）的**自带实现**。
 *
 * ## 为什么不用 `java.util.Base64`
 *
 * 它要 API 26，而本项目 minSdk 是 23；`docs/project-rules/api-compat-rules.md:42` 写得很清楚：
 * 这类 JDK 新 API 在 API 23 上是 `NoClassDefFoundError`，而**单测跑在 JVM 上根本发现不了**。
 * `android.util.Base64` 又是 `android.*`，内核里禁止 import（`XbsHostEnv` KDoc 第一条）。
 *
 * 唯一可用的第三方来源（BouncyCastle / commons-codec）意味着**新增依赖**，也不合规矩。
 * Base64 只有 40 行，自己写反而最安全：行为完全由本文件决定，且能用已知向量单测。
 *
 * ## 解码语义照抄 iOS 的 `.ignoreUnknownCharacters`
 *
 * `XBSNativeTool.swift:194` 用的是 `Data(base64Encoded:options:.ignoreUnknownCharacters)`：
 * 遇到字母表之外的字符（`\n`、空格、`-`、`_` 等）**跳过而不是报错**。这里的实现同义，
 * 另外额外接受 URL-safe 字母表（`-`→62、`_`→63）——真源里两种都出现过，宽松不会算错。
 * 但「有效字符数 % 4 == 1」这种结构性错误仍然返回 `null`（静默给半截字节比报错更糟）。
 */
internal object XbsBase64 {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** 编码。空字节数组 → `""`（与 iOS `Data().base64EncodedString()` 一致）。 */
    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or
                ((data[i + 1].toInt() and 0xFF) shl 8) or
                (data[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[(n ushr 18) and 0x3F])
                .append(ALPHABET[(n ushr 12) and 0x3F])
                .append(ALPHABET[(n ushr 6) and 0x3F])
                .append(ALPHABET[n and 0x3F])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = (data[i].toInt() and 0xFF) shl 16
                out.append(ALPHABET[(n ushr 18) and 0x3F])
                    .append(ALPHABET[(n ushr 12) and 0x3F])
                    .append("==")
            }

            2 -> {
                val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8)
                out.append(ALPHABET[(n ushr 18) and 0x3F])
                    .append(ALPHABET[(n ushr 12) and 0x3F])
                    .append(ALPHABET[(n ushr 6) and 0x3F])
                    .append('=')
            }
        }
        return out.toString()
    }

    /**
     * 解码。
     *
     * @return `null` 表示**结构性不可解**（`%4==1`）；文本为 `null` 也返回 `null`。
     *   空串返回空字节数组（与 iOS 同）。
     */
    fun decode(text: String?): ByteArray? {
        if (text == null) return null
        val values = ArrayList<Int>(text.length)
        for (c in text) {
            if (c == '=') break
            val index = ALPHABET.indexOf(c)
            when {
                index >= 0 -> values.add(index)
                c == '-' -> values.add(62)
                c == '_' -> values.add(63)
                // 其余字符一律跳过：iOS 的 ignoreUnknownCharacters 同义
                else -> Unit
            }
        }
        if (values.size % 4 == 1) return null
        val out = ByteArray(values.size * 3 / 4)
        var buffer = 0
        var bits = 0
        var offset = 0
        for (value in values) {
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[offset++] = ((buffer ushr bits) and 0xFF).toByte()
            }
        }
        return out
    }
}
