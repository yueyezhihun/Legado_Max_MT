package io.legado.app.model.xbs.parse

import com.google.gson.JsonElement
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.legado.app.model.xbs.rule.XbsSlashJsonPath

/**
 * 选择器执行器的默认装配：HTML（jsoup + JAXP）、JSON（Gson）、双轨 JSONPath。
 *
 * ## 与规则层的边界
 *
 * 规则串的前缀分派（`@path:` / `@replace:` / `@js:`、`||` 与 `|` 的切分）**不在这里**，
 * 那是规则层（`model/xbs/rule`）的活。本类只回答三个问题：
 * 1. 这段 HTML 的文档对象是什么；
 * 2. 这段 JSON 的文档对象是什么；
 * 3. 一条路径在 JSON 上取到什么值。
 *
 * 这样切的好处：`@js:` 的运行时（T5）没就绪时，DOM/XPath/JSONPath 全部可以先测。
 *
 * ## 双轨的判定只在这里做一次
 *
 * `$` 开头走 Jayway（0-based 标准 JSONPath），其余走香色的斜杠轨（1-based、
 * 负数倒序、`0`/越界回落首元素）。两轨的**下标基准不同**，若在别处再判一次，
 * 迟早出现「一条规则两处理解不一致」的静默错位。
 */
class XbsSelectorExecutorImpl : XbsSelectorExecutor {

    override fun parseHtml(html: String): XbsDocument = XbsHtmlDocument.parse(html)

    override fun parseJson(json: String): XbsNode = XbsJsonDocument.parse(json)

    override fun jsonPath(document: XbsNode, path: String): Any? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return null
        val payload = jsonPayload(document) ?: return null
        return if (XbsSlashJsonPath.isStandardJsonPath(trimmed)) {
            // 标准轨：喂 JSON 文本最稳（Gson 的 JsonElement 需要额外 provider 适配）
            XbsStandardJsonPath.read(payload.toString(), trimmed)
        } else {
            // 斜杠轨：由规则层实现，接受 Map/List/标量；Gson 的 JsonObject/JsonArray
            // 正好分别是 Map<String, JsonElement> 与 List<JsonElement>
            XbsSlashJsonPath.resolve(payload, trimmed)
        }
    }

    private fun jsonPayload(document: XbsNode): JsonElement? = when (document) {
        is XbsJsonDocument -> document.rootElement
        is XbsJsonNode -> document.element
        else -> null
    }

    companion object {
        /** 无状态，可全局复用。 */
        val Default: XbsSelectorExecutor by lazy { XbsSelectorExecutorImpl() }
    }
}
