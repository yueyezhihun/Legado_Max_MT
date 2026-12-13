package io.legado.app.model.xbs.js

/**
 * 从 Rhino 的错误消息里解析「未声明的标识符」，并判定它是不是"浏览器独有"的全局对象。
 *
 * 香色源把中文当变量名用，例如 `${encodeURIComponent(小说)}`、`encodeURIComponent(短剧)`
 * （iOS 端同一套兜底：`XBSJavaScriptCoreRunner.swift:126-139`，最多重试 4 次）。
 *
 * ## 为什么不能照抄 iOS 的前缀
 *
 * iOS 的 JavaScriptCore 报 `ReferenceError: Can't find variable: 小说`（标识符**不带引号**）；
 * Rhino 报 `ReferenceError: "小说" is not defined.`（**带引号**，且以句号结尾）。
 * 两者格式完全不同，直接按 iOS 的前缀解析永远拿不到东西。
 *
 * ## 为什么只取第一行
 *
 * [com.script.rhino.RhinoScriptEngine] 会把源码上下文和位置后缀拼进 `ScriptException.message`：
 *
 * ```
 * ReferenceError: "小说" is not defined.
 * Source context:
 *   1: encodeURIComponent(小说)
 *         ^
 *  in <script-13> at line number 1
 * ```
 *
 * 所以整段 `trim()` 之后当标识符是错的 —— 必须只看第一行、且只取 `is not defined` 之前的那截。
 *
 * ## 为什么纯 ASCII 的未声明变量不兜底
 *
 * 那是**真的写错了**（拼错变量名）。把 `foo` 也当字符串注入会把一个明确的 bug
 * 变成「URL 里多了一个 foo」这种静默错值，排查成本远高于直接报错。
 * 只有「非 ASCII 标识符」才是香色书源的真实惯用法。
 */
object XbsJsErrors {

    private const val MAX_IDENTIFIER_LENGTH = 32

    /**
     * 「浏览器/网络独有」的全局对象白名单。
     *
     * 只有命中这张表的未声明标识符才转成 `XbsJsResult.Unsupported`（交给 M2 的 WebView 逃生通道）。
     * **可枚举是硬要求**（Lead 明确）：判定必须是「查表」而不是「拿异常文本猜」——
     * 判错了要么把能跑的规则丢去慢路径，要么把跑不了的静默给空值，两种都极难查。
     *
     * 反过来，`JSON` / `Math` / `String` / `encodeURIComponent` 这类**标准内建**
     * 绝不允许出现在这里：它们本来就有，真报未声明说明是别的 bug。
     */
    private val WEB_ONLY_GLOBALS = setOf(
        "document",
        "window",
        "fetch",
        "XMLHttpRequest",
        "DOMParser",
        "localStorage",
        "sessionStorage",
        "navigator",
        "location",
        "jQuery",
    )

    /**
     * Rhino 实际形态：`ReferenceError: "小说" is not defined.`
     *
     * ⚠ **不能锚定行首**：引擎把 `RhinoException.toString()` 当 baseMessage 用
     * （`RhinoScriptEngine.createScriptException` 的 `exception.toString()` 分支），
     * 真实消息长这样：
     * `org.htmlunit.corejs.javascript.EcmaError: ReferenceError: "小说" is not defined.`
     * 加了 `^` 就一条都匹配不上 —— 这正是 2026-12-13 三条单测一起变红的原因（中文标识符没注进 scope）。
     */
    private val QUOTED = Regex("""ReferenceError:\s*"([^"]+)"\s+is not defined""")

    /** 版本差异保险：不带引号的同义文案。同样不锚定行首。 */
    private val BARE = Regex("""ReferenceError:\s*("?[\p{L}\p{N}_$]+"?)\s+is not defined""")

    /** JSC 形态。Android 不会产生，保留是为了跨端日志能对齐。 */
    private val JS_CORE = Regex("""ReferenceError:\s*Can't find variable:\s*(\S+)""")

    /** 标识符允许的字符：字母（含 CJK）、数字、下划线、美元符。 */
    private fun isIdentifierChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    /** 该名字是否属于「浏览器独有全局对象」白名单（纯查表，可单测）。 */
    fun isWebOnlyGlobal(name: String?): Boolean = name != null && name in WEB_ONLY_GLOBALS

    /**
     * 从 `ReferenceError` 消息里取出未声明的标识符名（**不限制字符集**，供白名单判定用）。
     *
     * @return 标识符名；消息不是「未声明标识符」类错误时返回 `null`
     */
    fun extractUndeclaredIdentifier(message: String?): String? {
        if (message.isNullOrBlank()) return null
        val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.isEmpty()) return null
        return (QUOTED.find(firstLine)
            ?: BARE.find(firstLine)
            ?: JS_CORE.find(firstLine))
            ?.groupValues?.getOrNull(1)
            ?.trim()
            ?.removeSurrounding("\"")
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_IDENTIFIER_LENGTH }
    }

    /**
     * 只认「非 ASCII 的未声明标识符」——中文变量名兜底的注入对象。
     *
     * @return 可以当字符串常量注入的标识符名；其他情况返回 `null`
     */
    fun extractUndeclaredNonAsciiIdentifier(message: String?): String? {
        val candidate = extractUndeclaredIdentifier(message) ?: return null
        return candidate.takeIf(::isInjectableIdentifier)
    }

    private fun isInjectableIdentifier(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_IDENTIFIER_LENGTH) return false
        // 必须含非 ASCII 字符：纯 ASCII 的未声明变量是真 bug，不能掩盖
        if (name.all { it.code < 0x80 }) return false
        return name.all(::isIdentifierChar)
    }
}
