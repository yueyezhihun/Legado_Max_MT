package io.legado.app.model.xbs.contract

/**
 * XBS 执行内核的唯一目标：用香色闺阁（StandarReader 2.56.1）的语义原生执行 `.xbs` 书源，
 * **不做规则翻译**。
 *
 * 为什么不能翻译成 Legado 规则：香色源的 `@path` 或回退、1-based 斜杠 JSONPath、
 * `@js` 的第三个参数、`#` 翻页哨兵、`removeHtml` 的两阶段执行，在 Legado 那六个规则对象里
 * 没有对应位置。翻译只会得到「看起来能存、跑起来不对」的源（详见 `analysis/09-xbs-kernel.md` §4）。
 *
 * ## 本包（`model.xbs.contract`）的定位
 *
 * **接口冻结层**：只有 enum / data class / interface，没有实现，也不许 import `android.*`。
 * 理由有三条，每条都是硬约束：
 * 1. 规则层、解析层、请求层、JS 桥由不同人并行实现，签名必须先定，否则各发明一套 DTO；
 * 2. 仓库没有 Robolectric（`app/build.gradle` 只有 junit + mockk），只有零 `android.*` 的代码
 *    才能在 `./gradlew test` 里验收；
 * 3. Android 能力一律经 [XbsHostEnv] 注入，测试可换成内存实现。
 *
 * 契约逐行对位 iOS 内核的 `Core/XBSKernel/XBSKernel.swift`：`:19-25` 是 5 个 Action 枚举，
 * `:51-93` 是 `XBSKernelExecuting` 的 5 个方法签名。**签名可以加默认参数，不许改名、不许减参数。**
 */
enum class XbsAction(val id: String) {
    /**
     * 搜索。`XBSKernel.swift:20`。
     *
     * M1 里程碑（搜索可用）的动作范围是 [SearchBook] / [BookDetail] / [ChapterList]。
     */
    SearchBook("searchBook"),

    /**
     * 发现页 / 书籍世界（排行榜、分类、三层筛选）。`XBSKernel.swift:21`。
     *
     * ⚠ 排在 M3：它要 `moreKeys` 的二级字典（`分类名 -> Action`）与 `%@filter` 模板注入，
     * 1084 源里 `params.filters` 出现 1800 处，是独立一块工作量，不阻塞 M1/M2 发版。
     */
    BookWorld("bookWorld"),

    /** 详情。`XBSKernel.swift:22`。 */
    BookDetail("bookDetail"),

    /** 目录。`XBSKernel.swift:23`。 */
    ChapterList("chapterList"),

    /** 正文。`XBSKernel.swift:24`。M2 里程碑（正文可读）的动作。 */
    ChapterContent("chapterContent"),
}

/**
 * 内核内部传递的「书籍字典」。
 *
 * 刻意用 `Map<String, String>` 而不是 data class：iOS 侧 `search` / `bookDetail` 的入参与出参
 * 都是 `[String: String]`（`XBSKernel.swift:74, 81, 90` 的 `book: [String: String]`），
 * 键名由书源规则自己决定（`bookName` / `author` / `cover` / `bookUrl` / `intro` / `lastChapter` …），
 * 内核不预设集合。真正映射到 Legado 的 `SearchBook` / `Book` 由 [XbsActionMappingLayer]（T6）负责。
 */
typealias XbsBookDict = Map<String, String>

/** [XbsAction.SearchBook] 与 [XbsAction.BookWorld] 的返回值。 */
data class XbsSearchResult(
    /** 每个字典至少含 `bookName` / `author`；`bookUrl` 缺失时由调用方兜底。 */
    val items: List<XbsBookDict>,
    val report: XbsRunReport = XbsRunReport(),
)

/** [XbsAction.BookDetail] 的返回值。 */
data class XbsDetailResult(
    val book: XbsBookDict,
    val report: XbsRunReport = XbsRunReport(),
)

/** 目录项。`title` 与 `url` 都可能是空串（香色源允许 `url` 取自 `nextPageUrl` 规则）。 */
data class XbsChapterItem(
    val title: String,
    val url: String,
)

/** [XbsAction.ChapterList] 的返回值。 */
data class XbsChapterListResult(
    val chapters: List<XbsChapterItem>,
    val report: XbsRunReport = XbsRunReport(),
)

