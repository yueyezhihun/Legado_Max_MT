package io.legado.app.model.xbs.action

import com.google.gson.JsonObject
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestInfoEvaluator
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsResponseFormat
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.model.xbs.contract.XbsTransport
import io.legado.app.model.xbs.net.XbsResponseProcessor
import io.legado.app.model.xbs.rule.XbsRuleEvaluator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 目录**多页聚合**的行为钉桩（M4-2）。
 *
 * ## 为什么这组用例必须存在
 *
 * 语料里 95txt / cuoceng / wcshuba 的 `chapterList` 都配了 `moreKeys.maxPage = 8/10/10`
 * **且**都有 `nextPageUrl` 规则。内核如果只抓第一页，用户看到的就是残缺目录 ——
 * 而且这个残缺是**静默的**：没有任何报错，章节数「看起来也不少」，只有跟真站比对才发现少了。
 * 更糟的是翻页翻错方向的代价不对称：多抓几页只是慢一点，少抓一页就是用户读不到书。
 * 所以这里的每一条断言都对着「请求次数」而不是「结果非空」——「有章节」不代表翻过页。
 *
 * ## 假实现边界（刻意选择）
 *
 * 只假两样：**网络**（[ScriptedTransport] 按调用顺序发页）与 **DOM**（[ScriptedSelectorExecutor]
 * 认识夹具里的 `ITEM|` / `NEXT|` 行）。规则层用**真的** [XbsRuleEvaluator]、多页状态机用
 * 真的实现、`XbsKernelService` 也是真的 —— 把 `XbsRuleEvaluator` 也 mock 掉的话，
 * 「`nextPageUrl` 规则求值出空串」这条最容易错的路径就完全没被测到。
 *
 * 翻页靠**传输层调用次数**区分第几页，而不是让假 `requestInfo` 去解析 `params.pageIndex`：
 * 实现怎么把页码传给脚本是实现细节（`params.pageIndex` / `params.lastResponse` / `offset`
 * 都可能用），而「第几次请求」是用户可观测的事实。
 *
 * ## 语义出处
 *
 * 终止条件与默认值对位 iOS `Core/XBSKernel/Action/XBSActionPipeline.swift:190-317`：
 * `nextPageUrl` 空 → 停；`#` 开头 → 停（且**不许发第二次请求**）；本页与上页全同 → 停；
 * 配了 `maxPage` 且已到 → 停；**没配 `maxPage` 默认只抓 1 页**（不是 50 —— 50 是
 * [io.legado.app.model.xbs.net.XbsPaginationImpl.HARD_PAGE_LIMIT] 的硬上限，
 * 只在「配了 maxPage 但源无限翻页」这种异常情况下兜底，不是默认值）。
 */
class XbsChapterListPaginationTest {

    // ── ① 两页都有下一页 → 合并 + 去重 ────────────────────────────────────

    @Test
    fun `maxPage 2 且两页都有 nextPageUrl 时合并两页并按 url 去重`() = runBlocking {
        val transport = ScriptedTransport(
            listOf(
                page("第1章" to "/c/1", "第2章" to "/c/2", next = "/toc/2"),
                // 第 2 页重复了第 2 章：真站目录翻页时首尾重叠是常态
                page("第3章" to "/c/3", "第2章" to "/c/2", next = ""),
            ),
        )

        val result = kernel(transport).chapterList(source(maxPage = 2), INPUT_URL, emptyMap())

        assertEquals(
            "maxPage=2 且有 nextPageUrl，应该正好发 2 次请求；实际=${transport.calls}\n${describe(result.report)}",
            2,
            transport.calls,
        )
        assertEquals(
            "两页应合并成 3 章（4 条里 /c/2 重复），实际=${result.chapters}",
            listOf("第1章", "第2章", "第3章"),
            result.chapters.map { it.title },
        )
        assertTrue(
            "正常翻页不该有 error，实际=${result.report.errors}\n${describe(result.report)}",
            result.report.errors.isEmpty(),
        )
    }

    // ── ② nextPageUrl 为空 → 只一页 ───────────────────────────────────────

    @Test
    fun `nextPageUrl 为空时只抓一页`() = runBlocking {
        val transport = ScriptedTransport(listOf(page("第1章" to "/c/1", next = "")))

        val result = kernel(transport).chapterList(source(maxPage = 8), INPUT_URL, emptyMap())

        assertEquals("nextPageUrl 是空串，不该再发请求", 1, transport.calls)
        assertEquals(1, result.chapters.size)
    }

    // ── ③ `#` 哨兵 → 第二页一次都不请求 ───────────────────────────────────

