package io.legado.app.model.xbs.rule

/**
 * `JSParser` 规则体的**前置整形**（把「两种写法」抹平成一种）。
 *
 * ## 为什么这里必须做，而不是改 JS 包装器
 *
 * `JSParser` 在香色里是**整段交给内核调用的函数体**，官方导出样本（《番茄小说-香色JS版》）
 * 写的是完整声明：
 *
 * ```js
 * function tocParser(config, params, result) { … return {list: …}; }
 * ```
 *
 * 而我们的 [XbsJsScriptWrapper] 会把它再包一层
 * `function <hash>(config, params, result) { <body> }` 然后调用 —— 双层定义后，
 * **内层函数声明了却没人调用**，返回值是 `undefined`：结果为空、不报错。
 * （iOS 的处理见 `Rule/XBSRuleDivider.swift:74-79`：先声明的完整函数要在同一全局里
 * 按 `functionName` 调。）
 *
 * 所以整形在**规则层**做：识别完整声明后，在原脚本末尾追加一句
 * `return <declaredName>(config, params, result);`。外层包装器照常工作，
 * 内层函数被显式调用 —— 两个运行时（Rhino / WebView）都不用改，也不会出现
 * 「同一份源在两个引擎里语义不同」。
 *
 * ## 为什么不用「剥掉 function 头再当函数体」
 *
 * 那需要按引号 / 正则字面量 / 注释做配对扫描才能找到真正的收尾 `}`。番茄源的脚本里
 * 有大量正则与字符串（`/<\/?em>/g`、`'{--'`），一次扫描错位就把**整段脚本变成语法错**；
 * 而「追加一句 return」只需要认开头那一个函数名，识别失败时原样返回，最坏情况等于今天的
 * 行为（返回 `undefined`），不会把能跑的源弄坏。
 *
 * ## 只读、纯函数
 *
 * 不碰 params、不碰运行时，便于纯 JVM 单测（`XbsJsParserTest`）。
 */
object XbsJsParser {

    /** `JSParser` 允许带 `@js:` 前缀（iOS `XBSResponseParser.swift:46` 会剥掉）。 */
    private const val JS_PREFIX = "@js:"

    /** 形参表。与 `XbsJsParams` 的三项顺序一致，改动会让所有源的实参错位。 */
    private const val PARAMETERS = "config, params, result"

    /**
     * 开头是不是一个**完整函数声明**；是就取其函数名。
     *
     * 允许前置空白与 `async`（`async` 形态在 Rhino 上会走 `Unsupported` → 逃生通道，
     * 这里只负责把名字认出来，不假装支持）。
     */
    private val DECLARED_FUNCTION =
        Regex("""^\s*(?:async\s+)?function\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*\([^)]*\)\s*\{""")

    /**
     * 整形后的规则体。返回空串表示「没有 JSParser」。
     *
     * 三种输入：
     * 1. **完整函数声明且脚本到此结束** → 追加 `return <name>(config, params, result);`；
     * 2. **完整函数声明但后面还有语句**（源自己已经调用了，例如 `… } f(config,params,result);`）
     *    → **原样返回**，绝不重复调用：JSParser 里常有 `nativeTool.setCache` 这类副作用，
     *    跑两遍不是幂等的；
     * 3. **裸函数体**（老式写法）→ 原样返回，由包装器包成函数。
     *
     * 关于第 1 条的判据「脚本去掉尾部空白后是否以 `}` 收尾」：不需要括号配对，
     * 也不会把 `{` 出现在字符串里的脚本误判 —— 字符串里的 `}` 如果在末尾，意味着
     * 脚本本身就没闭合，那种源本来就是错的。
     */
    fun prepare(rule: String): String {
        var script = rule.trim()
        if (script.startsWith(JS_PREFIX, ignoreCase = true)) {
            script = script.substring(JS_PREFIX.length).trim()
        }
        if (script.isEmpty()) return ""

        val declared = DECLARED_FUNCTION.find(script)?.groupValues?.get(1) ?: return script
        if (!script.trimEnd().endsWith("}")) return script

        return script + "\nreturn " + declared + "(" + PARAMETERS + ");"
    }
}
