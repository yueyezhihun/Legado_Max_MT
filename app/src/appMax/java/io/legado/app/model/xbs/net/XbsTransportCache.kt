package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsResponseFormat
import java.security.MessageDigest

/**
 * 进程内响应缓存（M4-3）。
 *
 * ## 为什么要有它
 *
 * 香色的内核在 iOS 侧本来就有一层响应缓存（四档 `cachePolicy`），Android 侧此前没有，
 * 同一个源在一次「搜索 → 详情 → 目录 → 正文」里会把同一个 URL 重复抓好几遍。
 *
 * ## 策略
 *
 * - key = `方法 + 有效URL（GET 已拼上查询串）+ 请求体 MD5`，**不同 body 不撞 key**；
 * - 只缓存「GET / 无体 POST」且 `responseFormatType` 是文本类（`html` / `json` / 文本 /
 *   缺省 / `xml`）的 2xx 响应；`data` / `base64str` / `filePath` 是二进制产物，不缓存；
 * - LRU：默认 32 条、单条 ≤ 2MB、总字节 ≤ 16MB，超限淘汰最久未用的；
 * - TTL：**只有源里显式配了 `cacheTime > 0` 才缓存**，TTL 就用它自己的值（一周封顶）。
 *   未配置或 `<= 0` 一律不缓存 —— 与原生一致（原生 `cacheTime=0` 就是不缓存）。
 *   这里刻意不套「默认 5 分钟」：语料里没有一个源配 `cacheTime`，默认开着等于给所有源
 *   引入一个未经验证的行为变更，而正文/目录的「重新加载」「防盗页重试」路径会读到过期内容；
 * - [invalidate] 供源刷新时按前缀失效（URL 或 key 前缀都行）；
 * - [enabled] 可整体关闭（正文、调试这类不该吃缓存的场景）。
 *
 * 线程安全：全部方法在 [lock] 上同步，因为传输层跑在 `Dispatchers.IO` 上，
 * 多个动作段可能并发打同一份缓存。
 */
class XbsTransportCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxEntryBytes: Int = DEFAULT_MAX_ENTRY_BYTES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    private class Entry(
        val url: String,
        val code: Int,
        val headers: Map<String, String>,
        val bytes: ByteArray,
        val expiresAt: Long,
    )

    /** `accessOrder = true`：迭代顺序即「最久未用 → 最近用」，淘汰从头部取。 */
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    private val lock = Any()

    private var totalBytes = 0L

    /** 关闭后 [keyOf] 一律返回 `null`，[get] 也直接不命中。 */
    @Volatile
    var enabled: Boolean = true

    /** 命中次数（观测用；要进运行报告需要改契约，见 task-28 说明）。 */
    var hits: Long = 0L
        private set

    var misses: Long = 0L
        private set

    var evictions: Long = 0L
        private set

    /**
     * 这次请求能不能进缓存？能则返回它的 key。
     *
     * key 形如 `scope|cookies|GET https://… ?q=1 <body-md5>`：
     * - `scope` 是书源标识（`null` 时表示该传输层实例只服务一个源，由构造方保证）；
     *   没有它，两个源打同一个 URL 会互相读到对方的响应；
     * - `cookies` 段区分 `forbidCookie`（原生也把 `forbid-cookie` 拼进缓存键，
     *   `XBSTransport.swift:531-532`）：带 Cookie 的响应不能被无 Cookie 的请求命中。
     *
     * `null` 表示不该缓存（关闭 / 有体 POST / 二进制格式 / 空 URL / `#` 哨兵地址）。
     */
    fun keyOf(spec: XbsRequestSpec, scope: String? = null): String? {
        if (!enabled) return null
        val method = spec.method.trim().uppercase().ifEmpty { "GET" }
        val sendsBody = method != "GET" && method != "HEAD"
        // 有体的 POST 不缓存：请求体是「当前页参数」，命中率极低且最容易串数据
        if (sendsBody && !spec.body.isNullOrBlank()) return null
        if (!isTextFormat(spec.responseFormat)) return null
        val url = spec.url.trim()
        if (url.isEmpty() || url.startsWith("#")) return null
        val effectiveUrl = if (sendsBody) url else appendQuery(url, spec.body)
        val cookieTag = if (spec.forbidCookie) "no-cookie" else "cookie"
        return scope.orEmpty() + "|" + cookieTag + "|" + method + " " + effectiveUrl +
            " " + digestOf(spec.body.orEmpty())
    }

    /**
     * 取缓存。
     *
     * @param allowExpired `cachePolicy` 为「有就用、过期也用」时传 `true`（原生 `staleIfPresent` / `cacheOnly`）。
     */
    fun get(key: String, allowExpired: Boolean = false): XbsRawResponse? = synchronized(lock) {
        if (!enabled) return@synchronized null
        val entry = entries[key]
        if (entry == null) {
            misses++
            return@synchronized null
        }
        if (!allowExpired && clock() >= entry.expiresAt) {
            entries.remove(key)
            totalBytes -= entry.bytes.size
            misses++
            return@synchronized null
        }
        hits++
        // 故意返回字节副本：调用方（响应处理器）不该改到缓存里的那份
        XbsRawResponse(
            url = entry.url,
            code = entry.code,
            headers = entry.headers,
            bytes = entry.bytes.copyOf(),
        )
    }

    /**
     * 存一次 2xx 响应。单条超过 [maxEntryBytes] 不存（塞进去只会把整池挤爆）。
     *
     * @return 是否真的存进去了（供单测与日志用）。
     */
    fun put(spec: XbsRequestSpec, key: String, response: XbsRawResponse): Boolean =
        synchronized(lock) {
            if (!enabled) return@synchronized false
            val bytes = response.bytes
            if (bytes.size > maxEntryBytes) return@synchronized false
            val ttl = ttlMillisFor(spec)
            if (ttl <= 0L) return@synchronized false
            entries.remove(key)?.let { totalBytes -= it.bytes.size }
            entries[key] = Entry(
                url = response.url,
                code = response.code,
                headers = response.headers,
                bytes = bytes.copyOf(),
                expiresAt = clock() + ttl,
            )
            totalBytes += bytes.size
            trim()
            true
        }

    /**
     * 按前缀失效。前缀可以打在 URL 上（源刷新时 `invalidate("https://www.95txt.com")`），
     * 也可以打在 key 上（`invalidate("GET ")`）。
     *
     * @return 清掉的条数。
     */
    fun invalidate(prefix: String): Int = synchronized(lock) {
        if (prefix.isEmpty()) return@synchronized clear()
        var removed = 0
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.startsWith(prefix) || entry.value.url.startsWith(prefix)) {
                totalBytes -= entry.value.bytes.size
                iterator.remove()
                removed++
            }
        }
        removed
    }

    /** 清空。返回清掉的条数；不重置命中/淘汰计数（那是累计指标）。 */
    fun clear(): Int = synchronized(lock) {
        val removed = entries.size
        entries.clear()
        totalBytes = 0L
        removed
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun totalBytes(): Long = synchronized(lock) { totalBytes }

    private fun trim() {
        val iterator = entries.entries.iterator()
        while ((entries.size > maxEntries || totalBytes > maxTotalBytes) && iterator.hasNext()) {
            val eldest = iterator.next()
            totalBytes -= eldest.value.bytes.size
            iterator.remove()
            evictions++
        }
    }

    /** 源里显式给了 `cacheTime`（秒且 > 0）才缓存；未配置按原生语义**不缓存**（返回 0）。 */
    private fun ttlMillisFor(spec: XbsRequestSpec): Long {
        val explicitSeconds = spec.cacheTimeSeconds
        if (explicitSeconds <= 0L) return 0L
        return explicitSeconds.coerceAtMost(MAX_EXPLICIT_TTL_SECONDS) * 1000L
    }

    private fun isTextFormat(format: XbsResponseFormat): Boolean = when (format) {
        XbsResponseFormat.Html,
        XbsResponseFormat.Json,
        XbsResponseFormat.Xml,
        XbsResponseFormat.Text,
        XbsResponseFormat.Unknown -> true

        XbsResponseFormat.Data,
        XbsResponseFormat.Base64String,
        XbsResponseFormat.FilePath -> false
    }

    private fun appendQuery(url: String, body: String?): String {
        if (body.isNullOrEmpty()) return url
        val separator = if (url.contains("?")) "&" else "?"
        return url + separator + body
    }

    private fun digestOf(text: String): String {
        if (text.isEmpty()) return EMPTY_DIGEST
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX[value shr 4])
            builder.append(HEX[value and 0x0F])
        }
        return builder.toString()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 32
        const val DEFAULT_MAX_ENTRY_BYTES: Int = 2 * 1024 * 1024
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 16L * 1024 * 1024

        /** 源里 `cacheTime` 大到离谱时别真按它存（一周封顶）。 */
        const val MAX_EXPLICIT_TTL_SECONDS: Long = 7L * 24 * 60 * 60

        private const val EMPTY_DIGEST = "-"

        private val HEX = "0123456789abcdef".toCharArray()
    }
}
