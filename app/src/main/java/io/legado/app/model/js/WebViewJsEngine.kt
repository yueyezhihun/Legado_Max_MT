package io.legado.app.model.js

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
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
import kotlin.coroutines.resumeWithException

/**
 * 「脚本需要浏览器环境」时的**逃生通道**：在 WebView 的 V8 里跑一条 Rhino 跑不动的规则。
 *
 * ## 什么时候会走到这里
 *
 * 阅读引擎（[io.legado.app.model.analyzeRule.AnalyzeRule.evalJS]）执行 `@js` 规则时，Rhino 是
 * ES5 **没有 DOM**：脚本一碰 `document` / `window` / `DOMParser` / `fetch` / `XMLHttpRequest` /
 * `atob` / `navigator` / `localStorage` 就抛 `ReferenceError: "document" is not defined`，
 * 整条规则失败。判定逻辑在 [WebViewJsFallback]：**只有**这类"缺浏览器环境"的错才降级，
 * 脚本自己写错、数组越界一律原样抛出（换引擎不该掩盖写错的规则）。
 *
 * ## 与 XBS 内核那份实现的关系
 *
 * 形状抄的是 `appMax` 源集里的 `XbsWebViewJsRuntime`（懒创建 → 主线程加载空白页 →
 * `evaluateJavascript` 执行"定义 + 调用" → `{ok,v|e}` 信封回传 → Kotlin 解 JSON），
 * 但**不 import** 它：那份在 `appMax` 源集，appS / appLegacy 看不到，主源集引用会直接编译失败。
 * 差异只有一处：这里是**普通脚本**，不是固定签名的规则函数，脚本怎么拿完成值见
 * [buildWebViewScript] 的说明（统一 `eval(<规则体>)`，表达式/语句都能拿到完成值）。
 *
 * ## 生命周期：绑定与创建分离，平时零开销
 *
 * - [bind] 任意线程可调，只记下 `applicationContext`，**不建 WebView**（WebView 构造是几十到
 *   几百 ms 的主线程开销，启动路径不该为一条可能永远用不上的逃生通道付费）。
 * - WebView 在**第一次降级时**懒创建（主线程 + 持锁）；创建失败（设备没有 WebView provider）
 *   记进 [initFailed]，之后直接返回 [WebViewJsResult.Failure]，不再反复尝试。
 * - 单例复用：WebView 新建会泄漏 native 资源，整个进程只建一个。
 * - 关掉网络/文件/存储：这里只借一台 JS 引擎，不需要浏览器能力（`fetch` 一类的网络能力
 *   本通道**不支持**，见类尾的"已知限制"）。
 *
 * ## 已知限制（做不到的事，别指望在这里补齐）
 *
 * 1. **宿主对象不存在**：`java` / `cookie` / `cache` / `source` / `book`(实体) 这些 Rhino 侧
 *    的宿主桥在 V8 里没有，脚本若用 `java.ajax(...)` 会在 V8 里继续失败 —— 逃生通道**只救纯 JS**。
 * 2. **超时只是不再等待**：V8 里跑飞的死循环无法从外部中断（`stopLoading` 不打断 JS），
 *    超时后由 [markBroken] 把 WebView 标脏、在下次求值前销毁重建；旧的那个会一直被占用到
 *    脚本自己结束。
 * 3. **回传值必须能 JSON 化**：函数、symbol、循环引用都会降级成"没有返回值"或运行时错误；
 *    完成值同样是走一次 IPC 回来的，**超大字符串（正文级、近 1MB）有被 Binder 截断的风险**。
 * 4. **`document` 是无网络的真 DOM**：用 `htmlForDocument` 换进去的 HTML 里的 `<img>`/`<script src>`
 *    不会联网（网络与图片加载都被关掉）。
 *
 * ## 线程
 *
 * [eval] 是 suspend 的，**从主线程调用是安全的**（内部 `withContext(Dispatchers.Main)` 只是
 * 把 WebView 那一段挪到主线程，调用方线程不会被阻塞）。反过来 [io.legado.app.model.analyzeRule.AnalyzeRule]
 * 那个同步的 `evalJS` 只有在**非主线程**才该桥接过来 —— 在主线程序上 `runBlocking` 会与
 * `withContext(Dispatchers.Main)` 互等死锁，这一点由调用方负责（见 `AnalyzeRule.evalJsOnWebView`）。
 */
object WebViewJsEngine {

    /**
     * 已绑定的应用上下文（见 [bind]）。
     *
     * 只存 `applicationContext`：这个单例活得比任何 Activity 都长，存 Activity 就是确定性泄漏。
     */
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var webView: WebView? = null

    /** 空白页加载完成前 `evaluateJavascript` 会被丢掉，所以要等它。 */
    @Volatile
    private var pageReady: CompletableDeferred<Unit>? = null

    /** 设备上压根没有可用 WebView（构造就抛）时置位，之后不再反复尝试。 */
    @Volatile
    private var initFailed = false

    /** 上一次求值超时/被取消，WebView 状态不可信：下次求值前销毁重建。 */
    @Volatile
    private var needsRebuild = false

