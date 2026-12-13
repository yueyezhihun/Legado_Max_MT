package io.legado.app.model.xbs.js

import com.script.ScriptBindings
import com.script.ScriptException
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert
import org.junit.Test

/**
 * 节点注入与 `nativeTool` 的**真实引擎**测试（真 Rhino）。
 *
 * 纯逻辑部分（24 个 API 的取值、沙箱、解压）在 `XbsNativeToolTest` 里跑；
 * 这里只测"接线是否通"：脚本里能不能拿到只读节点视图、`params.nativeTool` 是否可调、
 * 以及「没有的能力要报出可读错误」这三件事。
 */
class XbsJsNodeAndNativeToolTest {

    private val configJson = """{"host":"https://a.com"}"""

    // ── 节点视图 ────────────────────────────────────────────────────────

    @Test
    fun nodeViewExposesOnlyTheFiveIosMethods() {
        val scope = newScope()
        scope["node"] = newView(scope, element())

        // content = 递归文本；raw = 原始片段；tagName / attributes 各就各位
        Assert.assertEquals("内容链接", eval("node.content()", scope))
        Assert.assertEquals("<p><a href=\"/x\">链接</a></p>", eval("node.raw()", scope))
        Assert.assertEquals("p", eval("node.tagName()", scope))
        Assert.assertEquals("/x", eval("node.attributes().href", scope))
        Assert.assertEquals("/x", eval("node.attributes()['href']", scope))
        // 第 5 个方法返回**真 JS 数组**：74 个真源写的就是 queryWithXPath(...)[0].content()
        Assert.assertEquals("链接", eval("node.queryWithXPath('//a')[0].content()", scope))
        Assert.assertEquals("1", eval("String(node.queryWithXPath('//a').length)", scope))
        Assert.assertEquals("a", eval("node.queryWithXPath('//a')[0].tagName()", scope))
    }

    /**
     * 只有那 5 个：任何"顺手想想当然"的入口都不存在。
     *
     * 这条是安全性质的回归 —— 视图一旦退化成 Java 包装，`getClass` 之类就会冒出来。
     */
    @Test
    fun nodeViewLeaksNoReflectionSurface() {
        val scope = newScope()
        scope["node"] = newView(scope, element())
        Assert.assertEquals("undefined", eval("typeof node.getClass", scope))
        Assert.assertEquals("undefined", eval("typeof node.wait", scope))
        Assert.assertEquals("undefined", eval("typeof node.notify", scope))
        // 白皮书写的 searchWithXPathQuery 真机上不存在，我们也不提供
        Assert.assertEquals("undefined", eval("typeof node.searchWithXPathQuery", scope))
    }

    /** 不存在的入口必须**报可读错误**，不许静默返回空串。 */
    @Test
    fun missingNodeMethodIsALoudError() {
        val scope = newScope()
        scope["node"] = newView(scope, element())
        val error = try {
            eval("node.attr('href')", scope)
            null
        } catch (e: ScriptException) {
            e
        }
        Assert.assertNotNull("node.attr() 不存在，必须抛错而不是返回空串", error)
        Assert.assertTrue("错误消息要能看出缺什么：${error!!.message}", error.message.contains("attr"))
    }

    /** 根文档的 5 个方法照 iOS 返回固定提示串（不是错误、也不是空串）。 */
    @Test
    fun rootDocumentReturnsUseOnChildMessage() {
        val scope = newScope()
        scope["doc"] = newView(scope, FakeDocument(element()))
        Assert.assertEquals("请在Child中使用", eval("doc.content()", scope))
        Assert.assertEquals("请在Child中使用", eval("doc.raw()", scope))
        Assert.assertEquals("请在Child中使用", eval("doc.tagName()", scope))
        Assert.assertEquals("请在Child中使用", eval("doc.attributes().title", scope))
        // 但根文档照常能查子节点
        Assert.assertEquals("链接", eval("doc.queryWithXPath('//a')[0].content()", scope))
    }

    // ── @js 的 result 实参是节点 ────────────────────────────────────────

    @Test
    fun resultNodeIsInjectedAsView() {
        val runtime = XbsRhinoJsRuntime(sourceKey = "test")
        val result = runBlocking {
            runtime.evalRule(
                "ruleA",
                "return result.content() + '|' + result.attributes().href;",
                XbsJsParams(configJson, "{}", element()),
            )
        }
        Assert.assertTrue("期望正常返回，实际 $result", result is XbsJsResult.Value)
        Assert.assertEquals("内容链接|/x", (result as XbsJsResult.Value).value)
    }

    // ── nativeTool 接线 ────────────────────────────────────────────────

    @Test
    fun nativeToolIsCallableFromRule() {
        val tool = XbsNativeTool(FakeEnvForEngine(), "src")
        val runtime = XbsRhinoJsRuntime(sourceKey = "test", nativeTool = tool)
        val result = runBlocking {
            runtime.evalRule(
                "ruleA",
                "return params.nativeTool.base64Encode('中文abc');",
                XbsJsParams(configJson, "{}", null),
            )
        }
        Assert.assertEquals("5Lit5paHYWJj", (result as XbsJsResult.Value).value)
    }

    /** AES 返回字节 → `stringByObject` 拿文本，这条链最容易断在包装上（§3.3）。 */
    @Test
    fun nativeToolByteResultSurvivesStringByObject() {
        val tool = XbsNativeTool(FakeEnvForEngine(), "src")
        val runtime = XbsRhinoJsRuntime(sourceKey = "test", nativeTool = tool)
        val body = "var data = params.nativeTool.base64Decode('5Lit5paHYWJj'); " +
            "return params.nativeTool.stringByObject(data);"
        val result = runBlocking {
            runtime.evalRule("ruleA", body, XbsJsParams(configJson, "{}", null))
        }
        Assert.assertTrue("期望正常返回，实际 $result", result is XbsJsResult.Value)
        Assert.assertEquals("中文abc", (result as XbsJsResult.Value).value)
    }

