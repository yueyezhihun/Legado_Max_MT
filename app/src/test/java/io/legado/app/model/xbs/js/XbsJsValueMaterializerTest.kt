package io.legado.app.model.xbs.js

import com.google.gson.JsonParser
import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsNode
import kotlinx.coroutines.runBlocking
import org.junit.Assert
import org.junit.Test

/**
 * 参数物化的硬验收（`analysis/14-xbs-js-bridge.md` §2.7）。
 *
 * 断言全部拿**真引擎**跑，且用的是真实语料里的写法，不是"形状对得上"这种抽象断言：
 * 这些写法在 Legado 现成的 Java 对象注入下会静默失效，而失败表现是「搜不到书」——
 * 没有这条测试，改坏了也没人发现。
 *
 * 最后一条 [javaMapControlGroup] 是**对照组**（现状特征化，见 §10.7-4）：
 * Java 包装的属性读与 stringify 实测都可用，但 `typeof`/`===`/解构的语义由 ECMAScript 保证，
 * 这才是走 `JSON.parse` 的理由。
 */
class XbsJsValueMaterializerTest {

    private val runtime = XbsRhinoJsRuntime(sourceKey = "test")

    /** 真实源里 `config` 的最常见两键（`host` 18 次、`httpHeaders` 16 次）。 */
    private val configJson = """
        {"host":"https://www.wcshuba.com","httpHeaders":{"User-Agent":"Mozilla/5.0"}}
    """.trimIndent()

    private fun eval(body: String, params: XbsJsParams): Any? {
        val result = runBlocking { runtime.evalRule("ruleA", body, params) }
        Assert.assertTrue("期望正常返回，实际 $result", result is XbsJsResult.Value)
        return (result as XbsJsResult.Value).value
    }

    // ── 硬验收三条 ────────────────────────────────────────────────────

    /** ① `let {_type} = params.filters` —— 解构要能枚举自有属性。 */
    @Test
    fun filtersDestructuring() {
        val params = XbsJsParams.of(configJson, filtersJson = """{"_type":"xuanhuan"}""")
        val value = eval("let {_type} = params.filters; return _type;", params)
        Assert.assertEquals("xuanhuan", value)
    }

    /** ② `typeof params.pageIndex === 'number'`。 */
    @Test
    fun pageIndexIsNumber() {
        val params = XbsJsParams.of(configJson, pageIndex = 3)
        Assert.assertEquals("number", eval("return typeof params.pageIndex;", params))
    }

    /** ③ `params.POST === false`（严格相等，`0 !== false`）。 */
    @Test
    fun postFlagIsRealBoolean() {
        val params = XbsJsParams(configJson, """{"POST":false}""", null)
        Assert.assertEquals(true, eval("return params.POST === false;", params))
    }

    /**
     * `params.filter`（**单数**）是契约外的死键（95txt 里 14 处），必须保持不存在。
     *
     * 源里那句 `if (params && params.filter) … else if (params.filters.category) …`
     * 靠的就是它 `undefined`；谁"好心"补一个别名，分支就走错，而且照样能搜出东西 —— 最难查的那类错。
     */
    @Test
    fun singularFilterKeyMustStayUndefined() {
        val params = XbsJsParams.of(configJson, filtersJson = """{"category":"xuanhuan"}""")
        Assert.assertEquals("true", eval("return String(params.filter === undefined);", params))
        Assert.assertEquals("xuanhuan", eval("return params.filters.category;", params))
    }

    /** `of()` 的 JSON 转义：控制字符漏转义会让 `JSON.parse` 整段抛错。 */
    @Test
    fun paramsJsonEscapesControlCharacters() {
        val keyword = "a\nb\tc\"d\\e"
        val params = XbsJsParams.of(configJson, keyWord = keyword)
        val parsed = JsonParser.parseString(params.paramsJson).asJsonObject.get("keyWord").asString
        Assert.assertEquals(keyword, parsed)
        Assert.assertEquals(keyword, eval("return params.keyWord;", params))
    }

    /**
     * `result` 是节点时注入**只读视图**（M3）。
     *
     * 与 `XbsJsNodeAndNativeToolTest` 的分工：那边测「只有那 5 个方法与根文档提示串」，
     * 这里只测**参数物化这一侧**的接线 —— `result` 这个绑定不再抛异常、也不再变成空串。
     */
    @Test
    fun nodeResultIsInjectedAsReadOnlyView() {
        val value = eval("return result.content();", XbsJsParams(configJson, "{}", FakeNode("x")))
        Assert.assertEquals("x", value)
        // 视图里没有的入口必须报错（不许静默返回空串）
        val error = try {
            runBlocking {
                runtime.evalRule("ruleA", "return result.text();", XbsJsParams(configJson, "{}", FakeNode("x")))
            }
            null
        } catch (e: com.script.ScriptException) {
            e
        }
        Assert.assertNotNull("node.text() 不存在，必须抛错", error)
        Assert.assertTrue(
            "错误消息要能看出缺什么：${error!!.message}",
            error.message.orEmpty().contains("text"),
        )
    }

