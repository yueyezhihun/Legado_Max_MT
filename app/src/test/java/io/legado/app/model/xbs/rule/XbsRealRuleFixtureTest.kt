package io.legado.app.model.xbs.rule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实规则回归：`analysis/corpus/95txt_source.json` 的 `searchBook` 段原样抄录。
 *
 * 为什么值得单独一个文件：这些不是「为测试编的规则」，而是**线上在跑的规则**，
 * 它们同时踩到了切分器最难的几处——
 * - `@js:` 体里含 `||`（`String(result || '')`）和正则 `/\s+/`，绝不能按 `||` 错切；
 * - 链尾是 `…/@href||@js:` 这种「分隔符紧贴 `@js:`」的形状，切 head 会多出空段；
 * - `nextPageUrl` 的 `@js:` 体是多行（以 `\n` 开头）、含 `!==`、含 `/\d+/`；
 * - `requestInfo` 是**整条纯 `@js:`**，没有 `@path:` 段。
 *
 * 断言的是「切分形状」而不是「求值结果」：形状错了后面全错，而求值要等 T3/T5。
 */
class XbsRealRuleFixtureTest {

    @Test
    fun `plain xpath rule yields one path command`() {
        assertEquals(
            listOf(XbsRuleCommand.Path("""//div[contains(@class,'item')]""")),
            XbsRuleDivider.parse(LIST),
        )
    }

    @Test
    fun `book name rule keeps js body with double pipe untouched`() {
        val commands = XbsRuleDivider.parse(BOOK_NAME)
        assertEquals(2, commands.size)
        assertEquals(XbsRuleCommand.Path("//dl/dt/a/text()"), commands[0])
        val js = commands[1] as XbsRuleCommand.Js
        assertEquals("""return String(result || '').replace(/\s+/g, ' ').trim();""", js.body)
    }

    @Test
    fun `cover rule keeps regex and fallback inside js body`() {
        val commands = XbsRuleDivider.parse(COVER)
        assertEquals(2, commands.size)
        val js = commands[1] as XbsRuleCommand.Js
        assertEquals(
            """return String(result || '').trim().split(/\s+/)[0] || '';""",
            js.body,
        )
    }

    @Test
    fun `next page rule keeps multiline js body starting with newline`() {
        val commands = XbsRuleDivider.parse(NEXT_PAGE_URL)
        assertEquals(2, commands.size)
        assertEquals(XbsRuleCommand.Path(NEXT_PAGE_XPATH), commands[0])
        val js = commands[1] as XbsRuleCommand.Js
        assertTrue(js.body.startsWith("\nvar cur ="))
        assertTrue(js.body.contains("!== nm[1]"))
        assertTrue(js.body.endsWith("return nxt;"))
    }

    @Test
    fun `pure js request info has no path command`() {
        val commands = XbsRuleDivider.parse(REQUEST_INFO)
        assertEquals(1, commands.size)
        val js = commands.single() as XbsRuleCommand.Js
        assertTrue(js.body.startsWith("return {'url': config.host + '/fenlei/5/1/'"))
    }

    @Test
    fun `no command has a blank expression`() {
        // 尾随分隔符切出的空段必须被丢掉，否则会多出 Path("") 并搅乱 @path: 的短路语义
        ALL_RULES.forEach { (key, rule) ->
            XbsRuleDivider.parse(rule).forEach { command ->
                when (command) {
                    is XbsRuleCommand.Path ->
                        assertTrue("$key 产生了空 @path: 段", command.expr.isNotEmpty())

                    is XbsRuleCommand.Replace ->
                        assertTrue("$key 产生了空 @replace: 段", command.expr.isNotEmpty())

                    is XbsRuleCommand.Js ->
                        assertTrue("$key 产生了空 @js: 体", command.body.isNotBlank())
                }
            }
        }
    }

    private companion object {
        const val LIST = """//div[contains(@class,'item')]"""

        const val BOOK_NAME =
            """//dl/dt/a/text()||@js:return String(result || '').replace(/\s+/g, ' ').trim();"""

        const val COVER =
            """//div[contains(@class,'image')]/a/img/@src||@js:return String(result || '').trim().split(/\s+/)[0] || '';"""

        const val NEXT_PAGE_XPATH =
            """//a[contains(@href,'/fenlei/5/') and not(contains(@href,'/fenlei/5/1/'))][last()]/@href"""

        const val NEXT_PAGE_URL =
            """//a[contains(@href,'/fenlei/5/') and not(contains(@href,'/fenlei/5/1/'))][last()]/@href||@js:
var cur = String(params.responseUrl || '');
var nxt = String(result || '').trim().split(/\s+/)[0] || '';
if (!nxt) return '';
var cm = cur.match(/\/fenlei\/(\d+)\/(\d+)\//);
var nm = nxt.match(/\/fenlei\/(\d+)\/(\d+)\//);
if (!cm || !nm) return '';
if (cm[1] !== nm[1]) return '';
var cp = parseInt(cm[2] || '1', 10);
var np = parseInt(nm[2] || '1', 10);
if (np <= cp) return '';
return nxt;"""

        const val REQUEST_INFO =
            """@js:return {'url': config.host + '/fenlei/5/1/', 'httpHeaders': config.httpHeaders};"""

        val ALL_RULES = linkedMapOf(
            "requestInfo" to REQUEST_INFO,
            "list" to LIST,
            "bookName" to BOOK_NAME,
            "author" to
                """//dl/dt/span/text()||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "detailUrl" to
                """//div[contains(@class,'image')]/a/@href||@js:return String(result || '').trim().split(/\s+/)[0] || '';""",
            "desc" to
                """//dd/text()||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "cover" to COVER,
            "nextPageUrl" to NEXT_PAGE_URL,
        )
    }
}
