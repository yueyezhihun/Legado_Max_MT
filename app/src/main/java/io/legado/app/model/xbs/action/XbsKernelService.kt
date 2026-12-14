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
import io.legado.app.model.xbs.contract.XbsPagination
import io.legado.app.model.xbs.contract.XbsPaginationOutcome
import io.legado.app.model.xbs.contract.XbsParsePhase
import io.legado.app.model.xbs.contract.XbsRequestInfoEvaluator
import io.legado.app.model.xbs.contract.XbsResponseFormat
import io.legado.app.model.xbs.contract.XbsRunReport
import io.legado.app.model.xbs.contract.XbsSearchResult
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.model.xbs.contract.XbsTransport
import io.legado.app.model.xbs.net.XbsPaginationImpl
import io.legado.app.model.xbs.net.XbsResponseProcessor
import io.legado.app.model.xbs.net.XbsUrlResolver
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
    /** 多页聚合状态机（目录/正文翻页）。默认实现见 [XbsPaginationImpl]。 */
    private val pagination: XbsPagination = XbsPaginationImpl(),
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
            val fetched = fetchDocument(section, params, report, STAGE_SEARCH)
            val parseParams = params.withResponseUrl(fetched.responseUrl)
            XbsSearchResult(
                items = parseList(fetched.doc, section, parseParams, report, STAGE_SEARCH),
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
            val fetched = fetchDocument(section, params, report, STAGE_WORLD)
            val parseParams = params.withResponseUrl(fetched.responseUrl)
            XbsSearchResult(
                items = parseList(fetched.doc, section, parseParams, report, STAGE_WORLD),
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
            // 第 3 参 `result` 是 `requestInfo` 脚本的「上游地址」：番茄详情页直接
            // `'…?book_id=' + result` 拼 URL（`queryInfo` 它不看）。不传就是空 id，
            // 接口返回 92 字节的错误 JSON —— 详情与后续目录全空。
            result = inputUrl,
        )
        return try {
            val fetched = fetchDocument(section, params, report, STAGE_DETAIL)
            val parseParams = params.withResponseUrl(fetched.responseUrl)
            // 详情页的所有字段都在文档根上求值（没有 list 一说）
            val fields = parseFields(fetched.doc, fetched.doc, section, parseParams)
            val parsed = applyJsParser(
                section, parseParams,
                if (fields.isEmpty()) fetched.doc.raw() else fields,
                report, STAGE_DETAIL,
            )
            XbsDetailResult(
                book = dictOf(parsed) ?: fields,
                report = report.collectFallback(),
            )
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            XbsDetailResult(emptyMap(), report.collectFallback())
        }
    }

    // ── 目录 ────────────────────────────────────────────────────────────

    /**
     * 目录抓取，**含多页聚合**（对位 iOS `XBSActionPipeline.pageLoop`，`:190-317`）。
     *
     * 语料实测：95txt / cuoceng / wcshuba 的 `chapterList` 都配了
     * `moreKeys.maxPage`（8 / 10 / 10）且都有 `nextPageUrl` 规则。
     * 只抓第一页的结果是「目录只有前 80 章」，用户翻到后面就是空的 —— 这是本方法必须循环的原因。
     *
     * ## 页码怎么往下走
     *
     * 三类源的 `nextPageUrl` 都是 `XPath||@js:` 双分支，`@js:` 分支用
     * `params.responseUrl` 里的页码与取到的候选地址比大小，决定要不要翻页。所以：
     * - 页码**不进 URL 模板**，推进靠「把上一页算出的 `nextPageUrl`（补成绝对地址）喂成下一页的
     *   `queryInfo.url` / `responseUrl`」，正好对上 `requestInfo` 规则里
     *   「先读 `params.queryInfo.url`、没有再退回 `params.responseUrl`」的写法；
     * - 若下一页地址没换成，`requestInfo` 会退回同一个 URL，翻页退化成重复请求，
     *   所以「本页与上一页完全相同」必须先判。
     *
     * ## 终止条件交给 [XbsPagination] 的状态机
     *
     * 五个终止条件（空白地址 / `#` 哨兵 / 重复页 / `maxPage` / 50 页硬上限）在
     * [io.legado.app.model.xbs.net.XbsPaginationImpl] 里实现并单测，本方法只负责
     * 「按页重组请求」与「合并去重」。`maxPage` 没配时**默认 1**（iOS 二进制行为，
     * `XBSResponseParser.swift:130` 对目录/正文写 `maxPage = moreKeys.maxPage ?? 1`）：
     * 很多源目录页的「下一页」其实指向下一本书，按 50 页硬翻会把别人的目录抓进来。
     */
    override suspend fun chapterList(
        source: XbsSourceConfig,
        inputUrl: String,
        book: XbsBookDict,
    ): XbsChapterListResult {
        val report = XbsRunReport()
        val section = source.section(XbsAction.ChapterList)
        val host = source.host()
        val maxPage = maxPageOf(section).coerceAtMost(XbsPaginationImpl.HARD_PAGE_LIMIT)
        // 用 LinkedHashMap 而不是 MutableList：页与页之间常有重叠条目（源把上一页末尾也印在
        // 下一页开头）。按地址去重、但**保留首次出现的顺序**，目录顺序不能乱。
        val chapters = LinkedHashMap<String, XbsChapterItem>()
        var pages = 0
        var currentUrl = inputUrl
        var previousPage: List<XbsChapterItem> = emptyList()
        var pageItems: List<XbsChapterItem> = emptyList()
        var lastNextPageUrl: String? = null
        val outcome = try {
            pagination.collect(
                maxPage = maxPage,
                fetchPage = { page ->
                    pages = page
                    val params = XbsJsParams.of(
                        configJson = section.configJson(),
                        queryInfoJson = queryInfoOf(currentUrl),
                        lastResponseJson = lastNextPageUrl?.let {
                            lastResponseOf(nextPageUrl = it, count = previousPage.size)
                        },
                        responseUrl = currentUrl,
                        bookJson = bookJsonOf(book),
                        // 与详情同理：目录的 `requestInfo` 常写 `'?bookId=' + result`。
                        result = currentUrl,
                    )
                    val fetched = try {
                        fetchDocument(section, params, report, "$STAGE_TOC:$page")
                    } catch (e: XbsActionException) {
                        // 第 1 页失败就是真失败（书源不可用），照旧抛；
                        // 第 2 页起失败只把聚合停在这里 —— 已经抓到的章节是有效数据，
                        // 为了后面某一页的 403/超时把整个目录判成「无法显示」，
                        // 表现就是「目录空白」，比少几章严重得多。
                        if (page <= 1) throw e
                        report.error("$STAGE_TOC:第 $page 页失败，已保留前 ${page - 1} 页：${e.message}")
                        pageItems = emptyList()
                        return@collect ""
                    }
                    val parseParams = params.withResponseUrl(fetched.responseUrl)
                    pageItems = parseList(fetched.doc, section, parseParams, report, "$STAGE_TOC:$page")
                        .mapNotNull { toChapterItem(it) }
                    if (pageItems.isEmpty()) {
                        // 空页 = 源已经到底（或这一页被拦了）。再往下翻只会把同样内容再请求一遍，
                        // 而且会给「目录一路请求到 maxPage」这种事故续命。
                        report.step("$STAGE_TOC:page=$page 没有章节，停止聚合")
                        return@collect ""
                    }
                    // 空串 = 没有下一页（规则没配 / XPath 落空 / 脚本自己返回空）。
                    rules.evaluateNextPageUrl(fetched.doc, fetched.doc, section, parseParams)
                        ?.trim().orEmpty()
                },
                merge = { _, nextPageUrl ->
                    // 本页与上一页完全相同 = 源没真的翻页（地址没换 / XPath 落空），
                    // 再翻下去就是重复请求同一个地址，直接判终止。
                    val duplicated = pageItems.isNotEmpty() && pageItems == previousPage
                    if (!duplicated) {
                        pageItems.forEach { chapter ->
                            // 去重键**必须**是「标题 + 地址」二元组，不能只用地址：
                            // 95txt 真机目录里第 79/80 章共用同一个 `527990220.html`
                            // （89/90、84/85 也是），只按地址去重会把这几章直接丢掉；
                            // 反过来只按标题去重，同名不同书的「第1章」也会被折叠。
                            val key = chapter.title + '\u0000' + chapter.url
                            if (!chapters.containsKey(key)) chapters[key] = chapter
                        }
                        previousPage = pageItems
                        lastNextPageUrl = nextPageUrl?.takeIf { it.isNotEmpty() }
                        currentUrl = XbsUrlResolver.fullUrl(host, nextPageUrl.orEmpty())
                    }
                    !duplicated
                },
            )
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            XbsPaginationOutcome.Cancelled
        }
        report.step("$STAGE_TOC:pages=$pages outcome=$outcome chapters=${chapters.size}")
        return XbsChapterListResult(
            chapters = chapters.values.toList(),
            report = report.collectFallback(),
        )
    }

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
        // 页数上限取「调用方给的」与「源自己声明的 `moreKeys.maxPage`」的较小值。
        // 后者没配按 1（iOS 二进制行为，`XBSResponseParser.swift:130`）：正文页的「下一页」
        // 很多是指向下一章，按调用方的 50 页硬翻会把 50 个章节串成一章（番茄这类
        // `nextPageUrl` 恒返回非空、`maxPage: 2` 的两段式协议源尤其明显）。
        val limit = minOf(maxPageCount.coerceIn(1, MAX_CONTENT_PAGES), maxPageOf(section))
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
                // `params.pageIndex` 必须给：香色的正文按页区分协议（番茄第 1 页是
                // `POST registerkey` 登记设备、第 2 页才签名取正文），写成 undefined 会让
                // `params.pageIndex == 1` 恒假，第 1 页就落进「已登记」分支。
                pageIndex = page,
                queryInfoJson = queryInfoOf(next),
                lastResponseJson = if (bodies.isEmpty()) null else lastResponseOf(lastContent, lastNext),
                responseUrl = next,
                bookJson = bookJsonOf(book),
                chapterVariablesJson = chapterVariablesOf(chapterVariables),
                // 正文的 `requestInfo` 写 `'?itemId=' + result` 的源同样只认这一条。
                result = next,
            )
            val fetched = try {
                fetchDocument(section, params, report, "$STAGE_CONTENT:$page")
            } catch (e: XbsJsFallbackRequiredException) {
                report.jsFallbackReason = e.reason
                break
            }
            val parseParams = params.withResponseUrl(fetched.responseUrl)
            if (page == 1) {
                val parsedTitle = rules.evaluateField(
                    fetched.doc, fetched.doc, "title", section, parseParams, XbsParsePhase.Parse1,
                )
                if (parsedTitle.isNotEmpty()) firstTitle = parsedTitle
            }
            // 配了 JSParser 的源，正文**必须走 Parse1**：脚本要拿 `result.content` 里的 HTML 标签
            // 做正则提取（`SPEC:1552` 陷阱 9），先剥标签等于毁掉它的输入。
            // 没配 JSParser 才走 evaluateContent（Parse2，直接给出可排版的纯文本）。
            val hasJsParser = rules.hasJsParser(section)
            val rawContent = if (hasJsParser) {
                rules.evaluateField(
                    fetched.doc, fetched.doc, XbsNormalRuleKeys.CONTENT, section, parseParams,
                    XbsParsePhase.Parse1,
                )
            } else {
                rules.evaluateContent(fetched.doc, fetched.doc, section, parseParams)
            }
            val docNext = rules.evaluateNextPageUrl(fetched.doc, fetched.doc, section, parseParams)
                .orEmpty()
            // parse1：与 iOS 同形 —— 正文动作的 parse1 是「字段字典」，JSParser 从中读 result.content。
            val parse1 = linkedMapOf<String, Any?>(
                XbsNormalRuleKeys.CONTENT to rawContent,
                "title" to firstTitle,
                XbsNormalRuleKeys.NEXT_PAGE_URL to docNext,
            )
            val after = applyJsParser(section, parseParams, parse1, report, "$STAGE_CONTENT:$page")
            // JSParser 返回字符串 → 直接就是正文（番茄这类清洗型脚本）；
            // 返回字典 → 取里面的 content（键名归一仍在上层映射，这里只取值）。
            bodies.add(contentOf(after, rawContent))
            lastContent = bodies.last()
            lastNext = nextPageUrlOf(after) ?: docNext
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
    ): XbsFetchedDocument {
        val spec = try {
            requestInfo.buildRequestInfo(section, params)
        } catch (e: Exception) {
            throw XbsActionException("$stage: 构造请求失败：${e.message}", e)
        }
        // 请求形态进报告：XBS 的正文常常是「POST + 自定义 body + 签名头」的多段协议，
        // 只记「发了请求」在排查时等于没记 —— 服务端回一个十几字节的错误 JSON 时，
        // 唯一能分辨的是 method / url 尾部 / body 长度 / 头数量。
        report.step(
            "$stage:request:${spec.method} body=${spec.body?.length ?: 0} " +
                "h=${spec.httpHeaders.size} ${spec.url.take(150)}"
        )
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
        // 文本一律从 `raw.text` 取：处理器对所有文本类格式都会回填它。
        // **不要**退回 `processed.toString()` —— 那是节点/文档对象的默认 toString，
        // 混淆后的 release 包会得到 `nq.c@a08623` 这种串，然后被当成响应体继续往下解析，
        // 报错点飘到几层之外。
        val text = if (processed is String) processed else raw.text
        report.step("$stage:decoded:${text.length}")
        if (text.length <= SMALL_RESPONSE_CHARS) {
            // 小响应基本都是错误体（`{"code":-1}` 这类），原文进报告才能判断是签名、
            // 参数还是设备登记没生效。
            report.step("$stage:text=${text.replace('\n', ' ').take(180)}")
        }
        val doc = runCatching {
            if (spec.responseFormat == XbsResponseFormat.Json) {
                selectors.parseJson(text) as XbsDocument
            } else {
                selectors.parseHtml(text)
            }
        }.getOrElse { throw XbsActionException("$stage: 文档解析失败：${it.message}", it) }
        // **真实响应地址**（跟随重定向后的最终地址）必须一路传给解析规则：源的
        // `nextPageUrl` 的 `@js:` 分支靠它取页码，给逻辑入口地址会让翻页静默停在第 1 页
        // （见 [XbsJsParams.withResponseUrl]）。
        return XbsFetchedDocument(doc, raw.url.ifBlank { spec.url })
    }

    /** 一次抓取的两件产物：解析好的文档，以及**真实请求到的地址**（可能被重定向改写）。 */
    private class XbsFetchedDocument(
        val doc: XbsDocument,
        val responseUrl: String,
    )

    // ── 内部：列表 → 字典列表 ───────────────────────────────────────────

    private suspend fun parseList(
        doc: XbsDocument,
        section: XbsSection,
        params: XbsJsParams,
        report: XbsRunReport,
        stage: String,
    ): List<XbsBookDict> {
        val parse1 = parse1OfList(doc, section, params, report, stage)
        val effective = applyJsParser(section, params, parse1, report, stage)
        return itemsOf(effective, stage, report)
    }

    /**
     * 列表动作的 parse1（`XBSResponseParser.swift:81-154`）。
     *
     * 三种形状：
     * - 配了 `list`：`{list: [每项的 23 键字典], nextPageUrl?: …}`；
     * - 只配了 `JSParser` / 什么字段都没配：**原始响应文本**（`hasFieldRules` 为假时
     *   iOS 直接跳过 parse1，`SPEC:915`）——脚本自己解析整段；
     * - 配了字段但没有 `list`：也回落原始文本（详情类动作由 `parseFields` 处理，不走这里）。
     *
     * `nextPageUrl` 一并放进 parse1 是刻意的：分组目录的 JSParser 要靠它决定卷与卷的衔接。
     */
    private suspend fun parse1OfList(
        doc: XbsDocument,
        section: XbsSection,
        params: XbsJsParams,
        report: XbsRunReport,
        stage: String,
    ): Any? {
        val listRule = section.rule(XbsNormalRuleKeys.LIST)
        val hasFieldRules = listRule != null ||
            section.rule(XbsNormalRuleKeys.CONTENT) != null ||
            XbsNormalRuleKeys.ALL.any { section.rule(it) != null }
        if (!hasFieldRules) {
            report.step("$stage:parse1=raw")
            return doc.raw()
        }
        if (listRule.isNullOrEmpty()) {
            if (rules.hasJsParser(section)) {
                // 只有 JSParser 的源：把整段响应交给脚本，不要在这里抛「没配 list」
                report.step("$stage:parse1=raw")
                return doc.raw()
            }
            throw XbsActionException("$stage: 源没有配置 ${XbsNormalRuleKeys.LIST} 规则")
        }
        // 节点**只能**从 evaluateNodes 出来：路径求值在离开 path 阶段前就把命中归一成字符串
        // （iOS `valueForPath` 语义），普通 evaluate 再也不会吐节点。
        val nodes = rules.evaluateNodes(doc, doc, listRule, section, params)
        report.step("$stage:items=${nodes.size}")
        val list = nodes.map { node -> parseFields(doc, node, section, params) }
            .filter { it.isNotEmpty() }
        val out = LinkedHashMap<String, Any?>()
        out[XbsNormalRuleKeys.LIST] = list
        rules.evaluateNextPageUrl(doc, doc, section, params)?.let {
            out[XbsNormalRuleKeys.NEXT_PAGE_URL] = it
        }
        return out
    }

    /**
     * 有 `JSParser` 就跑它，返回值取代 parse1（`XBSResponseParser.swift:43-51`）。
     *
     * 没配 JSParser 时**原样返回 parse1** —— 这是「没有 JSParser 的源行为完全不变」的实现保证：
     * 一条分支都不多走，连 `report.step` 都不多记。
     *
     * 脚本跑不了（Rhino 不支持 / 需要 V8 而逃生通道没接）时**保留 parse1 继续**而不是整页报废：
     * 少了后处理最坏是数据不全，整页报错则是「这个源不能用」，前者可以修，后者只能换源。
     * 原因写进报告，用户与日志都看得见。
     */
    private suspend fun applyJsParser(
        section: XbsSection,
        params: XbsJsParams,
        parse1: Any?,
        report: XbsRunReport,
        stage: String,
    ): Any? {
        if (!rules.hasJsParser(section)) return parse1
        return try {
            val after = rules.evaluateJsParser(section, params, parse1)
            report.step("$stage:jsParser=${after?.javaClass?.simpleName ?: "null"}")
            after ?: parse1
        } catch (e: XbsJsFallbackRequiredException) {
            report.jsFallbackReason = e.reason
            report.error("$stage: JSParser 未能执行：${e.reason}")
            parse1
        }
    }

    /** 从 JSParser/parse1 的返回值里取列表：字典取 `list` 键，直接是数组就用数组。 */
    private fun itemsOf(value: Any?, stage: String, report: XbsRunReport): List<XbsBookDict> {
        val raw: Any? = if (value is Map<*, *>) value[XbsNormalRuleKeys.LIST] else value
        val list = raw as? List<*> ?: run {
            report.step("$stage:list=absent")
            return emptyList()
        }
        val items = list.mapNotNull { dictOf(it) }
        // 层数太多时「拿到 list 却只剩 0 条」是最难查的一种：脚本回的对象里带嵌套数组/对象，
        // dictOf 只收标量，条目会被整条丢掉。把「原始条数 → 可用条数」记下来，一眼能看出是脚本没数据还是归一丢的。
        report.step("$stage:list=${list.size}->${items.size}")
        return items
    }

    /**
     * 扁平化成 [XbsBookDict]（`Map<String, String>`）。
     *
     * 只收标量：JS 返回的对象里可能带嵌套字典/数组（番茄的 `intro` 偶尔是对象），
     * 塞进 `Map<String,String>` 只能 `toString()` 出一串调试文本，宁可不放。
     */
    private fun dictOf(value: Any?): XbsBookDict? {
        val map = value as? Map<*, *> ?: return null
        val out = LinkedHashMap<String, String>()
        map.forEach { (k, v) ->
            val key = k?.toString() ?: return@forEach
            when (v) {
                null -> Unit
                is String -> out[key] = v
                is Number, is Boolean -> out[key] = v.toString()
                else -> Unit
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    /** JSParser 返回字符串就直接当正文；返回字典则取 `content`；其余回落 parse1 的正文。 */
    private fun contentOf(value: Any?, fallback: String): String = when (value) {
        is String -> value
        is Map<*, *> -> value[XbsNormalRuleKeys.CONTENT] as? String ?: fallback
        else -> fallback
    }

    private fun nextPageUrlOf(value: Any?): String? {
        val map = value as? Map<*, *> ?: return null
        return (map[XbsNormalRuleKeys.NEXT_PAGE_URL] as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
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

    /**
     * 一个列表项 → 一个目录项。
     *
     * `title` / `bookName` 与 `url` / `detailUrl` 两套键名都要认：香色源两种写法都有，
     * 少认一个就是「目录只有一半条目」。
     */
    private fun toChapterItem(item: XbsBookDict): XbsChapterItem? {
        val title = item["title"] ?: item["bookName"] ?: return null
        val url = item["url"] ?: item["detailUrl"] ?: ""
        return XbsChapterItem(title = title, url = url)
    }

    /** `moreKeys.maxPage`，**没配时按 1**（iOS 二进制行为，见 [chapterList] 的终止条件 4）。 */
    private fun maxPageOf(section: XbsSection): Int {
        val raw = section.moreKeys()?.get("maxPage")?.takeIf { it.isJsonPrimitive } ?: return 1
        return runCatching { raw.asInt }.getOrDefault(1).coerceAtLeast(1)
    }

    private fun lastResponseOf(
        nextPageUrl: String,
        count: Int,
    ): String = JsonObject().apply {
        addProperty("nextPageUrl", nextPageUrl)
        addProperty("count", count)
    }.toString()

    /** 正文分页用的上一页摘要：脚本读 `params.lastResponse.nextPageUrl` 决定下一跳。 */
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

        /** 小于这个长度的响应按「错误体」处理，把原文记进报告（正常正文都是几千字符）。 */
        const val SMALL_RESPONSE_CHARS = 200

    }
}

/** 动作流水线里向上抛的业务异常（带阶段前缀，便于报告里定位卡在哪一步）。 */
class XbsActionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
