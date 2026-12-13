package io.legado.app.model.xbs.js

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.htmlunit.corejs.javascript.Function
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.ScriptableObject
import org.htmlunit.corejs.javascript.Undefined
import org.htmlunit.corejs.javascript.Wrapper

/**
 * JSON 文本与 Kotlin 值、JS 值三层互转的**唯一实现**。
 *
 * [XbsJsValueMaterializer]（参数物化/返回值还原）与 [XbsNativeTool]（`getCache`/`setCache`）
 * 都用这一份。分成两份的后果是「同一个对象经 `setCache` 存进去、经参数再传回来时形状不同」，
 * 而这正是最难查的一类问题。
 */
internal object XbsJsJson {

    private val compactGson = GsonBuilder()
        .disableHtmlEscaping()
        .create()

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

    /**
     * JS 值 → 可以交给 Gson 序列化的 Kotlin 值。
     *
     * `setCache` 的入参可能是原生对象（`{a:1}` 字面量、`JSON.parse` 的结果）、
     * 也可能是 Java 包装（`params.filters` 之类），这里两种都吃：
     * 包装先 `unwrap()`，原生对象按 `getIds()` 深挖成 `Map`/`List`。
     *
     * 函数、`undefined` 一律落成 `null`（JSON 里没有对应形态）。
     */
    fun fromScriptable(value: Any?): Any? = when {
        value == null || value is Undefined -> null
        value is Function -> null
        value is Wrapper -> fromScriptable(value.unwrap())
        value is Scriptable -> scriptableToJsonValue(value)
        else -> value
    }

    private fun scriptableToJsonValue(scriptable: Scriptable): Any? {
        val ids = scriptable.ids
        if (ids.isEmpty()) return LinkedHashMap<String, Any?>()
        // 全数字键 == 数组（Rhino 的 NativeArray 就是这么存的）
        val numeric = ids.all { it is Number }
        if (numeric) {
            val list = ArrayList<Any?>(ids.size)
            ids.forEach { id ->
                list.add(fromScriptable(ScriptableObject.getProperty(scriptable, (id as Number).toInt())))
            }
            return list
        }
        val map = LinkedHashMap<String, Any?>(ids.size)
        ids.forEach { id ->
            val key = id?.toString() ?: return@forEach
            map[key] = fromScriptable(ScriptableObject.getProperty(scriptable, key))
        }
        return map
    }
}
