package io.legado.app.model.xbs.js

import com.script.ScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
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
 * 最后一条 [javaMapControlGroup] 是**对照组**：证明「属性读能用」但与「结构完整」是两回事，
 * 也说明为什么这里不沿用 `Context.javaToJS(map)`。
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
     * 对照组：Legado 现成的 `Context.javaToJS(map)` 注入。
     *
     * 属性读确实是好的（所以不能只凭"取不到值"就否定它）；但 `JSON.stringify` 拿不到结构，
     * 说明它是 Java 包装而非原生对象 —— 这正是本实现绕 JSON 一圈的理由。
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

        val stringified = RhinoScriptEngine.eval("JSON.stringify(params)", bindings) as String
        Assert.assertFalse(
            "若哪天变成原生对象，说明引擎包装行为变了，本类注释与设计需要重看：$stringified",
            stringified.contains("xuanhuan"),
        )
    }
}
