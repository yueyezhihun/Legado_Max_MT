package io.legado.app.model.xbs.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 解码链的黄金用例。
 *
 * 对位 iOS `XBSTextDecoder`（`Core/XBSKernel/Text/XBSText.swift:50-116`）。
 * 这些用例的共同点是：写错**不会抛异常**，只会让某个站整站乱码，所以必须逐条钉住。
 */
class XbsTextDecoderTest {

    @Test
    fun `plain utf8 decodes without explicit encoding`() {
        val bytes = "第一章 风起".toByteArray(Charsets.UTF_8)
        assertEquals("第一章 风起", XbsTextDecoder.decode(bytes))
    }

    @Test
    fun `gbk bytes fall back to gb18030 when no encoding declared`() {
        // 语料里 0 个源配 responseEncode，GBK 站点全靠这条回退
        val bytes = "中文测试".toByteArray(java.nio.charset.Charset.forName("GBK"))
        assertEquals("中文测试", XbsTextDecoder.decode(bytes))
    }

    @Test
    fun `explicit gb18030 encoding is honoured`() {
        val bytes = "中文测试".toByteArray(java.nio.charset.Charset.forName("GBK"))
        // 2147485234 == 0x80000632，源里 GBK 站点写的就是它
        assertEquals("中文测试", XbsTextDecoder.decode(bytes, 2147485234))
    }

    @Test
    fun `gb2312 numeric maps to gb18030 superset`() {
        // 0x80000630 官方标签是 gb2312，但语料里 GBK 站点写它；GB18030 是超集，结果一致
        assertEquals(XbsTextDecoder.GB18030, XbsTextDecoder.stringEncoding(0x8000_0630))
        assertEquals(XbsTextDecoder.GB18030, XbsTextDecoder.stringEncoding(0x8000_0632))
        assertEquals(Charsets.UTF_8, XbsTextDecoder.stringEncoding(0L))
        assertEquals(Charsets.UTF_8, XbsTextDecoder.stringEncoding(4L))
    }

    @Test
    fun `unknown encoding number is not forced and yields null`() {
        // 认不出的 NSStringEncoding 不猜字符集：直接失败，让调用方报可读错误
        assertNull(XbsTextDecoder.decode("abc".toByteArray(), 0x7fff_0001L))
    }

    @Test
    fun `single invalid byte is dropped when utf8 is explicit`() {
        val bytes = "你好".toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xFF.toByte()) +
            "世界".toByteArray(Charsets.UTF_8)
        // 显式 UTF-8 时第一遍严格解码失败，第二遍剥掉非法字节后成功（DISCARD_ILSEQ 语义：丢弃，不是替换成 U+FFFD）
        assertEquals("你好世界", XbsTextDecoder.decode(bytes, 4L))
    }

    @Test
    fun `overlong encoding and bare continuation bytes are dropped`() {
        // 0xC0 0xAF 是 "/" 的过长编码，原生也判非法
        val bytes = byteArrayOf(0xC0.toByte(), 0xAF.toByte(), 'A'.code.toByte())
        assertArrayEquals(byteArrayOf('A'.code.toByte()), XbsTextDecoder.discardingInvalidUtf8(bytes))
    }

    @Test
    fun `truncated three byte sequence resyncs one byte at a time`() {
        // 0xE4 0xB8 是「中」的前两字节，后面直接跟 ASCII：原生逐字节跳，最后留下 A
        val bytes = byteArrayOf(0xE4.toByte(), 0xB8.toByte(), 'A'.code.toByte())
        assertArrayEquals(byteArrayOf('A'.code.toByte()), XbsTextDecoder.discardingInvalidUtf8(bytes))
    }

    @Test
    fun `valid multibyte sequences are kept byte for byte`() {
        val bytes = "中文abc🙂".toByteArray(Charsets.UTF_8)
        assertArrayEquals(bytes, XbsTextDecoder.discardingInvalidUtf8(bytes))
    }
}
