package io.legado.app.model.js

import com.google.gson.Gson
import com.script.rhino.RhinoScriptEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「脚本 → 信封拼接 → 回传字符串 → 解码」这条链路的**纯 JVM 单测**。
 *
 * WebView 本身在 JVM 上跑不起来（`Method … not mocked`），所以这里换一种做法：
 * 生成出来的那段源码是**标准 ES5**，直接喂给仓库里现成的 Rhino（`modules/rhino`）执行，
 * 把它的返回值当成 `evaluateJavascript` 的回调值再解码。这样验证的仍然是真链路：
 *
 * - 表达式规则（`result.replace(...)`）→ 完成值能拿到（这是用 `eval(<规则体>)` 的原因）；
 * - 语句规则（`var n=2; n*3`）→ 同样能拿到完成值；
 * - `undefined` / `null` 的区别；
 * - 引号、反斜杠、换行、U+2028 的转义（转义错了整段源码语法错，这里会直接抛）；
 * - 运行期报错 → `ok:false` 信封 → `Failure`。
 *
 * 唯一测不了的是 `htmlForDocument`：Rhino 里没有 `document`，那条路径只验结构（`document.open`
 * 必须出现在 `eval` 之前），真实 DOM 行为靠真机 / CI。
 */
class WebViewJsEnvelopeTest {

    // ── 源码形状 ────────────────────────────────────────────────────────

    @Test
    fun scriptIsAnIifeWithOkEnvelope() {
        val script = buildWebViewScript("result", mapOf("result" to "\"abc\""), null)
        assertTrue("必须是 IIFE（完成值才可控）：$script", script.startsWith("(function() {\n"))
        assertTrue("结尾必须是 IIFE 调用：$script", script.endsWith("})();"))
        // 规则体是**字符串**，交给 eval：表达式/语句都能拿完成值
        assertTrue("规则体必须走 eval：$script", script.contains("var __r = eval("))
        assertTrue("成功/失败共用一个信封：$script", script.contains("JSON.stringify({ok: true, v:"))
        assertTrue("运行期异常也要变成可读字符串：$script", script.contains("JSON.stringify({ok: false, e:"))
        // 绑定是 JSON 文本，浏览器侧 JSON.parse 成真对象
        assertTrue("绑定要走 JSON.parse：$script", script.contains("var result = JSON.parse(\"\\\"abc\\\"\");"))
    }

    @Test
    fun nullBindingBecomesJsNull() {
        val script = buildWebViewScript("result", mapOf("result" to null), null)
        assertTrue("null 绑定要落成 JS null：$script", script.contains("var result = null;"))
        assertFalse("null 绑定不该再 JSON.parse：$script", script.contains("var result = JSON.parse"))
    }

    @Test
    fun illegalBindingNameIsSkippedInsteadOfBreakingSyntax() {
        val script = buildWebViewScript("1", mapOf("a-b" to "1", "ok" to "1"), null)
        assertFalse("非法标识符不该拼进源码：$script", script.contains("var a-b"))
        assertTrue("合法名字照常绑定：$script", script.contains("var ok = JSON.parse(\"1\");"))
    }

    /** `htmlForDocument` 必须在求值**之前**换掉 document。 */
    @Test
    fun documentIsWrittenBeforeScriptRuns() {
        val html = "<p class=\"x\">hi</p>"
        val script = buildWebViewScript("document.title", emptyMap(), html)
        val openIndex = script.indexOf("document.open();")
        val writeIndex = script.indexOf("document.write(")
        val closeIndex = script.indexOf("document.close();")
        val evalIndex = script.indexOf("var __r = eval(")
        assertTrue("要调用 document.open：$script", openIndex >= 0)
        assertTrue("要调用 document.write：$script", writeIndex > openIndex)
        assertTrue("要调用 document.close：$script", closeIndex > writeIndex)
        assertTrue("document 必须先于脚本写好：$script", evalIndex > closeIndex)
        // HTML 里的引号要转义（这是 JSON 字符串字面量）
        assertTrue(
            "HTML 必须作为转义后的字符串字面量：$script",
            script.contains("""document.write("<p class=\"x\">hi</p>");""")
        )
    }

    @Test
    fun htmlNewlinesAreEscaped() {
        val script = buildWebViewScript("1", emptyMap(), "<html>\n<body>\n</body></html>")
        assertTrue(
            "换行必须转义，否则整段源码语法错：$script",
            script.contains("""document.write("<html>\n<body>\n</body></html>");""")
        )
    }

    // ── 真执行：表达式 / 语句 / undefined / null ────────────────────────

    /** 表达式规则（最常见的 `@js` 写法）能拿到完成值。 */
    @Test
    fun expressionRuleReturnsValue() {
        val result = runEnvelope("result.replace(/a/g, 'b')", mapOf("result" to "\"aaa\""))
        assertEquals("bbb", (result as WebViewJsResult.Value).value)
    }

    /** 语句规则（`var …; 表达式`）同样能拿到**最后那条**的完成值。 */
    @Test
    fun statementRuleReturnsCompletionValue() {
        val result = runEnvelope("var n = 2; n * 3")
        val value = (result as WebViewJsResult.Value).value
        assertNotNull(value)
        assertEquals(6.0, (value as Number).toDouble(), 0.0)
    }

    /** 隐式 `undefined` 与显式 `null` 都要落成 Kotlin 的 null，但信封里能区分。 */
    @Test
    fun undefinedAndNullAreDistinguished() {
        val undefined = runEnvelope("void 0") as WebViewJsResult.Value
        assertNull(undefined.value)
        assertTrue("undefined 要在信封里标记：$undefined", undefined.undefined)

        val nullValue = runEnvelope("null") as WebViewJsResult.Value
        assertNull(nullValue.value)
        assertFalse("显式 null 不算 undefined：$nullValue", nullValue.undefined)
    }

