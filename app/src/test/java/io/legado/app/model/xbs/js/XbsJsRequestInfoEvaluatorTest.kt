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
 *
 * ## 本类守护的核心性质：`httpHeaders` 只有**一个口径**
 *
 * 「该用源根的头还是动作段的头」由 `XbsSection.httpHeaders()` 一家判定
 * （iOS 判据是「键存不存在」，见 `XBSRequestBuilder.swift:44-50`；`XBSRequest.swift:8` 明说整体覆盖、不合并）。
 *
 * 这里断言的是 `spec.httpHeaders === section.httpHeaders()`（逐键相等），**不是**某个具体字典 ——
 * 一旦 evaluator 自己去解析 `actionConfig()/rootConfig()`，全库就有两份判定，
 * 表现是「某个站 403」或「脚本看到的头 ≠ 传输层带的头」，只在特定源上复现。
 */
class XbsJsRequestInfoEvaluatorTest {

    /** 真实源里的 `requestInfo` 写法（`analysis/corpus/` 里 4 份源都是这个形状）。 */
    private val realRule = """
        @js:return {'url': config.host + '/search/?searchkey=' + encodeURIComponent(params.keyWord),
                    'httpHeaders': config.httpHeaders};
    """.trimIndent()

    private val rootWithHeaders = """
        {"host":"https://www.wcshuba.com","httpHeaders":{"User-Agent":"root-ua","Referer":"https://root/"}}
    """.trimIndent()

    @Test
    fun headersComeFromSectionImplementation() {
        // section.httpHeaders() 已按 iOS 规则算好：动作段整份覆盖源根（所以没有 Referer）
        val sectionHeaders = mapOf("User-Agent" to "action-ua")
        val section = FakeSection(realRule, rootWithHeaders, sectionHeaders)

        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(
                section,
                XbsJsParams.of(section.rootJson, keyWord = "赘婿", pageIndex = 1),
            )
        }

        Assert.assertEquals("https://www.wcshuba.com/search/?searchkey=%E8%B5%98%E5%A9%BF", spec.url)
        // 核心性质：与 section 的实现逐键相等
        Assert.assertEquals(sectionHeaders, spec.httpHeaders)
        // 且源根独有的头没有漏进来（若 evaluator 自己解析 rootConfig 就会带上 Referer）
        Assert.assertFalse(spec.httpHeaders.containsKey("Referer"))
        Assert.assertEquals("GET", spec.method)
    }

    /**
     * Lead 指出的边界：动作段**声明空字典** = 「就是不要任何头」，不许回落源根。
     *
     * 这条同时钉住「脚本里的 `config.httpHeaders`」与「真正发出去的头」是同一份 ——
     * 只要有一处偷偷从 `rootConfig()` 捞，就会冒出 `Referer`。
     */
    @Test
    fun emptyDeclaredHeadersStayEmpty() {
        val section = FakeSection(
            // URL 里带上脚本看到的头数量：一次求值同时验证「发出去的头」与「脚本看到的头」
            requestInfo = """
                @js:return {'url': 'https://a.com/x?n=' + Object.keys(config.httpHeaders).length,
                            'httpHeaders': config.httpHeaders};
            """.trimIndent(),
            rootJson = """{"host":"https://a.com","httpHeaders":{"Referer":"https://a.com/"}}""",
            headers = emptyMap(),
        )
        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson))
        }
        Assert.assertTrue("动作段声明空头就是空，实际 ${spec.httpHeaders}", spec.httpHeaders.isEmpty())
        Assert.assertEquals("https://a.com/x?n=0", spec.url)
    }

    /**
     * `config` 的基座是**动作段**（iOS `XBSRequestBuilder.swift:46-53`）。
     *
     * 这条钉住三件事：动作段键优先（`pageSize` 取 50 不是 30）、动作段没写 `host` 时回落源根、
     * `httpHeaders` 走统一口径。用 rootConfig 当底会静默拿到源根的值 —— 脚本照样跑，结果悄悄错。
     */
    @Test
    fun configIsActionSegmentWithRootHostFallback() {
        val section = FakeSection(
            requestInfo = "@js:return config.host + '|' + config.pageSize + '|' + config.httpHeaders['User-Agent'];",
            rootJson = """{"host":"https://root.com","pageSize":30,"httpHeaders":{"User-Agent":"root-ua"}}""",
            headers = mapOf("User-Agent" to "action-ua"),
            actionJson = """{"pageSize":50,"httpHeaders":{}}""",
        )
        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson))
        }
        Assert.assertEquals("https://root.com|50|action-ua", spec.url)
    }

    @Test
    fun scriptReturnedHeadersWin() {
        val section = FakeSection(
            requestInfo = "@js:return {'url': 'https://a.com/x', 'httpHeaders': {'X-From-Script': '1'}};",
            rootJson = """{"host":"https://a.com"}""",
            headers = mapOf("User-Agent" to "ua"),
        )
        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson))
        }
        // 脚本自己给了 httpHeaders 就用它（iOS 的 layers 取最上层）
        Assert.assertEquals(mapOf("X-From-Script" to "1"), spec.httpHeaders)
    }

    @Test
    fun postFlagBecomesMethod() {
        val rule = """
            @js:return {'url': 'https://a.com/search', 'POST': true, 'body': 'k=' + params.keyWord};
        """.trimIndent()
        val section = FakeSection(rule, """{"host":"https://a.com"}""")

        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson, keyWord = "x"))
        }

        Assert.assertEquals("POST", spec.method)
        Assert.assertEquals("k=x", spec.body)
    }

    @Test
    fun plainStringReturnIsTreatedAsUrl() {
        val section = FakeSection(
            requestInfo = "@js:return config.host + '/list/1.html';",
            rootJson = """{"host":"https://a.com"}""",
            headers = mapOf("Referer" to "https://a.com/"),
        )
        val spec = runBlocking {
            XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson))
        }
        Assert.assertEquals("https://a.com/list/1.html", spec.url)
        Assert.assertEquals(section.httpHeaders(), spec.httpHeaders)
    }

    @Test(expected = IllegalStateException::class)
    fun nonJsRuleIsRejected() {
        val section = FakeSection("https://a.com/search?k=%@keyWord%", """{"host":"https://a.com"}""")
        runBlocking { XbsJsRequestInfoEvaluator().buildRequestInfo(section, XbsJsParams.of(section.rootJson)) }
    }

    /**
     * @param headers 由契约实现算好的两级结果（本类**故意不由 evaluator 计算**）
     * @param actionJson 动作段配置
     */
    private class FakeSection(
        private val requestInfo: String?,
        val rootJson: String,
        private val headers: Map<String, String> = emptyMap(),
        actionJson: String = "{}",
    ) : XbsSection {

        private val root: JsonObject = JsonParser.parseString(rootJson).asJsonObject
        private val actionConfigObject: JsonObject = JsonParser.parseString(actionJson).asJsonObject

        override val action: XbsAction = XbsAction.SearchBook

        override fun rule(key: String): String? =
            actionConfigObject.get(key)?.takeIf { it.isJsonPrimitive }?.asString

        override fun rootRule(key: String): String? =
            root.get(key)?.takeIf { it.isJsonPrimitive }?.asString

        override fun httpHeaders(): Map<String, String> = headers

        override fun requestInfoRule(): String? = requestInfo

        override fun removeHtmlKeys(): Set<String> = emptySet()

        override fun moreKeys(): com.google.gson.JsonObject? = null
        override fun actionKeys(): Set<String> = actionConfigObject.keySet()

        override fun actionConfig(): JsonObject = actionConfigObject

        override fun rootConfig(): JsonObject = root
    }
}
