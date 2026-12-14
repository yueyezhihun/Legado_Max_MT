package io.legado.app.model.xbs.contract

/**
 * `@js:` 规则求值。两个实现：Rhino（主路，M1）与 WebView/V8（逃生通道，M2）。
 *
 * ## 参数刻意是 JSON 文本，不是 Kotlin 对象
 *
 * 这是本契约最重要的一个决定，来自 `analysis/10-xbs-p2-runtime.md` §6.2：
 *
 * Legado 现在用 `Context.javaToJS` 把 Java `Map` 塞进脚本，JS 侧看到的是 Java 对象包装。
 * 香色源却把它们当**原生 JS 对象**用：
 * - `let {_type} = params.filters` —— 解构要可枚举自有属性，`NativeJavaObject` 上行为不保证；
 * - `typeof params.pageIndex === 'number'` —— Java `Integer` 可能给出别的结果；
 * - `params.POST === false` —— Java `Integer 0 !== false`。
 *
 * 所以契约里传 **JSON 字符串**，由实现侧 `JSON.parse` 成真对象再入作用域
 * （参考实现也是这么干的：`xbs-booksource-workflow/tools/validator/src/engine/jsSandbox.js:28-36`
 * 把 config/params 当 JSON 字面量拼进源码）。这样：
 * - 契约层不需要知道 Rhino，也不需要 Gson → 可 mock；
 * - 「参数物化」只有一处实现，出问题只有一处；
 * - 类型语义完全由 JSON 决定，`@YES` / `1` / `true` 的混淆（旧报告里的 R5 风险）自然消失。
 */
interface XbsJsRuntime {

    /**
     * 执行一条 `@js:` 规则。
     *
     * @param functionName 函数名。iOS 把规则体包成 `function <name>(config,params,result){...}`，
     *   找不到时抛「找不到js函数:<name>」（规格 `:930-932`）。**报错文案必须一致**，
     *   否则同一份源的报错在两端对不上。
     * @param body 规则体原文（不含 `@js:` 前缀）。
     * @param params 三个实参的 JSON 文本形式。
     */
    suspend fun evalRule(
        functionName: String,
        body: String,
        params: XbsJsParams,
    ): XbsJsResult
}

/**
 * `@js:` 的三个实参。
 *
 * 顺序与 iOS 一致：`(config, params, result)`（`SPEC:930-932`）。
 * - [configJson]：书源顶层 config 的 JSON 文本；
 * - [paramsJson]：见下方形状表；
 * - [result]：上一步的求值结果，**原样传**（可能是字符串、节点、列表；由实现侧转成 JS 值）。
 *
 * ## `params` 的形状（键来自真实语料统计，括号内是出现次数）
 *
 * ```jsonc
 * {
 *   "keyWord": "赘婿",              // 4 次
 *   "pageIndex": 1,                 // 2 次 —— 注意是 pageIndex，不是 page
 *   "queryInfo":  { … },            // 92 次，**对象**，形如 {"url":…,"detailUrl":…}
 *   "lastResponse": { … },          // 11 次，**对象**，形如 {"nextPageUrl":…}
 *   "filters": { … },               // 6 次，可能多组，值也可能再嵌套
 *   "responseUrl": "…",             // 46 次
 *   "book": { … },                  // 详情/目录/正文阶段回传的书籍字典
 *   "chapterVariables": { … }       // 章级变量
 * }
 * ```
 *
 * **`queryInfo` / `lastResponse` / `filters` 必须是可嵌套的 JSON 值，不能压成
 * `Map<String, String>`** —— 脚本真的在读 `params.queryInfo.url`、`params.lastResponse.nextPageUrl`。
 * 把它们压平，是「参数物化」最容易犯也最难查的错：JS 侧拿到 `undefined` 不报错，只是 URL 变空。
 *
 * `config` 侧同样有固定键：`host`(18) / `httpHeaders`(16)，见 [XbsTopKeys]。
 */
