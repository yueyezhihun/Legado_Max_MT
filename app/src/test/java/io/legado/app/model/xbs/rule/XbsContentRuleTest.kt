package io.legado.app.model.xbs.rule

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsAction
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsParsePhase
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `@path:` 命中后的**归一语义**（照 iOS `XBSRuleEvaluator.swift:183-198` 的 `valueForPath`）。
 *
 * 这是 P2 端到端的生死线：95txt 每个字段都是 `//path||@js:`，如果 path 阶段把 `XbsNode`
 * 直接往下传，`@js` 的第三参就是节点对象，JS 物化层会直接拒收 —— 一条源都跑不出来。
 *
 * 归一规则（逐条对位 iOS）：
 * - `list` → 原样返回元素数组（唯一不归一成字符串的键）；
 * - 路径最后一段以 `@` 开头 → 取该属性，多命中用 `\n` 连接，空属性丢弃；
 * - `content` → `strip(raw)` 再去 `&amp;`，`<br>`/`<p>` 才会变换行；
 * - 其余 → `shouldRemoveHtml` 为真取 `text()`，否则取 `raw()`；**不再 strip**。
 */
class XbsContentRuleTest {

    // ── 归一语义 ─────────────────────────────────────────────────────────

    @Test
    fun `js third argument is a string not a node`() = runBlocking {
        // 95txt 的形状：//dl/dt/a/text()||@js:... —— 这里若给的是节点，整条源全废
        val root = FakeNode(
            rawText = "",
            hits = mapOf("//v" to listOf(FakeNode(rawText = "书名"))),
        )
        val js = RecordingJs()

        evaluator(js).evaluateField(
            root = root,
            node = root,
            key = "bookName",
            section = section(rules = mapOf("bookName" to "//v||@js:return result;")),
            params = params(),
            phase = XbsParsePhase.Parse1,
        )

        assertEquals("书名", js.lastParams?.result)
        assertTrue(js.lastParams?.result !is XbsNode)
    }

    @Test
    fun `attribute path takes the attribute value from attribute nodes`() = runBlocking {
        // `//@href` 的命中是 W3C Attr 节点：它**没有** attributes() 可查（返回空表），
        // `text()` 才是属性值本身。用 element 假节点（带 attrs 表）测这条会漏掉真 bug。
        val root = FakeNode(
            rawText = "",
            hits = mapOf(
                "//@href" to listOf(
                    FakeNode(rawText = "a"),
                    FakeNode(rawText = "b"),
                    // 空属性值的命中必须被丢掉，不能变成空串占位
                    FakeNode(rawText = ""),
                ),
            ),
        )
        val section = section(rules = mapOf("url" to "//@href"))

        assertEquals(
            "a\nb",
            evaluator().evaluateField(root, root, "url", section, params(), XbsParsePhase.Parse1),
        )
    }

    @Test
    fun `single attribute node yields its value not null`() = runBlocking {
        // 95txt 的 toc/search 全部栽在这：属性节点上按属性名查值恒为 null → url 恒为空
        val root = FakeNode(rawText = "", hits = mapOf("//@href" to listOf(FakeNode(rawText = "x"))))
        val section = section(rules = mapOf("url" to "//@href"))

        assertEquals(
            "x",
            evaluator().evaluateField(root, root, "url", section, params(), XbsParsePhase.Parse1),
        )
    }

    @Test
    fun `list key still returns element nodes`() = runBlocking {
        val first = FakeNode(rawText = "一")
        val second = FakeNode(rawText = "二")
        val root = FakeNode(rawText = "", hits = mapOf("//item" to listOf(first, second)))

        val items = evaluator().evaluateNodes(
            root, root, "//item", section(rules = mapOf("list" to "//item")), params(),
        )
        assertEquals(listOf<XbsNode>(first, second), items)
    }

    // ── 阶段与白名单 ──────────────────────────────────────────────────────

    @Test
    fun `parse1 keeps raw html so that js can still read attributes`() = runBlocking {
        val root = richChild()
        val section = section(rules = mapOf("desc" to "//v"))

        assertEquals(
            """<p>甲</p><b>乙</b>""",
            evaluator().evaluateField(root, root, "desc", section, params(), XbsParsePhase.Parse1),
        )
    }

    @Test
    fun `parse2 takes plain text for ordinary keys`() = runBlocking {
        val root = richChild()
        val section = section(rules = mapOf("desc" to "//v"))

        assertEquals(
            "甲乙",
            evaluator().evaluateField(root, root, "desc", section, params(), XbsParsePhase.Parse2),
        )
    }

    @Test
    fun `parse2 keeps raw html for keys listed in remove html keys`() = runBlocking {
        // moreKeys.removeHtmlKeys 是「保留 HTML」的白名单（名字起反了）
        val root = richChild()
        val section = section(
            rules = mapOf("desc" to "//v"),
            removeHtmlKeys = setOf("desc"),
        )

        assertEquals(
            """<p>甲</p><b>乙</b>""",
            evaluator().evaluateField(root, root, "desc", section, params(), XbsParsePhase.Parse2),
        )
    }

    @Test
    fun `content strips tags regardless of the whitelist`() = runBlocking {
        // 正文永远要清洗；白名单保护的是「字段里保留富文本」，不是正文
        val root = FakeNode(
            rawText = "",
            hits = mapOf("//v" to listOf(FakeNode(rawText = "<p>正文</p>", plainText = "正文"))),
        )
        val section = section(
            rules = mapOf("content" to "//v"),
            removeHtmlKeys = setOf("content"),
        )

        assertEquals("\n正文", evaluator().evaluateContent(root, root, section, params()))
    }

