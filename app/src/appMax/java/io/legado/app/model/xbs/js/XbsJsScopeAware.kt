package io.legado.app.model.xbs.js

import org.htmlunit.corejs.javascript.VarScope

/**
 * 「这个宿主对象要用当前 JS 作用域才能干活」的标记接口。
 *
 * ## 为什么需要它
 *
 * `params.nativeTool.XPathParserWithSource(html)` 必须返回 [XbsJsNodeObject]（一个 `Scriptable`），
 * 否则脚本拿到的是 `NativeJavaObject`，方法名对不上、还带反射面。
 * 而造那个对象需要**当前作用域**（建真 `Array`、绑 `LambdaFunction` 的父作用域）。
 *
 * 实现方是 [XbsNativeTool]（由 T6 装配，构造时拿不到作用域），
 * 注入方是 [XbsRhinoJsRuntime]（每次求值手里正好有作用域）。两边都在本包里，
 * 这条依赖不会漏到外面去。
 *
 * ## 并发约定
 *
 * 一个 [XbsNativeTool] 实例对应一个书源；本运行时的求值是串行的（同一个 scope 内），
 * 所以实现方可以简单地把作用域记在字段里。**同一实例被两个线程并发求值时后写者胜** ——
 * 目前不存在这种调用方，若将来出现，应当按求值创建新实例（`XbsRhinoJsRuntime` 的 tool 参数本来
 * 就是每个 runtime 一份）。
 */
interface XbsJsScopeAware {

    /**
     * @param scope 当前求值作用域
     * @param evalScript 在同一作用域里求值一行脚本（用它建真 `Array`，不要自己 new 引擎对象）
     */
    fun attachJsScope(scope: VarScope, evalScript: (String) -> Any?)
}
