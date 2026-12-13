package io.legado.app.model.xbs.parse

import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 95txt 真实页面的 golden：`app/src/test/resources/xbs/95txt/` 下四份 HTML 是
 * **香色官方 App 真机抓的响应**（原始 URL 见同目录 `manifest.json`），不是合成页面。
 *
 * 规则串是从 `analysis/corpus/95txt_source.json` 原样抄的（`//` 开头、不写 `.`）。
 * 这组用例的价值在于：它是「源作者怎么写、iOS 就怎么读」这条链在 JVM 上的可执行副本，
 * 一旦锚定/取文本/属性 trim 任何一处被改，这里会立刻红。
 *
 * ## 三条用真实数据才验得出的结论（都已钉在下面）
 *
 * 1. **取文本不 trim**：`<a>书名 </a>` 的取值带尾随空格，与 iOS 一致。
 * 2. **`text()` 只取直接子文本节点**：`<h1 class="logo"><a>九五小说网</a></h1>`
 *    在 `//h1/text()` 下**不产出**（正文的 `<h1 class="title">` 才产出），
 *    这就是「末尾是否写 `/text()` 结果不同」的真实对照。
 * 3. **`desc` 规则在真机上也取不到值**：`//dd/text()` 命中 dd 的直接文本子节点，
 *    而 95txt 把简介放在 `dd > a` 里 ⇒ 恒空。这是**源侧规则的问题**，
 *    iOS 上同样是空；我们的目标是两端一致，**这里钉住空串，不去"修"**。
 */
class Xbs95txtShapeTest {

    private val executor: XbsSelectorExecutor = XbsSelectorExecutorImpl.Default

