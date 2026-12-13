package io.legado.app.model.xbs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * XBS 容器的黄金测试向量。
 *
 * 向量由 xbs-booksource-workflow/tools/scripts/decode_xbs.py 生成，该实现与官方
 * xbsrebuild / yang3yen-xxtea-go 的 XXTEA 语义一致，因此只要这些向量能解出来，
 * 就说明本实现与香色官方 .xbs 文件互通。
 */
class XbsCodecTest {

    @Test
    fun `解码纯 ASCII 向量`() {
        val plain = "{\"alias\":\"t\",\"name\":\"hello\"}"
        val xbs = hex("29cf8241b789597e56f241850fbd4b0b4a7e8d81881be5745c887f38a27c3170")
        assertEquals(plain, XbsCodec.decodeToString(xbs))
        assertArrayEquals(xbs, XbsCodec.encodeFromString(plain))
    }

    @Test
    fun `解码最小向量`() {
        val xbs = hex("8d10136095c1c5ab")
        assertEquals("{}", XbsCodec.decodeToString(xbs))
        assertArrayEquals(xbs, XbsCodec.encodeFromString("{}"))
    }

    @Test
    fun `解码多分组 UTF8 向量`() {
        val plain = "{\"alias\": \"测试源\", \"searchBook\": {\"url\": \"https://a.com/s?q=%s\", " +
                "\"listRule\": \".item\"}}"
        val xbs = hex(
            "ee3cffe7ce83ed89aa8746cca673715a672583f56e45f28d005d29c80e43ab8f" +
                    "d71ac1af22c3fec7ad92d8b9861bf7468f2b1752d9a691c07bc3d8f15297b983" +
                    "d6b7d05b126c7ffe0a396596af79298fa326c7b6b38fb1f2ce9402fedba44abd"
        )
        assertEquals(plain, XbsCodec.decodeToString(xbs))
        assertArrayEquals(xbs, XbsCodec.encodeFromString(plain))
    }

    @Test
    fun `明文长度刚好对齐时不补零也能往返`() {
        val plain = "{" + "x".repeat(101) + "}"
        assertEquals(103, plain.toByteArray(StandardCharsets.UTF_8).size)
        val encoded = XbsCodec.encodeFromString(plain)
        assertEquals(108, encoded.size) // 103 + 补齐 1 字节 + 长度 4 字节
        assertEquals(plain, XbsCodec.decodeToString(encoded))
    }

    @Test
    fun `非法容器必须抛异常而不是返回半截数据`() {
        assertThrows(XbsFormatException::class.java) { XbsCodec.decode(ByteArray(4)) }
        assertThrows(XbsFormatException::class.java) { XbsCodec.decode(ByteArray(10)) }
        // 长度合法但内容被篡改，尾部长度字段校验必然失败
        val broken = hex("29cf8241b789597e56f241850fbd4b0b4a7e8d81881be5745c887f38a27c3171")
        assertThrows(XbsFormatException::class.java) { XbsCodec.decode(broken) }
    }

    @Test
    fun `识别 xbs 时不把普通文本误判成容器`() {
        val json = """{"alias":"t","name":"hello"}""".toByteArray(StandardCharsets.UTF_8)
        assertTrue(XbsCodec.looksLikeXbs(XbsCodec.encode(json)))
        // 同样是 32 字节的明文，不能被当成容器
        assertFalse(XbsCodec.looksLikeXbs(json))
        assertFalse(XbsCodec.looksLikeXbs(ByteArray(0)))
        assertFalse(XbsCodec.looksLikeXbs(ByteArray(7)))
    }

    private fun hex(text: String): ByteArray {
        require(text.length % 2 == 0)
        return ByteArray(text.length / 2) {
            text.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }
}
