package io.legado.app.model.xbs.js.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.js.XbsJsJson
import io.legado.app.model.xbs.js.XbsJsScriptWrapper
import io.legado.app.model.xbs.js.XbsTextCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.coroutines.resume

/**
 * `@js:` 规则的**逃生通道**：在 Android WebView 的 V8 里跑 Rhino 跑不动的那条规则。
 *
 * ## 什么时候会走到这里
 *
 * `XbsJsResult.Unsupported` 只有两个来源（见 [XbsJsResult.Unsupported] 与 `XbsJsErrors`）：
 * 规则依赖浏览器独有全局对象（`document` / `fetch` / `XMLHttpRequest` …），或依赖本运行时
 * 没有的能力。调用方（规则层）收到它之后把**同一条规则**交给本实现重试一次。
 * 走到这里说明「这条规则要真浏览器」，因此这里给的是一个真 V8 环境。
 *
 * ## 已知限制（V8 里做不到的事，别指望在这里补齐）
 *
 * 1. **`nativeTool` 不存在**。宿主对象的注入依赖 Rhino 的 `ClassShutter` 与
 *    `Context.javaToJS`，V8 里没有这套桥；脚本若调用它会在 V8 里抛 `ReferenceError`。
 *    这是**如实**的表现（被我们的 try/catch 转成 `[V8] … is not defined`），不是假装支持。
 * 2. **`result` 只能是字符串**。节点传给 V8 时只取 `text()`（`XbsNode.text()`），
 *    `raw()` / `content()` 的差异、属性、`queryWithXPath` 全部丢失。
 *    判断方式：调用方 `params.result is XbsNode` 时就已经降级了 —— 依赖节点结构（`result.raw()`
 *    一类）的规则**不该**走逃生通道，应该在 Rhino 侧修好。
 * 3. **超时只是不再等待**。V8 里跑飞的死循环无法从外部中断（`WebView.stopLoading` 不打断 JS），
 *    那个 WebView 会一直被占用到脚本自己结束；之后排在它后面的调用会排队。
 * 4. **async 拿不到结果**：规则函数是同步调用的，返回 Promise 会被 `JSON.stringify` 成 `{}`。
 *    真要支持得再挂一条 `Promise` 回归通道（`WebViewCompat.addWebMessageListener`），
 *    P3 之前不做 —— 语料里没有 async 的 `@js` 规则。
 *
 * ## 线程与生命周期：绑定与创建**分离**
 *
 * - [bind] 任意线程可调，只记下 `applicationContext`，**不建 WebView**；[isAvailable] 的语义
 *   就是"已绑定 context"。所以调用方可以在启动的 IO 协程里顺手 bind，不必为 WebView 构造
 *   付启动时间（启动路径现在已经很重了）。
 * - WebView 是**懒创建**的：第一次降级时在 [evalRule] 的 `Dispatchers.Main` 段内、持锁创建，
 *   随后**挂起**等空白页就绪（`awaitReady`），不在主线程上自旋阻塞 —— 那才会 ANR。
 * - [init] 保留给老调用方：等价于 `bind` + 当前正好在主线程时顺手预热；**非主线程调用不抛**，
 *   那只是这次不预热而已。
 * - 单例复用：WebView 创建极慢（几十到几百 ms），每次新建还会泄漏 native 资源，所以整个进程
 *   只建一个，之后所有脚本都在它里面跑。
 * - 关掉 DOM 存储、数据库、文件访问、网络加载：这里只需要一个 JS 引擎，不需要浏览器能力。
 *
 * ## 与 Rhino 实现的共同点
 *
 * 包裹方式（函数名、形参顺序、调用语句）由 [XbsJsScriptWrapper] 统一生成，两处不可能拼出
 * 不同源码；参数一律 `JSON.parse` 成真对象（与 [XbsJsRuntime] 契约的 JSON 文本决定一致）。
 *
 * 纯逻辑（脚本拼接 / 返回值解码）都放在本文件顶层的 `internal` 函数里，不依赖 `WebView`，
 * 所以能在 JVM 单测里直接跑（`XbsWebViewJsRuntimeScriptTest`）。
 */
class XbsWebViewJsRuntime : XbsJsRuntime {

    /**
     * 已绑定的应用上下文（见 [bind]）。
     *
     * 只存 `applicationContext`：这个运行时活得比任何 Activity 都长，存 Activity 上下文就是确定性
     * 泄漏。非主线程读它是安全的（[Context.getApplicationContext] 只是读一个字段）。
     */
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var webView: WebView? = null

