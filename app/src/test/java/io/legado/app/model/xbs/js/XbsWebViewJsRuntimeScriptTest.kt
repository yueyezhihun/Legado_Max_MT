package io.legado.app.model.xbs.js

import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.js.android.XbsWebViewJsException
import io.legado.app.model.xbs.js.android.XbsWebViewJsRuntime
import io.legado.app.model.xbs.js.android.buildV8Script
import io.legado.app.model.xbs.js.android.decodeV8Result
import io.legado.app.model.xbs.js.android.v8ArgumentLiteral
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert
import org.junit.Test

/**
 * 逃生通道里**能离线验证的三件事**：
 * 1. 交给 V8 的源码形状（实参怎么来、成功/失败信封、包裹与 Rhino 同源）；
 * 2. 回调字符串 → [XbsJsResult] 的解码规则（含三种失败路径）；
 * 3. 绑定与创建分离后的对外语义（未绑定的报错、`bind` 之后 `isAvailable()` 为真）。
 *
 * WebView 本身在 JVM 单测里跑不起来（`Method ... not mocked`），所以这里只测纯逻辑与
 * **不进主线程**的那几条路径；`evaluateJavascript` / 懒创建那一层没有单测，靠真机。
 */
class XbsWebViewJsRuntimeScriptTest {

    private val params = XbsJsParams(
        configJson = """{"host":"https://a.com"}""",
        paramsJson = """{"keyWord":"赘婿"}""",
        result = null,
    )

    // ── 源码形状 ────────────────────────────────────────────────────────

    @Test
    fun scriptWrapsEverythingInIifeWithOkEnvelope() {
        val script = buildV8Script("xbsJs_ab12", "return config.host;", params)
        Assert.assertTrue("必须是 IIFE（完成值才可控）：$script", script.startsWith("(function() {\n"))
        Assert.assertTrue("结尾必须是 IIFE 调用：$script", script.endsWith("})();"))
        // 三个实参：config/params 走 JSON.parse，result 走字面量
        Assert.assertTrue(script.contains("var config = JSON.parse("))
        Assert.assertTrue(script.contains("var params = JSON.parse("))
        Assert.assertTrue(script.contains("var result = null;"))
        // 函数定义与 Rhino 同源（XbsJsScriptWrapper），调用在 try 里
        Assert.assertTrue(script.contains("function xbsJs_ab12(config, params, result) {\nreturn config.host;\n}"))
        Assert.assertTrue(
            script.contains("return JSON.stringify({ok: true, v: xbsJs_ab12(config, params, result)});"),
        )
        Assert.assertTrue(
            "运行期异常也要变成可读字符串：$script",
            script.contains("return JSON.stringify({ok: false, e: String((e && e.message) || e)});"),
        )
    }

    /** JSON 文本是被 `JSON.parse` 的**字符串字面量**，引号必须转义，否则整段语法错。 */
    @Test
    fun jsonTextsAreEmbeddedAsEscapedStringLiterals() {
        val script = buildV8Script("f", "return 1;", params)
        Assert.assertTrue(
            "config 的引号要转义：$script",
            script.contains("""JSON.parse("{\"host\":\"https://a.com\"}")"""),
        )
        Assert.assertTrue(
            "params 的引号要转义：$script",
            script.contains("""JSON.parse("{\"keyWord\":\"赘婿\"}")"""),
        )
        // 空文本退化成 {}（`params.xxx` 是 undefined，而不是 JSON.parse("") 抛错）
        val empty = buildV8Script("f", "return 1;", XbsJsParams("", "", null))
        Assert.assertTrue(empty.contains("""JSON.parse("{}")"""))
        Assert.assertEquals(2, Regex("""JSON\.parse\("\{\}"\)""").findAll(empty).count())
    }

    /** 规则体是**代码**，原样嵌入，不做任何转义。 */
    @Test
    fun bodyIsCodeNotJson() {
        val body = "if (result.indexOf('</script>') >= 0) return result.replace(/\\\\s+/g, ' ');"
        val script = buildV8Script("f", body, params)
        Assert.assertTrue("规则体不能被转义：$script", script.contains(body))
    }