    private fun fixture(name: String): String {
        javaClass.getResourceAsStream("/xbs/95txt/$name")?.let { stream ->
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        // 兜底：个别 AGP 配置不把 src/test/resources 打进单测 classpath，退化成直读文件
        for (file in listOf(
            java.io.File("src/test/resources/xbs/95txt/$name"),
            java.io.File("app/src/test/resources/xbs/95txt/$name"),
        )) {
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        throw AssertionError("缺少测试资源 xbs/95txt/$name")
    }

    private fun texts(list: List<XbsNode>): List<String> = list.map { it.text() }

    private fun one(node: XbsNode, xpath: String): String =
        node.select(xpath).firstOrNull()?.text() ?: ""

    // ── 搜索页：div.item 列表 ────────────────────────────────────────────

    private val search by lazy { executor.parseHtml(fixture("searchBook.html")) }

    @Test
    fun `搜索页列表项数与 dl 数不相等这正是锚定的天然护栏`() {
        // 真实页面：class="item" 6 处、<dl> 7 处（第 7 个是页尾空 dl）
        val items = search.select("//div[contains(@class,'item')]")
        assertEquals(6, items.size)
        assertEquals(6, search.select("//dl/dt/a/text()").size)
        assertEquals(7, search.select("//dl").size)
    }

    @Test
    fun `每个列表项自己解析时只拿到自己那份`() {
        val items = search.select("//div[contains(@class,'item')]")
        // 绝对语义下每个 item 的 //dl/dt/a/text() 都会是 6 个 → 这条必红
        for (item in items) {
            assertEquals(1, item.select("//dl/dt/a/text()").size)
            assertEquals(1, item.select("//dl/dt/span/text()").size)
        }
        assertEquals("扫我出门？我反手断亲送全家升天 ", one(items[0], "//dl/dt/a/text()"))
        assertEquals("让你当纨绔，你用帝王术混官场 ", one(items[1], "//dl/dt/a/text()"))
        assertEquals("梦天火 ", one(items[0], "//dl/dt/span/text()"))
    }

    @Test
    fun `封面与详情链接逐项独立且属性已 trim`() {
        val items = search.select("//div[contains(@class,'item')]")
        // 属性值没有首尾空白，但仍是「属性命中要 trim」的正向样本
        assertEquals("/xs/201190075/", one(items[0], "//div[contains(@class,'image')]/a/@href"))
        assertEquals("/xs/201371932/", one(items[1], "//div[contains(@class,'image')]/a/@href"))
        assertEquals(
            "http://www.95txt.com/images/201190/201190075/201190075s.jpg",
            one(items[0], "//div[contains(@class,'image')]/a/img/@src")
        )
    }

    @Test
    fun `简介字段在真实页面里取不到值源侧规则问题只钉住不修`() {
        // 95txt 把简介放在 <dd><a>…</a></dd>，而规则写的是 //dd/text()（dd 的直接文本子节点）
        // ⇒ 命不中。iOS 上同样是空串，所以这里断言空串而不是断言简介内容。
        val items = search.select("//div[contains(@class,'item')]")
        assertEquals(emptyList<String>(), texts(items[0].select("//dd/text()")))
    }

    // ── 详情页：og: meta ────────────────────────────────────────────────

    private val detail by lazy { executor.parseHtml(fixture("bookDetail.html")) }

    @Test
    fun `详情页 og novel 系列元信息`() {
        assertEquals(
            "扫我出门？我反手断亲送全家升天",
            one(detail, "//meta[@property='og:novel:book_name']/@content")
        )
        assertEquals("梦天火", one(detail, "//meta[@property='og:novel:author']/@content"))
        assertEquals("都市", one(detail, "//meta[@property='og:novel:category']/@content"))
        assertEquals("连载", one(detail, "//meta[@property='og:novel:status']/@content"))
        assertEquals(
            "2026-08-12 15:54:29",
            one(detail, "//meta[@property='og:novel:update_time']/@content")
        )
        // 源里写的是 lastest（站点自己的拼写），照抄才会命中
        assertEquals(
            "第804章 查叶南",
            one(detail, "//meta[@property='og:novel:lastest_chapter_name']/@content")
        )
        assertEquals(
            "http://www.95txt.com/images/201190/201190075/201190075s.jpg",
            one(detail, "//meta[@property='og:image']/@content")
        )
    }

    @Test
    fun `描述属性末尾带空格必须被 trim 掉`() {
        // 原始 HTML：content="…现在哭什么？ " ← 末尾一个空格
        val desc = one(detail, "//meta[@property='og:description']/@content")
        assertTrue(desc, desc.endsWith("现在哭什么？"))
        assertTrue(desc, !desc.endsWith(" "))
        assertTrue(desc, desc.startsWith("《扫我出门？我反手断亲送全家升天》"))
    }

    // ── 目录：详情页内联，与 bookDetail 同一份响应 ────────────────────────

    @Test
    fun `目录列表每章标题与链接都不串`() {
        val chapters = detail.select("//ul[contains(@class,'section-list')]/li/a")
        assertTrue("章节数应至少 12，实际 ${chapters.size}", chapters.size >= 12)
        // 真机上 title 写 //text()、url 写 //@href，靠相对锚定落到本章
        for (chapter in chapters) {
            assertEquals(1, chapter.select("//text()").size)
            assertEquals(1, chapter.select("//@href").size)
        }
        assertEquals("第804章 查叶南", one(chapters[0], "//text()"))
        assertEquals("/xs/201190075/586082413.html", one(chapters[0], "//@href"))
    }

    // ── 正文 ────────────────────────────────────────────────────────────

    private val contentPage by lazy { executor.parseHtml(fixture("chapterContent.html")) }

    @Test
    fun `正文标题只命中带直接文本的 h1`() {
        // 页面里有两个 h1：logo 那个的文本在子元素 <a> 里，所以 //h1/text() 只有 1 个命中
        assertEquals(listOf("第804章 查叶南"), texts(contentPage.select("//h1/text()")))
    }

    @Test
    fun `正文字段取文本不插分隔符`() {
        val content = contentPage.select("//div[@id='content']").first()
        val text = content.text()
        assertTrue("正文长度 ${text.length}", text.length > 1000)
        // </p> 不得变成空格或换行：两个段落相邻处必须直接相连
        assertTrue(text.take(200), text.contains("走了进来。叶心晴带头"))
        // textContent 不含标签
        assertTrue(text, !text.contains("<p>"))
    }

    @Test
    fun `正文字段取原文是 HTML 片段`() {
        val raw = contentPage.select("//div[@id='content']").first().raw()
        assertTrue(raw, raw.startsWith("<div class=\"content\" id=\"content\">"))
        assertTrue(raw, raw.contains("<p>"))
    }

    @Test
    fun `下一页链接在真实页面里有两处`() {
        // 正文页上「下一页」出现两次（正文上方与下方各一个 a#next_url），
        // 规则 //a[contains(text(),'下一页')]/@href 因此命中 2 个 —— 源里靠 @js 去重/校验，
        // 解析层如实返回 2 个，不做去重。
        val nextList = contentPage.select("//a[contains(text(),'下一页')]/@href")
        assertEquals(2, nextList.size)
        assertEquals(listOf("/xs/201190075/586082413_2.html", "/xs/201190075/586082413_2.html"), texts(nextList))
    }
}
