package io.legado.app.model.xbs.js

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.script.ScriptBindings
import io.legado.app.model.xbs.contract.XbsNode
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject

/**
 * 「这条规则本运行时跑不了」的信号，由 [XbsRhinoJsRuntime] 转成 `XbsJsResult.Unsupported`。
 *
 * 只有两种情况该抛出它（其余运行期异常一律如实上抛，见设计笔记 `14-xbs-js-bridge.md` §8-③）：
 * 1. 需要真 DOM / 真网络（`document` / `fetch` 之类，判定见 [XbsJsErrors.isWebOnlyGlobal]）；
 * 2. 需要 M3 才有的能力（`nativeTool` 的 24 个 API）。
 *
 * ⚠ **不是**"实现还没写全"的垃圾桶：值本身没法被表示（如节点注入）走
 * [XbsJsBridgeException]，那是可读的硬错误，不许静默降级成空值。
 */
class XbsUnsupportedException(message: String) : RuntimeException(message)

/**
 * 桥内部的硬错误：值没法按当前能力表示出来。
 *
 * 与 [XbsUnsupportedException] 的区别是"责任在谁"：这里说明**数据形状超出了当前实现**，
 * 调用方应当看到一条可读的错误（例如「result 是节点，节点注入要等 M3」），
 * 而不是把它当成"走慢路径"的信号悄悄换成 WebView、或退化成空字符串。
 */
class XbsJsBridgeException(message: String) : IllegalStateException(message)

/**
 * 参数物化与返回值还原。
 *
 * ## 为什么数据一律绕一圈 JSON 文本
 *
 * Legado 的现成做法是 `Context.javaToJS(map, scope)`，JS 侧拿到的是 `NativeJavaObject` 家族。
 * 香色源却按**原生 JS 对象**使用参数：`let {_type} = params.filters`（解构要枚举自有属性）、
 * `JSON.stringify(params)`（要真键）、`typeof params.filters === 'object'`。
 * Java 包装下这些行为的成败取决于 `NativeJavaMap` 有没有覆写对应钩子——
 * 而它只覆写了 `get`/`put`（`CatchableNativeJavaObject.kt:97-116`），**没有覆写 `getIds()`**。
 *
 * 走 `JSON.parse` 的好处是**判据来自 JavaScript 规范**，不来自我们对 Rhino 包装类的理解：
 * 真 `NativeObject` 上解构/枚举/stringify 全部是标准行为。代价只是每次多一次 `JSON.parse`
 * （微秒级，且编译结果被 [XbsRhinoScope] 缓存）。
 *
 * 反向同理：`JSON.stringify` 之后用 Gson 还原成 Kotlin `Map`/`List`，键名大小写原样保留
 * （`httpHeaders` 里的 `User-Agent` 不能被任何一堆 `toLowerCase` 吃掉）。
 */