    /** 当前是否有一段求值正在这个 WebView 上跑（只在主线程读写）。 */
    @Volatile
    private var evaluating = false

    /** `console` / 解析错误只在 [WebChromeClient] 里能看到；每次求值前清空。 */
    private val consoleLines: MutableList<String> =
        Collections.synchronizedList(ArrayList<String>())

    /** 单 WebView + 单 console 缓冲 ⇒ 求值必须串行（规则层会并发求值列表项）。 */
    private val mutex = Mutex()

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 只记下应用上下文，**不建 WebView**。任意线程、任意时刻可调，重复调用幂等。
     *
     * 启动路径只要一行 `WebViewJsEngine.bind(this)`（放在 IO 协程里即可），不会产生主线程开销。
     */
    fun bind(context: Context) {
        // 已绑定就保留先到的那个：换一个 context 不会让已经跑起来的 WebView 变好
        if (appContext != null) return
        appContext = context.applicationContext ?: context
    }

    /** 能不能试降级：已绑定 Context，且之前没确认过设备没有 WebView。 */
    fun isAvailable(): Boolean = appContext != null && !initFailed

    /**
     * 在 WebView 的 V8 里执行一段脚本并拿到完成值。
     *
     * 永不抛异常（除非调用方协程被取消）：线程/WebView/超时这些失败一律折成
     * [WebViewJsResult.Failure]，让调用方决定是"抛原来的错"还是"忽略降级"。
     *
     * @param script 要执行的脚本（表达式或完整语句都行，见 [buildWebViewScript]）。
     * @param bindingsJson 名字 → **JSON 文本**；`null` 值表示绑定到 JS `null`。
     * @param htmlForDocument 非空时先把 WebView 的 document 换成这段 HTML 再求值。
     * @param timeoutMs 整段求值（含首次建 WebView、等空白页、跑脚本）的上限。
     */
    suspend fun eval(
        script: String,
        bindingsJson: Map<String, String?> = emptyMap(),
        htmlForDocument: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): WebViewJsResult {
        if (script.isBlank()) return WebViewJsResult.Failure("脚本为空，没有可执行内容")
        if (appContext == null) return WebViewJsResult.Failure("WebView V8 通道未绑定 Context")
        if (initFailed) return WebViewJsResult.Failure("当前环境没有可用的 WebView，V8 通道不可用")
        return try {
            val source = buildWebViewScript(script, bindingsJson, htmlForDocument)
            withTimeout(timeoutMs) {
                withContext(Dispatchers.Main) {
                    mutex.withLock { evalLocked(source, htmlForDocument) }
                }
            }
        } catch (e: TimeoutCancellationException) {
            // V8 里的死循环无法中断：这个 WebView 状态不可信，标脏让下次求值重建
            markBroken("脚本 ${timeoutMs}ms 内没有返回（V8 里的死循环无法中断，WebView 会一直被占用到脚本自己结束）")
        } catch (e: CancellationException) {
            markBroken("求值被取消")
            throw e
        } catch (e: Throwable) {
            WebViewJsResult.Failure("V8 求值失败：${e.javaClass.simpleName}: ${e.message ?: ""}".trim())
        }
    }

    // ------------------------------------------------------------------ 内部（主线程）

    /** 主线程、已持锁时调用。 */
    private suspend fun evalLocked(source: String, htmlForDocument: String?): WebViewJsResult {
        evaluating = true
        try {
            val view = ensureViewReady()
            clearConsole()
            val raw = evaluate(view, source)
            // 本次换掉了 document：这个 WebView 只服务这一次求值，下一次要干净页面
            if (htmlForDocument != null) reloadBlankPage()
            return decodeWebViewJsResult(raw, consoleHint())
        } finally {
            evaluating = false
        }
    }

    /** 懒创建 + 等空白页就绪。**主线程、且已持锁**时调用。 */
    private suspend fun ensureViewReady(): WebView {
        if (needsRebuild) {
            // 上一次求值超时/取消：旧 WebView 可能还在跑死循环，也不用它了
            needsRebuild = false
            destroyView()
        }
        webView?.let { view ->
            awaitReady()
            return view
        }
        createWebView()
        val view = webView ?: throw IllegalStateException("WebView 创建失败")
        awaitReady()
        return view
    }

