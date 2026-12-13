package io.legado.app.model.xbs.rule

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsAction
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `@js:` 的**降级钩子**：主运行时（Rhino）说「这条规则我跑不了」时，交给备用运行时（V8）重跑。
 *
 * 边界只有一条：**只有 [XbsJsResult.Unsupported] 才是降级信号**。脚本自己 `throw`
 * 是源写错了，换引擎也一样错 —— 那种异常必须原样抛出去，绝不能用 V8 重试一遍把它掩盖掉
 * （掩盖的结果是「错误被重跑两次、日志里两个引擎各报一次错」，排查时更乱）。
 */
class XbsJsFallbackTest {

    // ── 1) 降级成功 ───────────────────────────────────────────────────────

    @Test
    fun `unsupported on primary retries on fallback and records the reason`() = runBlocking {
        val primary = ScriptedJs(XbsJsResult.Unsupported("规则依赖浏览器环境: document"))
        val fallback = ScriptedJs(XbsJsResult.Value("v8-ok"))
        val evaluator = XbsRuleEvaluator(FakeSelectorExecutor, primary, fallback)

        val result = evaluator.evaluate(
            doc, doc, "@js:return 1", section(), params(), key = "bookName",
        )

        assertEquals("v8-ok", result)
        // 必须用**同一份** functionName / body / params 重跑，否则等于换了一条规则
        assertEquals(1, fallback.calls)
        assertEquals(primary.lastFunctionName, fallback.lastFunctionName)
        assertEquals(primary.lastBody, fallback.lastBody)

        val reason = evaluator.consumeFallbackReason()
        assertNotNull(reason)
        assertTrue(reason!!.contains("bookName"))
        assertTrue(reason.contains("document"))

        // 读后清空：否则下一段动作会继承上一段的告警
        assertNull(evaluator.consumeFallbackReason())
    }

    // ── 2) 两条路都不支持 ─────────────────────────────────────────────────

    @Test
    fun `both runtimes unsupported reports both sides`() = runBlocking {
        val primary = ScriptedJs(XbsJsResult.Unsupported("主不支持X"))
        val fallback = ScriptedJs(XbsJsResult.Unsupported("备不支持Y"))
        val evaluator = XbsRuleEvaluator(FakeSelectorExecutor, primary, fallback)

        val error = try {
            evaluator.evaluate(doc, doc, "@js:return 1", section(), params(), key = "list")
            null
        } catch (e: XbsJsFallbackRequiredException) {
            e
        }
        assertNotNull(error)
        // 两边都要带上：只报主运行时的话，用户分不清「引擎不支持」和「脚本写错」
        assertTrue(error!!.message!!.contains("主不支持X"))
        assertTrue(error.message!!.contains("备不支持Y"))
    }

    // ── 3) 脚本异常：不降级 ───────────────────────────────────────────────

    @Test
    fun `script error is not a fallback signal`() = runBlocking {
        val primary = ThrowingJs(RuntimeException("script boom"))
        val fallback = ScriptedJs(XbsJsResult.Value("v8-ok"))
        val evaluator = XbsRuleEvaluator(FakeSelectorExecutor, primary, fallback)

        val error = try {
            evaluator.evaluate(doc, doc, "@js:return 1", section(), params(), key = "bookName")
            null
        } catch (e: RuntimeException) {
            e
        }

        assertEquals("script boom", error?.message)
        // 关键断言：脚本错误不该把备用运行时也拖下水
        assertEquals(0, fallback.calls)
        assertNull(evaluator.consumeFallbackReason())
    }

    // ── 4) 没有备用运行时：行为不变 ────────────────────────────────────────

    @Test
    fun `without fallback runtime behaviour is unchanged`() = runBlocking {
        val primary = ScriptedJs(XbsJsResult.Unsupported("不支持X"))
        val evaluator = XbsRuleEvaluator(FakeSelectorExecutor, primary)

        val error = try {
            evaluator.evaluate(doc, doc, "@js:return 1", section(), params(), key = "bookName")
            null
        } catch (e: XbsJsFallbackRequiredException) {
            e
        }

        assertNotNull(error)
        // 与引入降级之前逐字节一致：reason 就是主运行时给的那句话
        assertEquals("不支持X", error!!.reason)
        assertNull(evaluator.consumeFallbackReason())
    }

    // ── 假实现 ───────────────────────────────────────────────────────────

    private val doc: XbsDocument = FakeDocument { emptyList() }

    private fun params() = XbsJsParams(configJson = "{}", paramsJson = "{}", result = null)

    private class ScriptedJs(private val outcome: XbsJsResult) : XbsJsRuntime {
        var calls = 0
        var lastFunctionName: String? = null
        var lastBody: String? = null

        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult {
            calls++
            lastFunctionName = functionName
            lastBody = body
            return outcome
        }
    }

    private class ThrowingJs(private val error: Throwable) : XbsJsRuntime {
        override suspend fun evalRule(
            functionName: String,
            body: String,
            params: XbsJsParams,
        ): XbsJsResult = throw error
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

    private object FakeSelectorExecutor : XbsSelectorExecutor {
        override fun parseHtml(html: String): XbsDocument = throw UnsupportedOperationException()
        override fun parseJson(json: String): XbsNode = throw UnsupportedOperationException()
        override fun jsonPath(document: XbsNode, path: String): Any? =
            throw UnsupportedOperationException()
    }

    private fun section(): XbsSection = object : XbsSection {
        private val root: JsonObject = JsonParser.parseString(
            """{"sourceUrl":"https://example.com"}"""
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
        override fun removeHtmlKeys(): Set<String> = emptySet()
    }
}
