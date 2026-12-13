package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsResponseFormat
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import java.io.File
import java.util.UUID

/**
 * 把原始响应字节变成解析器要的对象（对位 iOS `XBSResponseProcessor.process`，
 * `Network/XBSResponseProcessor.swift:30-76`）。
 *
 * 七种 `responseFormatType` 的产物：
 *
 * | 格式 | 产物 |
 * |---|---|
 * | `html` | [XbsSelectorExecutor.parseHtml] 的文档 |
 * | `json` | [XbsSelectorExecutor.parseJson] 的节点 |
 * | `xml` | **暂不支持**（原生转成字典后走 JSONPath；转换归 T3，本期报可读错误） |
 * | `""` / 缺省 | 明文 `String`（**不是** HTML，见契约 `XbsResponseFormat.Unknown`） |
 * | `data` | `ByteArray` |
 * | `base64str` | 原始字节的 Base64 文本（是**编码**，不是解码） |
 * | `filePath` | 写入缓存目录后的绝对路径 `String` |
 *
 * `responseDecryptType == "encryptType1"`（XXTEA）本期只留桩：真实语料 0 次使用，
 * 实现排 P3。桩的报错文案是「加密响应暂不支持（encryptType1）」，避免被误读成网络故障。
 */
class XbsResponseProcessor(
    private val selectors: XbsSelectorExecutor,
    private val hostEnv: XbsHostEnv,
) {

    /**
     * @param spec 用来取 [XbsRequestSpec.responseCharset] 与 [XbsRequestSpec.responseFormat]。
     * @return 形状由格式决定，见类注释的表格。
     */
    fun process(raw: XbsRawResponse, spec: XbsRequestSpec): Any {
        return when (spec.responseFormat) {
            XbsResponseFormat.Data -> raw.bytes

            XbsResponseFormat.Base64String -> XbsBase64.encode(raw.bytes)

            XbsResponseFormat.FilePath -> writeCacheFile(raw.bytes)

            XbsResponseFormat.Json -> {
                val text = decodeText(raw, spec.responseCharset)
                raw.text = text
                parseJson(text)
            }

            XbsResponseFormat.Html -> {
                val text = decodeText(raw, spec.responseCharset)
                raw.text = text
                selectors.parseHtml(text)
            }

            XbsResponseFormat.Xml -> throw XbsResponseException.invalidXml()

            XbsResponseFormat.Text, XbsResponseFormat.Unknown -> {
                val text = decodeText(raw, spec.responseCharset)
                raw.text = text
                text
            }
        }
    }

    /**
     * 三阶解码：显式 `responseCharset` 只按它解 → 剥非法字节再解一次 → 报错；
     * 没配显式字符集就走 [XbsTextDecoder.decode] 的 UTF-8 → GB18030 兜底链。
     */
    private fun decodeText(raw: XbsRawResponse, responseCharset: String?): String {
        val charset = XbsTextDecoder.charsetByName(responseCharset)
        if (charset == null) {
            return XbsTextDecoder.decode(raw.bytes, 0L) ?: throw XbsResponseException.undecodable()
        }
        XbsTextDecoder.decodeStrict(raw.bytes, charset)?.let { return it }
        val stripped = XbsTextDecoder.discardingInvalidUtf8(raw.bytes)
        XbsTextDecoder.decodeStrict(stripped, charset)?.let { return it }
        throw XbsResponseException.undecodable()
    }

    private fun parseJson(text: String): Any {
        return try {
            selectors.parseJson(text)
        } catch (e: Exception) {
            throw XbsResponseException.invalidJson()
        }
    }

    /** `filePath`：写进内核缓存目录，脚本通过 `nativeTool.readFile` 才读得到。 */
    private fun writeCacheFile(bytes: ByteArray): String {
        val dir = hostEnv.cacheDir()
        val file = File(dir, UUID.randomUUID().toString())
        return try {
            if (!dir.exists()) dir.mkdirs()
            file.writeBytes(bytes)
            file.absolutePath
        } catch (e: Exception) {
            throw XbsResponseException.fileWriteFailed(e.message ?: e.javaClass.simpleName)
        }
    }
}
