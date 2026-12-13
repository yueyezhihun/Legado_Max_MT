package io.legado.app.model.xbs.js

import org.junit.Assert
import org.junit.Test

/**
 * 包裹形状的硬验收（`SPEC:930-932`）。
 *
 * 这些断言刻意**逐字符**比较：Rhino 与 WebView 两个运行时必须拼出同一段源码，一旦有人
 * "顺手美化"了换行或把调用语句挪走，同一份源在两端的报错就对不上，而这类差异没有任何
 * 运行期信号（结果只是变了）。所以这里钉死形状，而不是断言"包含某几个片段"。
 */
class XbsJsScriptWrapperTest {

    @Test
    fun wrapIsDefinitionPlusCallStatement() {
        Assert.assertEquals(
            "function xbsJs_ab12(config, params, result) {\n" +
                "return 1;\n" +
                "}\n" +
                "xbsJs_ab12(config, params, result);",
            XbsJsScriptWrapper.wrap("xbsJs_ab12", "return 1;"),
        )
    }

    /** 规则体原样进函数，**不 trim**：行号偏移会让报错行列对不上 iOS。 */
    @Test
    fun bodyIsEmbeddedVerbatim() {
        val body = "\n  let a = 1\n  return a \n"
        val source = XbsJsScriptWrapper.wrap("f", body)
        Assert.assertTrue("规则体必须原样嵌入：$source", source.contains("{\n$body\n}"))
    }

    @Test
    fun illegalFunctionNameFallsBackToSafeValue() {
        Assert.assertEquals(XbsJsScriptWrapper.DEFAULT_FUNCTION_NAME, XbsJsScriptWrapper.sanitize("a-b"))
        Assert.assertEquals(XbsJsScriptWrapper.DEFAULT_FUNCTION_NAME, XbsJsScriptWrapper.sanitize(""))
        Assert.assertEquals(XbsJsScriptWrapper.DEFAULT_FUNCTION_NAME, XbsJsScriptWrapper.sanitize("1abc"))
        // 合法的不许被改（含 $ 与 _、以及非 ASCII 之外的常见形状）
        Assert.assertEquals("xbsJs_ab12", XbsJsScriptWrapper.sanitize("xbsJs_ab12"))
        // 非法名在 wrap 里也要回落，否则整段语法错
        Assert.assertTrue(
            XbsJsScriptWrapper.wrap("a b", "return 1;").startsWith("function __xbs_rule("),
        )
    }

    /** 定义与调用分开也可用（WebView 侧要先准备实参再调用）。 */
    @Test
    fun definitionAndCallAreConsistent() {
        val definition = XbsJsScriptWrapper.definition("f", "return 2;")
        val call = XbsJsScriptWrapper.callExpression("f")
        Assert.assertEquals("function f(config, params, result) {\nreturn 2;\n}", definition)
        Assert.assertEquals("f(config, params, result)", call)
        Assert.assertEquals(definition + "\n" + call + ";", XbsJsScriptWrapper.wrap("f", "return 2;"))
    }

    /** 形参顺序是 iOS 语义的一部分：`(config, params, result)`。 */
    @Test
    fun parametersMatchIosOrder() {
        Assert.assertEquals("config, params, result", XbsJsScriptWrapper.PARAMETERS)
        Assert.assertTrue(XbsJsScriptWrapper.wrap("f", "return 1;").contains("function f(config, params, result)"))
    }
}
