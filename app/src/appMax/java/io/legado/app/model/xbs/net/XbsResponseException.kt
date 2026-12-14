package io.legado.app.model.xbs.net

/**
 * 响应处理阶段的错误。
 *
 * 文案必须与原生一致或更可读：`json` 解析失败的「无内容2」是脚本侧可能据此分支的原文
 * （`Network/XBSResponseProcessor.swift:53`），不要改成自造措辞。
 */
class XbsResponseException(message: String) : Exception(message) {

    companion object {
        fun undecodable() = XbsResponseException("响应无法解码为文本")

        fun invalidJson() = XbsResponseException("无内容2")

        fun invalidXml() = XbsResponseException("响应不是合法的 XML")

        fun decryptUnsupported() = XbsResponseException("加密响应暂不支持（encryptType1）")

        fun fileWriteFailed(reason: String) =
            XbsResponseException("响应写入缓存文件失败：$reason")
    }
}
