package io.legado.app.model.xbs.js

/**
 * `@js:` 规则体的**唯一**包裹方式（iOS 同构，`SPEC:930-932`）。
 *
 * ## 为什么必须共享，而不是各实现自己拼
 *
 * 同一份源的两个运行时（[XbsRhinoJsRuntime] 与 `XbsWebViewJsRuntime`）必须对同一条规则
 * 给出同一套语义：函数名、形参顺序 `(config, params, result)`、非法函数名的回落、调用语句的
 * 位置。任何一处抄错，表现都是「同一份源在逃生通道里结果不同」，而这类差异最难查 ——
 * 没有异常，只有结果变了。所以这里只放**拼接**，不放求值；求值各实现自己负责。
 *
 * ## 为什么把"调用语句"也拼进源码
 *
 * Rhino 侧刻意不去 `Function.call`（那要手工 `Context.enter` 并绕过引擎的 `allowScriptRun`
 * 闸门与协程取消检查），而是把定义与调用一起求值。WebView 侧同理：脚本是**一段可解析的源码**，
 * 而不是「先建函数再调」的两步操作。
 */
internal object XbsJsScriptWrapper {

    /** 形参表。顺序与 iOS 一致，改动会让所有源的实参错位。 */
    const val PARAMETERS = "config, params, result"

    /**
     * 函数名非法时的替代名。
     *
     * iOS 侧的规则体是我们包裹出来的，名字来自 `XbsRuleEvaluator.jsFunctionName()` 的固定形状，
     * 正常不会非法；但 WebView 侧要把它拼进源码，一旦非法就是**整段语法错**，
     * 所以宁可静默降级到一个安全名字，也不要把调用方笔误升级成「这条规则跑不了」。
     */
    const val DEFAULT_FUNCTION_NAME = "__xbs_rule"

    private val JS_IDENTIFIER = Regex("""^[A-Za-z_$][A-Za-z0-9_$]*$""")

    /** 合法 JS 标识符原样返回，否则回落 [DEFAULT_FUNCTION_NAME]。 */
    fun sanitize(functionName: String): String =
        functionName.takeIf { JS_IDENTIFIER.matches(it) } ?: DEFAULT_FUNCTION_NAME

    /**
     * 只生成函数定义：`function <name>(config, params, result) { … }`。
     *
     * 给需要先准备实参、再调用的实现用（WebView 侧要先把 JSON 文本 parse 成对象）。
     */
    fun definition(functionName: String, body: String): String =
        "function ${sanitize(functionName)}($PARAMETERS) {\n$body\n}"

    /** 函数调用表达式：`<name>(config, params, result)`。 */
    fun callExpression(functionName: String): String =
        "${sanitize(functionName)}($PARAMETERS)"

    /**
     * 完整可求值源码：定义 + 调用语句。
     *
     * 返回值就是这段脚本的**完成值**（Rhino 侧即函数返回值）。
     * 除定义与调用外没有顶层副作用，所以非 ASCII 兜底重试时整段重跑与「只重调函数」语义等价。
     */
    fun wrap(functionName: String, body: String): String =
        definition(functionName, body) + "\n" + callExpression(functionName) + ";"
}
