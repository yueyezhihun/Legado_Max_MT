package io.legado.app.model.xbs.js

import com.script.ScriptException
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNativeToolApi
import kotlinx.coroutines.currentCoroutineContext
import org.htmlunit.corejs.javascript.Scriptable

/**
 * `@js:` 规则求值的 Rhino 实现（M1 主路）。
 *
 * ## 执行形状：与 iOS 同构
 *
 * iOS 把规则体包成 `function <name>(config,params,result){…}` 再调用它
 * （`SPEC:930-932`）。这里同样包裹，但**把调用语句一起拼进源码**，而不是自己去
 * `Function.call` —— 后者需要手工 `Context.enter` 并绕过引擎的 `allowScriptRun` 闸门与
 * 协程取消检查；宁可重跑一遍整段包裹脚本，也不开那个口子。
 *
 * 代价：非 ASCII 兜底重试时整段脚本会重跑（iOS 只重调函数）。包裹脚本除定义与调用外没有
 * 顶层副作用，所以语义等价，只是多一次解释。
 *
 * ## 参数物化
 *
 * 见 [XbsJsValueMaterializer]：`config` / `params` 一律走 `JSON.parse` 得到真对象。
 *
 * ## 断了以后的表现
 *
 * 语法错误、运行期错误**如实上抛** [ScriptException]（消息里带源码上下文与行列号，与 iOS
 * 的报错语义要对得上）。只有两种情况转成 [XbsJsResult.Unsupported]：规则依赖浏览器环境
 * （`document` / `fetch` 等）或需要 M3 才有的能力 —— 那是给 M2 的 WebView 逃生通道的信号。
 *
 * 契约里提到的「找不到js函数:<name>」在本实现下不可能出现：函数是我们自己拼出来的，
 * 不是从脚本里查的。若将来改成"脚本自带函数、由我们调用"，那条文案必须补齐。
 */
class XbsRhinoJsRuntime(
    private val sourceKey: String = "xbs",
    /** `params.nativeTool` 的实现（[XbsNativeTool]）；为 `null` 时脚本里没有这个键。 */
    private val nativeTool: XbsNativeToolApi? = null,
) : XbsJsRuntime {

    override suspend fun evalRule(
        functionName: String,
        body: String,
        params: XbsJsParams,
    ): XbsJsResult {
        if (body.isBlank()) return XbsJsResult.Value(null)
        val scope = XbsRhinoScope(
            sourceKey = sourceKey,
            coroutineContext = currentCoroutineContext(),
            // 没有注入宿主对象时**不**放宽 ClassShutter —— 一张没有使用者的通行证只会变成后门
            hostObjectClass = nativeTool?.javaClass,
        )
        // 宿主能力需要当前作用域（`XPathParserWithSource` 要造真 JS 数组），每次求值前重新绑定
        (nativeTool as? XbsJsScopeAware)?.attachJsScope(scope.bindings, scope::eval)
        val materializer = XbsJsValueMaterializer(
            scope = scope.bindings,
            evalScript = scope::eval,
            // M3：节点以只读视图交给脚本（只有 iOS 那 5 个方法），不再走"抛异常"的默认实现
            nodeToJs = { node -> XbsJsNodeObject(node, scope.bindings, scope::eval) },
        )
        return try {
            materialize(scope, materializer, params)
            evaluate(scope, materializer, functionName, body)
        } catch (e: XbsUnsupportedException) {
            XbsJsResult.Unsupported(e.message ?: "规则需要本运行时没有的能力")
        }
    }

    // ------------------------------------------------------------------ 参数物化

    private fun materialize(
        scope: XbsRhinoScope,
        materializer: XbsJsValueMaterializer,
        params: XbsJsParams,
    ) {
        // nativeTool 是宿主对象，不能进 JSON 文本，只能在拿到真对象后另挂（与 iOS withNativeTool 同义）
        val hostProperties = if (nativeTool != null) mapOf(TOOL_KEY to nativeTool) else emptyMap()
        scope.putBinding("config", materializer.jsonObjectToJs(params.configJson, hostProperties))
        scope.putBinding("params", materializer.jsonObjectToJs(params.paramsJson, hostProperties))
        scope.putBinding("result", materializer.valueToJs(params.result))
    }

    // ------------------------------------------------------------------ 求值

    private fun evaluate(
        scope: XbsRhinoScope,
        materializer: XbsJsValueMaterializer,
        functionName: String,
        body: String,
    ): XbsJsResult {
        val jsName = functionName.takeIf { JS_IDENTIFIER.matches(it) } ?: DEFAULT_FUNCTION_NAME
        val source = "function $jsName(config, params, result) {\n$body\n}\n$jsName(config, params, result);"
        var retries = MAX_IDENTIFIER_RETRIES
        while (true) {
            try {
                return toResult(scope.eval(source), materializer)
            } catch (e: ScriptException) {
                val message = e.message
                // 逃生通道判定：只认白名单里的浏览器独有全局对象（查表，不猜文本）
                val missing = XbsJsErrors.extractUndeclaredIdentifier(message)
                if (XbsJsErrors.isWebOnlyGlobal(missing)) {
                    return XbsJsResult.Unsupported("规则依赖浏览器环境: $missing")
                }
                val identifier = XbsJsErrors.extractUndeclaredNonAsciiIdentifier(message)
                if (identifier == null) throw e
                if (retries <= 0) throw e
                // 已经注入过却还在报同一个未声明：说明注入没生效（作用域用错了），别空转
                if (scope.getBinding(identifier) != null) throw e
                retries--
                // 香色书源把中文当变量名用；把名字自身当字符串注入同名全局变量后重跑
                scope.putBinding(identifier, identifier)
            }
        }
    }

    private fun toResult(value: Any?, materializer: XbsJsValueMaterializer): XbsJsResult = when {
        value == null -> XbsJsResult.Value(null)
        value is String || value is Boolean -> XbsJsResult.Value(value)
        // 字节：iOS 的 data 返回类型，调用方会再喂给 nativeTool.stringByObject()
        value is ByteArray -> XbsJsResult.Value(value)
        value is Scriptable || value is Number -> XbsJsResult.Value(materializer.fromJson(materializer.jsToJson(value)))
        else -> XbsJsResult.Value(value)
    }

    private companion object {
        /** 与 iOS 对齐：`remainingRetries = 4`。 */
        const val MAX_IDENTIFIER_RETRIES = 4

        const val DEFAULT_FUNCTION_NAME = "__xbs_rule"
        const val TOOL_KEY = "nativeTool"

        val JS_IDENTIFIER = Regex("""^[A-Za-z_$][A-Za-z0-9_$]*$""")
    }
}
