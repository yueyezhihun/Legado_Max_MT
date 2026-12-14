package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsCachePolicy
import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.nio.charset.Charset

/**
 * 传输层实现（对位 iOS `XBSTransport.descriptor(for:)` + `fetch`，`Network/XBSTransport.swift:986-1016`）。
 *
 * 只负责「把 spec 变成一次 HTTP、拿回字节」，**不解码、不解析、不翻页**：
 * 解码与 `responseFormatType` 归 [XbsResponseProcessor]，翻页归 [XbsPaginationImpl]。
 *
 * 已实现：`#` 哨兵防御性短路、`requestDelay`（钳 60s）、`tryCount` 重试、GET 拼参、
 * POST 请求体与 Content-Type 兜底、重定向后的最终 URL、响应头与状态码，
 * 以及进程内响应缓存（[XbsTransportCache]；命中时**不发请求、也不走 delay**）。
 *
 * 缓存的四档 `cachePolicy` 按原生语义接好了：`Refresh` 跳过读但仍写、`OfflineFirst` 过期也用、
 * `OfflineOnly` 只读（未命中抛 [XbsTransportException.CacheMiss]）、`Default` 过期即重新请求。
 * **默认不缓存**：只有源自己配了 `cacheTime > 0` 才读写缓存（原生同样是这个语义）。
 */
class XbsTransportImpl(
    private val hostEnv: XbsHostEnv,
    private val clients: XbsHttpClientProvider,
    private val cache: XbsTransportCache = XbsTransportCache(),
    /**
     * 缓存的归属标识（书源 key）。`null` 表示本实例只服务一个源 —— 装配层若复用同一个
     * 传输层实例服务多个源，**必须**把源标识传进来，否则两个源打同一个 URL 会互相命中共用。
     */
    private val cacheScope: String? = null,
) : XbsTransport {

    override suspend fun execute(spec: XbsRequestSpec): XbsRawResponse = withContext(Dispatchers.IO) {
        val url = spec.url.trim()
        // 双保险的第一道：# 哨兵在「请求构造的上游」就已经判掉，原生根本不会发这次请求
        // （XBSRequestBuilder.swift:62-65）。放到这里是为了不让 host/# 变成一次真实垃圾请求。
        if (url.isEmpty()) throw XbsTransportException.MissingUrl()
        if (url.startsWith("#")) {
            hostEnv.log(TAG, "hash sentinel, skip request: $url")
            throw XbsTransportException.HashSentinel(url)
        }

        val cacheKey = cache.keyOf(spec, cacheScope)
        if (cacheKey != null) {
            // 只有源里显式配了 cacheTime（> 0）才读写缓存：未配置时按原生语义完全不缓存，
            // 否则正文/目录的「重新加载」「防盗页重试」会读到过期内容。
            val cacheable = spec.cacheTimeSeconds > 0L
            val allowExpired = spec.cachePolicy == XbsCachePolicy.OfflineFirst ||
                spec.cachePolicy == XbsCachePolicy.OfflineOnly
            if (cacheable && spec.cachePolicy != XbsCachePolicy.Refresh) {
                val hit = cache.get(cacheKey, allowExpired)
                if (hit != null) {
                    hostEnv.log(TAG, "cache hit ${hit.bytes.size}B ${hit.url}")
                    return@withContext hit
                }
            }
            // 只读策略：缓存里没有就报错（原生 cachePolicy==cacheOnly 也是直接抛缓存未命中）
            if (spec.cachePolicy == XbsCachePolicy.OfflineOnly) {
                throw XbsTransportException.CacheMiss()
            }
        }

        if (spec.requestDelayMs > 0) {
            // 源里给的 delay 不可信：超大值在时间换算上会溢出，最多等一分钟
            delay(spec.requestDelayMs.coerceAtMost(MAX_DELAY_MS))
        }
        val raw = fetchWithRetry(spec, url)
        if (cacheKey != null && spec.cacheTimeSeconds > 0L && raw.code in 200..299) {
            cache.put(spec, cacheKey, raw)
        }
        raw
    }

    private fun fetchWithRetry(spec: XbsRequestSpec, url: String): XbsRawResponse {
        val attempts = spec.tryCount.coerceIn(1, MAX_TRY_COUNT)
        var lastError: IOException? = null
        for (attempt in 1..attempts) {
            try {
                return fetchOnce(spec, url)
            } catch (e: IOException) {
                lastError = e
                hostEnv.log(TAG, "attempt $attempt/$attempts failed: ${e.message}")
            }
        }
        throw XbsTransportException.Network(lastError ?: IOException("unknown"))
    }

    private fun fetchOnce(spec: XbsRequestSpec, url: String): XbsRawResponse {
        val method = spec.method.trim().uppercase().ifEmpty { "GET" }
        val sendsBody = method != "GET" && method != "HEAD"
        val targetUrl = if (sendsBody) url else appendQuery(url, spec.body)
        val charset = XbsTextDecoder.charsetByName(spec.charset) ?: Charsets.UTF_8
        val bodyBytes = if (sendsBody) (spec.body ?: "").toByteArray(charset) else null

        val builder = Request.Builder().url(targetUrl)
        spec.httpHeaders.forEach { (name, value) -> builder.addHeader(name, value) }
        val requestBody = bodyBytes?.toRequestBody(mediaTypeOf(spec, charset))
        builder.method(method, requestBody)

        val client = clients.clientFor(spec.channel, withCookies = !spec.forbidCookie)
        val response = client.newCall(builder.build()).execute()
        response.use { result ->
            val bytes = result.body.bytes()
            val headers = LinkedHashMap<String, String>(result.headers.size)
            for (index in 0 until result.headers.size) {
                headers[result.headers.name(index)] = result.headers.value(index)
            }
            if (result.code !in 200..299) {
                throw XbsTransportException.HttpStatus(result.code)
            }
            val raw = XbsRawResponse(
                url = result.request.url.toString(),
                code = result.code,
                headers = headers,
                bytes = bytes,
            )
            hostEnv.log(TAG, "${result.code} ${bytes.size}B ${raw.url}")
            return raw
        }
    }

    /**
     * GET 的 `httpParams` 拼进查询串（已有 `?` 就接 `&`）。
     *
     * 契约里没有独立的 `httpParams` 字段：[XbsRequestSpec.body] 是「已按请求编码编好的
     * `a=1&b=2`」，GET 时由这里拼到 URL 上，POST 时原样当请求体 —— 与原生
     * `XBSTransport.swift:1008-1015` 的行为一致。
     */
    private fun appendQuery(url: String, body: String?): String {
        if (body.isNullOrEmpty()) return url
        val separator = if (url.contains("?")) "&" else "?"
        return url + separator + body
    }

    /** 没显式 Content-Type 时补 `application/x-www-form-urlencoded`（原生同样兜底）。 */
    private fun mediaTypeOf(spec: XbsRequestSpec, charset: Charset) = run {
        val declared = spec.httpHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.let { runCatching { it.toMediaType() }.getOrNull() }
        declared ?: "application/x-www-form-urlencoded; charset=${charset.name()}".toMediaType()
    }

    companion object {
        private const val TAG = "AppTag.XbsTransport"

        /** 原生把 `requestDelay` 也钳到一分钟（`XBSTransport.swift:332` 注释）。 */
        const val MAX_DELAY_MS: Long = 60_000

        /** `tryCount` 含首次，规格上限 5（`XBSRequest.swift:233`）。 */
        const val MAX_TRY_COUNT: Int = 5
    }
}
