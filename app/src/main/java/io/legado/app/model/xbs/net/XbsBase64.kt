package io.legado.app.model.xbs.net

/**
 * 标准 Base64（带 `=` 填充、不换行），对位 iOS `Data.base64EncodedString()`。
 *
 * 为什么不用现成的：`android.util.Base64` 是 `android.*`，`app/src/test` 下会
 * `Method not mocked` 直接炸；`java.util.Base64` 要 API 26，而本项目 minSdk 23。
 * 这个编码器 30 行、无依赖、可纯 JVM 单测，是唯一没有平台风险的选择。
 */
object XbsBase64 {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val builder = StringBuilder((bytes.size + 2) / 3 * 4)
        var index = 0
        while (index < bytes.size) {
            val b0 = bytes[index].toInt() and 0xFF
            val b1 = if (index + 1 < bytes.size) bytes[index + 1].toInt() and 0xFF else -1
            val b2 = if (index + 2 < bytes.size) bytes[index + 2].toInt() and 0xFF else -1
            builder.append(ALPHABET[b0 shr 2])
            if (b1 < 0) {
                builder.append(ALPHABET[(b0 and 0x03) shl 4])
                builder.append("==")
            } else {
                builder.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
                if (b2 < 0) {
                    builder.append(ALPHABET[(b1 and 0x0F) shl 2])
                    builder.append('=')
                } else {
                    builder.append(ALPHABET[((b1 and 0x0F) shl 2) or (b2 shr 6)])
                    builder.append(ALPHABET[b2 and 0x3F])
                }
            }
            index += 3
        }
        return builder.toString()
    }
}