    @Test
    fun `nextPageUrl 以 hash 开头时第二页一次都不请求`() = runBlocking {
        val transport = ScriptedTransport(
            listOf(
                page("第1章" to "/c/1", next = "#none"),
                // 备用页：真发出去就说明 `#` 判在请求之后（原生判在请求构造的上游）
                page("不该出现的第2章" to "/c/2"),
            ),
        )

        val result = kernel(transport).chapterList(source(maxPage = 8), INPUT_URL, emptyMap())

        assertEquals(
            "`#` 是尾页伪链接，必须**在发请求之前**终止；实际发了 ${transport.calls} 次：${transport.urls}",
            1,
            transport.calls,
        )
        assertEquals(
            "第 2 页的章节不许出现在结果里，实际=${result.chapters.map { it.title }}",
            listOf("第1章"),
            result.chapters.map { it.title },
        )
    }

    // ── ④ 第二页与第一页完全相同 → 停止且不重复 ───────────────────────────

    @Test
    fun `第二页与第一页完全相同则停止且不产生重复章节`() = runBlocking {
        // 源把「下一页」指向了自己（真站 404 兜底页 / 站方 bug 都会这样）
        val samePage = page("第1章" to "/c/1", "第2章" to "/c/2", next = "/toc/2")
        val transport = ScriptedTransport(listOf(samePage, samePage, samePage))

        val result = kernel(transport).chapterList(source(maxPage = 5), INPUT_URL, emptyMap())

        assertEquals(
            "第二页与第一页相同应立刻停：最多 2 次请求，实际=${transport.calls}",
            2,
            transport.calls,
        )
        assertEquals(
            "重复页不能把章节列表撑成 4 条，实际=${result.chapters.map { it.title }}",
            listOf("第1章", "第2章"),
            result.chapters.map { it.title },
        )
    }

    // ── ⑤ 没配 maxPage → 默认 1 ──────────────────────────────────────────

    @Test
    fun `没配 maxPage 时按 iOS 语义默认只抓一页`() = runBlocking {
        val transport = ScriptedTransport(
            listOf(
                page("第1章" to "/c/1", next = "/toc/2"),
                page("第2章" to "/c/2"),
            ),
        )

        val result = kernel(transport).chapterList(source(maxPage = null), INPUT_URL, emptyMap())

        assertEquals(
            "没配 moreKeys.maxPage 时默认 1 页（不是 50、也不是无限翻），实际=${transport.calls} 次：${transport.urls}",
            1,
            transport.calls,
        )
        assertEquals(listOf("第1章"), result.chapters.map { it.title })
    }

    // ── 装配 ─────────────────────────────────────────────────────────────

    private fun kernel(transport: XbsTransport): XbsKernelService {
        val selectors = ScriptedSelectorExecutor
        return XbsKernelService(
            selectors = selectors,
            transport = transport,
            responses = XbsResponseProcessor(selectors, RecordingHostEnv()),
            requestInfo = FakeRequestInfo,
            rules = XbsRuleEvaluator(selectors, SilentJsRuntime),
        )
    }

    /**
     * 目录夹具。
     *
     * `ITEM|标题|地址` 一行一条，`NEXT|地址` 一行表示 `nextPageUrl` ——
     * 这样 [ScriptedSelectorExecutor] 只需认这两种行，不必假装实现 XPath。
     */
    private fun page(vararg items: Pair<String, String>, next: String = ""): String = buildString {
        items.forEach { (title, url) -> append("ITEM|").append(title).append('|').append(url).append('\n') }
        if (next.isNotEmpty()) append("NEXT|").append(next).append('\n')
    }

    /**
     * 源配置。`maxPage = null` 表示**不写** `moreKeys.maxPage`（对应「没配」）。
     *
     * 规则用极简 XPath 只是为了配合假 DOM；真实语料是
     * `//div[@class='list']/ul/li` + `//@href||@js:…`，由 `XbsKernelE2ETest` 覆盖。
     */
    private fun source(maxPage: Int?): XbsSourceConfig {
        val section = JsonObject().apply {
            addProperty("actionID", "chapterList")
            addProperty("parserID", "DOM")
            addProperty("host", REAL_HOST)
            addProperty("responseFormatType", "html")
            // 取不到也会被 FakeRequestInfo 忽略：假实现直接返回固定 spec
            addProperty("requestInfo", "@js:return {'url': config.host + '/toc'};")
            addProperty("list", ITEM_XPATH)
            addProperty("title", TITLE_XPATH)
            addProperty("url", URL_XPATH)
            addProperty("nextPageUrl", NEXT_XPATH)
            if (maxPage != null) {
                add("moreKeys", JsonObject().apply { addProperty("maxPage", maxPage) })
            }
        }
        val wrapper = JsonObject().apply {
            add(ALIAS, JsonObject().apply { add(KEY_CHAPTER_LIST, section) })
        }
        return XbsSourceConfig.fromRaw(wrapper.toString())
    }

    private fun describe(report: io.legado.app.model.xbs.contract.XbsRunReport): String =
        "steps=${report.steps}\nerrors=${report.errors}"

    // ── 假实现 ───────────────────────────────────────────────────────────

