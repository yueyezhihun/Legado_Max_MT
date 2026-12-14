package io.legado.app.model.js

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "这条失败的规则该不该降级到 WebView V8" 的判定表。
 *
 * 这里全是**纯字符串逻辑**，没有一行 Android 依赖，所以是纯 JVM 单测。
 * 真正的 WebView 求值那一层在 JVM 上跑不起来（`Method … not mocked`），留真机/CI。
 */
class WebViewJsFallbackTest {

    // ── 正例：Rhino 缺浏览器全局 → 应该降级 ─────────────────────────────

    @Test
    fun missingDocumentFallsBack() {
        // Rhino 的实际报错形状（标识符带引号）
        assertTrue(WebViewJsFallback.shouldFallback("""ReferenceError: "document" is not defined."""))
    }

    @Test
    fun missingWindowFallsBack() {
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: window is not defined"))
    }

    @Test
    fun missingDomParserFallsBack() {
        assertTrue(WebViewJsFallback.shouldFallback("""ReferenceError: "DOMParser" is not defined."""))
    }

    @Test
    fun missingFetchFallsBack() {
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: fetch is not defined"))
    }

    @Test
    fun missingXmlHttpRequestFallsBack() {
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: XMLHttpRequest is not defined"))
    }

    @Test
    fun missingBase64HelpersFallBack() {
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: atob is not defined"))
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: btoa is not defined"))
    }

    @Test
    fun missingNavigatorAndLocalStorageFallBack() {
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: navigator is not defined"))
        assertTrue(WebViewJsFallback.shouldFallback("ReferenceError: localStorage is not defined"))
    }

    /** 浏览器全局已存在但用法不对（TypeError）同样说明"这里不是浏览器"。 */
    @Test
    fun domTypeErrorFallsBack() {
        assertTrue(
            WebViewJsFallback.shouldFallback("TypeError: document.querySelector is not a function")
        )
        assertTrue(
            WebViewJsFallback.shouldFallback("TypeError: window.setTimeout is not a function")
        )
    }

    /** 真实 Rhino 异常的 message 后面会拼源码上下文，首行报错仍然要能匹配。 */
    @Test
    fun envErrorWithSourceContextStillFallsBack() {
        val message = "ReferenceError: \"document\" is not defined. in <script-1> at line number 2\n" +
            "Source context:\n> 1: document.querySelectorAll('.x')"
        assertTrue(WebViewJsFallback.shouldFallback(message))
    }

    // ── 反例：脚本自己写错 / 与浏览器无关 → 一律不降级 ──────────────────

    /** 缺的是**自定义变量**：换引擎也不会好，而且这是脚本自己的 bug，必须原样抛给用户。 */
    @Test
    fun missingCustomVariableDoesNotFallBack() {
        assertFalse(WebViewJsFallback.shouldFallback("ReferenceError: myVar is not defined"))
        assertFalse(WebViewJsFallback.shouldFallback("ReferenceError: result is not defined"))
        assertFalse(WebViewJsFallback.shouldFallback("ReferenceError: book is not defined"))
    }

    /** 规则自己的运行时错误（数组越界）不该悄悄换引擎。 */
    @Test
    fun arrayIndexOutOfBoundsDoesNotFallBack() {
        assertFalse(
            WebViewJsFallback.shouldFallback(
                "java.lang.ArrayIndexOutOfBoundsException: Index 5 out of bounds for length 3"
            )
        )
        assertFalse(
            WebViewJsFallback.shouldFallback(
                "java.lang.IndexOutOfBoundsException: Index: 9, Size: 3"
            )
        )
    }

    /** TypeError 但没提到浏览器全局名 —— 是规则自己的类型错。 */
    @Test
    fun plainTypeErrorDoesNotFallBack() {
        assertFalse(
            WebViewJsFallback.shouldFallback(
                "TypeError: Cannot read property 'replace' of undefined"
            )
        )
        assertFalse(WebViewJsFallback.shouldFallback("TypeError: result.split is not a function"))
    }

    @Test
    fun syntaxErrorDoesNotFallBack() {
        assertFalse(WebViewJsFallback.shouldFallback("SyntaxError: Unexpected token '}'"))
        assertFalse(
            WebViewJsFallback.shouldFallback(
                "SyntaxError: missing ) after argument list in <script-2> at line number 1"
            )
        )
    }

    @Test
    fun nonJavaScriptFailuresDoNotFallBack() {
        assertFalse(WebViewJsFallback.shouldFallback("java.lang.NullPointerException"))
        assertFalse(WebViewJsFallback.shouldFallback("error: network unavailable"))
        assertFalse(WebViewJsFallback.shouldFallback(""))
        assertFalse(WebViewJsFallback.shouldFallback("   \n  "))
    }

    /** 词边界：`fetchData` / `myDocument` 不是浏览器全局名。 */
    @Test
    fun lookAlikeNamesDoNotFallBack() {
        assertFalse(WebViewJsFallback.shouldFallback("TypeError: fetchData is not a function"))
        assertFalse(WebViewJsFallback.shouldFallback("ReferenceError: myDocument is not defined"))
    }

    /** 大小写敏感：Java/JSoup 的 `Document` 类名不是浏览器的 `document`。 */
    @Test
    fun capitalisedDocumentDoesNotFallBack() {
        assertFalse(
            WebViewJsFallback.shouldFallback(
                "TypeError: org.jsoup.nodes.Document cannot be cast to java.util.Map"
            )
        )
    }

    /**
     * 关键边界：Rhino 的 message 会带上**出错行源码**。
     * 一条纯 Java 错误，只要源码里出现过 `document` 就降级 —— 那是错的（见类 KDoc 的裁剪说明）。
     */
    @Test
    fun sourceContextMentioningDocumentDoesNotFallBack() {
        val message = "TypeError: Cannot read property 'length' of undefined\n" +
            "Source context:\n> 1: document.querySelectorAll('.item').length"
        assertFalse(WebViewJsFallback.shouldFallback(message))
    }

    // ── 异常链重载 ─────────────────────────────────────────────────────

    @Test
    fun causeChainIsInspected() {
        val cause = RuntimeException("""ReferenceError: "document" is not defined.""")
        val outer = RuntimeException("规则执行失败", cause)
        assertTrue(WebViewJsFallback.shouldFallback(outer))

        // 外层消息不带任何线索时也要能看见 cause
        val blindOuter = RuntimeException(null as String?, cause)
        assertTrue(WebViewJsFallback.shouldFallback(blindOuter))
    }

    @Test
    fun unrelatedCauseChainDoesNotFallBack() {
        val cause = RuntimeException("java.lang.ArrayIndexOutOfBoundsException: Index 3 out of bounds")
        assertFalse(WebViewJsFallback.shouldFallback(RuntimeException("规则执行失败", cause)))
    }
}
