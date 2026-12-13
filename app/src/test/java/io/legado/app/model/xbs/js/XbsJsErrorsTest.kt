package io.legado.app.model.xbs.js

import com.script.ScriptBindings
import com.script.ScriptException
import com.script.rhino.RhinoScriptEngine
import org.junit.Assert
import org.junit.Test

/**
 * 非 ASCII 未声明标识符兜底的**文案解析**回归。
 *
 * 这里的样本一半来自真引擎（[realRhinoMessageWithChineseIdentifier]），不是手写的期望值 ——
 * Rhino 的 `ReferenceError` 文案随时可能随引擎版本变（iOS 那套 `Can't find variable:` 前缀
 * 拿到这边一条都匹配不上），所以必须拿真实抛出的消息当夹具。
 */
class XbsJsErrorsTest {

    @Test
    fun realRhinoMessageWithChineseIdentifier() {
        val scope = RhinoScriptEngine.getRuntimeScope(ScriptBindings())
        val error = try {
            RhinoScriptEngine.eval("encodeURIComponent(小说)", scope)
            null
        } catch (e: ScriptException) {
            e
        }
        Assert.assertNotNull("引擎应该抛出 ReferenceError", error)
        val message = error!!.message
        // 真消息形状：ReferenceError: "小说" is not defined. + Source context + 行号后缀
        Assert.assertTrue("真实消息应含 is not defined: $message", message.contains("is not defined"))
        Assert.assertEquals("小说", XbsJsErrors.extractUndeclaredNonAsciiIdentifier(message))
    }

    @Test
    fun sourceContextTailIsIgnored() {
        val message = """
            ReferenceError: "短剧" is not defined.
            Source context:
              1: encodeURIComponent(短剧)
                    ^
             in <script-13> at line number 1
        """.trimIndent()
        Assert.assertEquals("短剧", XbsJsErrors.extractUndeclaredNonAsciiIdentifier(message))
    }

    /**
     * 真实消息带引擎的**类名前缀**（`RhinoException.toString()` 进了 baseMessage）。
     *
     * 这条是 2026-12-13 三条单测一起变红的根因：旧正则锚定了 `^ReferenceError:`，
     * 而真消息是 `org.htmlunit.corejs.javascript.EcmaError: ReferenceError: "小说" is not defined.`，
     * 于是一个标识符都解析不出来 —— 中文兜底与 M2 逃生通道同时失效。
     */
    @Test
    fun engineClassPrefixIsTolerated() {
        val message = """
            org.htmlunit.corejs.javascript.EcmaError: ReferenceError: "小说" is not defined.
            Source context:
              1: encodeURIComponent(小说)
                   ^
             in <script-7> at line number 1
        """.trimIndent()
        Assert.assertEquals("小说", XbsJsErrors.extractUndeclaredNonAsciiIdentifier(message))

        val domMessage = """org.htmlunit.corejs.javascript.EcmaError: ReferenceError: "document" is not defined."""
        Assert.assertEquals("document", XbsJsErrors.extractUndeclaredIdentifier(domMessage))
        Assert.assertTrue(XbsJsErrors.isWebOnlyGlobal(XbsJsErrors.extractUndeclaredIdentifier(domMessage)))
    }

    @Test
    fun bareMessageWithoutQuotesIsParsed() {
        // 版本差异保险：不同 Rhino 版本可能不带引号
        Assert.assertEquals("小说", XbsJsErrors.extractUndeclaredNonAsciiIdentifier("ReferenceError: 小说 is not defined."))
    }

    @Test
    fun jscStyleMessageIsParsed() {
        // 保留 JSC 形态是为了跨端日志可比；Android 正常不会产生
        Assert.assertEquals("小说", XbsJsErrors.extractUndeclaredNonAsciiIdentifier("ReferenceError: Can't find variable: 小说"))
    }

    @Test
    fun asciiIdentifierIsRejected() {
        // 纯 ASCII 的未声明变量是真写错了，注入会把 bug 变成静默错值
        Assert.assertNull(XbsJsErrors.extractUndeclaredNonAsciiIdentifier("ReferenceError: foo is not defined."))
        Assert.assertNull(XbsJsErrors.extractUndeclaredNonAsciiIdentifier("ReferenceError: \"parseIntx\" is not defined."))
    }

    @Test
    fun otherErrorsAreRejected() {
        Assert.assertNull(XbsJsErrors.extractUndeclaredNonAsciiIdentifier("TypeError: Cannot read property \"url\" from undefined"))
        Assert.assertNull(XbsJsErrors.extractUndeclaredNonAsciiIdentifier("SyntaxError: missing ; before statement"))
        Assert.assertNull(XbsJsErrors.extractUndeclaredNonAsciiIdentifier(null))
        Assert.assertNull(XbsJsErrors.extractUndeclaredNonAsciiIdentifier(""))
    }

    @Test
    fun structuralCharactersAreRejected() {
        Assert.assertNull(
            XbsJsErrors.extractUndeclaredNonAsciiIdentifier(
                "ReferenceError: \"小说(); alert(1)\" is not defined."
            )
        )
    }

    /**
     * 逃生通道白名单必须**可枚举、可单测**（Lead 硬要求）。
     *
     * 这里同时钉住"正例"和"反例"：标准内建进了白名单，就会把真 bug 静默丢给 WebView。
     */
    @Test
    fun webOnlyWhitelistIsEnumerable() {
        listOf("document", "window", "fetch", "XMLHttpRequest", "localStorage").forEach {
            Assert.assertTrue(it, XbsJsErrors.isWebOnlyGlobal(it))
        }
        listOf("JSON", "Math", "String", "encodeURIComponent", "params", "config", "result").forEach {
            Assert.assertFalse(it, XbsJsErrors.isWebOnlyGlobal(it))
        }
        Assert.assertFalse(XbsJsErrors.isWebOnlyGlobal(null))
    }

    @Test
    fun undeclaredIdentifierExtraction() {
        val message = """
            ReferenceError: "document" is not defined.
            Source context:
              1: document.title
                   ^
             in <script-3> at line number 1
        """.trimIndent()
        // 不限字符集：白名单判定要能拿到 ASCII 名字
        Assert.assertEquals("document", XbsJsErrors.extractUndeclaredIdentifier(message))
        Assert.assertEquals("小说", XbsJsErrors.extractUndeclaredIdentifier("ReferenceError: \"小说\" is not defined."))
        Assert.assertNull(XbsJsErrors.extractUndeclaredIdentifier("TypeError: x is not a function"))
        Assert.assertNull(XbsJsErrors.extractUndeclaredIdentifier(null))
    }
}
