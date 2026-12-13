package io.legado.app.model.xbs.parse

import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.legado.app.model.xbs.rule.XbsSlashJsonPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双轨 JSONPath 的 golden 向量。
 *
 * ## 这一层最容易出的错是「静默错位」
 *
 * `$` 轨是 0-based、斜杠轨是 1-based（`[1]` 取第 1 项），混淆后所有搜索结果
 * 整体错一位，而两端都不报错。所以这里**同一份数据、两条轨并排断言**。
 */
class XbsJsonPathTest {

    private val executor: XbsSelectorExecutor = XbsSelectorExecutorImpl.Default

    private val json = """
        {"data":{
          "items":[{"v":"first"},{"v":"second"},{"v":"third"}],
          "list":[{"bookName":"A"},{"bookName":"B"}],
          "title":"T",
          "count":3
        }}
    """.trimIndent()

    private val document by lazy { executor.parseJson(json) }

    private fun slashText(path: String): String =
        XbsSlashJsonPath.asText(executor.jsonPath(document, path))

    @Test
    fun `标准轨是零基`() {
        assertEquals("first", executor.jsonPath(document, "$.data.items[0].v"))
        assertEquals("second", executor.jsonPath(document, "$.data.items[1].v"))
        assertEquals("T", executor.jsonPath(document, "$.data.title"))
    }

    @Test
    fun `斜杠轨是一基`() {
        assertEquals("first", slashText("data/items[1]/v"))
        assertEquals("second", slashText("data/items[2]/v"))
        assertEquals("T", slashText("data/title"))
    }

    @Test
    fun `两条轨取同一个元素时的下标不同`() {
        // 这条并排断言就是「双轨」本身：同一个元素，$ 轨写 0，斜杠轨写 1
        assertEquals(
            executor.jsonPath(document, "$.data.items[0].v"),
            slashText("data/items[1]/v")
        )
        assertEquals(
            executor.jsonPath(document, "$.data.items[1].v"),
            slashText("data/items[2]/v")
        )
    }

    @Test
    fun `零与越界回落到首元素`() {
        // 越界回落是特性不是 bug：列表页与详情页共用规则时作者不区分「有没有第 2 项」
        assertEquals("first", slashText("data/items[0]/v"))
        assertEquals("first", slashText("data/items[99]/v"))
    }

    @Test
    fun `负数下标从末尾数`() {
        assertEquals("third", slashText("data/items[-1]/v"))
        assertEquals("second", slashText("data/items[-2]/v"))
    }

    @Test
    fun `找不到的键返回 null`() {
        assertNull(executor.jsonPath(document, "data/nope"))
        assertNull(executor.jsonPath(document, "$.data.nope"))
        assertNull(executor.jsonPath(document, ""))
    }

    @Test
    fun `标准轨支持通配且返回纯 Kotlin 列表`() {
        val names = executor.jsonPath(document, "$.data.list[*].bookName") as? List<*>
        assertNotNull(names)
        assertEquals(listOf("A", "B"), names)
    }

    @Test
    fun `数字保持数字而不是字符串`() {
        val count = executor.jsonPath(document, "$.data.count")
        assertEquals(3, (count as? Number)?.toInt())
        assertEquals("3", slashText("data/count"))
    }

    @Test
    fun `JSON 文档节点不参与 XPath`() {
        assertTrue(document.select("//div").isEmpty())
    }

    @Test
    fun `JSON 标量的 text 不带引号`() {
        // Gson 的 JsonPrimitive.toString() 会给字符串加引号，直接用会让书名带引号进库
        val node = XbsJsonNode(JsonParser.parseString("\"abc\""))
        assertEquals("abc", node.text())
        assertEquals("\"abc\"", node.raw())
    }

    @Test
    fun `非法 JSON 不抛异常`() {
        assertNotNull(executor.parseJson("<html>404 Not Found</html>"))
        assertNotNull(executor.parseJson(""))
    }

    @Test
    fun `响应体是 JSON 文本时文档 text 就是原文`() {
        assertTrue(document.text().contains("\"title\":\"T\""))
    }
}
