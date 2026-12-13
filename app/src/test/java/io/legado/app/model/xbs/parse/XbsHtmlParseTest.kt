package io.legado.app.model.xbs.parse

import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HTML 后端的 golden 向量：同一段 HTML + 同一条规则 → 固定期望输出。
 *
 * ## 这些断言为什么值得存在
 *
 * 每一条都对应 `analysis/12-xbs-xpath-diff.md` 里的一行差异（或一条「完全等价」）。
 * 以后换引擎、改锚定、改取文本方式时，**这里先红**，就不会出现「改了解析顺手
 * 改了全部源的输出」这种最难发现的事故。
 */
class XbsHtmlParseTest {

    private val executor: XbsSelectorExecutor = XbsSelectorExecutorImpl.Default

    private val html = """
        <html><body>
        <div class="content">
        <dl><dt><a href="/book/1.html">书名一</a></dt><dd>作者：甲</dd><dd><span>连载</span><span>10万字</span></dd></dl>
        <dl><dt><a href="/book/2.html">书名二</a></dt><dd>作者：乙</dd></dl>
        </div>
        <div class="author">作者：甲</div>
        <ul><li><a rel="chapter" href="/c/1.html">第1章</a></li><li><a rel="chapter" href="/c/2.html">第2章</a></li></ul>
        <div id="content">第一段<br>第二段<p>第三段</p><script>var a=1;</script></div>
        <p class="intro big">多值 class</p>
        <a title="下一页" href="/p/2/">下一页</a>
        <a href="/fenlei/5/2/">分类</a>
        <a href=" /trim/me ">trim</a>
        <span class="pagination">末页</span>
        </body></html>
    """.trimIndent()

    private fun doc() = executor.parseHtml(html)

    private fun texts(list: List<XbsNode>): List<String> = list.map { it.text() }

    @Test
    fun `文档上下文用双斜杠做全文档搜索`() {
        val doc = doc()
        assertEquals(2, doc.select("//dl").size)
        assertEquals(listOf("书名一", "书名二"), texts(doc.select("//dt/a/text()")))
    }

    @Test
    fun `元素上下文里的双斜杠是相对于该元素的`() {
        // 这是与标准 XPath 唯一的分歧点，也是香色全部 list 子字段的写法。
        // 若哪天有人把这层改成「标准绝对语义」，这条会从 1 变成 2，现象=每条结果都变成全页文本。
        val doc = doc()
        val firstDl = doc.select("//dl").first()
        assertEquals(listOf("书名一"), texts(firstDl.select("//dt/a/text()")))
        assertEquals(listOf("/book/1.html"), texts(firstDl.select("//dt/a/@href")))
    }

    @Test
    fun `并集在元素上下文里每一支都相对`() {
        val firstDl = doc().select("//dl").first()
        // 第一支命中本 dl 里的 a；第二支在本文档里有，但不在本 dl 里 → 只应命中 1 个
        assertEquals(1, firstDl.select("//dt/a | //span[@class='pagination']").size)
    }

    @Test
    fun `位置谓词按每个父节点编号`() {
        val doc = doc()
        assertEquals(listOf("作者：甲"), texts(doc.select("//dl[1]/dd[1]/text()")))
        assertEquals(listOf("连载"), texts(doc.select("//dl[1]/dd[2]/span[1]/text()")))
        // last() 同理：div 下最后一个 dl，即第二本书
        assertEquals(listOf("/book/2.html"), texts(doc.select("//div[@class='content']//dl[last()]//a/@href")))
        // 注意与「全文第一个 dd」的区别：这里每个 dl 各有一个 dd[1]
        assertEquals(2, doc.select("//dd[1]").size)
    }

    @Test
    fun `属性类精确匹配与 contains 的区别`() {
        val doc = doc()
        // @class 是整串比较，不做多值匹配（libxml2 与 JAXP 一致，这是 HTML 语义不是移植差异）
        assertEquals(0, doc.select("//p[@class='intro']").size)
        assertEquals(1, doc.select("//p[contains(@class,'intro')]").size)
        assertEquals(1, doc.select("//p[@class='intro big']").size)
    }

    @Test
    fun `contains 的三种参数形态`() {
        val doc = doc()
        assertEquals(1, doc.select("//div[@class='author'][contains(.,'作者')]").size)
        assertEquals(0, doc.select("//div[@class='author'][contains(.,'译者')]").size)
        assertEquals(listOf("/p/2/"), texts(doc.select("//a[contains(text(),'下一页')]/@href")))
        assertEquals(2, doc.select("//ul//a[contains(@rel,'chap')]").size)
    }

    @Test
    fun `取文本等于 xmlNodeGetContent 不做空白归一`() {
        val doc = doc()
        val content = doc.select("//div[@id='content']").first()
        // br 不产生字符、p 不产生分隔、script 正文算进去、脚本后无空格
        assertEquals("第一段第二段第三段var a=1;", content.text())
    }

    @Test
    fun `取原文是 HTML 片段而不是 XML 自闭合`() {
        val raw = doc().select("//div[@id='content']").first().raw()
        assertTrue(raw, raw.startsWith("<div id=\"content\">"))
        assertTrue(raw, raw.contains("<br>"))
        assertTrue(raw, raw.contains("<script>var a=1;</script>"))
    }

