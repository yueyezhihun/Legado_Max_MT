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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 求值器三条执行语义的定点单测：`@path:` 短路或、`@replace:` 管道、`@js:` 第 3 参。
 *
 * 全部用假实现（假文档 / 假选择器 / 假 JS 运行时 / 假动作段），所以既不联网也不碰 HTML ——
 * 这三条语义错了都**不会抛异常**，只会让字段悄悄变空或变成全页文本，必须靠断言钉住。
 */
class XbsRuleEvaluatorTest {

    // ── 三个语义组 ───────────────────────────────────────────────────────

    @Test
    fun `path fallback tries next path only when previous missed`() = runBlocking {
        val calls = mutableListOf<String>()
        val hit = fakeNode("hit")
        val doc = FakeDocument { xpath ->
            calls += xpath
            if (xpath == "//present") listOf(hit) else emptyList()
        }
        val result = evaluator().evaluate(doc, doc, "//missing||//present", section(), params())

        // path 命中在离开 path 阶段前就已归一成字符串（iOS `valueForPath`），
        // 往下传的是「hit 的值」而不是 hit 这个节点
        assertEquals("hit", result)
        assertEquals(listOf("//missing", "//present"), calls)
    }

    @Test
    fun `path short circuits once a value is found`() = runBlocking {
        val calls = mutableListOf<String>()
        val hit = fakeNode("hit")
        val doc = FakeDocument { xpath ->
            calls += xpath
            if (xpath == "//first") listOf(hit) else listOf(fakeNode("second"))
        }
        val result = evaluator().evaluate(doc, doc, "//first||//second", section(), params())

        assertEquals("hit", result)
        assertEquals(listOf("//first"), calls)
    }

    @Test
    fun `both paths missing yields null`() = runBlocking {
        val doc = FakeDocument { emptyList() }
        assertNull(evaluator().evaluate(doc, doc, "//a||//b", section(), params()))
    }

    @Test
    fun `replace deletes matches when replacement is empty`() = runBlocking {
        val text = fakeNode("  Hello  ")
        val doc = FakeDocument { listOf(text) }
        val result = evaluator().evaluate(doc, doc, "//v||@replace:\\s", section(), params())

        assertEquals("Hello", result)
    }

    @Test
    fun `replace substitutes percent result instead of regex`() = runBlocking {
        val node = fakeNode("abc")
        val doc = FakeDocument { listOf(node) }
        val result = evaluator().evaluate(doc, doc, "//v||https://x.com/%@result", section(), params())

        assertEquals("https://x.com/abc", result)
    }

    @Test
    fun `replace is skipped when there is no previous value`() = runBlocking {
        val doc = FakeDocument { emptyList() }
        assertNull(evaluator().evaluate(doc, doc, "//missing||@replace:\\s", section(), params()))
    }

    @Test
    fun `js as first command receives the node as third argument`() = runBlocking {
        val js = FakeJs { _, _ -> "ok" }
        val doc = FakeDocument { emptyList() }
        evaluator(js).evaluate(doc, doc, "@js:return 1", section(), params())

        assertSame(doc, js.lastParams?.result)
    }

    @Test
    fun `js after a missed path does not receive the document`() = runBlocking {
        // 这条是关键：把整个 HTML 文档误传给后置 @js，会让它「猜」出一个像模像样的值
        val js = FakeJs { _, _ -> "ok" }
        val doc = FakeDocument { emptyList() }
        evaluator(js).evaluate(doc, doc, "//missing||@js:return 1", section(), params())

        assertNull(js.lastParams?.result)
    }

    @Test
    fun `js after a hit path receives that value`() = runBlocking {
        val js = FakeJs { _, _ -> "ok" }
        val hit = fakeNode("hit")
        val doc = FakeDocument { listOf(hit) }
        evaluator(js).evaluate(doc, doc, "//v||@js:return 1", section(), params())

        // 后置 @js 的第三参必须是**值**：给节点的话 JS 物化层会直接拒收
        assertEquals("hit", js.lastParams?.result)
        assertTrue(js.lastParams?.result !is XbsNode)
    }

    @Test
    fun `js function name is deterministic and source sensitive`() = runBlocking {
        val js = FakeJs { _, _ -> "ok" }
        val doc = FakeDocument { emptyList() }
        val evaluator = evaluator(js)

        evaluator.evaluate(doc, doc, "@js:return 1", section(sourceUrl = "https://a.com"), params())
        val first = js.lastFunctionName
        evaluator.evaluate(doc, doc, "@js:return 1", section(sourceUrl = "https://a.com"), params())
        assertEquals(first, js.lastFunctionName)

        evaluator.evaluate(doc, doc, "@js:return 2", section(sourceUrl = "https://a.com"), params())
        assertTrue(first != js.lastFunctionName)

        evaluator.evaluate(doc, doc, "@js:return 1", section(sourceUrl = "https://b.com"), params())
        assertTrue(first != js.lastFunctionName)

        assertTrue(first!!.startsWith("xbsJs_"))
    }

