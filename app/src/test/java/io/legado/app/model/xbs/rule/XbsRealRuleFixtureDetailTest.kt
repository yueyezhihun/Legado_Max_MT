package io.legado.app.model.xbs.rule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 真实规则回归（第二批）：`analysis/corpus/95txt_source.json` 的 `bookDetail` /
 * `chapterList` / `chapterContent` 三段原样抄录。
 *
 * 与 `XbsRealRuleFixtureTest` 合起来就是 M1/M2 的验收源 95txt 的四段全部字段规则。
 * 本批新增了三种第一批没覆盖到的形状：
 * - **纯 `@path:` 无管道**（`cover` = `//meta[@property='og:image']/@content`）；
 * - **多行带中文与全角标点的 `@js`**（`desc` 里 `^.*?简介[：:]` —— 全角冒号在字符类里）；
 * - **相对节点取值**（`chapterList` 的 `title = //text()`、`url = //@href`，即 D1 的典型写法）。
 */
class XbsRealRuleFixtureDetailTest {

    @Test
    fun `plain meta rule yields only a path command`() {
        assertEquals(
            listOf(XbsRuleCommand.Path("""//meta[@property='og:image']/@content""")),
            XbsRuleDivider.parse(BOOK_DETAIL_COVER),
        )
    }

    @Test
    fun `desc rule keeps fullwidth colon and newlines inside js body`() {
        val commands = XbsRuleDivider.parse(BOOK_DETAIL_DESC)
        assertEquals(2, commands.size)
        val js = commands[1] as XbsRuleCommand.Js
        assertTrue(js.body.startsWith("\nvar t ="))
        // 全角冒号必须原样保留，否则「简介：」前缀剥不掉，正文开头会带书名
        assertTrue(js.body.contains("""replace(/^.*?简介[：:]/, '')"""))
        assertTrue(js.body.endsWith("return t;"))
    }

    @Test
    fun `chapter list title and url use relative node syntax`() {
        // 这是 D1 的典型写法：作者写 //text() 当相对路径用，锚定改写是 T3 的事
        assertEquals(
            listOf(
                XbsRuleCommand.Path("//text()"),
                XbsRuleCommand.Js("""return String(result || '').replace(/\s+/g, ' ').trim();"""),
            ),
            XbsRuleDivider.parse(CHAPTER_LIST_TITLE),
        )
        assertEquals(
            listOf(
                XbsRuleCommand.Path("//@href"),
                XbsRuleCommand.Js("""return String(result || '').trim().split(/\s+/)[0] || '';"""),
            ),
            XbsRuleDivider.parse(CHAPTER_LIST_URL),
        )
    }

    @Test
    fun `pure js field rule has no path command`() {
        val commands = XbsRuleDivider.parse(BOOK_DETAIL_URL)
        assertEquals(1, commands.size)
        assertTrue(commands.single() is XbsRuleCommand.Js)
    }

    @Test
    fun `chapter content title keeps h1 xpath before js`() {
        val commands = XbsRuleDivider.parse(CHAPTER_CONTENT_TITLE)
        assertEquals(2, commands.size)
        assertEquals(XbsRuleCommand.Path("//h1/text()"), commands[0])
    }

    @Test
    fun `multi line request info bodies survive verbatim`() {
        // requestInfo 是 24/24 全 @js 的那类；三段都不含任何 @path:
        listOf(CHAPTER_LIST_REQUEST_INFO, CHAPTER_CONTENT_REQUEST_INFO).forEach { rule ->
            val commands = XbsRuleDivider.parse(rule)
            assertEquals(1, commands.size)
            val js = commands.single() as XbsRuleCommand.Js
            assertTrue(js.body.startsWith("\nvar host = String(config.host"))
            assertTrue(js.body.endsWith("'httpHeaders': config.httpHeaders};"))
        }
    }