/**
 * [XbsAction.ChapterContent] 的返回值。
 *
 * [nextPageUrl] 非空表示还有下一页（正文分页），由多页聚合状态机继续抓取并合并；
 * 以 `#` 开头表示终止（香色源用 `<a href="#none">下一页</a>` 这种伪链接标尾页，
 * 见 `STANDARREADER_2561_KERNEL_SPEC.md` §450-452）。
 */
data class XbsContentResult(
    val title: String,
    val content: String,
    val nextPageUrl: String? = null,
    val report: XbsRunReport = XbsRunReport(),
)

/**
 * 一次动作的执行报告。
 *
 * 为什么要为它单独留一个类型：XBS 的失败绝大多数是**静默的**（规则求值出空串、XPath 没命中、
 * `@js` 抛了但被 catch 成空），如果只把结果往上抛，用户看到的永远是「搜不到书」，而 P2 阶段
 * 我们要靠它区分「源坏了 / 内核没实现 / 网络失败」。所以每一步都往这里记。
 */
class XbsRunReport {
    /** 已走过的关键步骤，例如 `search:request` / `search:parse` / `content:page2`。 */
    val steps: MutableList<String> = mutableListOf()

    /** 非致命错误，例如某条规则求值抛异常但整体仍可继续。 */
    val errors: MutableList<String> = mutableListOf()

    /** 命中逃生通道（Rhino 跑不动 → WebView V8）时记录原因，非空即表示走了慢路径。 */
    var jsFallbackReason: String? = null

    fun step(name: String) {
        steps.add(name)
    }

    fun error(message: String) {
        errors.add(message)
    }
}

/**
 * 内核对上层的接口，与 iOS `XBSKernelExecuting`（`XBSKernel.swift:51-93`）一一对应。
 *
 * 实现只允许有一个：`model.xbs.action.XbsKernelService`。上层（`WebBook`）只认这个接口，
 * 因此 P1 时期的 `isXbsSource()` 守卫可以逐个替换成路由，而不动 Legado 的既有分支。
 */
interface XbsKernelExecuting {

    /** 对应 `XBSKernel.swift:52-57`。 */
    suspend fun search(
        source: XbsSourceConfig,
        keyword: String,
        page: Int = 1,
    ): XbsSearchResult

    /**
     * 对应 `XBSKernel.swift:61-68`。
     *
     * @param category 选中的一级分类名（`moreKeys` 的键）。
     * @param filterValue `moreKeys.requestFilters` 里选中项的值，填进请求模板的 `%@filter`。
     * @param filters 多组筛选时各组的选择，脚本里是 `params.filters`。
     */
    suspend fun bookWorld(
        source: XbsSourceConfig,
        category: String,
        filterValue: String? = null,
        filters: Map<String, String> = emptyMap(),
        page: Int = 1,
    ): XbsSearchResult

    /** 对应 `XBSKernel.swift:70-75`。 */
    suspend fun bookDetail(
        source: XbsSourceConfig,
        inputUrl: String,
        book: XbsBookDict = emptyMap(),
    ): XbsDetailResult

    /** 对应 `XBSKernel.swift:77-82`。 */
    suspend fun chapterList(
        source: XbsSourceConfig,
        inputUrl: String,
        book: XbsBookDict = emptyMap(),
    ): XbsChapterListResult

    /**
     * 对应 `XBSKernel.swift:84-92`。
     *
     * @param maxPageCount 正文最多抓几页（iOS 侧默认取配置；内核硬上限见规格 §703 的 50 页）。
     * @param chapterVariables 章级变量，脚本里可通过 `params.chapterVariables` 读写。
     */
    suspend fun chapterContent(
        source: XbsSourceConfig,
        inputUrl: String,
        chapterTitle: String? = null,
        maxPageCount: Int = 1,
        book: XbsBookDict = emptyMap(),
        chapterVariables: Map<String, String> = emptyMap(),
    ): XbsContentResult
}

/**
 * 领域模型映射层的占位记号（T6 实现）。
 *
 * 存在的唯一目的：让 [XbsBookDict] 的注释有一个明确的「谁负责把它变成 Legado 模型」的引用目标，
 * 避免后来者以为内核直接产出 `SearchBook` / `Book`（那会把 Room 实体拖进契约层，
 * 使 T2/T3/T4/T5 无法在 JVM 单测里使用）。
 */
interface XbsActionMappingLayer