    @Test
    fun `unsupported js asks the caller for the fallback channel`() {
        val js = object : XbsJsRuntime {
            override suspend fun evalRule(
                functionName: String,
                body: String,
                params: XbsJsParams,
            ): XbsJsResult = XbsJsResult.Unsupported("no async support")
        }
        val doc = FakeDocument { emptyList() }
        val error = runCatching {
            runBlocking { evaluator(js).evaluate(doc, doc, "@js:await x", section(), params()) }
        }.exceptionOrNull()

        assertTrue(error is XbsJsFallbackRequiredException)
        assertEquals("no async support", (error as XbsJsFallbackRequiredException).reason)
    }

    // ── removeHtml 白名单（名字起反的那个键） ──────────────────────────────

    @Test
    fun `parse1 never removes html`() {
        val section = section(removeHtmlKeys = emptySet())
        assertFalse(XbsNormalRuleKeys.shouldRemoveHtml("desc", section, XbsParsePhase.Parse1))
        assertFalse(XbsNormalRuleKeys.shouldRemoveHtml("content", section, XbsParsePhase.Parse1))
    }

    @Test
    fun `parse2 keeps html for keys listed in removeHtmlKeys`() {
        val section = section(removeHtmlKeys = setOf("desc"))
        assertFalse(XbsNormalRuleKeys.shouldRemoveHtml("desc", section, XbsParsePhase.Parse2))
        assertTrue(XbsNormalRuleKeys.shouldRemoveHtml("author", section, XbsParsePhase.Parse2))
        // 正文不受白名单保护
        assertTrue(XbsNormalRuleKeys.shouldRemoveHtml("content", section, XbsParsePhase.Parse2))
    }

    // ── 假实现 ───────────────────────────────────────────────────────────

    private fun evaluator(js: XbsJsRuntime = FakeJs { _, _ -> null }) =
        XbsRuleEvaluator(FakeSelectorExecutor, js)

    private fun params() = XbsJsParams(configJson = "{}", paramsJson = "{}", result = null)

    private fun fakeNode(text: String): XbsNode = object : XbsNode {
        override fun text(): String = text
        override fun raw(): String = text
        override fun tagName(): String = "div"
        override fun attributes(): Map<String, String> = emptyMap()
        override fun select(xpath: String): List<XbsNode> = emptyList()
    }

    private class FakeDocument(
        override val isJson: Boolean = false,
        private val resolver: (String) -> List<XbsNode>,
    ) : XbsDocument {
        override fun text(): String = ""
        override fun raw(): String = ""
        override fun tagName(): String = ""
        override fun attributes(): Map<String, String> = emptyMap()
        override fun select(xpath: String): List<XbsNode> = resolver(xpath)
    }

    private class FakeJs(
        private val answer: (String, Any?) -> Any?,
    ) : XbsJsRuntime {
        var lastParams: XbsJsParams? = null
        var lastFunctionName: String? = null

        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult {
            lastFunctionName = functionName
            lastParams = params
            return XbsJsResult.Value(answer(body, params.result))
        }
    }

    private object FakeSelectorExecutor : XbsSelectorExecutor {
        override fun parseHtml(html: String): XbsDocument = throw UnsupportedOperationException()
        override fun parseJson(json: String): XbsNode = throw UnsupportedOperationException()
        override fun jsonPath(document: XbsNode, path: String): Any? =
            throw UnsupportedOperationException()
    }

    private fun section(
        sourceUrl: String = "https://example.com",
        removeHtmlKeys: Set<String> = emptySet(),
    ): XbsSection = object : XbsSection {
        private val root: JsonObject = JsonParser.parseString(
            """{"sourceUrl":"$sourceUrl"}"""
        ).asJsonObject

        override val action: XbsAction = XbsAction.SearchBook
        override fun rule(key: String): String? = null
        override fun rootRule(key: String): String? = null
        override fun httpHeaders(): Map<String, String> = emptyMap()
        override fun requestInfoRule(): String? = null
        override fun moreKeys(): com.google.gson.JsonObject? = null
        override fun actionKeys(): Set<String> = emptySet()
        override fun actionConfig(): JsonObject = JsonObject()
        override fun rootConfig(): JsonObject = root
        override fun removeHtmlKeys(): Set<String> = removeHtmlKeys
    }
}
