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
import org.junit.Test

/**
 * M2 正文链路：`evaluateField` 的阶段判定、白名单、以及「下一页」取值。
 *
 * 这三处错了都不会抛异常 —— 阶段判错就是正文带满屏标签（或反过来被提前剥光、`@js` 抠不到数据），
 * 白名单判错就是书名/简介里的 `<b>` 原样进库，所以逐条钉住。
 */
class XbsContentRuleTest {

    @Test
    fun `parse1 keeps html so that js can still read attributes`() = runBlocking {
        val doc = documentOf("""<p>甲</p><b>乙</b>""")
        val section = section(rules = mapOf("desc" to "//v"))

        assertEquals(
            """<p>甲</p><b>乙</b>""",
            evaluator().evaluateField(doc, doc, "desc", section, params(), XbsParsePhase.Parse1),
        )
    }

    @Test
    fun `parse2 strips html for ordinary keys`() = runBlocking {
        val doc = documentOf("""<p>甲</p><b>乙</b>""")
        val section = section(rules = mapOf("desc" to "//v"))

        assertEquals(
            "\n甲乙",
            evaluator().evaluateField(doc, doc, "desc", section, params(), XbsParsePhase.Parse2),
        )
    }

    @Test
    fun `parse2 keeps html for keys listed in remove html keys`() = runBlocking {
        // moreKeys.removeHtmlKeys 是「保留 HTML」的白名单（名字起反了）
        val doc = documentOf("<b>乙</b>")
        val section = section(
            rules = mapOf("desc" to "//v"),
            removeHtmlKeys = setOf("desc"),
        )

        assertEquals(
            "<b>乙</b>",
            evaluator().evaluateField(doc, doc, "desc", section, params(), XbsParsePhase.Parse2),
        )
    }

    @Test
    fun `content is stripped regardless of the whitelist`() = runBlocking {
        // 正文永远要清洗，白名单保护的是「字段里保留富文本」，不是正文
        val doc = documentOf("<p>正文</p>")
        val section = section(
            rules = mapOf("content" to "//v"),
            removeHtmlKeys = setOf("content"),
        )

        assertEquals("\n正文", evaluator().evaluateContent(doc, doc, section, params()))
    }

    @Test
    fun `custom remove html regex is read from the source root`() = runBlocking {
        // `<br>` 在第 2 步就变成换行了，自定义正则管不到它；用空白实体区分默认与自定义
        val doc = documentOf("甲&nbsp;乙")
        val section = section(
            rules = mapOf("content" to "//v"),
            rootRules = mapOf("removeHtmlRegex" to "<zzz>"),
        )

        assertEquals("甲&nbsp;乙", evaluator().evaluateContent(doc, doc, section, params()))
        assertEquals(
            "甲乙",
            evaluator().evaluateContent(doc, doc, section(rules = mapOf("content" to "//v")), params()),
        )
    }

    @Test
    fun `missing rule yields empty text`() = runBlocking {
        val doc = documentOf("甲")
        assertEquals(
            "",
            evaluator().evaluateField(doc, doc, "author", section(), params(), XbsParsePhase.Parse2),
        )
    }

    @Test
    fun `next page url keeps hash sentinel for the pagination layer`() = runBlocking {
        val doc = documentOf("#none")
        val section = section(rules = mapOf("nextPageUrl" to "//v"))

        // `#` 必须原样返回：聚合层要靠它区分「没有下一页」和「尾页伪链接」
        assertEquals("#none", evaluator().evaluateNextPageUrl(doc, doc, section, params()))
    }

    @Test
    fun `next page url is null when missing or blank`() = runBlocking {
        val doc = documentOf("")
        assertNull(evaluator().evaluateNextPageUrl(doc, doc, section(), params()))
        assertNull(
            evaluator().evaluateNextPageUrl(
                doc, doc, section(rules = mapOf("nextPageUrl" to "//v")), params()
            )
        )
    }

    // ── 假实现 ───────────────────────────────────────────────────────────

    private fun evaluator() = XbsRuleEvaluator(FakeSelectorExecutor, FakeJs)

    private fun params() = XbsJsParams(configJson = "{}", paramsJson = "{}", result = null)

    /** 一个「取到就返回固定文本」的文档：规则 `//v` 命中它自身。 */
    private fun documentOf(text: String): XbsDocument = object : XbsDocument {
        override val isJson: Boolean = false
        override fun text(): String = text
        override fun raw(): String = text
        override fun tagName(): String = ""
        override fun attributes(): Map<String, String> = emptyMap()
        override fun select(xpath: String): List<XbsNode> = if (xpath == "//v") listOf(this) else emptyList()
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
        override fun actionKeys(): Set<String> = rules.keys
        override fun actionConfig(): JsonObject = JsonObject()
        override fun rootConfig(): JsonObject = root
        override fun removeHtmlKeys(): Set<String> = removeHtmlKeys
    }
}
