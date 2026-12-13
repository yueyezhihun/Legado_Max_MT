package io.legado.app.model.xbs.action

import com.google.gson.JsonObject
import io.legado.app.model.xbs.contract.XbsAction
import io.legado.app.model.xbs.contract.XbsBookDict
import io.legado.app.model.xbs.contract.XbsChapterItem
import io.legado.app.model.xbs.contract.XbsChapterListResult
import io.legado.app.model.xbs.contract.XbsContentResult
import io.legado.app.model.xbs.contract.XbsDetailResult
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsKernelExecuting
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsParsePhase
import io.legado.app.model.xbs.contract.XbsRequestInfoEvaluator
import io.legado.app.model.xbs.contract.XbsResponseFormat
import io.legado.app.model.xbs.contract.XbsRunReport
import io.legado.app.model.xbs.contract.XbsSearchResult
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.model.xbs.contract.XbsTransport
import io.legado.app.model.xbs.net.XbsResponseProcessor
import io.legado.app.model.xbs.rule.XbsJsFallbackRequiredException
import io.legado.app.model.xbs.rule.XbsNormalRuleKeys
import io.legado.app.model.xbs.rule.XbsRuleEvaluator

/**
 * XBS 执行内核的唯一实现（[XbsKernelExecuting]）。
 *
 * ## 它只做「串起来」这一件事
 *
 * 四条轨各有自己的实现与单测：规则求值（[XbsRuleEvaluator]）、文档解析
 * （[XbsSelectorExecutor]）、请求与响应（[XbsTransport] / [XbsResponseProcessor]）、
 * JS（[XbsRequestInfoEvaluator] 背后的 Rhino 运行时）。本类负责的是**动作语义**：
 * 一个动作 = 「取哪个段 → 组哪些参数 → 发一次请求 → 怎么按 `list` 拆项 → 每项取哪 23 个键」。
 *
 * 这也是为什么本文件里看不到 XPath、看不到 OkHttp、看不到 Rhino —— 它们都是别人的事。
 *
 * ## 三条容易写错的语义（每条都有真实语料依据）
 *
 * 1. **列表项之间互不可见**。`list` 选出的每个节点是各自求值的上下文节点，
 *    子字段的 `//xxx` 相对**该节点**。拿整份文档去求值会让每条书目都变成「全页所有书名」。
 * 2. **字段缺失不是错误**。23 个键里源只写一小部分，没写的键不该出现在结果字典里
 *    （空串与「没配」在 Legado 那边语义不同：前者会覆盖默认值）。
 * 3. **`bookUrl` 有两个来源**。香色源常写 `url`，也常写 `detailUrl`，两者都指向详情页；
 *    取第一个非空，两个都没有才算这条书目无效。
 */
