package io.legado.app.model.xbs.js

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsAction
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsSection
import kotlinx.coroutines.runBlocking
import org.junit.Assert
import org.junit.Test

/**
 * 动作段 `requestInfo` → [io.legado.app.model.xbs.contract.XbsRequestSpec] 的接线验证。
 *
 * 这条在 M1 就是关键路径：实测 24/24 的 `requestInfo` 都是 `@js:` 规则串，
 * 搜索的第一步就是它 —— 它坏了，M1 一个请求都发不出去。
 */
class XbsJsRequestInfoEvaluatorTest {

    /** 真实源里的 `requestInfo` 写法（`analysis/corpus/` 里 4 份源都是这个形状）。 */
    private val realRule = """
        @js:return {'url': config.host + '/search/?searchkey=' + encodeURIComponent(params.keyWord),
                    'httpHeaders': config.httpHeaders};
    """.trimIndent()

    @Test
    fun buildRequestSpecFromObjectReturn() {
        val section = FakeSection(
            requestInfo = realRule,
            rootJson = """
                {"host":"https://www.wcshuba.com","httpHeaders":{"User-Agent":"root-ua"}}
            """.trimIndent(),
            mergedHeaders = mapOf("User-Agent" to "merged-ua", "Accept-Language" to "zh-CN"),
        )
        val params = XbsJsParams.of(section.rootJson, keyWord = "赘婿", pageIndex = 1)

        val spec = runBlocking { XbsJsRequestInfoEvaluator().buildRequestInfo(section, params) }

        Assert.assertEquals(
            "https://www.wcshuba.com/search/?searchkey=%E8%B5%98%E5%A9%BF",
            spec.url,
        )
        // config.httpHeaders 必须是**合并后**的那份（动作段优先），不能只给源根
        Assert.assertEquals("merged-ua", spec.httpHeaders["User-Agent"])
        Assert.assertEquals("zh-CN", spec.httpHeaders["Accept-Language"])
        Assert.assertEquals("GET", spec.method)
    }

    @Test
    fun postFlagBecomesMethod() {
        val rule = """
            @js:return {'url': 'https://a.com/search', 'POST': true, 'body': 'k=' + params.keyWord};
        """.trimIndent()
        val section = FakeSection(rule, """{"host":"https://a.com"}""", emptyMap())

        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson, keyWord = "x"))
        }

        Assert.assertEquals("POST", spec.method)
        Assert.assertEquals("k=x", spec.body)
    }

    @Test
    fun plainStringReturnIsTreatedAsUrl() {
        val section = FakeSection("@js:return config.host + '/list/1.html';", """{"host":"https://a.com"}""", mapOf("Referer" to "https://a.com"))

        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson))
        }

        Assert.assertEquals("https://a.com/list/1.html", spec.url)
        Assert.assertEquals("https://a.com", spec.httpHeaders["Referer"])
    }

    @Test(expected = IllegalStateException::class)
    fun nonJsRuleIsRejected() {
        val section = FakeSection("https://a.com/search?k=%@keyWord%", """{"host":"https://a.com"}""", emptyMap())
        runBlocking { XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson)) }
    }

    private class FakeSection(
        private val requestInfo: String?,
        val rootJson: String,
        private val mergedHeaders: Map<String, String>,
    ) : XbsSection {

        private val root: JsonObject = JsonParser.parseString(rootJson).asJsonObject

        override val action: XbsAction = XbsAction.SearchBook

        override fun rule(key: String): String? = null

        override fun rootRule(key: String): String? =
            root.get(key)?.takeIf { it.isJsonPrimitive }?.asString

        override fun httpHeaders(): Map<String, String> = mergedHeaders

        override fun requestInfoRule(): String? = requestInfo

        override fun actionKeys(): Set<String> = emptySet()

        override fun actionConfig(): JsonObject = JsonObject()

        override fun rootConfig(): JsonObject = root
    }
}
