package io.legado.app.model.xbs.net

/**
 * 地址补全（对位 iOS `XBSURLResolver.fullURL`，`Core/XBSKernel/Request/XBSRequest.swift:354-370`）。
 *
 * 只在两处用得上：`nextPageUrl` 是相对路径时的解析，以及源里 `host` 与 `url` 拼接的兜底。
 * 请求 URL 本身由 [io.legado.app.model.xbs.contract.XbsRequestInfoEvaluator] 算好，
 * 这里**不是**给 T4 拼地址用的。
 *
 * 六条规则，顺序不能换：
 * 1. 去掉 `host` 末尾的 `/`，两侧都 trim；
 * 2. `url` 以 `http` 开头（不分大小写）→ 原样返回；
 * 3. `url` 以 `://` 开头 → 取 `host` 的协议（取不到用 `http`）拼上；
 * 4. `url` 以 `//` 开头 → 跟 `host` 的协议走；
 * 5. `url` 以 `/` 开头 → `host + url`；
 * 6. 其余 → `host + "/" + url`。
 */
object XbsUrlResolver {

    fun fullUrl(host: String, url: String): String {
        var normalizedHost = host.trim()
        val trimmedUrl = url.trim()
        if (normalizedHost.endsWith("/")) {
            normalizedHost = normalizedHost.dropLast(1)
        }
        if (trimmedUrl.lowercase().startsWith("http")) return trimmedUrl
        if (trimmedUrl.startsWith("://")) {
            val scheme = normalizedHost.indexOf("://").let { index ->
                if (index >= 0) normalizedHost.substring(0, index) else "http"
            }
            return scheme + trimmedUrl
        }
        if (trimmedUrl.startsWith("//")) {
            val scheme = if (normalizedHost.lowercase().startsWith("https")) "https:" else "http:"
            return scheme + trimmedUrl
        }
        return if (trimmedUrl.startsWith("/")) {
            normalizedHost + trimmedUrl
        } else {
            normalizedHost + "/" + trimmedUrl
        }
    }

    /** `nextPageUrl` 为空或 `#` 开头时没有下一页（哨兵判断见 [XbsPaginationImpl]）。 */
    fun isRelative(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.isNotEmpty() && !trimmed.lowercase().startsWith("http")
    }
}
