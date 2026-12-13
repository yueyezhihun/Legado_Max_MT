package io.legado.app.model.xbs.js

import com.google.gson.JsonObject
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsRequestInfoEvaluator
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsTopKeys

/**
 * 把动作段的 `requestInfo` 规则求值成一次具体请求（[XbsRequestSpec]）。
 *
 * ## 为什么它在 M1 就在关键路径上
 *
 * 实测 6 份真实源 **24/24 的 `requestInfo` 都是 `@js:` 规则串**，返回的是一个对象：
 *
 * ```js
 * @js:return {'url': config.host + '/search/?searchkey=' + encodeURIComponent(params.keyWord),
 *             'httpHeaders': config.httpHeaders};
 * ```
 *
 * 也就是说「搜索的第一步」就是 JS 求值 —— 没有这个实现，M1 连一个请求都发不出去。
 * 因此它属于 T5（JS 桥）而不是 T4（传输层）。
 *
 * ## 两级 `httpHeaders` 只有**一个口径**：`XbsSection.httpHeaders()`
 *
 * iOS 的判据是「动作段**有没有这个键**」（`XBSRequestBuilder.swift:44-50`）：有就整份采用、
 * 没有才回落源根；`XBSRequest.swift:8` 明说「整体覆盖、不合并」。
 * 这条规则（含"动作段声明空字典也算声明"这个边界）由 [XbsSection.httpHeaders] 实现，
 * 这里**只调用它，不自己判断层级** —— 全库若有两份「该用哪一层的头」的判定，
 * 表现就是「某个站 403」或「脚本看到的头 ≠ 传输层带的头」，只在特定源上复现。
 *
 * 同一份结果同时喂给 `config.httpHeaders` 与 [XbsRequestSpec.httpHeaders]，
 * 保证脚本看到的和真正发出去的永远是同一份数据。
 *
 * ## 不支持的情况
 *
 * - 规则没有 `@js:` 前缀：那是模板拼接的老路子（规则层的事），这里如实报错而不是猜；
 * - 求值返回 `Unsupported`（规则要浏览器环境）：M2 的 WebView 逃生通道还没接，如实报错。
 */
class XbsJsRequestInfoEvaluator(
    private val runtime: XbsJsRuntime = XbsRhinoJsRuntime(),
) : XbsRequestInfoEvaluator {

    override suspend fun buildRequestInfo(
        section: XbsSection,
        params: XbsJsParams,
    ): XbsRequestSpec {
        val rawRule = section.requestInfoRule()
            ?: throw IllegalStateException("动作 ${section.action} 没有配置 requestInfo")
        val body = stripJsPrefix(rawRule)
            ?: throw IllegalStateException("requestInfo 不是 @js 规则，模板拼接走规则层：$rawRule")

        // 单一口径：层级判定（动作段优先 / 键存在即整份采用 / 空字典也算声明）全在 section 实现里
        val headers = section.httpHeaders()
        val configJson = buildConfigJson(section, headers)
        val jsParams = XbsJsParams(
            configJson = configJson,
            paramsJson = params.paramsJson,
            result = params.result,
        )
        return when (val result = runtime.evalRule(FUNCTION_NAME, body, jsParams)) {
            is XbsJsResult.Unsupported ->
                throw IllegalStateException("requestInfo 需要逃生通道（M2）：${result.reason}")

            is XbsJsResult.Value -> toRequestSpec(result.value, headers)
        }
    }

    private fun toRequestSpec(
        value: Any?,
        defaultHeaders: Map<String, String>,
    ): XbsRequestSpec {
        // 允许规则只返回 URL 字符串（等价于 {"url": "..."}）
        if (value is String) {
            return XbsRequestSpec(url = value.requireUrl(), httpHeaders = defaultHeaders)
        }
        val map = value as? Map<*, *>
            ?: throw IllegalStateException("requestInfo 必须返回对象或 URL 字符串，实际返回: ${value?.javaClass?.name}")
        val url = (map[KEY_URL] as? String).requireUrl()
        // 规则自己给了 httpHeaders 就用它（iOS 同：脚本返回值优先，不合并）
        val headers = map[KEY_HTTP_HEADERS].toHeaders() ?: defaultHeaders
        val method = when {
            (map[KEY_METHOD] as? String).orEmpty().isNotBlank() -> map[KEY_METHOD].toString().uppercase()
            map[KEY_POST] == true -> "POST"
            else -> "GET"
        }
        return XbsRequestSpec(
            url = url,
            httpHeaders = headers,
            method = method,
            body = (map[KEY_BODY] as? String)?.takeIf { it.isNotBlank() },
            charset = (map[KEY_CHARSET] as? String)?.takeIf { it.isNotBlank() },
        )
    }

    private fun buildConfigJson(section: XbsSection, headers: Map<String, String>): String {
        // iOS `XBSRequestBuilder.swift:46-53`：config = **动作段**配置为底，
        // 动作段没写 host 才注入源根的 host，httpHeaders 用统一口径的结果覆盖。
        // 底用 rootConfig 是错的：脚本读 `config.pageSize` / 动作段自定义键时会拿到源根的值或 undefined。
        val config = JsonObject()
        section.actionConfig().entrySet().forEach { (key, value) -> config.add(key, value) }
        if (!config.has(XbsTopKeys.HOST)) {
            section.rootConfig().get(XbsTopKeys.HOST)?.let { config.add(XbsTopKeys.HOST, it) }
        }
        // 脚本里的 config.httpHeaders 必须与传输层带的那份完全一致
        val headerObject = JsonObject()
        headers.forEach { (key, value) -> headerObject.addProperty(key, value) }
        config.add(XbsTopKeys.HTTP_HEADERS, headerObject)
        return config.toString()
    }

    private fun String?.requireUrl(): String {
        val url = this?.trim().orEmpty()
        if (url.isEmpty()) throw IllegalStateException("requestInfo 求值结果没有 url")
        return url
    }

    private fun Any?.toHeaders(): Map<String, String>? {
        val map = this as? Map<*, *> ?: return null
        return map.entries
            .mapNotNull { (key, value) -> (key as? String)?.let { it to (value?.toString() ?: "") } }
            .toMap()
    }

    private companion object {
        const val FUNCTION_NAME = "requestInfo"
        const val JS_PREFIX = "@js:"
        const val KEY_URL = "url"
        const val KEY_HTTP_HEADERS = "httpHeaders"
        const val KEY_METHOD = "method"
        const val KEY_POST = "POST"
        const val KEY_BODY = "body"
        const val KEY_CHARSET = "charset"
    }
}

/** 去掉 `@js:` 前缀；不是 `@js:` 规则时返回 `null`。 */
internal fun stripJsPrefix(raw: String): String? {
    val trimmed = raw.trimStart()
    return if (trimmed.startsWith("@js:")) trimmed.removePrefix("@js:") else null
}