    // ── result 实参 ─────────────────────────────────────────────────────

    @Test
    fun resultArgumentLiterals() {
        Assert.assertEquals("null", v8ArgumentLiteral(null))
        Assert.assertEquals("\"abc\"", v8ArgumentLiteral("abc"))
        Assert.assertEquals("\"a\\\"b\"", v8ArgumentLiteral("a\"b"))
        Assert.assertEquals("true", v8ArgumentLiteral(true))
        Assert.assertEquals("7", v8ArgumentLiteral(7))
        Assert.assertEquals("1.0", v8ArgumentLiteral(1.0))
        // NaN / Infinity 不是合法 JS 字面量
        Assert.assertEquals("null", v8ArgumentLiteral(Double.NaN))
        Assert.assertEquals("null", v8ArgumentLiteral(Double.POSITIVE_INFINITY))
        // 集合走 JSON（与 Rhino 侧同一个决定）
        Assert.assertEquals("""{"a":1}""", v8ArgumentLiteral(mapOf("a" to 1)))
        Assert.assertEquals("""["x",1]""", v8ArgumentLiteral(listOf("x", 1)))
        // 字节：按 UTF-8 文本交出去（V8 没有字节类型）
        Assert.assertEquals("\"中文\"", v8ArgumentLiteral("中文".toByteArray(Charsets.UTF_8)))
    }

    /** 限制：节点只能交出 `text()`（`raw()`/属性/XPath 在 V8 里拿不到）。 */
    @Test
    fun nodeResultDegradesToText() {
        val node = FakeNode("正文 \"引号\"\n换行", "<p>raw</p>", mapOf("href" to "/x"))
        Assert.assertEquals("\"正文 \\\"引号\\\"\\n换行\"", v8ArgumentLiteral(node))
        val script = buildV8Script("f", "return result;", XbsJsParams("{}", "{}", node))
        Assert.assertTrue("节点只以文本形式进入 V8：$script", script.contains("var result = \"正文 \\\"引号\\\"\\n换行\";"))
    }

    // ── 解码 ────────────────────────────────────────────────────────────

    /** `evaluateJavascript` 回调给的是 **JSON 编码过的**完成值（多一层引号），解码要认。 */
    @Test
    fun decodesStringValue() {
        val envelope = """{"ok":true,"v":"abc"}"""
        val value = decodeV8Result(XbsJsJson.toJson(envelope)) as XbsJsResult.Value
        Assert.assertEquals("abc", value.value)
    }

    @Test
    fun decodesNumbersAndStructures() {
        Assert.assertEquals(7, (decodeV8Result(wire("""{"ok":true,"v":7}""")) as XbsJsResult.Value).value)
        Assert.assertEquals(
            listOf("a", 1),
            (decodeV8Result(wire("""{"ok":true,"v":["a",1]}""")) as XbsJsResult.Value).value,
        )
        Assert.assertEquals(
            mapOf("name" to "token", "value" to "t1"),
            (decodeV8Result(wire("""{"ok":true,"v":{"name":"token","value":"t1"}}""")) as XbsJsResult.Value)
                .value,
        )
    }

    /** 函数没返回值（`return;`）→ 信封里没有 `v` 键 → 对应 Rhino 侧的 `null`。 */
    @Test
    fun missingValueBecomesNull() {
        val value = decodeV8Result(wire("""{"ok":true}""")) as XbsJsResult.Value
        Assert.assertNull(value.value)
    }

    @Test
    fun runtimeErrorBecomesReadableException() {
        val error = decodeV8Error(wire("""{"ok":false,"e":"TypeError: x is not a function"}"""))
        Assert.assertTrue("必须带 [V8] 前缀：${error.message}", error.message.orEmpty().startsWith("[V8]"))
        Assert.assertTrue("要保留原始 message：${error.message}", error.message.orEmpty().contains("TypeError"))
    }

    /** 原始 message 只留前 200 字符，别把整段脚本塞进异常里。 */
    @Test
    fun errorMessageIsTruncated() {
        val long = "E".repeat(500)
        val error = decodeV8Error(wire("""{"ok":false,"e":"$long"}"""))
        val text = error.message.orEmpty()
        Assert.assertTrue("异常消息不该无限长：${text.length}", text.length < 260)
    }

