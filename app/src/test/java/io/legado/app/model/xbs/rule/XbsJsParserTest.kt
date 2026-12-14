package io.legado.app.model.xbs.rule

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsAction
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `JSParser` 的**整形与调用约定**（不含真实脚本求值 —— 那部分在
 * `action/XbsJsParserE2ETest` 用真 Rhino 跑）。
 *
 * 这里钉两件容易在重构中丢失的事：
 * 1. **两种写法都要能跑**：完整函数声明（官方导出样本的形态）与裸函数体（老式写法）。
 *    完整声明若不追加显式调用，返回值是 `undefined` —— 结果为空但不报错。
 * 2. `JSParser` 必须拿到**同一个 params**（只换 `result`）：脚本要读
 *    `params.keyWord` / `params.pageIndex` / `params.nativeTool`，换成「只含 result 的 params」
 *    会让脚本前半段全部退化成 `undefined`。
 */
class XbsJsParserTest {

    // ── 1) 两种写法的整形 ────────────────────────────────────────────────

    @Test
    fun `full function declaration gets an explicit call appended`() {
        val script = "function tocParser(config, params, result) {\n  return {list: result.list};\n}"

        val prepared = XbsJsParser.prepare(script)

        assertTrue(
            "完整声明必须调用它自己，否则外层包装器只会定义不调用，返回 undefined：\n$prepared",
            prepared.contains("return tocParser(config, params, result);"),
        )
        assertTrue(prepared.startsWith("function tocParser"))
    }

    @Test
    fun `js prefix is stripped and bare body is left untouched`() {
        val bare = "@js:return {list: result.list};"

        assertEquals("return {list: result.list};", XbsJsParser.prepare(bare))
        // 裸函数体里出现 function 关键字也不能被当成声明去追加调用
        val withHelper = "@js:function pick(a) { return a; }\nreturn {list: pick(result.list)};"
        assertEquals(
            "function pick(a) { return a; }\nreturn {list: pick(result.list)};",
            XbsJsParser.prepare(withHelper),
        )
    }

    @Test
    fun `source that already calls its own function is not called twice`() {
        // 源自己调过了：再追加一次会把 setCache 之类的副作用跑两遍，不是幂等的
        val script = "function p(config, params, result) { return {list: []}; }\np(config, params, result);"

        assertEquals(script, XbsJsParser.prepare(script))
    }

    // ── 2) 调用约定：同一个 params，只换 result ──────────────────────────

    @Test
    fun `jsparser receives parse1 as result and keeps the rest of params`() = runBlocking {
        val js = RecordingJs(XbsJsResult.Value(mapOf("list" to listOf(mapOf("bookName" to "x")))))
        val evaluator = XbsRuleEvaluator(FakeSelectorExecutor, js)
        val section = section(jsParser = "function p(config, params, result) { return {list: []}; }")
        val params = XbsJsParams.of(configJson = "{\"host\":\"h\"}", keyWord = "赘婿", pageIndex = 2)
        val parse1 = mapOf("list" to listOf(mapOf("bookName" to "旧值")))

        val result = evaluator.evaluateJsParser(section, params, parse1)

        // 返回值是脚本原样给出的字典（`{list: …}`）。取列表是内核的事（`itemsOf`），
        // 规则层不能替调用方拍平成数组 —— 正文动作要吃 `{content: …}`，扁平化在这里就丢了。
        assertEquals(mapOf("list" to listOf(mapOf("bookName" to "x"))), result)
        val call = js.lastParams
        requireNotNull(call)
        assertEquals("parse1 必须作为第 3 参传进去", parse1, call.result)
        assertTrue(
            "keyWord 丢了 —— JSParser 拿到的必须是同一个 params，只换 result：${call.paramsJson}",
            call.paramsJson.contains("赘婿"),
        )
        assertTrue(call.paramsJson.contains("\"pageIndex\":2"))
        assertEquals("{\"host\":\"h\"}", call.configJson)
    }

    @Test
    fun `no js parser rule means no script call`() = runBlocking {
        val js = RecordingJs(XbsJsResult.Value("不该被调用"))
        val evaluator = XbsRuleEvaluator(FakeSelectorExecutor, js)

        assertNull(evaluator.evaluateJsParser(section(jsParser = null), params(), null))
        assertNull(evaluator.evaluateJsParser(section(jsParser = "   "), params(), null))
        assertEquals("没有 JSParser 时一次都不该调用运行时", 0, js.calls)
        assertTrue(!evaluator.hasJsParser(section()))
    }

    // ── 假实现 ───────────────────────────────────────────────────────────

    private fun params() = XbsJsParams(configJson = "{}", paramsJson = "{}", result = null)

    private class RecordingJs(private val outcome: XbsJsResult) : XbsJsRuntime {
        var calls = 0
        var lastParams: XbsJsParams? = null

        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult {
            calls++
            lastParams = params
            return outcome
        }
    }

    private object FakeSelectorExecutor : XbsSelectorExecutor {
        override fun parseHtml(html: String): io.legado.app.model.xbs.contract.XbsDocument =
            throw UnsupportedOperationException()

        override fun parseJson(json: String): XbsNode = throw UnsupportedOperationException()

        override fun jsonPath(document: XbsNode, path: String): Any? =
            throw UnsupportedOperationException()
    }

    private fun section(jsParser: String? = null): XbsSection = object : XbsSection {
        private val root: JsonObject = JsonParser.parseString(
            """{"sourceUrl":"https://example.com"}"""
        ).asJsonObject

        override val action: XbsAction = XbsAction.SearchBook
        override fun rule(key: String): String? =
            if (key == XbsNormalRuleKeys.JS_PARSER) jsParser else null

        override fun rootRule(key: String): String? = null
        override fun httpHeaders(): Map<String, String> = emptyMap()
        override fun requestInfoRule(): String? = null
        override fun actionKeys(): Set<String> = emptySet()
        override fun actionConfig(): JsonObject = JsonObject()
        override fun rootConfig(): JsonObject = root
        override fun removeHtmlKeys(): Set<String> = emptySet()
        override fun moreKeys(): JsonObject? = null
    }
}
