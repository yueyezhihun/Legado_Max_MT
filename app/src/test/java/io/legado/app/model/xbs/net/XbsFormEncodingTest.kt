package io.legado.app.model.xbs.net

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 百分号编码与表单展开的黄金用例。
 *
 * 对位 iOS `XBSPercentEncoding` + `XBSFormEncoding`（`XBSRequest.swift:372-436`）。
 * 这两处错了不会崩，只会让 GBK 站点的中文搜索词变乱码、或缓存键每次都不同。
 */
class XbsFormEncodingTest {

    private val gb18030 = XbsTextDecoder.GB18030

    @Test
    fun `strict escape keeps only unreserved characters`() {
        assertEquals("a%20b%2F%E4%B8%AD", XbsFormEncoding.escapeStrict("a b/中", Charsets.UTF_8))
    }

    @Test
    fun `gb18030 escape sends chinese keywords as gbk bytes`() {
        // 中=D6D0 文=CEC4：GBK 站点的搜索接口只认这组字节
        assertEquals("%D6%D0%CE%C4", XbsFormEncoding.escapeStrict("中文", gb18030))
    }

    @Test
    fun `query escapes separators unless charset is strict`() {
        assertEquals(
            "k=a%26b%3Dc",
            XbsFormEncoding.query(listOf("k" to "a&b=c")),
        )
    }

    @Test
    fun `query never leaves plus or equals from values unescaped`() {
        // `+` 在 URLQueryAllowed 里，但 AFNetworking 会去掉它：否则服务端会当空格
        assertEquals("q=a+b", XbsFormEncoding.query(listOf("q" to "a b")).replace("%20", "+"))
        assertEquals("q=a%2Bb", XbsFormEncoding.query(listOf("q" to "a+b")))
    }

    @Test
    fun `flatten sorts keys and nests dictionaries and arrays`() {
        val params = linkedMapOf<String, Any?>(
            "b" to 1,
            "a" to linkedMapOf("y" to 2, "x" to 3),
            "c" to listOf("p", "q"),
            "d" to null,
        )
        assertEquals(
            listOf(
                "a[x]" to "3",
                "a[y]" to "2",
                "b" to "1",
                "c[]" to "p",
                "c[]" to "q",
                "d" to "",
            ),
            XbsFormEncoding.flatten(params),
        )
    }

    @Test
    fun `multi level query string is stable across map orderings`() {
        val first = linkedMapOf<String, Any?>("z" to "1", "a" to linkedMapOf("m" to "2", "b" to "3"))
        val second = linkedMapOf<String, Any?>("a" to linkedMapOf("b" to "3", "m" to "2"), "z" to "1")
        // 缓存键依赖这个顺序：原生也用同一份展开结果当 cacheKey 的素材
        assertEquals(
            XbsFormEncoding.query(XbsFormEncoding.flatten(first)),
            XbsFormEncoding.query(XbsFormEncoding.flatten(second)),
        )
    }
}
