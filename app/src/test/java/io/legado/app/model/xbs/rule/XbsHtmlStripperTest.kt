package io.legado.app.model.xbs.rule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `removeHtml` 四步流水线（规格 `STANDARREADER_2561_KERNEL_SPEC.md:655-672`）。
 *
 * 断言的重点不是「标签被去掉了」——那太容易碰巧通过——而是**步骤顺序**：
 * 同样的输入换个顺序执行会得到不同的字符串，下面每条用例都挑了一个能区分顺序的输入。
 */
class XbsHtmlStripperTest {

    @Test
    fun `paragraph tags become newlines not nothing`() {
        // 第 2 步是唯一产生换行的地方：先剥标签的话两个段落会粘成一行
        assertEquals("\n第一段\n第二段", XbsHtmlStripper.strip("<p>第一段</p><p>第二段</p>"))
    }

    @Test
    fun `br becomes newline`() {
        assertEquals("甲\n乙", XbsHtmlStripper.strip("甲<br>乙"))
        assertEquals("甲\n乙", XbsHtmlStripper.strip("甲<br/>乙"))
        assertEquals("乙", XbsHtmlStripper.strip("<br class=\"x\">乙").trimStart())
    }

    @Test
    fun `entities are unescaped before tags are stripped`() {
        // 若先剥标签，`&lt;b&gt;` 不是标签、会原样留下；先反转义才能被第 3 步清掉
        assertEquals("粗", XbsHtmlStripper.strip("&lt;b&gt;粗&lt;/b&gt;"))
        // `&lt;br/&gt;` 反转义成 `<br/>` 后由第 2 步变成换行
        assertEquals("甲\n乙", XbsHtmlStripper.strip("甲&lt;br/&gt;乙"))
    }

    @Test
    fun `nested content keeps its text`() {
        val html = """<div id="content"><p>第一段</p><p>第二段</p></div>"""
        val text = XbsHtmlStripper.strip(html)
        assertTrue(text.contains("第一段"))
        assertTrue(text.contains("第二段"))
        assertTrue(!text.contains("<"))
    }

    @Test
    fun `space entities are removed`() {
        assertEquals("ab", XbsHtmlStripper.strip("a&nbsp;b"))
        assertEquals("ab", XbsHtmlStripper.strip("a&ensp;b"))
        assertEquals("ab", XbsHtmlStripper.strip("a&emsp;b"))
    }

    @Test
    fun `chinese quotes are restored last`() {
        assertEquals("\u201c你好\u201d", XbsHtmlStripper.strip("&ldquo;你好&rdquo;"))
        assertEquals("\u201c你好\u201d", XbsHtmlStripper.strip("&amp;ldquo;你好&amp;rdquo;"))
    }

    @Test
    fun `custom tag regex overrides the default`() {
        // 注意：<br> 在第 2 步就已经变成换行，自定义正则管不到它；
        // 要区分默认与自定义，得用**第 3 步**才处理的东西，比如空白实体。
        assertEquals("甲乙", XbsHtmlStripper.strip("甲&nbsp;乙"))
        assertEquals("甲&nbsp;乙", XbsHtmlStripper.strip("甲&nbsp;乙", customTagRegex = "<zzz>"))
        // 空白自定义正则等于没配置
        assertEquals("甲乙", XbsHtmlStripper.strip("甲&nbsp;乙", customTagRegex = "   "))
    }

    @Test
    fun `invalid custom regex keeps tags instead of swallowing content`() {
        // 非法正则走 getOrDefault：不剥标签，但也绝不能把正文吞成空串
        assertEquals(
            "<i>甲</i><i>乙</i>",
            XbsHtmlStripper.strip("<i>甲</i><i>乙</i>", customTagRegex = "[["),
        )
    }

    @Test
    fun `does not trim`() {
        // trim 是各源 @js 的活（replace 加 trim），清洗层顺手 trim 会让两处逻辑打架
        assertEquals("  甲  ", XbsHtmlStripper.strip("  甲  "))
    }
}