    @Test
    fun `content restores ampersand entity`() = runBlocking {
        // raw 是序列化产物，`&` 一律写成 `&amp;`；不还原会破坏媒体地址的查询参数
        val root = FakeNode(
            rawText = "",
            hits = mapOf("//v" to listOf(FakeNode(rawText = "<p>a&amp;b</p>", plainText = "a&b"))),
        )
        val section = section(rules = mapOf("content" to "//v"))

        assertEquals("\na&b", evaluator().evaluateContent(root, root, section, params()))
    }

    @Test
    fun `custom remove html regex is read from the source root`() = runBlocking {
        val root = FakeNode(
            rawText = "",
            hits = mapOf("//v" to listOf(FakeNode(rawText = "甲&nbsp;乙"))),
        )
        val custom = section(
            rules = mapOf("content" to "//v"),
            rootRules = mapOf("removeHtmlRegex" to "<zzz>"),
        )
        assertEquals("甲&nbsp;乙", evaluator().evaluateContent(root, root, custom, params()))
        assertEquals(
            "甲乙",
            evaluator().evaluateContent(
                root, root, section(rules = mapOf("content" to "//v")), params(),
            ),
        )
    }

    @Test
    fun `missing rule yields empty text`() = runBlocking {
        val root = FakeNode(rawText = "甲")
        assertEquals(
            "",
            evaluator().evaluateField(root, root, "author", section(), params(), XbsParsePhase.Parse2),
        )
    }

    // ── 下一页 ───────────────────────────────────────────────────────────

    @Test
    fun `next page url keeps hash sentinel for the pagination layer`() = runBlocking {
        val root = FakeNode(rawText = "", hits = mapOf("//v" to listOf(FakeNode(rawText = "#none"))))
        val section = section(rules = mapOf("nextPageUrl" to "//v"))

        // `#` 必须原样返回：聚合层要靠它区分「没有下一页」和「尾页伪链接」
        assertEquals("#none", evaluator().evaluateNextPageUrl(root, root, section, params()))
    }

    @Test
    fun `next page url is null when missing or blank`() = runBlocking {
        val blank = FakeNode(rawText = "", hits = mapOf("//v" to listOf(FakeNode(rawText = ""))))
        assertNull(evaluator().evaluateNextPageUrl(blank, blank, section(), params()))
        assertNull(
            evaluator().evaluateNextPageUrl(
                blank, blank, section(rules = mapOf("nextPageUrl" to "//v")), params()
            )
        )
    }

    // ── 假实现 ───────────────────────────────────────────────────────────

    private fun evaluator(js: XbsJsRuntime = FakeJs) = XbsRuleEvaluator(FakeSelectorExecutor, js)

    private fun params() = XbsJsParams(configJson = "{}", paramsJson = "{}", result = null)

    /** 同一份 HTML 既有原始串也有纯文本，用来区分 `raw()` 与 `text()` 两条取值路径。 */
    private fun richChild(): XbsDocument = FakeNode(
        rawText = "",
        hits = mapOf(
            "//v" to listOf(FakeNode(rawText = """<p>甲</p><b>乙</b>""", plainText = "甲乙"))
        ),
    )

    /**
     * 假文档：`select` 默认返回自身（模拟「子规则命中当前节点」），
     * 需要多命中时通过 [hits] 指定。
     */
    private class FakeNode(
        private val rawText: String,
        private val plainText: String = rawText,
        private val attrs: Map<String, String> = emptyMap(),
        private val hits: Map<String, List<XbsNode>> = emptyMap(),
    ) : XbsDocument {
        override val isJson: Boolean = false
        override fun raw(): String = rawText
        override fun text(): String = plainText
        override fun tagName(): String = "div"
        override fun attributes(): Map<String, String> = attrs
        override fun select(xpath: String): List<XbsNode> = hits[xpath] ?: listOf(this)
    }

    private class RecordingJs : XbsJsRuntime {
        var lastParams: XbsJsParams? = null

        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult {
            lastParams = params
            return XbsJsResult.Value(params.result)
        }
    }

    private object FakeJs : XbsJsRuntime {
        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult = XbsJsResult.Value("")
    }

    private object FakeSelectorExecutor : XbsSelectorExecutor {
        override fun parseHtml(html: String): XbsDocument = throw UnsupportedOperationException()
        override fun parseJson(json: String): XbsNode = throw UnsupportedOperationException()
        override fun jsonPath(document: XbsNode, path: String): Any? =
            throw UnsupportedOperationException()
    }

    private fun section(
        rules: Map<String, String> = emptyMap(),
        rootRules: Map<String, String> = emptyMap(),
        removeHtmlKeys: Set<String> = emptySet(),
    ): XbsSection = object : XbsSection {
        private val root: JsonObject = JsonParser.parseString(
            """{"sourceUrl":"https://example.com"}"""
        ).asJsonObject

        override val action: XbsAction = XbsAction.ChapterContent
        override fun rule(key: String): String? = rules[key]
        override fun rootRule(key: String): String? = rootRules[key]
        override fun httpHeaders(): Map<String, String> = emptyMap()
        override fun requestInfoRule(): String? = null
        override fun moreKeys(): com.google.gson.JsonObject? = null
        override fun actionKeys(): Set<String> = rules.keys
        override fun actionConfig(): JsonObject = JsonObject()
        override fun rootConfig(): JsonObject = root
        override fun removeHtmlKeys(): Set<String> = removeHtmlKeys
    }
}