    // ── 真实语料的其余写法 ────────────────────────────────────────────

    /** 嵌套两层：`params.queryInfo.url` + `params.lastResponse.nextPageUrl`。 */
    @Test
    fun nestedObjectsAreRealObjects() {
        val params = XbsJsParams.of(
            configJson,
            keyWord = "赘婿",
            queryInfoJson = """{"url":"https://a.com/list","detailUrl":"https://a.com/b/1"}""",
            lastResponseJson = """{"nextPageUrl":"/list/2.html"}""",
        )
        Assert.assertEquals(
            "https://a.com/list|/list/2.html",
            eval("return params.queryInfo.url + '|' + params.lastResponse.nextPageUrl;", params),
        )
        // 没传的键必须是 undefined（源里写成 `params.filters === undefined` 的分支才会走对）
        Assert.assertEquals("true", eval("return String(params.filters === undefined);", params))
    }

    /** 缺键必须给 `undefined`，不能变成字符串 `"null"`（香色源大量 `params.keyWord || ''`）。 */
    @Test
    fun missingKeyIsUndefinedNotEmptyString() {
        val params = XbsJsParams.of(configJson, pageIndex = 1)
        Assert.assertEquals("", eval("return String(params.keyWord || '');", params))
        Assert.assertEquals("false", eval("return String(params.keyWord === null);", params))
    }

    /** `result` 实参：字符串原样传，对象字面量回 Kotlin 是 `Map`。 */
    @Test
    fun resultArgumentRoundTrip() {
        val stringParams = XbsJsParams(configJson, "{}", "第二章")
        Assert.assertEquals("第二章", eval("return result;", stringParams))

        val firstStep = eval(
            "return {'url': config.host + '/s?k=' + encodeURIComponent(params.keyWord), 'httpHeaders': config.httpHeaders};",
            XbsJsParams.of(configJson, keyWord = "赘婿"),
        )
        val map = firstStep as Map<*, *>
        Assert.assertEquals("https://www.wcshuba.com/s?k=%E8%B5%98%E5%A9%BF", map["url"])
        val headers = map["httpHeaders"] as Map<*, *>
        Assert.assertEquals("Mozilla/5.0", headers["User-Agent"])

        // 上一步的对象再作为下一步的 result 传回去
        val secondStep = eval(
            "return typeof result.url === 'string' ? result.url : 'wrong';",
            XbsJsParams(configJson, "{}", firstStep),
        )
        Assert.assertEquals("https://www.wcshuba.com/s?k=%E8%B5%98%E5%A9%BF", secondStep)
    }

    /**
     * 对照组（现状特征化）：Legado 现成的 `Context.javaToJS(hashMap)` 注入到底能做什么。
     *
     * ⚠ **2026-12-13 CI 实测推翻了我原来的判断**：`JSON.stringify(params)` 拿到的是
     * `{"filters":{"_type":"xuanhuan"},"pageIndex":3,"POST":0}` —— **结构完整**。
     * 也就是说在 `FEATURE_ENABLE_JAVA_MAP_ACCESS = true` 下，Java Map 的包装对象对
     * stringify 是可枚举的；先前"Java 包装会丢结构"的结论是错的（旧断言写反了）。
     *
     * 所以走 `JSON.parse` 路线的理由不是"Java 包装会坏"，而是：
     * 1. `typeof` / `===` / 解构这些语义由 ECMAScript 规范保证，不依赖引擎包装类的实现细节
     *    （后者会随引擎版本变，而这套代码恰恰要跨 iOS/Android 两个引擎对齐）；
     * 2. 契约 [XbsJsParams] 本来就定成 JSON 文本，模拟验证器（`jsSandbox.js:28-36`）也是同一套输入。
     *
     * 这条测试留着做"引擎包装行为变了"的报警器：真变了就说明需要重看上面两条理由。
     */
    @Test
    fun javaMapControlGroup() {
        val bindings = ScriptBindings()
        bindings["params"] = hashMapOf(
            "filters" to hashMapOf("_type" to "xuanhuan"),
            "pageIndex" to 3,
            "POST" to 0,
        )
        Assert.assertEquals("object", RhinoScriptEngine.eval("typeof params.filters", bindings))
        Assert.assertEquals("3", RhinoScriptEngine.eval("String(params.pageIndex)", bindings))
        Assert.assertEquals(
            "Java Map 包装的 stringify 行为变了，请重看本方法的 KDoc：",
            """{"filters":{"_type":"xuanhuan"},"pageIndex":3,"POST":0}""",
            RhinoScriptEngine.eval("JSON.stringify(params)", bindings),
        )
    }

    /** 最小节点：验证节点视图的接线（`content()←text()`）。 */
    private class FakeNode(private val textValue: String) : XbsNode {
        override fun text(): String = textValue
        override fun raw(): String = "<p>$textValue</p>"
        override fun tagName(): String = "p"
        override fun attributes(): Map<String, String> = emptyMap()
        override fun select(xpath: String): List<XbsNode> = emptyList()
    }
}