    @Test
    fun `属性命中结果要去掉首尾空白`() {
        val doc = doc()
        assertEquals(listOf("/trim/me"), texts(doc.select("//a[contains(text(),'trim')]/@href")))
    }

    @Test
    fun `章节列表的 title 与 url 写法与真实源一致`() {
        val doc = doc()
        val chapters = doc.select("//ul//a[@rel='chapter']")
        assertEquals(2, chapters.size)
        assertEquals(listOf("第1章"), texts(chapters[0].select("//text()")))
        assertEquals(listOf("/c/1.html"), texts(chapters[0].select("//@href")))
    }

    @Test
    fun `并集去重且按文档序`() {
        val doc = doc()
        val union = doc.select("//a[@title='下一页'] | //span[@class='pagination']")
        assertEquals(2, union.size)
        assertEquals(listOf("下一页", "末页"), texts(union))
    }

    @Test
    fun `字符串相加的谓词恒为真这是源侧 bug 不是移植差异`() {
        // 95txt 的 bookWorld 里 16 处写成 not(contains(@href,'/fenlei/' + curcat + '/1/')):
        // XPath 1.0 没有字符串 +，curcat 是裸名字（子元素，空节点集）→ NaN →
        // 实际求值 not(contains(@href,'NaN')) = 恒 true。iOS 上这条谓词从未生效过。
        // 我们的目标是两端一致，所以这里钉住「恒 true」，不许有人去"修"它。
        val doc = doc()
        val matched = doc.select(
            "//a[contains(@href,'/fenlei/') and not(contains(@href,'/fenlei/' + curcat + '/1/'))]"
        )
        assertEquals(1, matched.size)
        assertEquals(listOf("/fenlei/5/2/"), texts(doc.select(
            "//a[contains(@href,'/fenlei/') and not(contains(@href,'/fenlei/' + curcat + '/1/'))]/@href"
        )))
    }

    @Test
    fun `根文档的取值方法返回固定提示串`() {
        val doc = doc()
        assertEquals("请在Child中使用", doc.text())
        assertEquals("请在Child中使用", doc.raw())
        assertEquals("请在Child中使用", doc.tagName())
        assertEquals("请在Child中使用", doc.attributes()["title"])
    }

    @Test
    fun `空表达式等价于单斜杠取根元素`() {
        val doc = doc()
        val root = doc.select("")
        assertEquals(1, root.size)
        assertEquals("html", root.first().tagName())
    }

    @Test
    fun `坏表达式静默不命中而不是抛异常`() {
        val doc = doc()
        assertEquals(0, doc.select("//div[contains(@class,").size)
        assertEquals(0, doc.select("//*[${'$'}notBound]").size)
    }

    @Test
    fun `无命名空间时无前缀 name test 才匹配`() {
        // 若 DocumentBuilder 误开 namespaceAware，元素会属于 XHTML 命名空间，
        // //div 会全部落空 —— 现象是「所有源都解析出空」。
        val doc = doc()
        assertEquals(1, doc.select("//div[@class='author']").size)
        assertEquals(0, doc.select("//*[local-name()='nonexistent']").size)
    }

    @Test
    fun `文档层出现游离节点时不炸`() {
        // W3C 的 Document 只允许「一个元素 + 注释/PI/DTD」子节点，文本与第二个元素都会被拒
        // (HIERARCHY_REQUEST_ERR)。真实响应里 jsoup 可能在文档层留下非元素节点
        // （响应开头的 BOM/空白、</html> 之后的游离内容），所以这组用例守住镜像的兜底：
        // 这类页面必须照常解析出结构，而不是整次解析炸掉。
        val pages = listOf(
            "\uFEFF\n<!DOCTYPE html><html><body><div id=\"a\">x</div></body></html>",
            "\n\n<!DOCTYPE html><html><body><div id=\"b\">y</div></body></html>\n\ntrailing",
            "<div id=\"c\">没有 html 包裹的片段</div>",
        )
        for (html in pages) {
            val doc = executor.parseHtml(html)
            assertEquals(1, doc.select("//div").size)
        }
    }

    @Test
    fun `表格页的相对写法不受隐式 tbody 影响`() {
        // 合成页面：95txt 三份真实样本里 <table>/<tr> 都是 0 处，D5 用真实语料验不出来。
        // jsoup 是 HTML5 解析器，会给 table 插一层 tbody；libxml2 不会（差异表 D5）。
        // 这里只钉「源作者实际用的 //tr / //td[n] 相对写法不受影响」，
        // **不**断言 tbody 到底插没插 —— 那样会把没有语料支撑的假设钉成契约。
        val page = executor.parseHtml(
            "<table><tr><td>1</td><td><a href=\"/b/1\">A</a></td></tr>" +
                "<tr><td>2</td><td><a href=\"/b/2\">B</a></td></tr></table>"
        )
        val rows = page.select("//tr")
        assertEquals(2, rows.size)
        assertEquals(2, page.select("//table//tr").size)
        assertEquals(listOf("A"), texts(rows[0].select("//td[2]/a/text()")))
        assertEquals(listOf("2"), texts(rows[1].select("//td[1]/text()")))
    }
}
