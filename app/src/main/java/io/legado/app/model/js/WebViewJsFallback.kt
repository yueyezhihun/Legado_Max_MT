package io.legado.app.model.js

/**
 * 「这条失败的 `@js` 规则是不是因为缺浏览器环境」——决定要不要降级到 [WebViewJsEngine]。
 *
 * ## 为什么要一个单独的判定
 *
 * 降级不是免费的：第一次要建 WebView（几十~几百 ms + 主线程），之后每条规则还要排一次队、
 * 多一次 IPC。更重要的是**换引擎不该掩盖写错的规则**：脚本数组越界、方法名拼错、语法错，
 * 都应该原样抛出原来的错——否则用户在别的设备上看到的是一条莫名其妙的 V8 报错，
 * 而真正的 `Cannot read property 'replace' of undefined` 被吞掉了。
 *
 * ## 判定规则
 *
 * 两个条件同时成立才降级：
 * 1. 消息里有 `ReferenceError` / `TypeError` / `is not defined` —— 即"运行时找不到东西"；
 * 2. 且提到浏览器独有的全局名：`document` / `window` / `DOMParser` / `fetch` /
 *    `XMLHttpRequest` / `atob` / `btoa` / `navigator` / `localStorage`。
 *
 * 于是：
 * - `ReferenceError: "document" is not defined` → 降级（Rhino 没有 DOM，V8 有）；
 * - `ReferenceError: myVar is not defined` → **不降级**（自定义变量没定义，换引擎也不会好，
 *   而且这条错是脚本自己的 bug，必须让用户看到）；
 * - `ArrayIndexOutOfBoundsException: length=3; index=5` → 不降级；
 * - `SyntaxError: unexpected token` → 不降级。
 *
 * ## 一个刻意的裁剪：只看报错的首行
 *
 * Rhino 抛的错会把**出错行的源码上下文**（`\nSource context:\n…`）拼进 message 里。
 * 若拿整段 message 去匹配，规则里恰好写着 `document.querySelector(...)` 时，
 * 一条纯 Java 错误（甚至一条语法错）也会因为"源码里出现过 document"被误判成缺 DOM。
 * 所以匹配前先切掉 `Source context` 那段——报错归因只看错误本身。
 */
object WebViewJsFallback {

    /**
     * 浏览器独有、V8 里有而 Rhino（ES5 无 DOM）里没有的全局名。
     *
     * 大小写敏感 + 词边界：`org.jsoup.nodes.Document`（大写 D）不会被当成 `document`；
     * `fetching` 里的 `fetch` 也不会命中。
     */
    private val BROWSER_GLOBAL_PATTERN = Regex(
        "\\b(document|window|DOMParser|fetch|XMLHttpRequest|atob|btoa|navigator|localStorage)\\b"
    )

    /** "找不到东西"这一类：Rhino 的 `ReferenceError` / `TypeError`，或引擎直接说 `is not defined`。 */
    private val ENV_ERROR_PATTERN = Regex("\\b(ReferenceError|TypeError)\\b|is not defined")

    /** `Source context` 之前的那段才是报错本身（见类 KDoc 的"刻意的裁剪"）。 */
    private val SOURCE_CONTEXT_MARKER = "\nSource context"

    /** 顺着 cause 链最多看几层，防止异常链自己成环。 */
    private const val MAX_CAUSE_DEPTH = 8

    /** 这条 message 像不像"缺浏览器环境"。 */
    fun shouldFallback(message: String): Boolean {
        if (message.isBlank()) return false
        val head = message.substringBefore(SOURCE_CONTEXT_MARKER)
        return ENV_ERROR_PATTERN.containsMatchIn(head) && BROWSER_GLOBAL_PATTERN.containsMatchIn(head)
    }

    /**
     * 同 [shouldFallback]，但看整条异常链。
     *
     * 阅读引擎拿到的是 `com.script.ScriptException`（message 里已经有报错文本），Rhino 的原始
     * `EcmaError` 挂在 `cause` 上；两层都看一眼最稳，也兼容将来别处包一层的情况。
     */
    fun shouldFallback(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (shouldFallback(current.toString())) return true
            val cause = current.cause
            if (cause === current) return false
            current = cause
            depth++
        }
        return false
    }
}