    /**
     * 只认三种路径的假 DOM：[ITEM_XPATH] 出列表项，字段规则在该项上取 `title` / `url`，
     * [NEXT_XPATH] 出下一页地址。其余路径一律落空（真 DOM 里没命中也是空）。
     */
    private object ScriptedSelectorExecutor : XbsSelectorExecutor {
        override fun parseHtml(html: String): XbsDocument = ScriptedDocument(html)

        override fun parseJson(json: String): XbsNode =
            throw UnsupportedOperationException("本章节用例只有 HTML 轨")

        override fun jsonPath(document: XbsNode, path: String): Any? =
            throw UnsupportedOperationException("本章节用例只有 HTML 轨")
    }

    private class ScriptedDocument(private val html: String) : XbsDocument {
        private val items: List<XbsNode> = ITEM_LINE.findAll(html)
            .map { ScriptedNode(fields = mapOf(TITLE_XPATH to it.groupValues[1], URL_XPATH to it.groupValues[2])) }
            .toList()

        private val next: String = NEXT_LINE.find(html)?.groupValues?.get(1).orEmpty()

        override val isJson: Boolean = false
        override fun text(): String = html
        override fun raw(): String = html
        override fun tagName(): String = "#document"
        override fun attributes(): Map<String, String> = emptyMap()

        override fun select(xpath: String): List<XbsNode> = when (xpath) {
            ITEM_XPATH -> items
            NEXT_XPATH -> if (next.isEmpty()) emptyList() else listOf(ScriptedNode(leaf = next))
            else -> emptyList()
        }
    }

    /** 叶子节点：`leaf` 非空时 `select` 恒空（真 HTML 里 `text()` 节点也没有子节点）。 */
    private class ScriptedNode(
        private val fields: Map<String, String> = emptyMap(),
        private val leaf: String = "",
    ) : XbsNode {
        override fun text(): String = leaf.ifEmpty { fields.values.firstOrNull().orEmpty() }
        override fun raw(): String = text()
        override fun tagName(): String = "li"
        override fun attributes(): Map<String, String> = emptyMap()

        override fun select(xpath: String): List<XbsNode> {
            val value = fields[xpath] ?: return emptyList()
            return listOf(ScriptedNode(leaf = value))
        }
    }

    /** 记录调用次数与 URL：翻页断言全靠它，别改成「返回固定页」。 */
    private class ScriptedTransport(private val pages: List<String>) : XbsTransport {
        var calls = 0
            private set
        val urls = mutableListOf<String>()

        override suspend fun execute(spec: XbsRequestSpec): XbsRawResponse {
            if (calls >= pages.size) {
                // 多抓一页说明终止条件漏了。直接抛而不是复用最后一页：
                // 复用会让「无限翻页」这类 bug 变成安静的慢查询。
                throw AssertionError("第 ${calls + 1} 次请求超出脚本（只准备了 ${pages.size} 页），疑似终止条件失效")
            }
            urls.add(spec.url)
            val body = pages[calls]
            calls++
            return XbsRawResponse(
                url = spec.url,
                code = 200,
                headers = emptyMap(),
                bytes = body.toByteArray(Charsets.UTF_8),
            )
        }
    }

    private object FakeRequestInfo : XbsRequestInfoEvaluator {
        override suspend fun buildRequestInfo(section: XbsSection, params: XbsJsParams) =
            XbsRequestSpec(url = "$REAL_HOST/toc", responseFormat = XbsResponseFormat.Html)
    }

    /** 本类源没有 `@js:` 规则；被调用说明夹具写错了，宁可炸掉。 */
    private object SilentJsRuntime : XbsJsRuntime {
        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult = throw UnsupportedOperationException("目录夹具不该跑到 @js：$body")
    }

    private class RecordingHostEnv : io.legado.app.model.xbs.contract.XbsHostEnv {
        private val root = File(System.getProperty("java.io.tmpdir"), "xbs-toc-pagination")
        private val kv = HashMap<String, String>()

        override fun cacheDir(): File = root.also { it.mkdirs() }
        override fun sandboxRoot(): File = cacheDir()
        override fun log(tag: String, message: String) = Unit
        override fun kvGet(sourceKey: String, key: String): String? = kv["$sourceKey::$key"]
        override fun kvSet(sourceKey: String, key: String, value: String?) {
            if (value == null) kv.remove("$sourceKey::$key") else kv["$sourceKey::$key"] = value
        }
    }

    private companion object {
        const val ALIAS = "分页夹具源"
        const val KEY_CHAPTER_LIST = "chapterList"
        const val INPUT_URL = "https://mock.local/detail/1"
        const val REAL_HOST = "https://mock.local"

        const val ITEM_XPATH = "//item"
        const val TITLE_XPATH = "//title"
        const val URL_XPATH = "//url"
        const val NEXT_XPATH = "//next"

        val ITEM_LINE = Regex("""ITEM\|([^|\n]*)\|([^|\n]*)""")
        val NEXT_LINE = Regex("""NEXT\|([^|\n]*)""")
    }
}
