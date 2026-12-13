package io.legado.app.model.xbs.js

import com.script.ScriptException
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert
import org.junit.Test

/**
 * [XbsRhinoJsRuntime] 的行为回归：包裹形状、非 ASCII 兜底、逃生通道信号、报错语义。
 *
 * 「非 ASCII 兜底」在这里是**端到端**验证的：真实规则体里写中文变量名，靠重试机制跑通，
 * 而不是只测一个正则解析器。
 */
class XbsRhinoJsRuntimeTest {

    private val runtime = XbsRhinoJsRuntime(sourceKey = "test")
    private val configJson = """{"host":"https://www.example.com"}"""

    private fun eval(body: String, params: XbsJsParams = XbsJsParams(configJson, "{}", null)): Any? {
        val result = runBlocking { runtime.evalRule("ruleA", body, params) }
        Assert.assertTrue("期望正常返回，实际 $result", result is XbsJsResult.Value)
        return (result as XbsJsResult.Value).value
    }

    /** 香色源把中文当变量名：`encodeURIComponent(小说)`，iOS 同款兜底最多重试 4 次。 */
    @Test
    fun undeclaredChineseIdentifierIsInjectedAsString() {
        Assert.assertEquals(
            "https://www.example.com/?q=%E5%B0%8F%E8%AF%B4",
            eval("return config.host + '/?q=' + encodeURIComponent(小说);"),
        )
    }

    /** 多个中文标识符要能连续注入（不是只兜一次）。 */
    @Test
    fun multipleChineseIdentifiersAreInjected() {
        val value = eval(
            """
            var t = typeof 短剧 === 'string' ? 短剧 : '';
            var n = typeof 小说 === 'string' ? 小说 : '';
            return n + '|' + t;
            """.trimIndent()
        )
        Assert.assertEquals("小说|短剧", value)
    }

    /**
     * 逃生通道判定必须可枚举（Lead 硬要求）：白名单里每个名字都要触发 `Unsupported`。
     *
     * 判错的两种后果都难查：把能跑的规则丢去 WebView（慢），或把跑不了的静默给空值。
     */
    @Test
    fun webOnlyGlobalsMapToUnsupported() {
        listOf("document", "window", "fetch", "XMLHttpRequest", "localStorage").forEach { name ->
            val result = runBlocking {
                runtime.evalRule("ruleA", "return $name.length;", XbsJsParams(configJson, "{}", null))
            }
            Assert.assertTrue("$name 应转 Unsupported，实际 $result", result is XbsJsResult.Unsupported)
            val reason = (result as XbsJsResult.Unsupported).reason
            Assert.assertTrue("reason 应含 $name，实际：$reason", reason.contains(name))
        }
    }

    /** 标准内建**绝不能**触发 Unsupported —— 它们本来就有，真报未声明说明是别的 bug。 */
    @Test
    fun standardBuiltinsNeverTriggerUnsupported() {
        listOf(
            "JSON.stringify({a:1})",
            "String(1)",
            "Math.max(1,2)",
            "encodeURIComponent('中')",
        ).forEach { expression ->
            val result = runBlocking {
                runtime.evalRule("ruleA", "return $expression;", XbsJsParams(configJson, "{}", null))
            }
            Assert.assertTrue("$expression 不该是 Unsupported：$result", result is XbsJsResult.Value)
        }
    }

    /** 纯 ASCII 的未声明变量不兜底：如实抛（真 bug 不许被掩盖）。 */
    @Test
    fun undeclaredAsciiIdentifierThrows() {
        val error = try {
            runBlocking { runtime.evalRule("ruleA", "return fooBarBaz;", XbsJsParams(configJson, "{}", null)) }
            null
        } catch (e: ScriptException) {
            e
        }
        Assert.assertNotNull("应抛出 ScriptException", error)
        Assert.assertTrue(error!!.message.contains("fooBarBaz"))
    }

    /** 语法错误如实抛，消息里带源码（便于调试面板定位）。 */
    @Test
    fun syntaxErrorIsPropagated() {
        val error = try {
            runBlocking { runtime.evalRule("ruleA", "return {{{;", XbsJsParams(configJson, "{}", null)) }
            null
        } catch (e: ScriptException) {
            e
        }
        Assert.assertNotNull("应抛出 ScriptException", error)
        Assert.assertTrue(error!!.message.isNotBlank())
    }

    /** 空规则体返回 `null`，不抛。 */
    @Test
    fun blankBodyReturnsNull() {
        Assert.assertNull(eval("   "))
    }

    /** 规则体没有 `return` 时结果为 `null`（与 iOS 的 undefined 语义一致）。 */
    @Test
    fun noReturnMeansNull() {
        Assert.assertNull(eval("var unused = 1 + 1;"))
    }

    /** 数字返回值要能被 Kotlin 侧直接用（`parseInt(params.pageIndex)` 这类结果）。 */
    @Test
    fun numberResultIsKotlinNumber() {
        val value = eval("return parseInt(params.pageIndex || '1', 10);", XbsJsParams(configJson, """{"pageIndex":7}""", null))
        Assert.assertEquals(7, value)
    }
}