class XbsJsParams(
    val configJson: String,
    val paramsJson: String,
    val result: Any?,
    /** 组装这份 params 用的原始入参；只为 [withResponseUrl] 能重建。外部直接构造时为 `null`。 */
    private val snapshot: Snapshot? = null,
) {

    /**
     * 拿到**真实响应地址**之后重建一份 params：`responseUrl` 换成最终地址，其余原样。
     *
     * 为什么必须有这一步：源里的 `nextPageUrl` 全是 `XPath||@js:` 双分支，`@js:` 分支靠
     * `params.responseUrl` 里的页码做「要不要翻页」的判断（语料 3 个源 20+ 处）。
     * 请求阶段的 `responseUrl` 只能是用户给的逻辑地址（如书的详情页），真实地址是
     * `requestInfo` 规则算出来的（如 `/xs/123/`、`/chapterlist/456.html`）—— 两者不同时，
     * 脚本里的正则永远匹配不到页码，翻页直接静默停在第 1 页。
     *
     * 直接用外部构造（[snapshot] 为空）的实例无法重建，原样返回。
     */
    fun withResponseUrl(responseUrl: String?): XbsJsParams {
        val base = snapshot ?: return this
        if (responseUrl.isNullOrBlank() || responseUrl == base.responseUrl) return this
        return of(
            configJson = configJson,
            keyWord = base.keyWord,
            pageIndex = base.pageIndex,
            queryInfoJson = base.queryInfoJson,
            lastResponseJson = base.lastResponseJson,
            filtersJson = base.filtersJson,
            filter = base.filter,
            responseUrl = responseUrl,
            bookJson = base.bookJson,
            chapterVariablesJson = base.chapterVariablesJson,
            result = result,
        )
    }

    /** [of] 的入参快照，供 [withResponseUrl] 重建。 */
    data class Snapshot(
        val keyWord: String?,
        val pageIndex: Int?,
        val queryInfoJson: String?,
        val lastResponseJson: String?,
        val filtersJson: String?,
        val filter: String?,
        val responseUrl: String?,
        val bookJson: String?,
        val chapterVariablesJson: String?,
    )

    companion object {
        /**
         * 按上面的形状组装。
         *
         * 实现（T5/T2）负责把嵌套值序列化成 JSON；**契约层不碰 Gson**，
         * 这样 [XbsJsRuntime] 的假实现可以在单测里直接拼一段字符串。
         */
        fun of(
            configJson: String,
            keyWord: String? = null,
            pageIndex: Int? = null,
            queryInfoJson: String? = null,
            lastResponseJson: String? = null,
            filtersJson: String? = null,
            filter: String? = null,
            responseUrl: String? = null,
            bookJson: String? = null,
            chapterVariablesJson: String? = null,
            result: Any? = null,
        ): XbsJsParams {
            val out = StringBuilder("{")
            // null 项**不写入**：脚本里 `params.keyWord` 必须是 `undefined`，不能是 `"null"`
            // （香色源大量写 `String(params.keyWord || '')`，写成 "null" 会让 URL 里出现 null）
            fun raw(key: String, json: String) {
                if (out.length > 1) out.append(',')
                out.append('"').append(key).append("\":").append(json)
            }

            fun text(key: String, value: String?) {
                if (value != null) raw(key, quoteJson(value))
            }

            text(XbsParamsKeys.KEY_WORD, keyWord)
            if (pageIndex != null) raw(XbsParamsKeys.PAGE_INDEX, pageIndex.toString())
            if (!queryInfoJson.isNullOrBlank()) raw(XbsParamsKeys.QUERY_INFO, queryInfoJson)
            if (!lastResponseJson.isNullOrBlank()) raw(XbsParamsKeys.LAST_RESPONSE, lastResponseJson)
            if (!filtersJson.isNullOrBlank()) raw(XbsParamsKeys.FILTERS, filtersJson)
            text(XbsParamsKeys.FILTER, filter)
            text(XbsParamsKeys.RESPONSE_URL, responseUrl)
            if (!bookJson.isNullOrBlank()) raw(XbsParamsKeys.BOOK, bookJson)
            if (!chapterVariablesJson.isNullOrBlank()) {
                raw(XbsParamsKeys.CHAPTER_VARIABLES, chapterVariablesJson)
            }
            out.append('}')
            return XbsJsParams(
                configJson = configJson,
                paramsJson = out.toString(),
                result = result,
                snapshot = Snapshot(
                    keyWord = keyWord,
                    pageIndex = pageIndex,
                    queryInfoJson = queryInfoJson,
                    lastResponseJson = lastResponseJson,
                    filtersJson = filtersJson,
                    filter = filter,
                    responseUrl = responseUrl,
                    bookJson = bookJson,
                    chapterVariablesJson = chapterVariablesJson,
                ),
            )
        }

        /** 极简 JSON 字符串转义。契约层不引 Gson（见 [XbsJsRuntime] 的说明），这里只处理标量文本。 */
        private fun quoteJson(value: String): String {
            val sb = StringBuilder(value.length + 2)
            sb.append('"')
            value.forEach { c ->
                when (c) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    else -> if (c < ' ') {
                        sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}

/**
 * `params` 的键常量。
 *
 * 只收**语料里真实出现过**的键与几个内核必需键；加键请附语料证据。
 * 用常量而不是裸字符串，是为了让「脚本读 `params.page` 却拿不到东西」这种问题
 * 在编译期就能被发现（契约里没有 `page`，只有 [PAGE_INDEX]）。
 */
object XbsParamsKeys {
    const val KEY_WORD = "keyWord"

    /** ⚠ 是 `pageIndex`。写 `params.page` 在香色源里永远是 `undefined`。 */
    const val PAGE_INDEX = "pageIndex"

    /** 对象。跨动作传递的查询上下文，`params.queryInfo.url` / `.detailUrl`。 */
    const val QUERY_INFO = "queryInfo"

    /** 对象。上一页响应的摘要，`params.lastResponse.nextPageUrl`。 */
    const val LAST_RESPONSE = "lastResponse"

    /** 对象。多组筛选的选择，`moreKeys.requestFilters` 的值。 */
    const val FILTERS = "filters"

    /**
     * 单个筛选值（`params.filter`），与 [FILTERS] 不是同一件东西：
     * 后者是「各筛选组的选择」对象，前者是当前命中的那一个字符串。
     * 单测语料 95txt 里 `params.filter` 出现 38 处，多写在 URL 拼接里，故单列一个键。
     */
    const val FILTER = "filter"

    const val RESPONSE_URL = "responseUrl"

    /** 书籍字典（详情/目录/正文阶段）。 */
    const val BOOK = "book"

    /** 章级变量（正文阶段）。 */
    const val CHAPTER_VARIABLES = "chapterVariables"
}

/** [XbsJsRuntime.evalRule] 的结果。 */
sealed interface XbsJsResult {

    /** 正常返回。`null` 是合法结果（规则体 `return;` 或只副作用）。 */
    data class Value(val value: Any?) : XbsJsResult

    /**
     * 这条规则本运行时跑不了（语法不支持、需要真 DOM 等）。
     *
     * **这是逃生通道的触发条件**：调用方收到它时，把同一条规则交给 WebView 实现重试一次，
     * 并在 [XbsRunReport.jsFallbackReason] 记下原因。有了这条路径，
     * 「规则跑不动」对用户表现为「这条规则走慢路径」，而不是「这个源坏了」。
     */
    data class Unsupported(val reason: String) : XbsJsResult
}
