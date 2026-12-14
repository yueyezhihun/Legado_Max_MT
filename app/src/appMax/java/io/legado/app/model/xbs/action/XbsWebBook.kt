package io.legado.app.model.xbs.action

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.exception.ContentEmptyException
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.simulatedTotalChapterNum
import io.legado.app.help.book.addType
import io.legado.app.help.book.removeAllBookType
import io.legado.app.help.source.exploreInfoMapList
import io.legado.app.help.source.getBookType
import io.legado.app.model.Debug
import io.legado.app.model.xbs.XbsFeature
import io.legado.app.model.xbs.contract.XbsBookDict
import io.legado.app.model.xbs.contract.XbsKernelExecuting
import io.legado.app.model.xbs.contract.XbsRunReport
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.model.xbs.net.XbsUrlResolver

/**
 * XBS 源在 Legado 业务入口上的适配层（[io.legado.app.model.xbs.contract.XbsActionMappingLayer] 的实现）。
 *
 * ## 它解决什么问题
 *
 * 内核只认「书字典」（[XbsBookDict]，键名由书源规则决定）与 [XbsRunReport]，
 * **不认 Room 实体**。把 `SearchBook` / `Book` / `BookChapter` 拖进契约层会让内核
 * 再也无法在纯 JVM 单测里跑（`app/src/test` 没有 Robolectric）。所以这层只做三件事：
 *
 * 1. **键名归一**：香色用 `bookName` / `detailUrl` / `desc` / `lastChapterTitle`，
 *    Legado 用 `name` / `bookUrl` / `intro` / `latestChapterTitle`；
 * 2. **相对地址补全**：章节链接、封面常是相对路径，Legado 全链路按绝对地址走；
 * 3. **缓存与日志**：正文保存、`Debug` 调试日志、失败时把 `XbsRunReport` 里的步骤与错误带出去。
 *
 * ## 一条容易写错的地方
 *
 * 判失败**不能只看列表是否为空**。XBS 的失败大多是静默的（规则求值落空、XPath 没命中），
 * 所以这里在列表为空且 `report.errors` 非空时把错误原文抛出去 —— 否则用户只会看到
 * 「搜不到书」，而我们自己也无法区分「源坏了」与「内核没实现」。
 */
object XbsWebBook {

    /** 一次搜索。`filter` 与声明式书源一致，供「精准搜索」二次过滤。 */
    suspend fun searchAwait(
        source: BookSource,
        key: String,
        page: Int? = 1,
        filter: ((name: String, author: String, kind: String?) -> Boolean)? = null,
    ): ArrayList<SearchBook> {
        val config = configOf(source)
        val host = config.host()
        val result = kernel().search(config, key, page ?: 1)
        Debug.log(source.bookSourceUrl, result.report.describe("search"), state = 10)
        val books = ArrayList<SearchBook>(result.items.size)
        result.items.forEach { dict ->
            val book = dict.toSearchBook(source, host)
            if (book == null) {
                AppLog.put("XBS 搜索结果缺少 bookName/detailUrl，已丢弃：$dict")
                return@forEach
            }
            books.add(book)
        }
        if (filter != null) books.removeAll { !filter(it.name, it.author, it.kind) }
        throwIfSilentlyEmpty(source, "搜索", result.items, result.report)
        Debug.log(source.bookSourceUrl, "◇XBS 源搜索完成，共${books.size}条")
        return books
    }

