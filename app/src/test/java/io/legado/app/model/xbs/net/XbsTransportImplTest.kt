package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsRequestChannel
import io.legado.app.model.xbs.contract.XbsRequestSpec
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 传输层的硬断言：**数请求次数**、看真实请求行，而不是「跑完没报错」。
 *
 * 用真 MockWebServer（`app/build.gradle` 已有 `testImplementation(libs.mockwebserver)`）：
 * 自建 socket 桩会把桩自己的 bug 混进结论里，这类断言就白做了。
 */
class XbsTransportImplTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: XbsTransportImpl

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val client = OkHttpClient()
        transport = XbsTransportImpl(
            hostEnv = NoopHostEnv,
            clients = object : XbsHttpClientProvider {
                override fun clientFor(channel: XbsRequestChannel, withCookies: Boolean) = client
            },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String): String = server.url(path).toString()

    @Test
    fun `get request is sent exactly once and keeps its query`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>ok</html>"))
        val raw = transport.execute(XbsRequestSpec(url = url("/search?q=abc")))
        assertEquals(200, raw.code)
        assertEquals("<html>ok</html>", String(raw.bytes, Charsets.UTF_8))
        assertEquals(1, server.requestCount)
        assertEquals("GET", server.takeRequest().method)
    }

    @Test
    fun `get body is appended to the query string`() = runTest {
        // 契约没有独立的 httpParams：GET 时 body 就是「已编码的 a=1&b=2」
        server.enqueue(MockResponse().setResponseCode(200))
        transport.execute(XbsRequestSpec(url = url("/s"), body = "q=%E4%B8%AD"))
        assertEquals("/s?q=%E4%B8%AD", server.takeRequest().path)
    }

    @Test
    fun `post sends body with form content type fallback`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        transport.execute(
            XbsRequestSpec(url = url("/post"), method = "POST", body = "a=1&b=2"),
        )
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("a=1&b=2", recorded.body.readUtf8())
        assertTrue(
            recorded.getHeader("Content-Type")?.contains("application/x-www-form-urlencoded") == true,
        )
    }

    @Test
    fun `final url follows redirect`() = runTest {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/final"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("done"))
        val raw = transport.execute(XbsRequestSpec(url = url("/start")))
        assertTrue(raw.url.endsWith("/final"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `hash sentinel makes zero requests`() = runTest {
        // 双保险的第一道：源里 nextPageUrl 是 "#" 时，绝不能把 host/# 变成一次真实请求
        var caught: Throwable? = null
        try {
            transport.execute(XbsRequestSpec(url = "#"))
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is XbsTransportException.HashSentinel)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `http error status becomes typed exception`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        var caught: Throwable? = null
        try {
            transport.execute(XbsRequestSpec(url = url("/boom")))
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is XbsTransportException.HttpStatus)
        assertEquals(500, (caught as XbsTransportException.HttpStatus).code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `headers from spec are sent verbatim`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        transport.execute(
            XbsRequestSpec(url = url("/h"), httpHeaders = mapOf("Referer" to "https://a.com/x")),
        )
        assertEquals("https://a.com/x", server.takeRequest().getHeader("Referer"))
    }

    /** 传输层不碰 HostEnv 的真实能力，只记日志。 */
    private object NoopHostEnv : XbsHostEnv {
        override fun cacheDir() = File(System.getProperty("java.io.tmpdir") ?: ".")

        override fun sandboxRoot() = cacheDir()

        override fun log(tag: String, message: String) = Unit

        override fun kvGet(sourceKey: String, key: String): String? = null

        override fun kvSet(sourceKey: String, key: String, value: String?) = Unit
    }
}