    /** 连信封都拿不到 ⇒ 语法/解析错误：带上 console 里的最后一条报错。 */
    @Test
    fun nullCompletionIsParseErrorWithConsoleHint() {
        val error = decodeV8Error(null, "Uncaught SyntaxError: Unexpected token '}'")
        Assert.assertTrue(error.message.orEmpty().startsWith("[V8]"))
        Assert.assertTrue("要带上 console 报错：${error.message}", error.message.orEmpty().contains("SyntaxError"))
        // 没有 console 时也要能读
        Assert.assertTrue(decodeV8Error("null").message.orEmpty().startsWith("[V8]"))
    }

    @Test
    fun unexpectedEnvelopeShapeIsReported() {
        // 完成值是个字符串，但内容不是信封对象
        val error = decodeV8Error(wire("""["ok"]"""))
        Assert.assertTrue("形状不对要报出来：${error.message}", error.message.orEmpty().contains("形状"))
    }

    // ── 绑定 / 可用性（不进主线程的那几条路径）────────────────────────────

    /**
     * 没 `bind` 就直接降级：必须是**可读异常**，而不是切主线程时先炸一个 looper 错误。
     *
     * 这条断言刻意跑在纯 JVM 上（没有 `Dispatchers.Main`）：它证明了未绑定判定发生在
     * `withContext(Dispatchers.Main)` **之前** —— 否则真机之外的任何环境都只能看到
     * 「Module with the Main dispatcher had failed to initialize」。
     */
    @Test
    fun unboundRuntimeReportsReadableError() {
        val runtime = XbsWebViewJsRuntime()
        Assert.assertFalse("没绑定就不能自报可用", runtime.isAvailable())
        val error = try {
            runBlocking { runtime.evalRule("f", "return 1;", params) }
            null
        } catch (e: XbsWebViewJsException) {
            e
        }
        Assert.assertNotNull("未绑定时必须抛可读异常", error)
        val message = error!!.message.orEmpty()
        Assert.assertTrue("消息要说明未绑定 Context：$message", message.contains("未绑定 Context"))
        Assert.assertTrue("必须带 [V8] 前缀：$message", message.startsWith("[V8]"))
    }

    /** `bind` 之后即可用（WebView 懒创建），且重复绑定幂等、不抛。 */
    @Test
    fun bindMakesRuntimeAvailableAndIsIdempotent() {
        val runtime = XbsWebViewJsRuntime()
        Assert.assertFalse(runtime.isAvailable())

        val appContext = mockk<android.content.Context>(relaxed = true)
        val activityContext = mockk<android.content.Context>(relaxed = true)
        every { activityContext.applicationContext } returns appContext
        runtime.bind(activityContext)
        Assert.assertTrue("bind 之后 isAvailable 必须为 true", runtime.isAvailable())

        // 幂等：再绑一个不同的 context 不该抛，也不该把状态弄坏
        runtime.bind(mockk(relaxed = true))
        Assert.assertTrue(runtime.isAvailable())
    }

    // ── 辅助 ────────────────────────────────────────────────────────────

    /** 模拟 `evaluateJavascript` 回调：脚本返回字符串时，回调是它的 JSON 编码。 */
    private fun wire(envelope: String): String = XbsJsJson.toJson(envelope)!!

    private fun decodeV8Error(raw: String?, hint: String = ""): XbsWebViewJsException = try {
        decodeV8Result(raw, hint)
        throw AssertionError("应当抛 XbsWebViewJsException，实际正常返回")
    } catch (e: XbsWebViewJsException) {
        e
    }

    private class FakeNode(
        private val textValue: String,
        private val rawValue: String,
        private val attrs: Map<String, String>,
    ) : XbsNode {
        override fun text(): String = textValue
        override fun raw(): String = rawValue
        override fun tagName(): String = "p"
        override fun attributes(): Map<String, String> = attrs
        override fun select(xpath: String): List<XbsNode> = emptyList()
    }
}
