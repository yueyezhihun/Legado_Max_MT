package io.legado.app.model.xbs.js

import com.script.CompiledScript
import com.script.ScriptBindings
import com.script.buildScriptBindings
import com.script.rhino.RhinoClassShutter
import com.script.rhino.RhinoScriptEngine
import org.htmlunit.corejs.javascript.Scriptable
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/**
 * 一条 `@js:` 规则求值用的作用域、编译缓存与安全边界。
 *
 * ## 为什么求值必须走这里的 [eval]
 *
 * 脚本只能经 [RhinoScriptEngine] 入口运行（引擎的 `allowScriptRun` 闸门与协程取消都在那里），
 * 而"宿主对象能被脚本看见"需要在**求值期间**挂 [RhinoClassShutter.withHostObjectClassAccess]。
 * 两件事只有包在同一个方法里才不会漏 —— 所以本类不暴露裸的 `compiled.eval`。
 *
 * ## 两层缓存
 *
 * 1. [localCache]：本次求值内的短生命周期缓存（`JSON.parse` / `JSON.stringify` / 包裹后的规则
 *    各编译一次，参数物化要用它们 3~4 次）；
 * 2. [SHARED_CACHE]：进程级，按**脚本原文**缓存编译结果。目录规则一页一条、全书上千页，
 *    不缓存就是"同一个 2 KB 脚本重编译一千次"。`CompiledScript` 编译时不带作用域，
 *    跨作用域复用因此是安全的（[com.script.rhino.RhinoCompiledScript] 也只持 `Script`）。
 */
internal class XbsRhinoScope(
    private val sourceKey: String,
    private val coroutineContext: CoroutineContext? = null,
    private val hostObjectClass: Class<*>? = null,
) {

    /** 供 [XbsJsValueMaterializer] 往真对象上挂宿主属性（`nativeTool`）。 */
    internal val bindings: ScriptBindings = RhinoScriptEngine.getRuntimeScope(buildScriptBindings { })
    private val localCache = HashMap<String, CompiledScript>()

    /**
     * 求值一段脚本。
     *
     * @throws com.script.ScriptException 语法错误、运行期错误（文案已带源码上下文）
     */
    fun eval(script: String): Any? {
        val compiled = localCache.getOrPut(script) { compile(script) }
        val hostClass = hostObjectClass
        return inBookSourcePolicy {
            if (hostClass == null) {
                compiled.eval(bindings, coroutineContext)
            } else {
                RhinoClassShutter.withHostObjectClassAccess(hostClass) {
                    compiled.eval(bindings, coroutineContext)
                }
            }
        }
    }

    /** 往全局作用域塞一个绑定（非 ASCII 标识符兜底、参数物化都用它）。 */
    fun putBinding(key: String, value: Any?) {
        bindings[key] = value
    }

    /** 读一个全局绑定；不存在返回 `null`（注意：与脚本里的 `undefined` 同义）。 */
    fun getBinding(key: String): Any? {
        val value = bindings.get(key, bindings)
        return if (value === Scriptable.NOT_FOUND) null else value
    }

    private fun compile(script: String): CompiledScript {
        SHARED_CACHE[script]?.let { return it }
        val compiled = RhinoScriptEngine.compile(script)
        // 简单容量兜底：书源多时不至于无限涨
        if (SHARED_CACHE.size >= MAX_SHARED_CACHE) SHARED_CACHE.clear()
        SHARED_CACHE[script] = compiled
        return compiled
    }

    private inline fun <T> inBookSourcePolicy(crossinline block: () -> T): T =
        RhinoClassShutter.withBookSourceClassPolicy(
            enabled = true,
            sourceLabel = sourceKey,
            block = { block() },
        )

    private companion object {
        const val MAX_SHARED_CACHE = 64
        val SHARED_CACHE = ConcurrentHashMap<String, CompiledScript>()
    }
}