    /**
     * Cookie 走宿主契约后，脚本侧必须拿到**真 JS 值**：
     * `cookiesByUrl` 是能 `JSON.stringify` 的真数组；`cookieByKey` 缺键是**假值**（不是空串）。
     *
     * 缺键到底是 `null` 还是 `undefined` 取决于 Rhino `WrapFactory.wrap(null)` 的分支
     * （Java 方法返回 `null` 之后的换算，离线无法确认），所以断言写成「`== null` 且不是空串」，
     * 两种引擎约定都成立 —— 源里写的是 `if (!c)`。
     */
    @Test
    fun cookiesByUrlIsRealJsArrayAndMissingKeyIsFalsy() {
        val env = FakeEnvForEngine()
        env.jar["https://a.com/x"] = linkedMapOf("token" to "t1")
        val tool = XbsNativeTool(env, "src")
        val runtime = XbsRhinoJsRuntime(sourceKey = "test", nativeTool = tool)
        val body = """
            var cs = params.nativeTool.cookiesByUrl('https://a.com/x');
            var missing = params.nativeTool.cookieByKey('nope');
            var hit = params.nativeTool.cookieByKey('token');
            return JSON.stringify(cs) + '|' + cs.length + '|' +
                (missing == null && missing !== '') + '|' + (missing ? 'truthy' : 'falsy') + '|' + hit;
        """.trimIndent()
        val result = runBlocking {
            runtime.evalRule("ruleA", body, XbsJsParams(configJson, "{}", null))
        }
        Assert.assertTrue("期望正常返回，实际 $result", result is XbsJsResult.Value)
        Assert.assertEquals(
            """[{"name":"token","value":"t1"}]|1|true|falsy|t1""",
            (result as XbsJsResult.Value).value,
        )
    }

    /** `XPathParserWithSource` 的返回值必须是**节点视图**（脚本能直接 `[0].content()`）。 */
    @Test
    fun xpathParserReturnsScriptableView() {
        val tool = XbsNativeTool(FakeEnvForEngine(), "src", FakeSelector())
        val runtime = XbsRhinoJsRuntime(sourceKey = "test", nativeTool = tool)
        val body = "return params.nativeTool.XPathParserWithSource('<html/>')" +
            ".queryWithXPath('//a')[0].content();"
        val result = runBlocking {
            runtime.evalRule("ruleA", body, XbsJsParams(configJson, "{}", null))
        }
        Assert.assertEquals("子节点", (result as XbsJsResult.Value).value)
    }

    // ── 辅助 ───────────────────────────────────────────────────────────

    private fun newScope(): ScriptBindings =
        RhinoScriptEngine.getRuntimeScope(buildScriptBindings { })

    private fun eval(script: String, scope: ScriptBindings): Any? =
        RhinoScriptEngine.eval(script, scope)

    private fun newView(scope: ScriptBindings, node: XbsNode): XbsJsNodeObject =
        XbsJsNodeObject(node, scope, { script -> RhinoScriptEngine.eval(script, scope) })

    private fun element(): FakeNode = FakeNode(
        textValue = "内容链接",
        rawValue = """<p><a href="/x">链接</a></p>""",
        tag = "p",
        attrs = mapOf("class" to "c", "href" to "/x"),
        children = listOf(FakeNode("链接", """<a href="/x">链接</a>""", "a", mapOf("href" to "/x"))),
    )

    private class FakeNode(
        private val textValue: String,
        private val rawValue: String = "",
        private val tag: String = "p",
        private val attrs: Map<String, String> = emptyMap(),
        private val children: List<XbsNode> = emptyList(),
    ) : XbsNode {
        override fun text(): String = textValue
        override fun raw(): String = rawValue.ifEmpty { textValue }
        override fun tagName(): String = tag
        override fun attributes(): Map<String, String> = attrs
        override fun select(xpath: String): List<XbsNode> = children
    }

    private class FakeDocument(private val inner: XbsNode) : XbsDocument, XbsNode by inner {
        override val isJson: Boolean = false
    }

    private class FakeSelector : XbsSelectorExecutor {
        override fun parseHtml(html: String): XbsDocument =
            FakeDocument(FakeNode("文档", "<html/>", "html", emptyMap(), listOf(FakeNode("子节点", "", "a"))))

        override fun parseJson(json: String): XbsNode = FakeNode("")

        override fun jsonPath(document: XbsNode, path: String): Any? = null
    }

    private class FakeEnvForEngine : io.legado.app.model.xbs.contract.XbsHostEnv {
        private val store = HashMap<String, String>()

        /** 生产实现走 `CookieStore`；这里只模拟「按 url 查到 / 查不到」。 */
        val jar = HashMap<String, Map<String, String>>()

        override fun cacheDir() = java.io.File(System.getProperty("java.io.tmpdir"))

        override fun sandboxRoot() = java.io.File(System.getProperty("java.io.tmpdir"))

        override fun log(tag: String, message: String) = Unit

        override fun kvGet(sourceKey: String, key: String): String? = store["$sourceKey::$key"]

        override fun kvSet(sourceKey: String, key: String, value: String?) {
            if (value == null) store.remove("$sourceKey::$key") else store["$sourceKey::$key"] = value
        }

        override fun cookieValue(url: String, name: String): String? = jar[url]?.get(name)

        override fun cookieMap(url: String): Map<String, String> = jar[url] ?: emptyMap()
    }
}