    /** 空白页加载完成前 `evaluateJavascript` 会被丢掉，所以要等它。 */
    @Volatile
    private var pageReady: CompletableDeferred<Unit>? = null

    /** V8 的 `console` / 解析错误只在 `WebChromeClient` 里能看到；每次调用前清空。 */
    private val consoleLines: MutableList<String> = Collections.synchronizedList(ArrayList<String>())

    /** 单 WebView + 单 console 缓冲 ⇒ 求值必须排队（规则层会并发求值列表项）。 */
    private val mutex = Mutex()

    /**
     * 只记下应用上下文，**不建 WebView**。任意线程、任意时刻可调，重复调用幂等。
     *
     * 这就是"绑定与创建分离"的意义：启动路径只要一行 `bind(appCtx)`（IO 协程里即可），
     * 不必为几十~几百 ms 的 WebView 构造付启动时间；真正的创建推迟到第一次降级。
     */
    fun bind(context: Context) {
        // 已绑定就保留先到的那个：换一个 context 不会让已经跑起来的 WebView 变好
        if (appContext != null) return
        appContext = context.applicationContext ?: context
    }

    /**
     * 老入口：等价于 [bind]，并**在当前正好是主线程时**顺手把 WebView 建好（老调用方零改动）。
     *
     * 非主线程调用**不抛** —— 那不是错误，只是这次不预热，等第一次 [evalRule] 再懒创建。
     */
    fun init(context: Context) {
        bind(context)
        if (Looper.myLooper() == Looper.getMainLooper()) ensureWebView()
    }

    /** 语义是"已绑定 context"（绑定之后 [evalRule] 会自己懒创建 WebView）。 */
    fun isAvailable(): Boolean = appContext != null