    @Test
    fun objectAndArrayValuesArrive() {
        val array = runEnvelope("[1, 'a', true]") as WebViewJsResult.Value
        assertEquals(listOf(1.0, "a", true), array.value)

        val obj = runEnvelope("({name: 'token', value: 't1'})") as WebViewJsResult.Value
        assertEquals(mapOf("name" to "token", "value" to "t1"), obj.value)
    }

    /** 多个绑定各走一次 JSON.parse，互相不串。 */
    @Test
    fun multipleBindingsWorkTogether() {
        val result = runEnvelope(
            "result + ':' + n + ':' + flag",
            mapOf("result" to "\"a\"", "n" to "7", "flag" to "true"),
        )
        assertEquals("a:7:true", (result as WebViewJsResult.Value).value)
    }

    // ── 转义：必须能让任意脚本/数据安全穿过字符串字面量 ─────────────────

    @Test
    fun trickyStringsSurviveEscaping() {
        // 引号、反斜杠、换行、U+2028/U+2029（JS 里算换行，转义漏了就是语法错）
        val tricky = "引号\"反斜杠\\换行\n隔离\u2028\u2029末"
        // jsStringLiteral 的输出必须是一个**合法的 JS 字符串字面量**，求值回来还是原文
        val evaluated = RhinoScriptEngine.eval(jsStringLiteral(tricky))
        assertEquals(tricky, evaluated)

        // 同一段字符串当规则体：长度能算出来，说明整段源码没被转义搞坏
        val result = runEnvelope(jsStringLiteral(tricky) + ".length")
        assertEquals(tricky.length.toDouble(), ((result as WebViewJsResult.Value).value as Number).toDouble(), 0.0)
    }

    // ── 运行期报错 ─────────────────────────────────────────────────────

    /** 规则在 V8 里报错（比如真的缺 `document`）→ 可读的 Failure，而不是静默 null。 */
    @Test
    fun runtimeErrorBecomesFailure() {
        val result = runEnvelope("document.title")
        assertTrue("运行期错误要给 Failure：$result", result is WebViewJsResult.Failure)
        val message = (result as WebViewJsResult.Failure).message
        assertTrue("要带上 [V8] 前缀：$message", message.startsWith("[V8]"))
        assertTrue("要保留原始报错：$message", message.contains("ReferenceError"))
    }

    // ── 解码：回调值的几种形态 ─────────────────────────────────────────

    @Test
    fun decodesCallbackWireFormat() {
        val wire = wireGson.toJson("""{"ok":true,"v":"abc"}""")
        val value = decodeWebViewJsResult(wire) as WebViewJsResult.Value
        assertEquals("abc", value.value)
    }

    /** 函数没返回值时信封里没有 `v` 键 —— 与 undefined 同一个结论：null。 */
    @Test
    fun missingValueKeyBecomesNull() {
        val wire = wireGson.toJson("""{"ok":true}""")
        val value = decodeWebViewJsResult(wire) as WebViewJsResult.Value
        assertNull(value.value)
        assertTrue(value.undefined)
    }

    /** 连信封都没回来（`null` / `"null"` / 空）⇒ 语法或解析错误。 */
    @Test
    fun missingEnvelopeIsFailure() {
        assertTrue(decodeWebViewJsResult(null) is WebViewJsResult.Failure)
        assertTrue(decodeWebViewJsResult("null") is WebViewJsResult.Failure)
        assertTrue(decodeWebViewJsResult("") is WebViewJsResult.Failure)
        assertTrue(decodeWebViewJsResult(wireGson.toJson("")) is WebViewJsResult.Failure)
    }

    @Test
    fun missingEnvelopeCarriesConsoleHint() {
        val failure = decodeWebViewJsResult(
            null,
            "Uncaught SyntaxError: Unexpected token '}'",
        ) as WebViewJsResult.Failure
        assertTrue("要带上 console 报错：${failure.message}", failure.message.contains("SyntaxError"))
    }

    @Test
    fun unexpectedEnvelopeShapeIsReported() {
        val failure = decodeWebViewJsResult(wireGson.toJson("""["ok"]""")) as WebViewJsResult.Failure
        assertTrue("形状不对要报出来：${failure.message}", failure.message.contains("形状"))
    }

    /** 异常原文只留前 200 字符，别把整段脚本塞进日志。 */
    @Test
    fun errorMessageIsTruncated() {
        val long = "E".repeat(500)
        val failure = decodeWebViewJsResult(
            wireGson.toJson("""{"ok":false,"e":"$long"}"""),
        ) as WebViewJsResult.Failure
        assertTrue("异常消息不该无限长：${failure.message.length}", failure.message.length < 260)
    }

    // ── 辅助 ────────────────────────────────────────────────────────────

    /** 模拟 `evaluateJavascript` 的回调：脚本返回字符串时，回调是它的 **JSON 编码**。 */
    private val wireGson = Gson()

    /**
     * 生成源码 → 用 JVM 里的 Rhino 执行（等价于 WebView 跑同一段 ES5）→ 按 Android 的回传
     * 编码方式解回来。
     */
    private fun runEnvelope(
        script: String,
        bindings: Map<String, String?> = emptyMap(),
        htmlForDocument: String? = null,
    ): WebViewJsResult {
        val generated = buildWebViewScript(script, bindings, htmlForDocument)
        val envelope = RhinoScriptEngine.eval(generated)
        assertTrue("JVM Rhino 里也必须返回字符串信封，实际：$envelope", envelope is String)
        return decodeWebViewJsResult(wireGson.toJson(envelope as String))
    }
}