    /**
     * 发现页（`bookWorld`）。
     *
     * `url` 是导入时由 [XbsExploreSynthesizer.exploreUrlJson] 合成进 `exploreUrl` 的分类伪协议，
     * 一路由 `WebBook.exploreBookAwait` 原样传下来；用户的筛选芯片选择在
     * `exploreInfoMapList[sourceUrl]` 里（Legado 的发现页自己维护），这里只读不写。
     *
     * 只有**分类**走 url，页码走 `page`：香色 `bookWorld` 的翻页是 `params.pageIndex`，
     * 由内核负责，url 里不带页码，这样用户切分类时不会残留上一页。
     */
    suspend fun exploreAwait(
        source: BookSource,
        url: String,
        page: Int? = 1,
    ): ArrayList<SearchBook> {
        val config = configOf(source)
        val ui = XbsExploreSynthesizer.build(config)
            ?: throw NoStackTraceException("该 XBS 源没有发现页分类（bookWorld 为空）")
        val category = XbsExploreSynthesizer.categoryOf(url)
            ?: throw NoStackTraceException("无法识别的发现页地址：$url")
        if (category !in ui.categories) {
            throw NoStackTraceException("源里没有发现页分类「$category」")
        }
        val infoMap = exploreInfoMapList[source.bookSourceUrl]
        val chosen = ui.filterGroups.associate { group -> group.key to infoMap?.get(group.key) }
        val args = XbsExploreSynthesizer.resolveWorldArgs(ui, category, chosen)
        val host = config.host()
        val result = kernel().bookWorld(
            source = config,
            category = category,
            filterValue = args.filterValue,
            filters = args.filters,
            page = page ?: 1,
        )
        Debug.log(source.bookSourceUrl, result.report.describe("bookWorld"), state = 10)
        val books = ArrayList<SearchBook>(result.items.size)
        result.items.forEach { dict ->
            val book = dict.toSearchBook(source, host)
            if (book == null) {
                AppLog.put("XBS 发现页结果缺少 bookName/detailUrl，已丢弃：$dict")
                return@forEach
            }
            books.add(book)
        }
        throwIfSilentlyEmpty(source, "发现页", result.items, result.report)
        Debug.log(source.bookSourceUrl, "◇XBS 源发现页完成，共${books.size}条")
        return books
    }

    /**
     * 按当前阅读进度回填 [Book] 的目录摘要字段（对位 `JsSourceBook.updateChapterSummary`）。
     *
     * 三个字段缺一不可，缺哪个就有一处界面是空的：
     * - `totalChapterNum`：阅读界面与目录的「共 N 章」，**为 0 时目录直接空白**；
     * - `latestChapterTitle`：书架/详情页的「最新章节」，也用来判断是否有更新；
     * - `durChapterTitle`：目录里当前阅读位置的高亮标题。
     *
     * 标题一律走 [BookChapter.getDisplayTitle]，与声明式书源用同一套替换规则/简繁处理，
     * 否则同一本书在 XBS 源与规则源下显示的名字会不一样。
     */
    private fun updateChapterSummary(book: Book, chapters: List<BookChapter>) {
        val replaceRules = ContentProcessor.get(book).getTitleReplaceRules()
        val replaceBook = book.toReplaceBook()
        val useReplace = book.getUseReplaceRule()
        book.totalChapterNum = chapters.size
        book.durChapterTitle = chapters.getOrElse(book.durChapterIndex) { chapters.last() }
            .getDisplayTitle(replaceRules, useReplace, replaceBook = replaceBook)
        book.latestChapterTitle = chapters
            .getOrElse(book.simulatedTotalChapterNum() - 1) { chapters.last() }
            .getDisplayTitle(replaceRules, useReplace, replaceBook = replaceBook)
    }

    /** 详情：补齐书名/作者（受 `canReName` 控制）、简介、封面、字数、最新章节。 */
    suspend fun getBookInfoAwait(
        source: BookSource,
        book: Book,
        canReName: Boolean,
    ): Book {
        // 规则源在详情里会先 removeAllBookType() 再按书源类型补齐；XBS 走同口径，
        // 否则书架上的类型标记会停留在推导出来的旧值。
        book.removeAllBookType()
        book.addType(source.getBookType())
        val config = configOf(source)
        val host = config.host()
        val result = kernel().bookDetail(config, book.bookUrl, book.toXbsDict())
        Debug.log(source.bookSourceUrl, result.report.describe("detail"), state = 20)
        if (result.book.isEmpty()) {
            throwIfSilentlyEmpty(source, "详情", emptyList<Any>(), result.report)
            return book
        }
        book.applyDetail(result.book, host, canReName)
        return book
    }

