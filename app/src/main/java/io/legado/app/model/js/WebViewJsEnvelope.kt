package io.legado.app.model.js

import com.google.gson.Gson
import com.google.gson.GsonBuilder

/**
 * WebView 求值通道里**与 Android 完全无关**的那一层：拼给 WebView 的源码、解回传的信封。
 *
 * 单独成文件是为了能在**纯 JVM 单测**里直接验证（[WebViewJsEnvelopeTest]）：这里没有一行
 * `android.*`，只要 JVM + Gson 就能跑；`WebView` 那一侧（创建、主线程、超时）留给真机/CI。
 *
 * ## 为什么脚本要绕一层 `eval(<字符串>)`
 *
 * 阅读的 `@js` 规则体**既可能是表达式也可能是语句**：
 * `result.replace(/<[^>]+>/g, '')` 与 `var x = 1; x + 1` 都合法。若把规则体原样拼进
 * `(function(){ <规则体> })()`，表达式不会自动 `return`，拿不到完成值（这是 XBS 用
 * 「函数定义 + return」的形状所不适用于普通规则的原因）。
 *
 * 所以这里统一把规则体当**字符串**交给 `eval`：直接 `eval` 的完成值就是最后一条语句/
 * 表达式的值，两种写法都对；语法错误也变成**可捕获的异常**（走 `ok:false` 信封），
 * 而不是整段源码解析失败、回调只给 `"null"` 分不清是语法错还是规则返回了 null。
 *
 * ## 信封
 *
 * ```js
 * (function() {
 * try {
 *   <可选> document.open(); document.write("<html>"); document.close();
 *   <可选> var result = JSON.parse("…");       // 每个名字一条，作用域在这个 IIFE 里
 *   var __r = eval("<规则体>");
 *   return JSON.stringify({ok: true, v: (typeof __r === 'undefined' ? null : __r), u: …});
 * } catch (e) {
 *   // JS 的 Error 对象里 name 与 message 是分开的：message 不含 "ReferenceError:" 前缀，
 *   // 而调用方靠这一句判断"是缺 DOM 还是规则写错"，所以要把 name 拼回去。
 *   var __e = String((e && e.message) || e);
 *   try { if (e && e.name) __e = e.name + ': ' + __e; } catch (ignored) {}
 *   return JSON.stringify({ok: false, e: __e});
 * }
 * })();
 * ```
 *
 * 三个决定：
 * 1. **成功/失败都走同一个信封**：`evaluateJavascript` 的回调只给一个字符串，
 *    `null` 既可能来自语法错也可能来自"规则返回 null"，必须自己带 `ok` 位。
 * 2. **`undefined` 显式落成 `null` 并打 `u:true`**：`JSON.stringify` 会直接省略 undefined
 *    属性，Kotlin 侧就看不出"没返回值"与"返回了 null"的差别；顺手把那一位留在信封里。
 * 3. **字符串一律走 JSON 字面量**：浏览器侧用的 `JSON.parse` / `eval` 实参是**字符串**，
 *    引号、反斜杠、换行、U+2028/2029 都必须转义（Gson 负责这些），否则整段源码语法错。
 */

/** 回传 JSON 的解析只用这一份 Gson：不参与项目里那些实体适配器，行为可预期。 */
private val ENVELOPE_JSON: Gson = GsonBuilder().disableHtmlEscaping().create()

/** 合法 JS 标识符（只用来决定 bindings 能不能写成 `var <name> = …`）。 */
private val JS_IDENTIFIER = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

/** JSON 字符串字面量同时也是合法 JS 字符串字面量（Gson 转义引号/反斜杠/控制字符/U+2028/2029）。 */
internal fun jsStringLiteral(text: String): String = ENVELOPE_JSON.toJson(text)

/**
 * 名字 → 能不能当 JS 变量名。
 *
 * 非法名字**静默跳过**：它只会让该绑定在 V8 里是 `undefined`（脚本自己会报错），
 * 不该因为调用方写错一个键就把整次求值拼成语法错。
 */
internal fun isJsIdentifier(name: String): Boolean = JS_IDENTIFIER.matches(name)

/**
 * 拼出交给 `evaluateJavascript` 的整段源码（见文件 KDoc 的形状）。
 *
 * @param script 阅读 `@js` 规则体（表达式或语句），**原样**作为字符串交给 `eval`。
 * @param bindingsJson 名字 → **JSON 文本**（对象/数组/字符串/数字/null 都可以）；
 *   值为 `null` 表示该名字绑定到 JS 的 `null`。
 * @param htmlForDocument 非空时先用 `document.open/write/close` 把文档换成这段 HTML，
 *   让规则里的 `document.querySelector` 真能命中。
 */
