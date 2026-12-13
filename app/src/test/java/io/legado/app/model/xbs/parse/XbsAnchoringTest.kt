package io.legado.app.model.xbs.parse

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 锚定改写器的 golden 向量。
 *
 * 这些用例是「香色语义 = 标准 XPath」之间唯一的翻译契约，改动本层逻辑时
 * **先看这里的断言**：改一条就要说清为什么两端行为仍然一致。
 */
class XbsAnchoringTest {

    @Test
    fun `元素上下文里的双斜杠被改成相对锚定`() {
        assertEquals(".//dt/a//text()", XbsAnchoring.childScoped("//dt/a//text()"))
        assertEquals(".//@href", XbsAnchoring.childScoped("//@href"))
        assertEquals(".//text()", XbsAnchoring.childScoped("//text()"))
        // 首尾空白先裁掉，避免把缩进带进表达式
        assertEquals(".//h1/text()", XbsAnchoring.childScoped("  //h1/text()  "))
    }

    @Test
    fun `已经是相对写法的不再动`() {
        assertEquals(".//div/a", XbsAnchoring.childScoped(".//div/a"))
        assertEquals("./div/a", XbsAnchoring.childScoped("./div/a"))
        assertEquals("div/a", XbsAnchoring.childScoped("div/a"))
        assertEquals("@href", XbsAnchoring.childScoped("@href"))
    }

    @Test
    fun `单斜杠的显式绝对路径保持原意`() {
        assertEquals("/html/body/div", XbsAnchoring.childScoped("/html/body/div"))
    }

    @Test
    fun `引号里的双斜杠不能被改写`() {
        // 字面量里出现 // 是合法的（源作者常把 URL 片段写进谓词）
        assertEquals(
            ".//a[contains(@href,'//img.example.com/1.jpg')]",
            XbsAnchoring.childScoped("//a[contains(@href,'//img.example.com/1.jpg')]")
        )
        assertEquals(
            ".//a[@data-x=\"//x\"]",
            XbsAnchoring.childScoped("//a[@data-x=\"//x\"]")
        )
    }

    @Test
    fun `并集的每一支都要各自锚定`() {
        assertEquals(
            ".//div[@class='a']|.//div[@class='b']",
            XbsAnchoring.childScoped("//div[@class='a'] | //div[@class='b']")
        )
        // 混合：一支已经是相对的，不重复加前缀
        assertEquals(
            ".//div[@class='a']|.//span",
            XbsAnchoring.childScoped("//div[@class='a'] | .//span")
        )
    }

    @Test
    fun `谓词里的竖线不被当成并集分隔符`() {
        // 括号内的 | 不是顶层并集（防御性用例：正则片段写进规则时不该被切）
        assertEquals(
            ".//a[contains(@href,'a|b')]",
            XbsAnchoring.childScoped("//a[contains(@href,'a|b')]")
        )
    }

    @Test
    fun `空表达式原样返回`() {
        assertEquals("", XbsAnchoring.childScoped(""))
        assertEquals("   ", XbsAnchoring.childScoped("   "))
    }
}