    /** 目录。返回 `Result` 与其它入口保持一致：调用方都按 `Result` 处理，抛异常会绕过它们的错误分支。 */
    suspend fun getChapterListAwait(
        source: BookSource,
        book: Book,
    ): Result<List<BookChapter>> {
        return runCatching {
            val config = configOf(source)
            val tocUrl = book.tocUrl.ifBlank { book.bookUrl }
            val result = kernel().chapterList(config, tocUrl, book.toXbsDict())
            Debug.log(source.bookSourceUrl, result.report.describe("toc"), state = 30)
            val chapters = result.chapters.mapIndexed { index, item ->
                BookChapter(
                    // 章节地址**按源给的原文存**，不在这里补成绝对地址：这个值只会被原样
                    // 传回内核当 `params.queryInfo.url`，而源自己的 `requestInfo` 才决定怎么拼
                    // （95txt 写 `if (u.indexOf('http') !== 0) u = host + u`，番茄直接把整串当 id 用）。
                    // 提前补绝对地址会让番茄拿到 `https://…/7229…`、拼出 `item_id=https%3A…`，
                    // 接口只回一个十几字节的错误 JSON —— 正文永远为空。
                    url = item.url,
                    title = item.title,
                    index = index,
                    baseUrl = tocUrl,
                    bookUrl = book.bookUrl,
                )
            }
            if (chapters.isEmpty()) {
                throwIfSilentlyEmpty(source, "目录", result.chapters, result.report)
                throw NoStackTraceException("目录为空")
            }
            // 目录拿到了还不够：Legado 的阅读界面按 `book.totalChapterNum` 决定「有几章」，
            // 不在这里回填就是「日志里有 500 章、点开目录一片空白」——别的源类型
            // （[io.legado.app.model.jsSource.JsSourceBook]、声明式书源、本地书）都在各自
            // 适配层里做了这件事，XBS 这条链路此前漏了。
            updateChapterSummary(book, chapters)
            chapters
        }
    }

