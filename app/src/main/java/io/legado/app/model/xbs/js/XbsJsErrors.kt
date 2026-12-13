package io.legado.app.model.xbs.js

/**
 * 从 Rhino 的错误消息里解析「未声明的非 ASCII 标识符」。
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

    /** Rhino 实际形态：`ReferenceError: "小说" is not defined.` */
    private val QUOTED = Regex("""^ReferenceError:\s*"([^"]+)"\s+is not defined""")

    /** 版本差异保险：不带引号的同义文案。 */
    private val BARE = Regex("""^ReferenceError:\s*("?[\p{L}\p{N}_$]+"?)\s+is not defined""")

    /** JSC 形态。Android 不会产生，保留是为了跨端日志能对齐。 */
    private val JS_CORE = Regex("""^ReferenceError:\s*Can't find variable:\s*(\S+)""")

    /** 标识符允许的字符：字母（含 CJK）、数字、下划线、美元符。 */
    private fun isIdentifierChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '$'

    /**
     * @return 可以当字符串常量注入的标识符名；不是「未声明非 ASCII 标识符」时返回 `null`。
     */
    fun extractUndeclaredNonAsciiIdentifier(message: String?): String? {
        if (message.isNullOrBlank()) return null
        // Rhino 的消息是多行的（带 Source context），只看第一行
        val firstLine = message.lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.isEmpty()) return null
        val candidate = (QUOTED.find(firstLine)
            ?: BARE.find(firstLine)
            ?: JS_CORE.find(firstLine))
            ?.groupValues?.getOrNull(1)
            ?.trim()
            ?.removeSurrounding("\"")
            ?: return null
        return candidate.takeIf(::isInjectableIdentifier)
    }

    private fun isInjectableIdentifier(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_IDENTIFIER_LENGTH) return false
        // 必须含非 ASCII 字符：纯 ASCII 的未声明变量是真 bug，不能掩盖
        if (name.all { it.code < 0x80 }) return false
        return name.all(::isIdentifierChar)
    }
}
