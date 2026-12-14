package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsCachePolicy
import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestChannel
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsResponseFormat
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 响应缓存的黄金用例（task-28）。
 *
 * 两类断言：
 * 1. 缓存自身的语义（未配 cacheTime 不缓存 / 命中 / 过期 / LRU 淘汰 / 关闭 / key 不撞 / 前缀失效）
 *    —— 直接调 [XbsTransportCache]，假时钟控制 TTL，不依赖真实时间；
 * 2. 接进传输层之后**真的少发了一次请求** —— MockWebServer 数 `requestCount`，
 *    这是「缓存有没有用」唯一不会骗人的证据。
 *
 * 注意：缓存**默认关闭**（原生语义：`cacheTime` 未配置就不缓存），所以凡是断言命中的用例
 * 都必须显式给 `cacheTimeSeconds > 0`。
 */
class XbsTransportCacheTest {

    private var now = 1_000L

    private fun cache(
        maxEntries: Int = XbsTransportCache.DEFAULT_MAX_ENTRIES,
        maxEntryBytes: Int = XbsTransportCache.DEFAULT_MAX_ENTRY_BYTES,
        maxTotalBytes: Long = XbsTransportCache.DEFAULT_MAX_TOTAL_BYTES,
    ) = XbsTransportCache(
        maxEntries = maxEntries,
        maxEntryBytes = maxEntryBytes,
        maxTotalBytes = maxTotalBytes,
        clock = { now },
    )

    private fun spec(
        url: String = "https://www.95txt.com/search?q=1",
        method: String = "GET",
        body: String? = null,
        format: XbsResponseFormat = XbsResponseFormat.Html,
        cachePolicy: XbsCachePolicy = XbsCachePolicy.Default,
        cacheTimeSeconds: Long = 0,
    ) = XbsRequestSpec(
        url = url,
        method = method,
        body = body,
        responseFormat = format,
        cachePolicy = cachePolicy,
        cacheTimeSeconds = cacheTimeSeconds,
    )

    /** 可缓存的请求（显式 cacheTime，符合原生语义）。 */
    private fun cacheableSpec(
        url: String = "https://www.95txt.com/search?q=1",
        cacheTimeSeconds: Long = 60,
        cachePolicy: XbsCachePolicy = XbsCachePolicy.Default,
    ) = spec(url = url, cacheTimeSeconds = cacheTimeSeconds, cachePolicy = cachePolicy)

    private fun response(
        content: String = "<html>1</html>",
        url: String = "https://www.95txt.com/search?q=1",
        code: Int = 200,
    ) = XbsRawResponse(url = url, code = code, headers = emptyMap(), bytes = content.toByteArray())

    // ---------- 缓存自身语义 ----------

    @Test
    fun `cacheTime must be positive or nothing is stored`() {
        val cache = cache()
        val plain = spec()
        val key = cache.keyOf(plain)!!
        // 未配 cacheTime：key 还在（供 OfflineOnly 判缓存未命中），但不会真的存
        assertFalse(cache.put(plain, key, response()))
        assertEquals(0, cache.size())

        val withTtl = cacheableSpec()
        assertTrue(cache.put(withTtl, cache.keyOf(withTtl)!!, response()))
        assertEquals(1, cache.size())
    }

    @Test
    fun `put then get returns the cached bytes`() {
        val cache = cache()
        val request = cacheableSpec()
        val key = cache.keyOf(request)!!
        assertTrue(cache.put(request, key, response()))
        val hit = cache.get(key)
        assertEquals("<html>1</html>", String(hit!!.bytes, Charsets.UTF_8))
        assertEquals(1L, cache.hits)
        assertEquals(0L, cache.misses)
    }

    @Test
    fun `entry expires after the configured ttl`() {
        val cache = cache()
        val request = cacheableSpec(cacheTimeSeconds = 5)
        val key = cache.keyOf(request)!!
        cache.put(request, key, response())
        now += 4_999L
        assertTrue(cache.get(key) != null)
        now += 2L
        assertNull(cache.get(key))
        // 过期条目在读取时就被摘掉了
        assertEquals(0, cache.size())
    }

