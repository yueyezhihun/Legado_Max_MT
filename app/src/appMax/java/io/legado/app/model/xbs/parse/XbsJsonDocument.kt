package io.legado.app.model.xbs.parse

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.jayway.jsonpath.JsonPath
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsNode

/**
 * JSON 后端：Gson 树上的 [XbsNode]，外加双轨 JSONPath 的「标准轨」。
 *
 * ## 两条轨的分工（不要混）
 *
 * | 轨 | 触发 | 实现 | 下标 |
 * | :-- | :-- | :-- | :-- |
 * | 标准 JSONPath | 路径以 `$` 开头 | 本文件 [XbsStandardJsonPath]（Jayway） | **0-based** |
 * | 斜杠轨 | 其余全部 | 规则层的 `XbsSlashJsonPath` | **1-based，越界回落首元素** |
 *
 * 两条轨的区分由 `XbsSelectorExecutorImpl.jsonPath` 收敛，**不要在别处再判断一次**。
 *
 * ## JSON 节点的取值语义
 *
 * 香色里 JSON 节点就是 `NSDictionary` / `NSArray` / `NSString`，没有 `.content` 的概念
 * （只有 HTML 节点才有），所以：
 * - `tagName()` 返回空串、`attributes()` 返回空 map；
 * - `text()` 对标量给字面值（字符串**不带引号**，Gson 的 `toString()` 会带），
 *   对对象/数组给紧凑 JSON 文本（T2 若只要标量，本来就不该对容器调 `text()`）；
 * - `select()` 返回空列表：XPath 对 JSON 无意义，静默不命中与 iOS 一致。
 */
class XbsJsonDocument(val rootElement: JsonElement) : XbsDocument {

    /** JSON 树：规则串走 JSONPath（`$` 开头 Jayway，其余斜杠轨）。 */
    override val isJson: Boolean = true

    override fun text(): String = rootElement.toString()

    override fun raw(): String = rootElement.toString()

    override fun tagName(): String = ""

    override fun attributes(): Map<String, String> = emptyMap()

    override fun select(xpath: String): List<XbsNode> = emptyList()

    companion object {
        /**
         * 解析 JSON 响应体。
         *
         * 解析失败**不抛异常**，返回一个包着 `JsonNull` 的空文档：
         * 走到解析层时响应已经是字符串了，解析不了说明站点给了 HTML 报错页或限流页，
         * 那属于「这条规则没有结果」，不是内核崩溃（与 iOS 静默不命中一致）。
         */
        fun parse(json: String): XbsJsonDocument {
            val element = try {
                JsonParser.parseString(json)
            } catch (e: Exception) {
                JsonNull.INSTANCE
            }
            return XbsJsonDocument(element)
        }
    }
}

/** JSON 树上的单个节点。 */
class XbsJsonNode(val element: JsonElement) : XbsNode {

    override fun text(): String = when (element) {
        is JsonNull -> ""
        is JsonPrimitive -> element.asString
        is JsonArray, is JsonObject -> element.toString()
        else -> ""
    }

    override fun raw(): String = element.toString()

    override fun tagName(): String = ""

    override fun attributes(): Map<String, String> = emptyMap()

    override fun select(xpath: String): List<XbsNode> = emptyList()

    override fun toString(): String = "XbsJsonNode(${text().take(32)})"
}

/**
 * 标准 JSONPath 轨（`$` 开头）。
 *
 * 直接复用仓库既有的 Jayway（`libs.json.path`，`AnalyzeByJSonPath` 已在用），
 * **不新写引擎**，也**不换 JsonProvider**：喂字符串进去最稳（Gson 的 `JsonElement`
 * 需要额外的 provider 适配，而 `toString()` 出来的就是合法 JSON）。
 *
 * 返回值刻意转成纯 Kotlin 结构（Map / List / 标量），不做归一化：
 * 形状由路径决定，归一化是规则层的事（契约 `XbsSelectorExecutor.jsonPath` 的 KDoc）。
 */
internal object XbsStandardJsonPath {

    fun read(jsonText: String, path: String): Any? {
        if (jsonText.isBlank()) return null
        return try {
            val context = JsonPath.parse(jsonText)
            toPlain(context.read<Any>(path))
        } catch (e: Exception) {
            // 路径不存在、类型不匹配、JSON 非法：一律按「没命中」处理
            null
        }
    }

    /** 把 Jayway 的返回（net.minidev 集合 / JSONArray / 标量）转成纯 Kotlin 结构。 */
    fun toPlain(value: Any?): Any? = when (value) {
        null -> null
        is Map<*, *> -> {
            val result = LinkedHashMap<String, Any?>(value.size)
            for ((key, item) in value) {
                result[key?.toString() ?: "null"] = toPlain(item)
            }
            result
        }

        is Iterable<*> -> value.map { toPlain(it) }
        is Array<*> -> value.map { toPlain(it) }
        else -> value
    }
}