    override suspend fun evalRule(
        functionName: String,
        body: String,
        params: XbsJsParams,
    ): XbsJsResult {
        if (body.isBlank()) return XbsJsResult.Value(null)
        // 先在当前线程判绑定：这一步不需要主线程，失败时给的是可读异常，
        // 而不是切换到 Main 时先炸一个"没有主线程 looper"的底层错误
        if (appContext == null) throw XbsWebViewJsException("[V8] 逃生通道未绑定 Context")
        return withContext(Dispatchers.Main) {
            // 只有一个 WebView、一份 console 缓冲：并发调用必须串行，否则两次求值的 console 会互相污染
            mutex.withLock {
                val view = ensureViewReady()
                val script = buildV8Script(functionName, body, params)
                clearConsole()
                val raw = evaluate(view, script)
                decodeV8Result(raw, consoleHint())
            }
        }
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 懒创建 + 等空白页就绪。**主线程、且已持锁**时调用。
     *
     * 创建本身是同步的（WebView 只能在创建它的线程上构造，逃不掉），但"等 `loadDataWithBaseURL`
     * 完成"是**挂起**等待，不在主线程上阻塞自旋。
     */
    private suspend fun ensureViewReady(): WebView {
        webView?.let { view ->
            awaitReady(pageReady ?: throw XbsWebViewJsException("[V8] 逃生通道状态异常：pageReady 为空"))
            return view
        }
        ensureWebView()
        val view = webView ?: throw XbsWebViewJsException("[V8] 逃生通道状态异常：WebView 创建失败")
        awaitReady(pageReady ?: throw XbsWebViewJsException("[V8] 逃生通道状态异常：pageReady 为空"))
        return view
    }

    /** 建唯一的 WebView。**主线程**调用，重复调用安全。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "XbsWebViewJsRuntime 只能在主线程创建 WebView（WebView 只能在创建它的线程上使用）"
        }
        if (webView != null) return
        synchronized(this) {
            if (webView != null) return
            val context = appContext ?: throw XbsWebViewJsException("[V8] 逃生通道未绑定 Context")
            val ready = CompletableDeferred<Unit>()
            val view = WebView(context)
            with(view.settings) {
                javaScriptEnabled = true
                domStorageEnabled = false
                databaseEnabled = false
                // 逃生通道不需要任何网络/文件能力：只借 V8 这台引擎
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = true
                setSupportMultipleWindows(false)
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            view.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val text = consoleMessage?.message() ?: return true
                    synchronized(consoleLines) {
                        if (consoleLines.size >= MAX_CONSOLE_LINES) consoleLines.removeAt(0)
                        consoleLines.add(text)
                    }
                    // 返回 true 表示"已处理"，避免再刷一条 logcat 噪音；内容我们自己带回异常里
                    return true
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    ready.complete(Unit)
                }
            }
            view.loadDataWithBaseURL(BASE_URL, BLANK_PAGE, "text/html", "utf-8", null)
            pageReady = ready
            webView = view
        }
    }

    private suspend fun awaitReady(ready: CompletableDeferred<Unit>) {
        try {
            withTimeout(READY_TIMEOUT_MS) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            throw XbsWebViewJsException(
                "[V8] 空白页 ${READY_TIMEOUT_MS}ms 内没加载完成，逃生通道本次不可用"
            )
        }
    }

    /**
     * 跑一段脚本并拿回**字符串**完成值（Android 只会回传 JSON 编码后的标量/字符串）。
     *
     * `withTimeout` 只是不再等；V8 里跑飞的脚本无法从外部中断（见类 KDoc 限制 3）。
     */
    private suspend fun evaluate(view: WebView, script: String): String? {
        val raw = try {
            withTimeout(EVAL_TIMEOUT_MS) {
                suspendCancellableCoroutine<String?> { continuation ->
                    // 回调来自 WebView 线程；取消后 continuation 不再接受 resume
                    view.evaluateJavascript(script) { value ->
                        if (continuation.isActive) continuation.resume(value)
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw XbsWebViewJsException(
                "[V8] 脚本 ${EVAL_TIMEOUT_MS}ms 内没返回（V8 里的死循环无法中断，这个 WebView 会被占用到它自己结束）"
            )
        }
        return raw
    }

    private fun clearConsole() {
        synchronized(consoleLines) { consoleLines.clear() }
    }

    /** 解析错误只出现在 console 里，取最后几条拼一句人话带上。 */
    private fun consoleHint(): String = synchronized(consoleLines) {
        if (consoleLines.isEmpty()) "" else consoleLines.joinToString(" | ").take(MAX_MESSAGE_CHARS)
    }
}

/**
 * 逃生通道的可读失败。带 `[V8]` 前缀 + 原始 message 前 [MAX_MESSAGE_CHARS] 字符。
 *
 * 单独一个类型是为了让调用方能把它与 Rhino 的 `ScriptException` 区分开（前者说明"慢路径也
 * 没跑通"，后者说明"规则本身写错了"）。
 */
class XbsWebViewJsException(message: String) : IllegalStateException(message)

/**
 * 拼出要在 V8 里求值的整段源码。
 *
 * 形状（与 Rhino 的差异只有"实参怎么来"）：
 * ```js
 * (function() {
 *   var config = JSON.parse("…");
 *   var params = JSON.parse("…");
 *   var result = …;
 *   function <name>(config, params, result) {
 *   <body>
 *   }
 *   try { return JSON.stringify({ok: true, v: <name>(config, params, result)}); }
 *   catch (e) { return JSON.stringify({ok: false, e: String((e && e.message) || e)}); }
 * })();
 * ```
 *
 * 三个决定：
 * 1. 用 IIFE 包住：函数定义与调用是**同一段可解析源码**（与 [XbsJsScriptWrapper.wrap] 同构），
 *    同时把临时的 `config`/`params`/`result` 变量藏进函数作用域，不污染全局页。
 * 2. 返回 `JSON.stringify` 的**字符串**：跨 WebView 边界只能传字符串（Android 的回调给的是
 *    JSON 编码后的完成值），`decodeV8Result` 再还原成 [XbsJsResult]。
 * 3. 出错也写在字符串里而不是靠回调的 `null`：语法错时整段解析失败、完成值是 `null`，
 *    和"规则 `return null`"无法区分，所以**成功/失败都走同一个 `ok` 信封**，
 *    只有"信封都拿不到"才判定为解析错误（并带上 console 里最后一条报错）。
 */
internal fun buildV8Script(functionName: String, body: String, params: XbsJsParams): String {
    val definition = XbsJsScriptWrapper.definition(functionName, body)
    val call = XbsJsScriptWrapper.callExpression(functionName)
    return buildString {
        append("(function() {\n")
        append("var config = ").append(jsonParseCall(params.configJson)).append(";\n")
        append("var params = ").append(jsonParseCall(params.paramsJson)).append(";\n")
        append("var result = ").append(v8ArgumentLiteral(params.result)).append(";\n")
        append(definition).append('\n')
        append("try {\n")
        append("return JSON.stringify({ok: true, v: ").append(call).append("});\n")
        append("} catch (e) {\n")
        append("return JSON.stringify({ok: false, e: String((e && e.message) || e)});\n")
        append("}\n")
        append("})();")
    }
}

/** `JSON.parse("<json 文本>")`；空文本退化成 `{}`（让 `params.xxx` 是 `undefined` 而不是抛错）。 */
private fun jsonParseCall(jsonText: String): String {
    val text = jsonText.ifBlank { "{}" }
    return "JSON.parse(" + jsStringLiteral(text) + ")"
}

/**
 * `result` 实参的 JS 字面量。
 *
 * **节点只取 [XbsNode.text]**：V8 里没有宿主对象，`raw()` / `attributes()` / `queryWithXPath`
 * 都没法跨过去（见 [XbsWebViewJsRuntime] 类 KDoc 的限制 2）。
 */
internal fun v8ArgumentLiteral(result: Any?): String = when (result) {
    null -> "null"
    is XbsNode -> jsStringLiteral(result.text())
    is String -> jsStringLiteral(result)
    is Char -> jsStringLiteral(result.toString())
    is Boolean -> result.toString()
    is Number -> numberLiteral(result)
    is ByteArray -> jsStringLiteral(XbsTextCodec.decode(result))
    // 集合走 JSON：与 Rhino 侧同一个决定（结构与类型完全由 JSON 决定）
    is Map<*, *>, is Collection<*>, is Array<*> -> XbsJsJson.toJson(result) ?: "null"
    else -> jsStringLiteral(result.toString())
}

/** `NaN` / `Infinity` 不是合法 JS 字面量（`NaN` 其实是标识符），统一落成 `null`。 */
private fun numberLiteral(value: Number): String {
    val double = value.toDouble()
    return if (double.isNaN() || double.isInfinite()) "null" else value.toString()
}

/** JSON 字符串字面量就是合法 JS 字面量；Gson 会转义引号、反斜杠、控制字符与 U+2028/2029。 */
private fun jsStringLiteral(text: String): String = XbsJsJson.toJson(text) ?: "\"\""

/**
 * 把 V8 回传的完成值还原成 [XbsJsResult]。
 *
 * @param rawFromWebView `evaluateJavascript` 回调的原文：**JSON 编码过的**完成值
 *   （脚本返回的是字符串，所以这里要先解一层引号）。
 * @param consoleHint console 里最后的报错，只在"连信封都拿不到"时用于补齐可读原因。
 */
internal fun decodeV8Result(rawFromWebView: String?, consoleHint: String = ""): XbsJsResult {
    val envelopeText = rawFromWebView?.let { XbsJsJson.fromJson(it) } as? String
        ?: throw XbsWebViewJsException(
            "[V8] 脚本没有回传结果，多半是语法/解析错误" +
                if (consoleHint.isBlank()) "" else "：$consoleHint"
        )
    val envelope = XbsJsJson.fromJson(envelopeText) as? Map<*, *>
        ?: throw XbsWebViewJsException("[V8] 回传的 JSON 形状不对：" + envelopeText.take(MAX_MESSAGE_CHARS))
    if ((envelope["ok"] as? Boolean) != true) {
        val message = (envelope["e"] as? String).orEmpty().ifBlank { "未提供错误信息" }
        throw XbsWebViewJsException("[V8] 运行时错误：" + message.take(MAX_MESSAGE_CHARS))
    }
    // 键不存在 == 函数没返回值（JS 的 undefined 会被 JSON.stringify 省略）→ 对应 Rhino 侧的 null
    return XbsJsResult.Value(envelope["v"])
}

/** 空白页的 base url：给一个不会解析到真实站点的值。 */
private const val BASE_URL = "https://xbs.local/"

private const val BLANK_PAGE = "<html><head><meta charset=\"utf-8\"></head><body></body></html>"

/** 空白页加载的等待上限。首次 init 之后正常在几十 ms 内完成。 */
private const val READY_TIMEOUT_MS = 5000L

/** 单条规则在 V8 里的执行上限（Lead 指定 5000ms）。 */
private const val EVAL_TIMEOUT_MS = 5000L

/** 异常信息里保留的原始 message 长度上限。 */
private const val MAX_MESSAGE_CHARS = 200

/** 只留最后几条 console，够定位语法错即可，别把整段脚本的噪音攒起来。 */
private const val MAX_CONSOLE_LINES = 8
