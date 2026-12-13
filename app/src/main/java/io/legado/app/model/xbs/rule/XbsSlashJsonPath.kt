package io.legado.app.model.xbs.rule

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/**
 * 香色内置的「斜杠 JSONPath」引擎：**不是标准 JSONPath**，下标语义是 1-based。
 *
 * ## 为什么它必须自成一类（而不是复用 `com.jayway.jsonpath`）
 *
 * 内核其实有**两套**寻址引擎（`STANDARREADER_2561_KERNEL_SPEC.md:1550` 陷阱 7）：
 *
 * | 轨 | 触发条件 | 数组下标 | 越界 |
 * | :-- | :-- | :-- | :-- |
 * | 标准 JSONPath | 规则以 `$` 开头 | **0-based** | 报错/空 |
 * | **斜杠轨（本类）** | 规则不以 `$` 开头 | **正整数 `idx>=1` 访问 `arr[idx-1]`**；负数 `count+idx` | **回落到首元素** |
 *
 * 混淆两轨的后果是**静默错位**：`data/list[1]/bookName` 用 0-based 解会拿到第 2 本书，
 * 搜索结果整列错开一位，而两侧都不报任何错误。规格原文：
 * 「`list[1]` 访问的是数组第 1 个元素（即 `index 0`）」（`:853-862`）、
 * 向量 3（`:1580-1585`）：`data/items[1]/v → first`、`data/items[2]/v → second`。
 *
 * ## 越界回落是特性，不是 bug
 *
 * `[0]` 与任何越界下标都会安静地回落到 `firstObject`（`:998`）。香色源大量依赖这点：
 * 列表页与详情页共用一套规则时，作者不区分「有没有第 2 项」。
 * **不要**顺手改成返回 `null`，那会让一大批源在最后一页变空。
 *
 * ## 纯 JVM、零 Android
 *
 * 只认 `Map` / `List` / 标量，外加 Gson 的 `JsonObject` / `JsonArray`。
 * **注意：Gson 的 `JsonObject` / `JsonArray` 既不实现 `Map` 也不实现 `List`**
 * （只实现 `Iterable`），必须显式分支；否则每条斜杠规则都会静默落空 ——
 * 整列结果变空却不报错，是最难查的一类事故。
 */
object XbsSlashJsonPath {

    /**
     * 以 `$` 开头才算标准 JSONPath（0-based，由 T3 的 executor 交给 `json-path` 库）；
     * 其余全部走本对象，**由 T3 的 `XbsSelectorExecutor.jsonPath` 在内部调用** ——
     * 这样两条轨的分界只有一处判断，规则层（T2）不重复实现。
     */
    fun isStandardJsonPath(path: String): Boolean = path.trimStart().startsWith("$")

    /**
     * 在 [root] 上执行斜杠路径。
     *
     * @return 命中的值（可能是标量、对象、列表）；任何一段落空都返回 `null`
     *   （**只有数组下标越界会回落首元素，键名找不到仍然返回 `null`**）。
     */
    fun resolve(root: Any?, path: String): Any? {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return root
        var current: Any? = root
        for (rawSegment in trimmed.split('/')) {
            val segment = parseSegment(rawSegment.trim())
            if (segment.name.isNotEmpty()) {
                current = childByName(current, segment.name)
                if (current == null) return null
            }
            for (index in segment.indexes) {
                current = childByIndex(current, index)
                if (current == null) return null
            }
        }
        return normalize(current)
    }

    /**
     * 把 Gson 容器拆成纯 Kotlin 的 `Map` / `List`，标量原样返回。
     *
     * 调用方（规则层 / 解析层）不该被迫认识 Gson 类型；而且 `JsonArray` 不是 `List`，
     * 不拆就会让「整段数组」的规则拿到一个 `is List` 为 false 的对象。
     * 标量保持 `JsonPrimitive`：它的 `toString()` 带引号这一行为被 `asText` 依赖。
     */
    private fun normalize(value: Any?): Any? = when (value) {
        is JsonObject -> {
            val map = LinkedHashMap<String, Any?>(value.size())
            for ((key, item) in value.entrySet()) map[key] = normalize(item)
            map
        }

        is JsonArray -> value.map { normalize(it) }
        else -> value
    }

    /**
     * 把求值结果转成文本（`@replace:` / `result` 第三参都要用）。
     *
     * 单独提供是为了避免各处 `toString()` 各写一套：Gson 的 `JsonPrimitive` 在
     * `toString()` 时会给字符串**加上引号**（`"abc"` 而不是 `abc`），
     * 直接用会让书名、作者带着引号进库，这是最难发现的一类脏数据。
     */
    fun asText(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is CharSequence -> value.toString()
        is Number, is Boolean -> value.toString()
        is JsonPrimitive -> value.asString
        is JsonElement -> value.toString()
        else -> value.toString()
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    /** 一个路径段：`name[1][-2]` → name=`name`、indexes=`[1, -2]`；纯下标段 `[2]` → name 为空。 */
    private class Segment(val name: String, val indexes: List<Int>)

    private val INDEX_PATTERN = Regex("""\[(-?\d+)]""")

    private fun parseSegment(raw: String): Segment {
        val bracket = raw.indexOf('[')
        val name = if (bracket < 0) raw else raw.substring(0, bracket)
        val indexes = INDEX_PATTERN.findAll(raw)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .toList()
        return Segment(name, indexes)
    }

    private fun childByName(node: Any?, name: String): Any? = when (node) {
        is Map<*, *> -> node[name]
        is JsonObject -> if (node.has(name)) node.get(name) else null
        // 列表上写名字不做任何隐式映射（标准 JSONPath 也是这个态度），当成未命中。
        else -> null
    }

    /**
     * 取数组下标。**必须同时认 `JsonArray` 和 `List`**。
     *
     * Gson 的 `JsonArray` 只实现 `Iterable`，**不实现 `java.util.List`**（`JsonObject` 同样不实现 `Map`）。
     * 只写 `node as? List<*>` 会让所有 `items[1]` 这类下标在 JSON 文档上一律落空 ——
     * 表现是搜索结果整列变空，而两侧都不报错，最难查。
     */
    private fun childByIndex(node: Any?, index: Int): Any? {
        val size = when (node) {
            is JsonArray -> node.size()
            is List<*> -> node.size
            else -> return null
        }
        if (size == 0) return null
        val position = when {
            index > 0 -> index - 1          // 1-based，核心差异点
            index < 0 -> size + index       // 负数倒序
            else -> 0                       // [0] 视同越界，回落首元素
        }
        val at = if (position in 0 until size) position else 0
        return if (node is JsonArray) node.get(at) else (node as List<*>)[at]
    }
}