    /** 建唯一的 WebView。**主线程**调用，重复调用安全。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "WebViewJsEngine 只能在主线程创建 WebView（WebView 只能在创建它的线程上使用）"
        }
        if (webView != null) return
        val context = appContext ?: return
        try {
            val view = WebView(context)
            with(view.settings) {
                javaScriptEnabled = true
                // 只需要 JS 引擎：存储、数据库、文件、网络全部关掉
                domStorageEnabled = false
                databaseEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkImage = true
                javaScriptCanOpenWindowsAutomatically = false
                mediaPlaybackRequiresUserGesture = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            // 个别 ROM 上没声明 INTERNET 权限时 blockNetworkLoads 会抛 SecurityException，
            // 这条不是必须的保险丝（页面本身是 data 加载），失败就算了
            runCatching { view.settings.blockNetworkLoads = true }
            view.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    val text = consoleMessage?.message() ?: return true
                    synchronized(consoleLines) {
                        if (consoleLines.size >= MAX_CONSOLE_LINES) consoleLines.removeAt(0)
                        consoleLines.add(text)
                    }
                    // 返回 true 表示"已处理"，内容我们自己带回失败信息里，别再刷 logcat 噪音
                    return true
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    // 读当前那一个：换文档后 [reloadBlankPage] 会换一个新的 deferred
                    pageReady?.complete(Unit)
                }
            }
            pageReady = CompletableDeferred()
            webView = view
            view.loadDataWithBaseURL(BASE_URL, BLANK_PAGE, "text/html", "utf-8", null)
        } catch (e: Throwable) {
            // 没有 WebView provider、或 WebView 初始化崩了：这次的逃生通道就是不可用，
            // 不要把异常丢给调用方（那会把"规则缺 DOM"变成"进程级崩溃"）
            initFailed = true
            webView = null
            pageReady = null
            Log.w(TAG, "WebView 创建失败，V8 逃生通道不可用", e)
        }
    }

    private suspend fun awaitReady() {
        val ready = pageReady ?: throw IllegalStateException("WebView 状态异常：pageReady 为空")
        ready.await()
    }

    /** 把页面换回空白页（上一次求值用 [htmlForDocument] 污染了 document）。**主线程**调用。 */
    private fun reloadBlankPage() {
        val view = webView ?: return
        pageReady = CompletableDeferred()
        view.loadDataWithBaseURL(BASE_URL, BLANK_PAGE, "text/html", "utf-8", null)
    }

    /** **主线程**调用：销毁并清空状态，下次求值会重建。 */
    private fun destroyView() {
        val view = webView ?: return
        webView = null
        pageReady = null
        runCatching {
            view.stopLoading()
            view.destroy()
        }
        clearConsole()
    }

    /**
     * 跑一段脚本并拿回**字符串**完成值（Android 只会回传 JSON 编码后的标量/字符串）。
     *
     * 超时由 [eval] 的 `withTimeout` 负责：这里只负责"回传就 resume"。
     */
    private suspend fun evaluate(view: WebView, source: String): String? =
        suspendCancellableCoroutine<String?> { continuation ->
            try {
                view.evaluateJavascript(source) { value ->
                    // 回调来自 WebView 所在线程；超时/取消后 continuation 不再接受 resume
                    if (continuation.isActive) continuation.resume(value)
                }
            } catch (e: Throwable) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        }

    /**
     * 求值失败且 WebView 状态不可信：标脏 + 顺手在空闲时销毁。
     *
     * 销毁必须发生在**主线程**，而超时点在调用方线程上，所以走 post；真正的重建保证在
     * [ensureViewReady] 里（读 [needsRebuild]），即使这条 post 没跑到也不会用坏实例。
     */
    private fun markBroken(reason: String): WebViewJsResult.Failure {
        needsRebuild = true
        mainHandler.post {
            // 可能已经有下一段求值抢到锁在跑：那就别动它的 WebView，让它自己按 needsRebuild 重建
            if (!evaluating) destroyView()
        }
        return WebViewJsResult.Failure(reason)
    }

    private fun clearConsole() {
        synchronized(consoleLines) { consoleLines.clear() }
    }

    /** 解析错误只出现在 console 里，取最后几条拼一句人话带上。 */
    private fun consoleHint(): String = synchronized(consoleLines) {
        if (consoleLines.isEmpty()) "" else consoleLines.joinToString(" | ").take(MAX_MESSAGE_CHARS)
    }

    private const val TAG = "AppTag.WebViewJsEngine"
}

/**
 * 逃生通道的求值结果。
 *
 * [Failure] **不抛异常**是有意的：调用方（[io.legado.app.model.analyzeRule.AnalyzeRule.evalJS]）
 * 要的是"降级没成 → 抛原来那个 Rhino 的错"，不是"再包一层 V8 的错"——原来的错更有信息量。
 */
sealed class WebViewJsResult {

    /**
     * @param undefined 完成值是 JS 的 `undefined`（或不可 JSON 化的函数等）。
     *   此时 [value] 同样是 `null`，这一位只是为了让调用方/日志能区分"没返回值"与"返回了 null"。
     */
    data class Value(val value: Any?, val undefined: Boolean = false) : WebViewJsResult()

    /** 没跑起来 / 跑出错 / 超时。message 是给人看的原因。 */
    data class Failure(val message: String) : WebViewJsResult()
}

/** 空白页的 base url：给一个不会解析到真实站点的值。 */
private const val BASE_URL = "https://legado.local/webview-js/"

private const val BLANK_PAGE =
    "<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body></body></html>"

/** 单条规则在整个通道里的执行上限（含首次建 WebView）。与 XBS 逃生通道保持一致。 */
private const val DEFAULT_TIMEOUT_MS = 5000L

/** 只留最后几条 console，够定位错误即可。 */
private const val MAX_CONSOLE_LINES = 8

/** 异常信息里保留的原始 message 长度上限。 */
private const val MAX_MESSAGE_CHARS = 200