    @Test
    fun `allowExpired returns stale entry for offline policies`() {
        val cache = cache()
        val request = cacheableSpec(cacheTimeSeconds = 1)
        val key = cache.keyOf(request)!!
        cache.put(request, key, response())
        now += 60_000L
        assertNull(cache.get(key))
        cache.put(request, key, response("stale"))
        now += 60_000L
        assertEquals("stale", String(cache.get(key, allowExpired = true)!!.bytes))
    }

    @Test
    fun `lru evicts the least recently used entry beyond max entries`() {
        val cache = cache(maxEntries = 2)
        val a = cacheableSpec(url = "https://x.com/a")
        val b = cacheableSpec(url = "https://x.com/b")
        val c = cacheableSpec(url = "https://x.com/c")
        val ka = cache.keyOf(a)!!
        val kb = cache.keyOf(b)!!
        val kc = cache.keyOf(c)!!
        cache.put(a, ka, response("a"))
        cache.put(b, kb, response("b"))
        // 访问 a，让 b 变成最久未用
        assertTrue(cache.get(ka) != null)
        cache.put(c, kc, response("c"))
        assertEquals(2, cache.size())
        assertNull(cache.get(kb))
        assertTrue(cache.get(ka) != null)
        assertTrue(cache.evictions >= 1L)
    }

    @Test
    fun `response larger than the per entry cap is not stored`() {
        val cache = cache(maxEntryBytes = 4)
        val request = cacheableSpec()
        val key = cache.keyOf(request)!!
        assertFalse(cache.put(request, key, response("0123456789")))
        assertNull(cache.get(key))
        assertEquals(0, cache.size())
    }

    @Test
    fun `total byte cap evicts the oldest entry`() {
        val cache = cache(maxTotalBytes = 10L)
        val a = cacheableSpec(url = "https://x.com/a")
        val b = cacheableSpec(url = "https://x.com/b")
        val ka = cache.keyOf(a)!!
        val kb = cache.keyOf(b)!!
        cache.put(a, ka, response("123456"))
        cache.put(b, kb, response("123456"))
        assertEquals(1, cache.size())
        assertEquals(6L, cache.totalBytes())
        assertTrue(cache.evictions >= 1L)
    }

    @Test
    fun `disabled cache neither stores nor returns`() {
        val cache = cache()
        val request = cacheableSpec()
        val key = cache.keyOf(request)!!
        cache.put(request, key, response())
        cache.enabled = false
        assertNull(cache.keyOf(request))
        assertNull(cache.get(key))
        cache.enabled = true
        assertTrue(cache.get(key) != null)
    }

    @Test
    fun `different request bodies never share a key`() {
        val cache = cache()
        val first = spec(body = "q=a", cacheTimeSeconds = 60)
        val second = spec(body = "q=b", cacheTimeSeconds = 60)
        val keyFirst = cache.keyOf(first)!!
        val keySecond = cache.keyOf(second)!!
        assertNotEquals(keyFirst, keySecond)
        cache.put(first, keyFirst, response("first"))
        cache.put(second, keySecond, response("second"))
        assertEquals("first", String(cache.get(keyFirst)!!.bytes))
        assertEquals("second", String(cache.get(keySecond)!!.bytes))
    }

    @Test
    fun `post with body and binary formats are not cacheable`() {
        val cache = cache()
        assertNull(cache.keyOf(spec(method = "POST", body = "a=1", cacheTimeSeconds = 60)))
        assertNull(cache.keyOf(spec(format = XbsResponseFormat.Data, cacheTimeSeconds = 60)))
        assertNull(cache.keyOf(spec(format = XbsResponseFormat.Base64String, cacheTimeSeconds = 60)))
        assertNull(cache.keyOf(spec(format = XbsResponseFormat.FilePath, cacheTimeSeconds = 60)))
        assertNull(cache.keyOf(spec(url = "#", cacheTimeSeconds = 60)))
        // 无体 POST 与 GET 都是可缓存的
        assertTrue(cache.keyOf(spec(method = "POST", cacheTimeSeconds = 60)) != null)
        assertTrue(cache.keyOf(cacheableSpec()) != null)
    }