    @Test
    fun `no command from the four segments has a blank expression`() {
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
        const val BOOK_DETAIL_COVER = """//meta[@property='og:image']/@content"""

        const val BOOK_DETAIL_DESC =
            """//meta[@property='og:description']/@content||@js:
var t = String(result || '').replace(/\s+/g, ' ').trim();
t = t.replace(/^.*?简介[：:]/, '').replace(/^.*?簡介[：:]/, '');
return t;"""

        const val BOOK_DETAIL_URL = """@js:
if (params && params.queryInfo) {
  if (params.queryInfo.detailUrl) return params.queryInfo.detailUrl;
  if (params.queryInfo.url) return params.queryInfo.url;
}
if (typeof result === 'string') return result;
if (result && result.detailUrl) return result.detailUrl;
if (result && result.url) return result.url;
return '';"""

        const val CHAPTER_LIST_TITLE =
            """//text()||@js:return String(result || '').replace(/\s+/g, ' ').trim();"""

        const val CHAPTER_LIST_URL =
            """//@href||@js:return String(result || '').trim().split(/\s+/)[0] || '';"""

        const val CHAPTER_CONTENT_TITLE =
            """//h1/text()||@js:return String(result || '').replace(/\s+/g, ' ').trim();"""

        const val CHAPTER_LIST_REQUEST_INFO = """@js:
var host = String(config.host || 'https://www.95txt.com');
var u = '';
if (params && params.queryInfo) u = params.queryInfo.url || params.queryInfo.detailUrl || '';
if (!u && typeof result === 'string') u = result;
if (!u && result && result.url) u = result.url;
if (!u && result && result.detailUrl) u = result.detailUrl;
if (!u && params && params.responseUrl) u = params.responseUrl;
u = String(u).trim().split(/\s+/)[0] || '';
var m = u.match(/\/xs\/(\d+)\//);
if (m) u = host + '/xs/' + m[1] + '/';
else if (u && u.indexOf('http') !== 0) u = host + u;
return {'url': u, 'httpHeaders': config.httpHeaders};"""

        const val CHAPTER_CONTENT_REQUEST_INFO = """@js:
var host = String(config.host || 'https://www.95txt.com');
var u = '';
if (params && params.queryInfo) u = params.queryInfo.url || params.queryInfo.detailUrl || '';
if (!u && params && params.lastResponse && params.lastResponse.nextPageUrl) u = params.lastResponse.nextPageUrl;
if (!u && typeof result === 'string') u = result;
if (!u && result && result.url) u = result.url;
if (!u && result && result.detailUrl) u = result.detailUrl;
if (!u && params && params.responseUrl) u = params.responseUrl;
u = String(u).trim().split(/\s+/)[0] || '';
if (u && u.indexOf('http') !== 0) u = host + u;
return {'url': u, 'httpHeaders': config.httpHeaders};"""

        val ALL_RULES = linkedMapOf(
            "bookDetail.requestInfo" to
                """@js:
var u = '';
if (params && params.queryInfo) u = params.queryInfo.detailUrl || params.queryInfo.url || '';
if (!u && typeof result === 'string') u = result;
u = String(u).trim().split(/\s+/)[0] || '';
if (u && u.indexOf('http') !== 0) u = config.host + u;
return {'url': u, 'httpHeaders': config.httpHeaders};""",
            "bookDetail.bookName" to
                """//meta[@property='og:novel:book_name']/@content||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "bookDetail.author" to
                """//meta[@property='og:novel:author']/@content||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "bookDetail.cover" to BOOK_DETAIL_COVER,
            "bookDetail.cat" to
                """//meta[@property='og:novel:category']/@content||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "bookDetail.status" to
                """//meta[@property='og:novel:status']/@content||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "bookDetail.desc" to BOOK_DETAIL_DESC,
            "bookDetail.lastChapterTitle" to
                """//meta[@property='og:novel:lastest_chapter_name']/@content||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "bookDetail.updateTime" to
                """//meta[@property='og:novel:update_time']/@content||@js:return String(result || '').replace(/\s+/g, ' ').trim();""",
            "bookDetail.url" to BOOK_DETAIL_URL,
            "chapterList.requestInfo" to CHAPTER_LIST_REQUEST_INFO,
            "chapterList.list" to """//ul[contains(@class,'section-list')]/li/a""",
            "chapterList.title" to CHAPTER_LIST_TITLE,
            "chapterList.url" to CHAPTER_LIST_URL,
            "chapterList.nextPageUrl" to
                """//a[contains(@href,'/xs/') and contains(@href,'/2/')][1]/@href||@js:
var cur = String(params.responseUrl || '');
var nxt = String(result || '').trim().split(/\s+/)[0] || '';
if (!nxt) return '';
var cm = cur.match(/\/xs\/(\d+)\/(\d+)?\/?$/);
var nm = nxt.match(/\/xs\/(\d+)\/(\d+)\//);
if (!cm || !nm) return '';
if (cm[1] !== nm[1]) return '';
var cp = parseInt(cm[2] || '1', 10);
var np = parseInt(nm[2] || '1', 10);
if (!np || np <= cp) return '';
return nxt;""",
            "chapterContent.requestInfo" to CHAPTER_CONTENT_REQUEST_INFO,
            "chapterContent.title" to CHAPTER_CONTENT_TITLE,
        )
    }
}
