package io.legado.app.model.xbs.net

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 地址补全的黄金用例（对位 `XBSRequest.swift:354-370` 的六条规则）。
 *
 * 真实依赖点只有一个：`nextPageUrl` 是相对路径时（95txt / wcshuba / cuoceng 的正文分页），
 * 必须拼成绝对地址；拼错不会崩，只会 404。
 */
class XbsUrlResolverTest {

    private val host = "https://www.95txt.com"

    @Test
    fun `absolute http url is returned untouched`() {
        assertEquals("http://a.com/b", XbsUrlResolver.fullUrl(host, "http://a.com/b"))
        assertEquals("HTTPS://A.com/b", XbsUrlResolver.fullUrl(host, "HTTPS://A.com/b"))
    }

    @Test
    fun `scheme relative url reuses host scheme`() {
        assertEquals("https://a.com/b", XbsUrlResolver.fullUrl(host, "://a.com/b"))
        assertEquals("http://a.com/b", XbsUrlResolver.fullUrl("http://www.95txt.com", "://a.com/b"))
    }

    @Test
    fun `protocol relative url derives scheme from host`() {
        assertEquals("https://cdn.a.com/x.js", XbsUrlResolver.fullUrl(host, "//cdn.a.com/x.js"))
        assertEquals("http://cdn.a.com/x.js", XbsUrlResolver.fullUrl("http://x.com", "//cdn.a.com/x.js"))
    }

    @Test
    fun `root relative url is appended to host`() {
        assertEquals("https://www.95txt.com/2/", XbsUrlResolver.fullUrl(host, "/2/"))
    }

    @Test
    fun `bare relative url gets a slash`() {
        assertEquals("https://www.95txt.com/2.html", XbsUrlResolver.fullUrl(host, "2.html"))
    }

    @Test
    fun `host trailing slash and whitespace are trimmed`() {
        // 源里 host 常写成带尾斜杠或多行空白的形式
        assertEquals("https://www.95txt.com/2/", XbsUrlResolver.fullUrl("  https://www.95txt.com/  ", " /2/ "))
    }

    @Test
    fun `only non http urls count as relative`() {
        assertEquals(false, XbsUrlResolver.isRelative("https://a.com/b"))
        assertEquals(true, XbsUrlResolver.isRelative("/2/"))
        assertEquals(false, XbsUrlResolver.isRelative(""))
    }
}
