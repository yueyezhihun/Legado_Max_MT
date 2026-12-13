package io.legado.app.model.xbs.rule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则切分器的黄金用例。
 *
 * 每个用例都对应 `STANDARREADER_2561_KERNEL_SPEC.md` §8.2 的一条明文规则，
 * 出错时**不会抛异常、只会静默改变求值结果**，所以这里必须逐条钉住。
 */
class XbsRuleDividerTest {

    @Test
    fun `single xpath stays one command`() {
        val commands = XbsRuleDivider.parse("//div[@id='content']")
        assertEquals(listOf(XbsRuleCommand.Path("//div[@id='content']")), commands)
    }

    @Test
    fun `xpath union pipe is not a pipeline delimiter`() {
        // 没有 @js:/@replace:/%@result 任何一个，单竖线属于 XPath 1.0 联合运算符
        val rule = """//div[@class="a"] | //div[@class="b"]"""
        assertEquals(listOf(XbsRuleCommand.Path(rule)), XbsRuleDivider.parse(rule))
    }

    @Test
    fun `spec example splits into three commands`() {
        // 规格 §8.2.1 的原始示例：|| 先切，再对每组按 | 切
        val commands = XbsRuleDivider.parse("//a/@href || //a/text() | @replace:http://")
        assertEquals(
            listOf(
                XbsRuleCommand.Path("//a/@href"),
                XbsRuleCommand.Path("//a/text()"),
                XbsRuleCommand.Replace("http://"),
            ),
            commands,
        )
    }

    @Test
    fun `double pipe protects xpath union from replace`() {
        val rule = """//div[@class="a"] | //div[@class="b"] || @replace:foo"""
        assertEquals(
            listOf(
                XbsRuleCommand.Path("""//div[@class="a"] | //div[@class="b"]"""),
                XbsRuleCommand.Replace("foo"),
            ),
            XbsRuleDivider.parse(rule),
        )
    }

    @Test
    fun `bare replace shorthand keeps whole segment`() {
        // 形如「替换内容@replace:目标正则」，段首没有 @replace:，自动补全为 Replace
        assertEquals(
            listOf(XbsRuleCommand.Replace("https://@replace:^http://")),
            XbsRuleDivider.parse("https://@replace:^http://"),
        )
    }

    @Test
    fun `percent result segment is a replace command`() {
        assertEquals(
            listOf(XbsRuleCommand.Replace("http://example.com%@result/read")),
            XbsRuleDivider.parse("http://example.com%@result/read"),
        )
    }

    @Test
    fun `explicit path prefix is stripped`() {
        assertEquals(listOf(XbsRuleCommand.Path("//div")), XbsRuleDivider.parse("@path://div"))
    }

    @Test
    fun `js at rule start swallows everything verbatim`() {
        val body = "return params.keyWord + '|' + config.host"
        val commands = XbsRuleDivider.parse("@js:$body")
        assertEquals(1, commands.size)
        val js = commands.single() as XbsRuleCommand.Js
        assertEquals(body, js.body)
    }

    @Test
    fun `js after path keeps body with double pipe inside`() {
        val commands = XbsRuleDivider.parse("//div||@js:var a = x || y; return a")
        assertEquals(2, commands.size)
        assertEquals(XbsRuleCommand.Path("//div"), commands[0])
        assertEquals(XbsRuleCommand.Js("var a = x || y; return a"), commands[1])
    }

    @Test
    fun `js body is preserved verbatim instead of being re-joined`() {
        // 整条规则外层 trim 一次，之后 body 内部（含前导空白、双空格）必须原样保留：
        // 「切完再用分隔符拼回去」的实现会顺手吃掉这些空白，对 JS 有实际影响。
        val commands = XbsRuleDivider.parse("//a || @js:  return  1 +  2 ")
        val js = commands.last() as XbsRuleCommand.Js
        assertEquals("  return  1 +  2", js.body)
    }

    @Test
    fun `blank rule yields no command`() {
        assertTrue(XbsRuleDivider.parse("   ").isEmpty())
    }
}