internal class XbsJsValueMaterializer(
    private val scope: ScriptBindings,
    private val evalScript: (String) -> Any?,
) {

    companion object {
        /** 传 JSON 文本用的临时绑定名。每次用完就删，别把几 KB 的文本永久留在全局。 */
        private const val TEMP_KEY = "__xbs_json"

        private const val EMPTY_OBJECT = "{}"

        private val compactGson = GsonBuilder()
            .disableHtmlEscaping()
            .create()
    }

    // ---------------------------------------------------------------- Kotlin → JS

    /** JSON 文本 → 真 JS 值（`NativeObject` / `NativeArray` / 标量）。 */
    fun jsonToJs(jsonText: String?): Any? {
        if (jsonText.isNullOrBlank()) return null
        scope[TEMP_KEY] = jsonText
        return try {
            evalScript("JSON.parse($TEMP_KEY)")
        } finally {
            scope.delete(TEMP_KEY)
        }
    }

    /** JSON 文本 → 真对象，再把宿主对象（`nativeTool` 等）挂上去。 */
    fun jsonObjectToJs(jsonText: String?, properties: Map<String, Any?>): Any? {
        // 空文本也要给一个空对象：脚本里 `params.xxx` 必须报「属性不存在」而不是「params 是 null」
        val js = jsonToJs(jsonText) ?: jsonToJs(EMPTY_OBJECT)
        if (js !is Scriptable || properties.isEmpty()) return js
        properties.forEach { (key, value) -> putProperty(js, key, value) }
        return js
    }

    /** 把任意 Kotlin 值放进 JS 对象（`Context.javaToJS`；`Scriptable` 原样透传）。 */
    fun putProperty(target: Scriptable, key: String, value: Any?) {
        Context.enter()
        try {
            ScriptableObject.putProperty(target, key, Context.javaToJS(value, scope))
        } finally {
            Context.exit()
        }
    }

    /**
     * 任意 Kotlin 值 → JS 值（`result` 实参用）。
     *
     * @throws XbsJsBridgeException 值需要当前实现还没有的能力（如节点注入）或无法序列化时。
     *   刻意**不**转成 `Unsupported`：那会把「数据形状超出实现」误报成「这条规则要用浏览器」。
     */
    fun valueToJs(value: Any?): Any? = when (value) {
        null -> null
        is XbsNode -> throw XbsJsBridgeException(
            "@js 的 result 实参是节点（${value.javaClass.simpleName}）：节点注入要等 M3，不能当空字符串静默降级"
        )

        is Boolean, is String -> value
        is ByteArray -> value
        is Int, is Long, is Short, is Byte -> (value as Number).toDouble()
        is Number, is Char -> value
        // 集合：结构与类型完全交给 JSON，避免 Java 包装下解构/stringify 静默失效
        is Map<*, *>, is Collection<*>, is Array<*> -> jsonToJs(toJson(value))
            ?: throw XbsJsBridgeException("集合无法序列化为 JSON: ${value.javaClass.name}")

        is Scriptable -> value
        else -> value
    }

    // ---------------------------------------------------------------- JS → Kotlin

    /**
     * JS 值 → JSON 文本。
     *
     * @return `null` 表示这个值没有 JSON 形态（`undefined`、函数等）
     */
    fun jsToJson(value: Any?): String? {
        if (value == null) return null
        scope[TEMP_KEY] = value
        return try {
            evalScript("JSON.stringify($TEMP_KEY)") as? String
        } finally {
            scope.delete(TEMP_KEY)
        }
    }

    // ---------------------------------------------------------------- JSON 文本 <-> Kotlin

    /** Kotlin 值 → JSON 文本；失败返回 `null`（调用方决定是否当错误处理）。 */
    fun toJson(value: Any?): String? = runCatching { compactGson.toJson(value) }.getOrNull()

    /** JSON 文本 → Kotlin 值（`Map`/`List`/`String`/`Boolean`/`Int`|`Long`|`Double`/`null`）。 */
    fun fromJson(jsonText: String?): Any? {
        if (jsonText.isNullOrBlank() || jsonText == "null") return null
        val element = runCatching { JsonParser.parseString(jsonText) }.getOrNull() ?: return null
        return fromJsonElement(element)
    }

    private fun fromJsonElement(element: JsonElement): Any? = when {
        element.isJsonNull -> null
        element.isJsonObject -> LinkedHashMap<String, Any?>(element.asJsonObject.size()).also { map ->
            element.asJsonObject.entrySet().forEach { (key, value) -> map[key] = fromJsonElement(value) }
        }

        element.isJsonArray -> ArrayList<Any?>(element.asJsonArray.size()).also { list ->
            element.asJsonArray.forEach { list.add(fromJsonElement(it)) }
        }

        element.isJsonPrimitive -> element.asJsonPrimitive.let { primitive ->
            when {
                primitive.isBoolean -> primitive.asBoolean
                primitive.isNumber -> {
                    // 整数给 Int/Long（`parseInt(params.pageIndex || 1, 10)` 之类更贴合），小数给 Double
                    val text = primitive.asString
                    val asLong = text.toLongOrNull()
                    when {
                        asLong == null -> primitive.asDouble
                        asLong in Int.MIN_VALUE..Int.MAX_VALUE -> asLong.toInt()
                        else -> asLong
                    }
                }

                else -> primitive.asString
            }
        }

        else -> null
    }
}