    @Test
    fun `forbid cookie and scope are part of the key`() {
        val cache = cache()
        val base = cacheableSpec()
        val withoutCookie = XbsRequestSpec(url = base.url, forbidCookie = true, cacheTimeSeconds = 60)
        assertNotEquals(cache.keyOf(base), cache.keyOf(withoutCookie))
        // 不同书源打同一个 URL 不能共用一份响应
        assertNotEquals(cache.keyOf(base, scope = "source-a"), cache.keyOf(base, scope = "source-b"))
    }

    @Test
    fun `invalidate drops entries by url prefix`() {
        val cache = cache()
        val a = cacheableSpec(url = "https://www.95txt.com/a")
        val b = cacheableSpec(url = "https://www.95txt.com/b")
        val other = cacheableSpec(url = "https://other.com/a")
        listOf(a, b, other).forEach { cache.put(it, cache.keyOf(it)!!, response(url = it.url)) }
        assertEquals(3, cache.size())
        assertEquals(2, cache.invalidate("https://www.95txt.com"))
        assertEquals(1, cache.size())
        assertEquals(1, cache.clear())
        assertEquals(0, cache.size())
        assertEquals(0L, cache.totalBytes())
    }

    // ---------- 接进传输层：真的少发一次请求 ----------

    private lateinit var server: MockWebServer

    @Before
    fun setUpServer() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDownServer() {
        server.shutdown()
    }

    private fun transport(cache: XbsTransportCache): XbsTransportImpl {
        val client = OkHttpClient()
        return XbsTransportImpl(
            hostEnv = NoopHostEnv,
            clients = object : XbsHttpClientProvider {
                override fun clientFor(channel: XbsRequestChannel, withCookies: Boolean) = client
            },
            cache = cache,
        )
    }

    @Test
    fun `second identical request is served from cache with exactly one network request`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>正文</html>"))
        val transport = transport(cache())
        val request = cacheableSpec(url = server.url("/search?q=1").toString())

        val first = transport.execute(request)
        val second = transport.execute(request)

        assertEquals("<html>正文</html>", String(first.bytes, Charsets.UTF_8))
        assertEquals("<html>正文</html>", String(second.bytes, Charsets.UTF_8))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `without cacheTime every request hits the network`() = runTest {
        // 默认关闭：语料里没有任何源配 cacheTime，不能凭空给所有源引入缓存行为
        server.enqueue(MockResponse().setResponseCode(200).setBody("v1"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("v2"))
        val transport = transport(cache())
        val url = server.url("/nocache").toString()

        assertEquals("v1", String(transport.execute(spec(url = url)).bytes))
        assertEquals("v2", String(transport.execute(spec(url = url)).bytes))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `refresh policy bypasses the read but still stores`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("v1"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("v2"))
        val transport = transport(cache())
        val url = server.url("/refresh").toString()

        assertEquals("v1", String(transport.execute(cacheableSpec(url = url)).bytes))
        val refreshed = transport.execute(
            cacheableSpec(url = url, cachePolicy = XbsCachePolicy.Refresh),
        )
        assertEquals("v2", String(refreshed.bytes))
        assertEquals(2, server.requestCount)

        // Refresh 写回去之后，普通请求又该命中了
        assertEquals("v2", String(transport.execute(cacheableSpec(url = url)).bytes))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `offline only policy without a cached entry sends no request`() = runTest {
        val transport = transport(cache())
        var caught: Throwable? = null
        try {
            transport.execute(
                cacheableSpec(
                    url = server.url("/offline").toString(),
                    cachePolicy = XbsCachePolicy.OfflineOnly,
                ),
            )
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is XbsTransportException.CacheMiss)
        assertEquals(0, server.requestCount)
    }

    private object NoopHostEnv : XbsHostEnv {
        override fun cacheDir() = File(System.getProperty("java.io.tmpdir") ?: ".")

        override fun sandboxRoot() = cacheDir()

        override fun log(tag: String, message: String) = Unit

        override fun kvGet(sourceKey: String, key: String): String? = null

        override fun kvSet(sourceKey: String, key: String, value: String?) = Unit
    }
}
