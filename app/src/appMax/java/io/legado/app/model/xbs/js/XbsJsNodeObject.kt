package io.legado.app.model.xbs.js

import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsNode
import org.htmlunit.corejs.javascript.Context
import org.htmlunit.corejs.javascript.LambdaFunction
import org.htmlunit.corejs.javascript.NativeObject
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.VarScope

/**
 * `@js` 里能拿到的**节点视图**：只有 iOS 那 5 个只读方法，没有任何别的入口。
 *
 * ## 为什么是「白名单式 NativeObject」而不是宿主对象
 *
 * 两条硬约束同时成立才行：
 * 1. 方法名必须逐字是 iOS 的 5 个（`raw` / `content` / `tagName` / `attributes` / `queryWithXPath`），
 *    因为 1084 个真源里 74 个写的是 `queryWithXPath(...)[0].content()`
 *    （`mtsk/Core/XBSKernel/HTML/XBSHTML+JSExport.swift:16-22`，白皮书写的 `searchWithXPathQuery`
 *    在真机上根本不存在）；
 * 2. 不能暴露任何「可写 / 可反射回宿主」的路径。
 *
 * 把 `XbsNode` 直接交给 Rhino 会变成 `NativeJavaObject`：方法名是 Kotlin 的
 * （`text()` 而不是 `content()`），而且反射面是整个类（含继承来的 `Object` 成员）。
 * 所以这里换个方向：本类**自己就是一个 `Scriptable`**（`NativeObject` 子类），
 * 属性只有下面这 5 个函数。`Context.javaToJS` 对 `Scriptable` 是原样透传（不包装、不泛化），
 * 因此脚本能看到的就只有这 5 个，`getClass` 之类连名字都不存在。
 *
 * ## 为什么它还得是 `XbsNode`
 *
 * 契约里 `XbsNativeToolApi.XPathParserWithSource` 的返回类型是 `XbsNode?`
 * （`XbsNativeToolApi.kt:144`），所以本类用 Kotlin 委托实现 `XbsNode by node` 来满足类型，
 * 但那些 Kotlin 方法**不会**出现在 JS 侧。
 *
 * ## 根文档的提示串必须复刻
 *
 * 对根文档调 `content()` / `raw()` / `tagName()` 时，iOS 返回固定提示「请在Child中使用」
 * （`XBSHTML+JSExport.swift:24-33`）；`attributes()` 返回 `{"title": 提示串}`。
 * 这是给源作者的诊断信息，**不是错误**：换成空串会让同一条规则在两端 diff 不上。
 */
internal class XbsJsNodeObject(
    private val node: XbsNode,
    private val scope: VarScope,
    private val evalScript: (String) -> Any?,
) : NativeObject(), XbsNode by node {

    private val isRoot: Boolean = node is XbsDocument

    init {
        // `LambdaFunction` 的构造可能要问当前 Context（引擎内部会用它挂原型链），
        // 而本对象也可能在"没有 JS 栈"的时候被造出来（`result` 实参物化），所以显式进一次。
        Context.enter()
        try {
            install()
        } finally {
            Context.exit()
        }
    }

    /**
     * 装 5 个方法。参数个数只是给 `Function.length` 用的信息，真正的校验在方法体里。
     */
    private fun install() {
        put(
            "raw", this,
            LambdaFunction(scope, "raw", 0) { _, _, _, _ ->
                if (isRoot) USE_ON_CHILD else node.raw()
            },
        )
        put(
            "content", this,
            LambdaFunction(scope, "content", 0) { _, _, _, _ ->
                // iOS 的 content 就是 xmlNodeGetContent（递归拼全部后代文本）= 契约的 text()
                if (isRoot) USE_ON_CHILD else node.text()
            },
        )
        put(
            "tagName", this,
            LambdaFunction(scope, "tagName", 0) { _, _, _, _ ->
                if (isRoot) USE_ON_CHILD else node.tagName()
            },
        )
        put(
            "attributes", this,
            LambdaFunction(scope, "attributes", 0) { _, _, _, _ ->
                // 包成真 JS 对象（iOS 那边是 NSDictionary）：`attrs.href`、`attrs['href']`、
                // `JSON.stringify(attrs)` 三种写法都必须成立，不能只靠 Java Map 包装凑合
                val result = NativeObject()
                attributes().forEach { (key, value) -> result.put(key, result, value) }
                result
            },
        )
        put(
            "queryWithXPath", this,
            LambdaFunction(scope, "queryWithXPath", 1) { _, _, _, args ->
                queryWithXPath(args.firstOrNull() as? String)
            },
        )
    }

    /** 根文档的 `attributes()` 也返回提示（`{"title": 提示串}`），与 iOS 一致。 */
    override fun attributes(): Map<String, String> =
        if (isRoot) mapOf("title" to USE_ON_CHILD) else node.attributes()

    /**
     * `queryWithXPath(xpath)`：返回**真 JS 数组**，元素是同类型的节点视图。
     *
     * 这里不用 `Context.newArray`（该 API 在本 fork 里的参数类型是 `VarScope`，
     * 跨版本签名不稳），而是借同一作用域里的一行脚本 `new Array(n)` 造数组 ——
     * 与参数物化走 `JSON.parse` 是同一个思路：**形状由 ECMAScript 决定，不靠我们对引擎 API 的理解**。
     *
     * @param xpath 空串/`null` 返回空数组（iOS 对空 xpath 走 libxml2 也会得空集）
     */
    fun queryWithXPath(xpath: String?): Any? {
        val nodes = if (xpath.isNullOrBlank()) emptyList() else node.select(xpath)
        val array = evalScript("new Array(${nodes.size})") as? Scriptable
            ?: return emptyList<Any?>()
        nodes.forEachIndexed { index, child ->
            array.put(index, array, XbsJsNodeObject(child, scope, evalScript))
        }
        return array
    }

    private companion object {
        /** iOS 二进制的原文，别翻译、别改标点（`XBSHTML+JSExport.swift:25`）。 */
        const val USE_ON_CHILD = "请在Child中使用"
    }
}