class XbsKernelService(
    private val selectors: XbsSelectorExecutor,
    private val transport: XbsTransport,
    private val responses: XbsResponseProcessor,
    private val requestInfo: XbsRequestInfoEvaluator,
    private val rules: XbsRuleEvaluator,
) : XbsKernelExecuting {

    // ── 搜索 ────────────────────────────────────────────────────────────

    override suspend fun search(
        source: XbsSourceConfig,
        keyword: String,
        page: Int,
    ): XbsSearchResult {
        val report = XbsRunReport()
        val section = source.section(XbsAction.SearchBook)
        val params = XbsJsParams.of(
            configJson = section.configJson(),
            keyWord = keyword,
            pageIndex = page,
        )
        return try {
            val doc = fetchDocument(section, params, report, STAGE_SEARCH)
            XbsSearchResult(
                items = parseList(doc, section, params, report, STAGE_SEARCH),
                report = report.collectFallback(),
            )
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            XbsSearchResult(emptyList(), report.collectFallback())
        }
    }

    // ── 发现页 ──────────────────────────────────────────────────────────

    /**
     * 对应 `XBSKernel.swift:61-68`（`XBSKernelService.swift:147-160`）。
     *
     * 与搜索的**唯一区别**是「段从哪来」：发现页的规则不在 `config.bookWorld` 上，
     * 而在 `config.bookWorld.<分类名>` 这一段（二级动作，`XBSSource.categories(of:)`）。
     * 所以分类不存在时必须明确报错 —— 用户点了不该有的分类，与「源里这个分类没规则」
     * 是两件事，静默返回空列表会把两者混成「发现页没书」。
     *
     * 参数注入照 iOS：`filterValue` → `params.filter`（`%@filter` 模板的单值），
     * `filters` → `params.filters`（多组筛选，脚本里 `params.filters.category` 这种写法）。
     * 95txt 的 `requestInfo` 就是「先读 `params.filter`，没有再读 `params.filters.category`」，
     * **两条链都要喂**，只喂一个会让另一批源拼出错误 URL。
     */
    override suspend fun bookWorld(
        source: XbsSourceConfig,
        category: String,
        filterValue: String?,
        filters: Map<String, String>,
        page: Int,
    ): XbsSearchResult {
        val report = XbsRunReport()
        val section = source.worldCategorySection(category)
        if (section == null) {
            report.error("源里没有发现页分类「$category」")
            return XbsSearchResult(emptyList(), report.collectFallback())
        }
        val maxPage = section.moreKeys()?.get("maxPage")
            ?.takeIf { it.isJsonPrimitive }
            ?.let { runCatching { it.asInt }.getOrNull() }
        if (maxPage != null && page > maxPage) {
            // 香色源的 `moreKeys.maxPage` 是源自己声明的上限（95txt = 3）。
            // 超了要**明确**停下并在报告里留痕：继续请求只会换回一页重复数据，
            // 用户看到的是「发现页翻不动」，而我们这边要能解释为什么。
            report.step("$STAGE_WORLD:page=$page>maxPage=$maxPage")
            return XbsSearchResult(emptyList(), report.collectFallback())
        }
        val params = XbsJsParams.of(
            configJson = section.configJson(),
            keyWord = category,
            pageIndex = page,
            filter = filterValue,
            filtersJson = filtersJsonOf(filters),
        )
        return try {
            val doc = fetchDocument(section, params, report, STAGE_WORLD)
            XbsSearchResult(
                items = parseList(doc, section, params, report, STAGE_WORLD),
                report = report.collectFallback(),
            )
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            XbsSearchResult(emptyList(), report.collectFallback())
        }
    }

    // ── 详情 ────────────────────────────────────────────────────────────

    override suspend fun bookDetail(
        source: XbsSourceConfig,
        inputUrl: String,
        book: XbsBookDict,
    ): XbsDetailResult {
        val report = XbsRunReport()
        val section = source.section(XbsAction.BookDetail)
        val params = XbsJsParams.of(
            configJson = section.configJson(),
            queryInfoJson = queryInfoOf(inputUrl),
            responseUrl = inputUrl,
            bookJson = bookJsonOf(book),
        )
        return try {
            val doc = fetchDocument(section, params, report, STAGE_DETAIL)
            // 详情页的所有字段都在文档根上求值（没有 list 一说）
            XbsDetailResult(
                book = parseFields(doc, doc, section, params),
                report = report.collectFallback(),
            )
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            XbsDetailResult(emptyMap(), report.collectFallback())
        }
    }

    // ── 目录 ────────────────────────────────────────────────────────────

    override suspend fun chapterList(
        source: XbsSourceConfig,
        inputUrl: String,
        book: XbsBookDict,
    ): XbsChapterListResult {
        val report = XbsRunReport()
        val section = source.section(XbsAction.ChapterList)
        val params = XbsJsParams.of(
            configJson = section.configJson(),
            queryInfoJson = queryInfoOf(inputUrl),
            responseUrl = inputUrl,
            bookJson = bookJsonOf(book),
        )
        return try {
            val doc = fetchDocument(section, params, report, STAGE_TOC)
            val items = parseList(doc, section, params, report, STAGE_TOC)
            val chapters = items.mapNotNull { item ->
                val title = item["title"] ?: item["bookName"] ?: return@mapNotNull null
                val url = item["url"] ?: item["detailUrl"] ?: ""
                XbsChapterItem(title = title, url = url)
            }
            XbsChapterListResult(chapters = chapters, report = report.collectFallback())
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            XbsChapterListResult(emptyList(), report.collectFallback())
        }
    }

    // ── 正文 ────────────────────────────────────────────────────────────

    /**
     * 正文抓取。M2 只做「一页 + 可选的后续页」：
     *
     * 香色源的正文分页（`nextPageUrl`）与目录分页是**两套独立规则**，正文的
     * `nextPageUrl` 依赖 `params.lastResponse.nextPageUrl`（语料实测），所以第 2 页起
     * 必须把上一页的响应喂回去，否则脚本永远拿不到下一跳地址。
     */
    override suspend fun chapterContent(
        source: XbsSourceConfig,
        inputUrl: String,
        chapterTitle: String?,
        maxPageCount: Int,
        book: XbsBookDict,
        chapterVariables: Map<String, String>,
    ): XbsContentResult {
        val report = XbsRunReport()
        val section = source.section(XbsAction.ChapterContent)
        val limit = maxPageCount.coerceIn(1, MAX_CONTENT_PAGES)
        var next = inputUrl
        var firstTitle = chapterTitle.orEmpty()
        val bodies = ArrayList<String>(1)
        var page = 0
        var lastContent = ""
        var lastNext = ""
        while (page < limit && next.isNotEmpty() && !next.startsWith("#")) {
            page++
            val params = XbsJsParams.of(
                configJson = section.configJson(),
                queryInfoJson = queryInfoOf(next),
                lastResponseJson = if (bodies.isEmpty()) null else lastResponseOf(lastContent, lastNext),
                responseUrl = next,
                bookJson = bookJsonOf(book),
                chapterVariablesJson = chapterVariablesOf(chapterVariables),
            )
            val doc = try {
                fetchDocument(section, params, report, "$STAGE_CONTENT:$page")
            } catch (e: XbsJsFallbackRequiredException) {
                report.jsFallbackReason = e.reason
                break
            }
            if (page == 1) {
                val parsedTitle = rules.evaluateField(
                    doc, doc, "title", section, params, XbsParsePhase.Parse1,
                )
                if (parsedTitle.isNotEmpty()) firstTitle = parsedTitle
            }
            // 正文走 evaluateContent 而不是 evaluate：剥不剥 HTML 必须由规则层按
            // 「阶段 + moreKeys.removeHtmlKeys 白名单」判（Parse1 一律不剥、正文在 Parse2 一律剥）。
            // 在这里自己判会漏掉源级 removeHtmlRegex，且与列表页口径分叉。
            bodies.add(rules.evaluateContent(doc, doc, section, params))
            lastContent = bodies.last()
            lastNext = rules.evaluateNextPageUrl(doc, doc, section, params).orEmpty()
            next = lastNext
        }
        val content = bodies.filter { it.isNotEmpty() }.joinToString(CONTENT_JOINER)
        report.step("$STAGE_CONTENT:pages=$page")
        return XbsContentResult(
            title = firstTitle,
            content = content,
            nextPageUrl = next.takeIf { it.isNotEmpty() && !it.startsWith("#") },
            report = report.collectFallback(),
        )
    }

    /**
     * 收尾：把「本次某条规则降级到 V8 跑」的原因补进报告。
     *
     * 为什么必须在这里读：降级是**成功路径**（`Unsupported` → 备用运行时跑通），不会抛
     * [XbsJsFallbackRequiredException]，所以 `catch` 分支里那几行赋值碰不到它。
     * 不读的话报告看上去一切正常，实际慢了一两个数量级，线上排查会无从下手。
     * 读一次就清零（[XbsRuleEvaluator.consumeFallbackReason]），不会串到下一个动作。
     */
    private fun XbsRunReport.collectFallback(): XbsRunReport = apply {
        if (jsFallbackReason == null) {
            jsFallbackReason = rules.consumeFallbackReason()
        }
    }

    // ── 内部：请求 → 文档 ───────────────────────────────────────────────

    private suspend fun fetchDocument(
        section: XbsSection,
        params: XbsJsParams,
        report: XbsRunReport,
        stage: String,
    ): XbsDocument {
        val spec = try {
            requestInfo.buildRequestInfo(section, params)
        } catch (e: Exception) {
            throw XbsActionException("$stage: 构造请求失败：${e.message}", e)
        }
        report.step("$stage:request")
        val raw = try {
            transport.execute(spec)
        } catch (e: Exception) {
            throw XbsActionException("$stage: 请求失败：${e.message}", e)
        }
        report.step("$stage:response:${raw.code}")
        val processed = try {
            responses.process(raw, spec)
        } catch (e: Exception) {
            throw XbsActionException("$stage: 响应解析失败：${e.message}", e)
        }
        val text = when (processed) {
            is String -> processed
            else -> raw.text.ifEmpty { processed.toString() }
        }
        report.step("$stage:decoded:${text.length}")
        return runCatching {
            if (spec.responseFormat == XbsResponseFormat.Json) {
                selectors.parseJson(text) as XbsDocument
            } else {
                selectors.parseHtml(text)
            }
        }.getOrElse { throw XbsActionException("$stage: 文档解析失败：${it.message}", it) }
    }

    // ── 内部：列表 → 字典列表 ───────────────────────────────────────────

    private suspend fun parseList(
        doc: XbsDocument,
        section: XbsSection,
        params: XbsJsParams,
        report: XbsRunReport,
        stage: String,
    ): List<XbsBookDict> {
        val listRule = section.rule(XbsNormalRuleKeys.LIST).orEmpty()
        if (listRule.isEmpty()) throw XbsActionException("$stage: 源没有配置 ${XbsNormalRuleKeys.LIST} 规则")
        // 节点**只能**从 evaluateNodes 出来：路径求值在离开 path 阶段前就把命中归一成字符串
        // （iOS `valueForPath` 语义），普通 evaluate 再也不会吐节点。
        val nodes = rules.evaluateNodes(doc, doc, listRule, section, params)
        report.step("$stage:items=${nodes.size}")
        if (nodes.isEmpty()) return emptyList()
        return nodes.map { node -> parseFields(doc, node, section, params) }
            .filter { it.isNotEmpty() }
    }

    /**
     * 在 [node] 上求 23 个规则键。
     *
     * 只处理**源真的配了规则**的键：没配的键不写进结果字典。写空串会覆盖 Legado 侧的默认值
     * （例如 `cover` 被空串覆盖后，图片加载器会去请求一个空地址）。
     */
    private suspend fun parseFields(
        doc: XbsDocument,
        node: XbsNode,
        section: XbsSection,
        params: XbsJsParams,
    ): XbsBookDict {
        val out = LinkedHashMap<String, String>()
        for (key in XbsNormalRuleKeys.ALL) {
            if (section.rule(key) == null) continue
            // 统一走 evaluateField：剥不剥 HTML、按哪个阶段取 raw/text，全部由规则层判，
            // 内核自己拼 evaluate + textOf 会绕过 removeHtmlKeys 白名单。
            val text = rules.evaluateField(doc, node, key, section, params, XbsParsePhase.Parse2)
            if (text.isNotEmpty() || key == "bookName") out[key] = text
        }
        return out
    }

    // ── 内部：小工具 ────────────────────────────────────────────────────

    private fun queryInfoOf(url: String): String = JsonObject().apply {
        addProperty("url", url)
        addProperty("detailUrl", url)
    }.toString()

    private fun lastResponseOf(content: String, nextPageUrl: String): String = JsonObject().apply {
        addProperty("content", content)
        addProperty("nextPageUrl", nextPageUrl)
    }.toString()

    /**
     * `params.filters`：多组筛选的 JSON。
     *
     * 键是**组名**（`requestFilters` 里那一行的组名，如 `category` / `状态`），
     * 值是**源里声明的实际取值**（`玄幻::1` 里的 `1`，不是显示名 `玄幻`）。
     * 空表返回 `null`，让脚本里 `params.filters` 是 `undefined` 而不是空的 `{}`——
     * 香色源常写 `params.filters && params.filters.category`，空对象虽为真但取不到值，
     * 与「没传」在行为上等价，而在 `typeof` 判断上不等价，宁可保持「没传」。
     */
    private fun filtersJsonOf(filters: Map<String, String>): String? {
        if (filters.isEmpty()) return null
        return JsonObject().apply { filters.forEach { (k, v) -> addProperty(k, v) } }.toString()
    }

    private fun bookJsonOf(book: XbsBookDict): String? {
        if (book.isEmpty()) return null
        return JsonObject().apply { book.forEach { (k, v) -> addProperty(k, v) } }.toString()
    }

    private fun chapterVariablesOf(variables: Map<String, String>): String? {
        if (variables.isEmpty()) return null
        return JsonObject().apply { variables.forEach { (k, v) -> addProperty(k, v) } }.toString()
    }

    private companion object {
        const val STAGE_WORLD = "world"
        const val STAGE_SEARCH = "search"
        const val STAGE_DETAIL = "detail"
        const val STAGE_TOC = "toc"
        const val STAGE_CONTENT = "content"

        /** 正文分页拼接：香色的正文页之间不加任何字符，`@js` 自己在页尾留好断点。 */
        const val CONTENT_JOINER = ""

        /** 规格 §703 的硬上限（50 页）；参数再大也不越过它。 */
        const val MAX_CONTENT_PAGES = 50
    }
}

/** 动作流水线里向上抛的业务异常（带阶段前缀，便于报告里定位卡在哪一步）。 */
class XbsActionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
