package io.legado.app.model.xbs.parse

import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 按 95txt 的规则形状做的回归用例（M1 验收源：搜索页 + 目录页 + 表格页）。
 *
 * 与 [XbsHtmlParseTest] 的分工：那边一条用例钉一个差异点，这边钉**真实源的多字段组合**
 * —— `list` 命中后逐项取 `bookName/author/detailUrl/desc`，正是香色全部源的标准形状。
 * 这里的规则串是从 `corpus/95txt_source.json` 抄来的原样写法（`//` 开头、无 `.`）。
 *
 * 关键护栏：**每个列表项自己解析时都必须只拿到自己那份**。若锚定改写被改回标准语义，
 * 这里的「第 5 章标题」会变成「12 章标题拼在一起」，而单条差异用例未必覆盖得到。
 */
class Xbs95txtShapeTest {

    private val executor: XbsSelectorExecutor = XbsSelectorExecutorImpl.Default

    private fun texts(list: List<XbsNode>): List<String> = list.map { it.text() }

    private fun textOf(node: XbsNode?): String = node?.text() ?: ""

    // ── 搜索页：div.item 列表，字段各自 XPath -------------------------------------

    private val searchHtml = """
        <html><body>
        <div class="item">
        <div class="image"><a href="/xs/1/"><img src="/cover/1.jpg"></a></div>
        <dl><dt><a href="/xs/1/">书名一</a><span>作者：甲</span></dt><dd>简介一</dd></dl>
        </div>
        <div class="item">
        <div class="image"><a href="/xs/2/"><img src="/cover/2.jpg"></a></div>
        <dl><dt><a href="/xs/2/">书名二</a><span>作者：乙</span></dt><dd>简介二</dd></dl>
        </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `搜索列表逐项取字段且互不串行`() {
        val doc = executor.parseHtml(searchHtml)
        val items = doc.select("//div[contains(@class,'item')]")
        assertEquals(2, items.size)

        // 95txt 原样写法：bookName/author/desc 都是 // 开头，靠相对锚定才落到本项
        assertEquals(listOf("书名一"), texts(items[0].select("//dl/dt/a/text()")))
        assertEquals(listOf("作者：甲"), texts(items[0].select("//dl/dt/span/text()")))
        assertEquals(listOf("简介一"), texts(items[0].select("//dd/text()")))
        assertEquals(listOf("/xs/1/"), texts(items[0].select("//div[contains(@class,'image')]/a/@href")))
        assertEquals(listOf("/cover/1.jpg"), texts(items[0].select("//div[contains(@class,'image')]/a/img/@src")))

        // 第二项必须是第二份，不是「全页拼接」
        assertEquals(listOf("书名二"), texts(items[1].select("//dl/dt/a/text()")))
    }

    @Test
    fun `封面路径逐项独立`() {
        val doc = executor.parseHtml(searchHtml)
        val covers = doc.select("//div[contains(@class,'item')]").map { item ->
            textOf(item.select("//img/@src").firstOrNull())
        }
        assertEquals(listOf("/cover/1.jpg", "/cover/2.jpg"), covers)
    }

    // ── 目录页：长列表，title 写 //text()、url 写 //@href --------------------------

    private val chapterHtml: String = buildString {
        append("<html><body><ul class=\"section-list\">")
        for (i in 1..12) {
            append("<li><a href=\"/xs/9/$i.html\">第${i}章</a></li>")
        }
        append("</ul></body></html>")
    }

    @Test
    fun `长目录列表每章标题与链接都不串`() {
        val doc = executor.parseHtml(chapterHtml)
        val chapters = doc.select("//ul[contains(@class,'section-list')]/li/a")
        assertEquals(12, chapters.size)

        // 每一章自己解析时只应有 1 个文本节点（绝对语义下会是 12 个）
        for (chapter in chapters) {
            assertEquals(1, chapter.select("//text()").size)
            assertEquals(1, chapter.select("//@href").size)
        }
        assertEquals("第5章", textOf(chapters[4].select("//text()").firstOrNull()))
        assertEquals("/xs/9/5.html", textOf(chapters[4].select("//@href").firstOrNull()))
        assertEquals("第12章", textOf(chapters[11].select("//text()").firstOrNull()))
    }

    // ── 表格榜页：先命中 tr，再按列取字段 -----------------------------------------

    private val tableHtml: String = buildString {
        append("<html><body><table class=\"rank\">")
        for (i in 1..3) {
            append("<tr>")
            append("<td>$i</td>")
            append("<td><a href=\"/book/$i\">书名$i</a></td>")
            append("<td>第${i}章</td>")
            append("<td>作者$i</td>")
            append("<td>2024-01-0$i</td>")
            append("</tr>")
        }
        append("</table></body></html>")
    }

    @Test
    fun `表格榜页按列取字段`() {
        val doc = executor.parseHtml(tableHtml)
        val rows = doc.select("//tr")
        assertEquals(3, rows.size)

        // 「列到字段」写法：每行内 //td[n] 相对本行
        assertEquals(listOf("1"), texts(rows[0].select("//td[1]/text()")))
        assertEquals(listOf("书名1"), texts(rows[0].select("//td[2]/a/text()")))
        assertEquals(listOf("第1章"), texts(rows[0].select("//td[3]/text()")))
        assertEquals(listOf("作者1"), texts(rows[0].select("//td[4]/text()")))
        assertEquals(listOf("2024-01-01"), texts(rows[0].select("//td[5]/text()")))
    }

    @Test
    fun `表格行数与列数在插了 tbody 之后仍然对`() {
        // jsoup 是 HTML5 解析器，会给 table 插一层 tbody；libxml2 不会。
        // 差异只影响写死 //table/tr 的路径，源作者的 //tr、//td[n] 写法不受影响（见差异表 D5）。
        val doc = executor.parseHtml(tableHtml)
        assertEquals(3, doc.select("//table//tr").size)
        assertEquals(3, doc.select("//tr").size)
        assertTrue(doc.select("//td[2]/a/@href").isNotEmpty())
    }
}
