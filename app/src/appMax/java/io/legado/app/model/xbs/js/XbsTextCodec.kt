package io.legado.app.model.xbs.js

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 字节 → 文本的**唯一入口**（`stringByObject` / `readTxtFile` / `Base64DecodeToString` 共用）。
 *
 * ## 为什么必须先严格试 UTF-8，再退 GB18030
 *
 * 香色源大量的 `responseFormatType = "filePath"` 落盘文件是 GBK/GB18030 编码的
 * （iOS `XBSTextDecoder.decode` 就是这个顺序）。而 `String(bytes, UTF_8)` 是**替换式解码**：
 * GB18030 的字节几乎都能被 UTF-8 解成乱码「」，于是永远走不到回落分支 ——
 * 表现是「文件读到了、内容全乱」，最难查的一种。
 *
 * 所以 UTF-8 必须用 `CodingErrorAction.REPORT`（解码器默认值是 REPORT，这里显式写出来），
 * 让它对自己解不了的内容**抛异常**，才轮到 GB18030。
 */
internal object XbsTextCodec {

    private val GB18030: Charset? = runCatching { Charset.forName("GB18030") }.getOrNull()

    fun decode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val utf8 = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            return utf8.decode(ByteBuffer.wrap(data)).toString()
        } catch (e: CharacterCodingException) {
            val fallback = GB18030
            if (fallback != null) {
                val decoder = fallback.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                try {
                    return decoder.decode(ByteBuffer.wrap(data)).toString()
                } catch (ignored: CharacterCodingException) {
                    // 两种都不成立：退回替换式 UTF-8，至少给调用方一个可读文本
                }
            }
            return String(data, Charsets.UTF_8)
        }
    }
}