    /** 正文。多页合并已在核心里做完，这里只补「空正文」判定与缓存。 */
    suspend fun getContentAwait(
        source: BookSource,
        book: Book,
        chapter: BookChapter,
        needSave: Boolean = true,
    ): String {
        if (chapter.isVolume && chapter.url.startsWith(chapter.title)) {
            Debug.log(source.bookSourceUrl, "⇒XBS 一级目录正文不解析")
            return ""
        }
        val config = configOf(source)
        val result = kernel().chapterContent(
            source = config,
            inputUrl = chapter.url,
            chapterTitle = chapter.title,
            maxPageCount = MAX_CONTENT_PAGES,
            book = book.toXbsDict(),
        )
        Debug.log(source.bookSourceUrl, result.report.describe("content"), state = 40)
        val content = result.content
        if (!chapter.isVolume && content.isBlank()) {
            throwIfSilentlyEmpty(source, "正文", emptyList<Any>(), result.report)
            throw ContentEmptyException("正文为空")
        }
        Debug.log(source.bookSourceUrl, content, state = 40)
        if (needSave) BookHelp.saveContent(source, book, chapter, content)
        return content
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    private fun kernel(): XbsKernelExecuting = XbsKernelProvider.kernel

    /**
     * `xbsRaw` → 类型化源视图。**解析失败要抛业务异常**：走到这一步说明导入期已经接受过这个源，
     * 此刻解析不出来是内核的 bug，静默返回空会让用户以为「这个源没书」。
     */
    private fun configOf(source: BookSource): XbsSourceConfig {
        // 五个公开入口（搜索/发现/详情/目录/正文）都从这里拿 config，门禁放这里就全覆盖了。
        XbsFeature.requireEnabled()
        val raw = source.xbsRaw
        if (raw.isNullOrBlank()) {
            throw NoStackTraceException("该源没有 XBS 原文（xbsRaw 为空），无法执行内核")
        }
        return XbsSourceConfig.fromRaw(raw)
    }

    /**
     * 静默失败的可见化。
     *
     * 条件刻意收窄：**只有「结果空 且 报告里有错误」才抛**。
     * 结果是空但没有错误是合法情形（例如真的搜不到这本书），抛出去会让正常搜索变成崩溃。
     */
    private fun throwIfSilentlyEmpty(
        source: BookSource,
        stage: String,
        result: Any?,
        report: XbsRunReport,
    ) {
        val empty = when (result) {
            null -> true
            is Collection<*> -> result.isEmpty()
            else -> false
        }
        if (!empty || report.errors.isEmpty()) return
        val detail = report.describe(stage)
        AppLog.put("XBS $detail")
        throw NoStackTraceException("XBS 源执行失败：$detail")
    }

    /** 报告 → 一行可读文本（进调试日志与异常消息）。 */
    private fun XbsRunReport.describe(stage: String): String {
        val steps = if (steps.isEmpty()) "无" else steps.joinToString(" → ")
        val errors = if (errors.isEmpty()) "" else "；错误：${errors.joinToString("；")}"
        val fallback = jsFallbackReason?.let { "；JS 降级：$it" }.orEmpty()
        return "[$stage] 步骤：$steps$errors$fallback"
    }

    /** 香色键名 → [SearchBook]。缺 `bookName` 或详情地址时返回 null（该条丢弃，不影响整页）。 */
    private fun XbsBookDict.toSearchBook(source: BookSource, host: String): SearchBook? {
        val name = firstNonBlank("bookName", "title") ?: return null
        val bookUrl = firstNonBlank("detailUrl", "url") ?: return null
        return SearchBook(
            name = name,
            author = firstNonBlank("author").orEmpty(),
            bookUrl = resolve(host, bookUrl),
            kind = firstNonBlank("cat", "subTitle"),
            coverUrl = firstNonBlank("cover")?.let { resolve(host, it) },
            intro = firstNonBlank("desc"),
            wordCount = firstNonBlank("wordCount"),
            latestChapterTitle = firstNonBlank("lastChapterTitle"),
            origin = source.bookSourceUrl,
            originName = source.bookSourceName,
            originOrder = source.customOrder,
            type = source.getBookType(),
        )
    }

    /**
     * 详情字典 → [Book]。
     *
     * `canReName=false` 时**不覆盖**已有书名/作者：书架重命名过的书不能被源改回去
     * （与 `JsSourceMarshaller.mergeBookInfo` 同口径）。
     */
    private fun Book.applyDetail(dict: XbsBookDict, host: String, canReName: Boolean) {
        dict.firstNonBlank("bookName", "title")?.let { if (canReName) name = it }
        dict.firstNonBlank("author")?.let { if (canReName || author.isEmpty()) author = it }
        dict.firstNonBlank("desc")?.let { intro = it }
        dict.firstNonBlank("cover")?.let { coverUrl = resolve(host, it) }
        dict.firstNonBlank("cat", "subTitle")?.let { kind = it }
        dict.firstNonBlank("wordCount")?.let { wordCount = it }
        dict.firstNonBlank("lastChapterTitle")?.let { latestChapterTitle = it }
        dict.firstNonBlank("detailUrl", "url")?.let {
            val resolved = resolve(host, it)
            // tocUrl 只在原值缺失时补，避免把用户手动改过（或详情页跳转后）的目录地址降级
            if (bookUrl.isBlank()) bookUrl = resolved
            if (tocUrl.isBlank()) tocUrl = resolved
        }
    }

    /** [Book] → 内核的书字典（`@js` 脚本里是 `params.book`）。 */
    private fun Book.toXbsDict(): XbsBookDict = buildMap {
        put("bookName", name)
        put("name", name)
        put("author", author)
        put("bookUrl", bookUrl)
        put("tocUrl", tocUrl)
        if (kind != null) put("cat", kind!!)
        if (coverUrl != null) put("cover", coverUrl!!)
        if (intro != null) put("desc", intro!!)
        if (wordCount != null) put("wordCount", wordCount!!)
    }

    private fun XbsBookDict.firstNonBlank(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> this[key]?.takeIf { it.isNotBlank() } }

    /** 相对地址补全；绝对地址原样返回。 */
    private fun resolve(host: String, url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return trimmed
        if (!XbsUrlResolver.isRelative(trimmed)) return trimmed
        return XbsUrlResolver.fullUrl(host, trimmed)
    }

    /** 正文最多抓多少页：规格硬上限 50，与内核 `MAX_CONTENT_PAGES` 对齐。 */
    private const val MAX_CONTENT_PAGES = 50
}
