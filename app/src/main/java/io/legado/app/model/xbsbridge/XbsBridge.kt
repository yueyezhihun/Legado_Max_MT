package io.legado.app.model.xbsbridge

import android.content.Context
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.exception.NoStackTraceException

/**
 * 主源集 → XBS 内核（香色闺阁格式）的**唯一**入口。
 *
 * ## 为什么要有这一层
 *
 * XBS 内核已经按 flavor 拆到 `app/src/appMax/java`：它是私人格式的专用执行器
 * （8.4k 行主代码），对 appS / appLegacy 两个包毫无用处，没有理由让它们也背着。
 * 但主源集里的 `WebBook` / 导入器 / `App` 必须**三份包都能编译**，所以：
 *
 * - 接口在**主源集**（[XbsBridge]），调用点只认接口；
 * - 实现放在 `src/appMax`（[XbsBridgeImpl]），另外两个 flavor 的
 *   `XbsBridgeFactory.create()` 直接返回 `null`；
 * - [XbsApi] 负责「有实现就转调、没有就给出可读错误」。
 *
 * ## 一条纪律
 *
 * 主源集里**不许**出现 `io.legado.app.model.xbs.*` 的任何引用（除本文件的接口方法签名）。
 * 一旦有人图省事直接 import 内核类，appS / appLegacy 立刻编译不过 —— 这是故意的：
 * 让错误在编译期出现，而不是发布三个包以后才发现其中一个少东西。
 */
interface XbsBridge {

    // ── 五个动作 ────────────────────────────────────────────────────────

    suspend fun search(
        source: BookSource,
        key: String,
        page: Int?,
        filter: ((name: String, author: String, kind: String?) -> Boolean)?,
    ): ArrayList<SearchBook>

    suspend fun explore(source: BookSource, url: String, page: Int?): ArrayList<SearchBook>

    suspend fun bookInfo(source: BookSource, book: Book, canReName: Boolean): Book

    suspend fun chapterList(source: BookSource, book: Book): Result<List<BookChapter>>

    suspend fun chapterContent(
        source: BookSource,
        book: Book,
        chapter: BookChapter,
        needSave: Boolean = true,
    ): String

    // ── 启动期接线 ──────────────────────────────────────────────────────

    /** 绑定 V8 逃生通道用的 Context（`@js` 规则降级）。 */
    fun bindJsFallback(context: Context)

    /** 补齐历史导入源的发现页元数据（导入流程早于本功能时 `exploreUrl` 是空的）。 */
    suspend fun refreshExploreMetadata()

    // ── 导入 ────────────────────────────────────────────────────────────

    /** 头部字节像不像 `.xbs`（XXTEA 容器）。没有内核时恒 `false`，让文件按「非文本」报错。 */
    fun looksLikeXbs(bytes: ByteArray): Boolean

    /**
     * 解一份 `.xbs` 成若干书源。
     *
     * @throws Exception 解不开（格式/长度校验失败）。调用方统一翻成用户可读的一句话。
     */
    fun importSources(bytes: ByteArray): List<BookSource>
}

/**
 * 主源集访问内核的唯一门面。
 *
 * 三个 flavor 各有一个 `XbsBridgeFactory`（同 FQN，只在各自源码集里存在），
 * 所以这里**不需要反射**，也不会出现「运行时才找不到实现」。
 */
object XbsApi {

    private val bridge: XbsBridge? by lazy {
        runCatching { XbsBridgeFactory.create() }.getOrNull()
    }

    /** 当前安装包是否带 XBS 内核。 */
    val available: Boolean
        get() = bridge != null

    /** 直接拿实现（可能为 `null`，调用方自己决定降级行为）。 */
    val impl: XbsBridge?
        get() = bridge

    /** 拿实现，拿不到就抛一条用户看得懂的错误。 */
    fun require(): XbsBridge = bridge ?: throw NoStackTraceException(
        "当前安装包不包含 XBS（香色闺阁）实验能力"
    )

    /** 头部像不像 `.xbs`；没有内核时一律「不像」，让调用方走原来的文本/二进制分支。 */
    fun looksLikeXbs(bytes: ByteArray): Boolean = bridge?.looksLikeXbs(bytes) ?: false
}
