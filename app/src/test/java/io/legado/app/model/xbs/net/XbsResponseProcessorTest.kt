package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsResponseFormat
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files

/**
 * 响应处理的黄金用例（对位 `Network/XBSResponseProcessor.swift:30-76`）。
 *
 * 重点钉住两条**曾经写错就会静默变形**的语义：
 * 1. `responseFormatType` 缺省/空串 → 明文 `String`，绝不能当 HTML 再解析（书旗正文靠它）；
 * 2. 没配 `responseCharset` 时走 UTF-8 → GB18030 兜底（语料里 0 个源配它）。
 */
class XbsResponseProcessorTest {

    private val selectors = mockk<XbsSelectorExecutor>(relaxed = true)
    private val tempDir: File = Files.createTempDirectory("xbs-net").toFile()
    private val processor = XbsResponseProcessor(selectors, TempHostEnv(tempDir))

    private fun raw(bytes: ByteArray) =
        XbsRawResponse(url = "https://x.com/1", code = 200, headers = emptyMap(), bytes = bytes)

    private fun spec(format: XbsResponseFormat, responseCharset: String? = null) =
        XbsRequestSpec(
            url = "https://x.com/1",
            responseFormat = format,
            responseCharset = responseCharset,
        )

    @Test
    fun `unknown format returns plain text not a document`() {
        val response = raw("<p>正文</p>".toByteArray(Charsets.UTF_8))
        val result = processor.process(response, spec(XbsResponseFormat.Unknown))
        assertEquals("<p>正文</p>", result)
        assertEquals("<p>正文</p>", response.text)
    }

    @Test
    fun `text format is also plain text`() {
        val response = raw("hello".toByteArray())
        assertEquals("hello", processor.process(response, spec(XbsResponseFormat.Text)))
    }

    @Test
    fun `gbk bytes decode through gb18030 fallback when no charset declared`() {
        val bytes = "中文正文".toByteArray(Charset.forName("GBK"))
        assertEquals("中文正文", processor.process(raw(bytes), spec(XbsResponseFormat.Text)))
    }

    @Test
    fun `explicit response charset wins`() {
        val bytes = "中文正文".toByteArray(Charset.forName("GBK"))
        assertEquals(
            "中文正文",
            processor.process(raw(bytes), spec(XbsResponseFormat.Text, "GB18030")),
        )
    }

    @Test
    fun `json goes through selector`() {
        val node = mockk<io.legado.app.model.xbs.contract.XbsNode>()
        every { selectors.parseJson(any()) } returns node
        val response = raw("""{"a":1}""".toByteArray())
        val result = processor.process(response, spec(XbsResponseFormat.Json))
        assertSame(node, result)
        assertEquals("""{"a":1}""", response.text)
    }

    @Test
    fun `invalid json reports the native message`() {
        every { selectors.parseJson(any()) } throws IllegalStateException("bad")
        var caught: Throwable? = null
        try {
            processor.process(raw("not json".toByteArray()), spec(XbsResponseFormat.Json))
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is XbsResponseException)
        assertEquals("无内容2", caught?.message)
    }

    @Test
    fun `html goes through selector`() {
        val document = mockk<XbsDocument>()
        every { selectors.parseHtml(any()) } returns document
        val result = processor.process(raw("<html></html>".toByteArray()), spec(XbsResponseFormat.Html))
        assertSame(document, result)
    }

    @Test
    fun `base64str encodes the raw bytes`() {
        assertEquals(
            "aGk=",
            processor.process(raw("hi".toByteArray()), spec(XbsResponseFormat.Base64String)),
        )
    }

    @Test
    fun `data format returns the bytes untouched`() {
        val bytes = byteArrayOf(1, 2, 3, 0xFF.toByte())
        assertArrayEquals(bytes, processor.process(raw(bytes), spec(XbsResponseFormat.Data)) as ByteArray)
    }

    @Test
    fun `filePath writes into the cache dir and returns an absolute path`() {
        val path = processor.process(raw("abc".toByteArray()), spec(XbsResponseFormat.FilePath)) as String
        val file = File(path)
        assertTrue(file.exists())
        assertEquals("abc", file.readText())
        assertEquals(tempDir.absolutePath, file.parentFile?.absolutePath)
    }

    @Test
    fun `encryptType1 stub has a readable message`() {
        // 语料 0 次使用，本期只留桩；报错必须能与网络故障区分开
        assertEquals(
            "加密响应暂不支持（encryptType1）",
            XbsResponseException.decryptUnsupported().message,
        )
    }

    private class TempHostEnv(private val dir: File) : XbsHostEnv {
        override fun cacheDir() = dir

        override fun sandboxRoot() = dir

        override fun log(tag: String, message: String) = Unit

        override fun kvGet(sourceKey: String, key: String): String? = null

        override fun kvSet(sourceKey: String, key: String, value: String?) = Unit
    }
}