internal fun buildWebViewScript(
    script: String,
    bindingsJson: Map<String, String?>,
    htmlForDocument: String?,
): String = buildString {
    append("(function() {\n")
    append("  try {\n")
    if (htmlForDocument != null) {
        // 先换文档再求值：document.write 是同步的，写完后同一个执行上下文里 querySelector 已可用。
        // 不还原：这个 WebView 只服务本次求值，调用方（WebViewJsEngine）用完会把页面重新清空。
        append("    document.open();\n")
        append("    document.write(").append(jsStringLiteral(htmlForDocument)).append(");\n")
        append("    document.close();\n")
    }
    for ((name, json) in bindingsJson) {
        if (!isJsIdentifier(name)) continue
        append("    var ").append(name).append(" = ")
        if (json == null) {
            append("null")
        } else {
            append("JSON.parse(").append(jsStringLiteral(json)).append(")")
        }
        append(";\n")
    }
    // var 是函数作用域：eval 里的直接 eval 能看见上面这些绑定
    append("    var __r = eval(").append(jsStringLiteral(script)).append(");\n")
    append("    return JSON.stringify({ok: true, v: (typeof __r === 'undefined' ? null : __r), ")
    append("u: (typeof __r === 'undefined')});\n")
    append("  } catch (e) {\n")
    // `e.name` 里才是 "ReferenceError"/"TypeError"：只取 `e.message` 会把错误类型丢掉，
    // 而调用方（日志、报障）恰恰靠这一句判断"是缺 DOM 还是规则写错"。
    // 单独 try 住：`e` 也可能是宿主包的异常对象，取 name 本身可能抛，不能让它把信封也带走。
    append("    var __e = String((e && e.message) || e);\n")
    append("    try { if (e && e.name) __e = e.name + ': ' + __e; } catch (ignored) {}\n")
    append("    return JSON.stringify({ok: false, e: __e});\n")
    append("  }\n")
    append("})();")
}

/**
 * 把 `evaluateJavascript` 的回调值还原成 [WebViewJsResult]。
 *
 * @param rawFromWebView 回调原文。脚本返回的是**字符串**，Android 会给它再套一层 JSON 编码
 *   （即多一层引号/转义），所以这里先解一层再解信封；`null` / `"null"` 说明连信封都没回来
 *   （语法错、页面被换掉、或求值被取消后迟到的回调）。
 * @param consoleHint `console` 里最后的报错，只在"连信封都拿不到"时用于补齐可读原因。
 */
internal fun decodeWebViewJsResult(
    rawFromWebView: String?,
    consoleHint: String = "",
): WebViewJsResult {
    if (rawFromWebView.isNullOrBlank()) return WebViewJsResult.Failure(missingEnvelope(consoleHint))
    val envelopeText = runCatching { ENVELOPE_JSON.fromJson(rawFromWebView, String::class.java) }
        .getOrNull() ?: return WebViewJsResult.Failure(missingEnvelope(consoleHint))
    val envelope = runCatching { ENVELOPE_JSON.fromJson(envelopeText, Any::class.java) }
        .getOrNull() as? Map<*, *> ?: return WebViewJsResult.Failure(
        "[V8] 回传的 JSON 形状不对：" + envelopeText.take(MAX_MESSAGE_CHARS)
    )
    if (envelope["ok"] != true) {
        val message = (envelope["e"] as? String).orEmpty().ifBlank { "未提供错误信息" }
        return WebViewJsResult.Failure("[V8] 运行时错误：" + message.take(MAX_MESSAGE_CHARS))
    }
    // 键不存在 == 完成值被 JSON.stringify 省略（函数、symbol 等）→ 与 undefined 同一个结论：null
    return WebViewJsResult.Value(
        value = envelope["v"],
        undefined = envelope["u"] == true || !envelope.containsKey("v"),
    )
}

private fun missingEnvelope(consoleHint: String): String =
    "[V8] 脚本没有回传结果，多半是语法/解析错误" +
        if (consoleHint.isBlank()) "" else "：$consoleHint"

/** 异常/回传信息里保留的原文长度上限，别把整段脚本塞进日志。 */
private const val MAX_MESSAGE_CHARS = 200
