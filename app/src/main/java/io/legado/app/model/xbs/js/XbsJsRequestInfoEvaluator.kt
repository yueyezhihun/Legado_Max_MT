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
 * ## `config` 是怎么造出来的
 *
 * 脚本读的是 `config.host` 与 `config.httpHeaders`。源是两级结构（源根 + 动作段），
 * 两级的 `httpHeaders` 要**合并且动作段优先** —— 这条规则已经由 [XbsSection.httpHeaders]
 * 实现了，所以这里以 `rootConfig()` 为底、把合并结果覆盖上去，
 * 保证「脚本里的 config.httpHeaders」与「传输层真正带的请求头」是同一份数据。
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

        val configJson = buildConfigJson(section)
        val jsParams = XbsJsParams(
            configJson = configJson,
            paramsJson = params.paramsJson,
            result = params.result,
        )
        return when (val result = runtime.evalRule(FUNCTION_NAME, body, jsParams)) {
            is XbsJsResult.Unsupported ->
                throw IllegalStateException("requestInfo 需要逃生通道（M2）：${result.reason}")

            is XbsJsResult.Value -> toRequestSpec(section, result.value)
        }
    }

    private fun toRequestSpec(section: XbsSection, value: Any?): XbsRequestSpec {
        // 允许规则只返回 URL 字符串（等价于 {"url": "..."}）
        if (value is String) {
            return XbsRequestSpec(url = value.requireUrl(), httpHeaders = section.httpHeaders())
        }
        val map = value as? Map<*, *>
            ?: throw IllegalStateException("requestInfo 必须返回对象或 URL 字符串，实际返回: ${value?.javaClass?.name}")
        val url = (map[KEY_URL] as? String).requireUrl()
        val headers = map[KEY_HTTP_HEADERS].toHeaders() ?: section.httpHeaders()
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

    private fun buildConfigJson(section: XbsSection): String {
        val config = JsonObject()
        // 源根放在最前：动作段若同名键，后面覆盖
        section.rootConfig().entrySet().forEach { (key, value) -> config.add(key, value) }
        val mergedHeaders = section.httpHeaders()
        if (mergedHeaders.isNotEmpty()) {
            val headers = JsonObject()
            mergedHeaders.forEach { (key, value) -> headers.addProperty(key, value) }
            config.add(XbsTopKeys.HTTP_HEADERS, headers)
        }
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
