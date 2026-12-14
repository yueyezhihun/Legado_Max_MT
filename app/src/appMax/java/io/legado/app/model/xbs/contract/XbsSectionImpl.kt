package io.legado.app.model.xbs.contract

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * [XbsSection] 的唯一实现：一份「动作段 + 源根」的两级只读视图。
 *
 * 放在契约包里而不是 `rule/`：它不含任何求值逻辑，只是**决定一个键该从哪一层读**，
 * 而这个决定本身就是契约的一部分（[XbsSection] 的 KDoc 已经写死了取值链）。
 * 让 T2 再实现一遍等于同一条链有两个版本。
 *
 * ## 两级取值链

 * - **规则键**（`rule(key)`）：`动作段 > 源根`，**两级，不查 `moreKeys`**。
 * - **请求类键**（[httpHeaders] / [requestInfoRule]）：`动作段 > moreKeys > 源根`，整体覆盖不合并。
 *
 * ## 为什么规则键不进 `moreKeys`
 *
 * `moreKeys` 与 23 个规则键**存在键名碰撞**，这是实测发现而不是假想：
 * `maxPage` 既是 `SPEC:750` 的常规字段键（分页动作的字段规则），又是 `SPEC:875` 的
 * `moreKeys` 配置键（一个数字）。`more` 同理。若 `rule(key)` 三级回退，
 * 动作段没写 `maxPage` 时会拿到 `moreKeys.maxPage` 那个数字，规则层拿 `"20"` 当 XPath 跑，
 * **静默返回空**——这类错误不抛异常，只会表现为「这一页少了字段」。
 *
 * 结论：`moreKeys` 是**配置命名空间**，不是规则命名空间；它有独立入口（[moreKeys]）。
 */
internal class XbsSectionImpl(
    override val action: XbsAction,
    /** 动作段；源里没配这个动作时传空对象（不是 null，见 [XbsSourceConfig.section]）。 */
    private val actionSection: JsonObject,
    /** 源根 config（alias 对应的那层，`{alias: <root>}` 里的 `<root>`）。 */
    private val rootSection: JsonObject,
) : XbsSection {

    override fun rule(key: String): String? =
        stringOf(actionSection, key) ?: stringOf(rootSection, key)

    override fun rootRule(key: String): String? = stringOf(rootSection, key)

    /**
     * 请求头：**动作段写了就整份采用**（写空对象也算写了），否则回落 `moreKeys`、再回落源根。
     *
     * 判据是「键存不存在」，不是「取到的字典空不空」—— iOS 就是这么写的
     * （`Request/XBSRequestBuilder.swift:44-50` 的 `if config.setting("httpHeaders") == nil`）。
     * 差别在空字典这一种输入上：动作段声明 `"httpHeaders": {}` 时，
     * 按「取第一个有值的」会继续回落源根、把源根那份头带进去；
     * 按「键存在即采用」则得到一个空头字典。前者会让个别站点拿到不该有的 Referer。
     */
    override fun httpHeaders(): Map<String, String> {
        if (actionSection.has(XbsTopKeys.HTTP_HEADERS)) return headersOf(actionSection)
        val moreKeys = moreKeys()
        if (moreKeys != null && moreKeys.has(XbsTopKeys.HTTP_HEADERS)) return headersOf(moreKeys)
        return headersOf(rootSection)
    }

    override fun requestInfoRule(): String? =
        stringOf(actionSection, XbsTopKeys.REQUEST_INFO)
            ?: stringOf(moreKeys() ?: EMPTY, XbsTopKeys.REQUEST_INFO)
            ?: stringOf(rootSection, XbsTopKeys.REQUEST_INFO)

    /**
     * `moreKeys.removeHtmlKeys`：**保留 HTML** 的字段名单（名字起反了，见契约 KDoc）。
     *
     * 值的三种写法都见过：JSON 数组、换行分隔的多行字符串、空格/逗号分隔的单行串。
     * 统一拆成集合 —— 调用方只做 `key in set`，不该关心源里怎么写的。
     */
    override fun removeHtmlKeys(): Set<String> {
        val element = moreKeys()?.get(REMOVE_HTML_KEYS) ?: return emptySet()
        val raw = when {
            element.isJsonArray -> element.asJsonArray.mapNotNull { it.stringOrNull() }
            else -> listOfNotNull(element.stringOrNull())
        }
        val out = LinkedHashSet<String>(raw.size)
        for (line in raw) {
            for (token in line.split('\n', ',', ' ', '\t', '，', '、')) {
                val name = token.trim()
                if (name.isNotEmpty()) out.add(name)
            }
        }
        return out
    }

    override fun actionKeys(): Set<String> = actionSection.keySet()

    override fun actionConfig(): JsonObject = actionSection

    override fun rootConfig(): JsonObject = rootSection

    /**
     * `moreKeys` 子树；不存在返回 `null`（区别于「存在但为空」）。
     *
     * 取值链是 **动作段 > 源根**，顺序照 `mtsk/Core/XBSKernel/Model/XBSSource.swift:188-194`
     * 的 `setting(_:)`（动作字典顶层优先，其次 `moreKeys`）。两级都要看，因为：
     * - 发现页的 `pageSize` / `maxPage` / `requestFilters` 写在**分类自己**的 `moreKeys` 里
     *   （95txt 实测），只读源根会全丢；
     * - `removeHtmlKeys` 这类通用设置可能写在源根（动作段只覆盖自己要改的那几项）。
     *
     * 值还允许写成「能解析成对象的 JSON 字符串」（`XBSSource.swift:175-186` 明确支持），
     * 所以两种形态都要认。
     */
    override fun moreKeys(): JsonObject? =
        moreKeysOf(actionSection) ?: moreKeysOf(rootSection)

    private fun moreKeysOf(obj: JsonObject): JsonObject? {
        val element = obj.get(XbsTopKeys.MORE_KEYS) ?: return null
        if (element.isJsonObject) return element.asJsonObject
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isString) return null
        val text = primitive.asString.trim()
        if (!text.startsWith("{")) return null
        return runCatching { JsonParser.parseString(text) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
    }

    private companion object {
        val EMPTY = JsonObject()
        const val REMOVE_HTML_KEYS = "removeHtmlKeys"

        /**
         * 取一个**非空字符串**值；缺失 / 非字符串 / 空白一律 `null`。
         *
         * 「空白算没有」是刻意的：源里大量写 `"validConfig": ""` 这种占位，
         * 把它当成有值会让调用方拿去求值，然后得到一条空规则。
         */
        fun stringOf(obj: JsonObject, key: String): String? =
            obj.get(key)?.stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }

        fun JsonElement.stringOrNull(): String? {
            if (!isJsonPrimitive) return null
            val primitive = asJsonPrimitive
            if (!primitive.isString) return null
            return primitive.asString
        }

        /** `httpHeaders` 只认对象；值不是字符串的键直接跳过（不问、不猜、不 stringify）。 */
        fun headersOf(obj: JsonObject): Map<String, String> {
            val element = obj.get(XbsTopKeys.HTTP_HEADERS) ?: return emptyMap()
            if (!element.isJsonObject) return emptyMap()
            val headers = element.asJsonObject
            if (headers.size() == 0) return emptyMap()
            val out = LinkedHashMap<String, String>(headers.size())
            for ((name, value) in headers.entrySet()) {
                val text = value.stringOrNull() ?: continue
                out[name] = text
            }
            return out
        }
    }
}
