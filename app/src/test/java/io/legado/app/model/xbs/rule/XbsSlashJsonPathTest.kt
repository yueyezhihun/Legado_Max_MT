package io.legado.app.model.xbs.rule

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 斜杠 JSONPath 的黄金向量，直接取规格 §1580-1585 的「向量 3」。
 *
 * 这一层的错误是**静默错位**（所有书往后错一位），所以用例必须包含
 * 「`[1]` 取第 1 项」「`[0]`/越界回落首项」「负数取末项」三件事。
 */
class XbsSlashJsonPathTest {

    private val root = JsonParser.parseString(
        """
        {
          "data": { "items": [ {"v": "first"}, {"v": "second"}, {"v": "third"} ] },
          "list": [1, 2, 3]
        }
        """.trimIndent()
    )

    private fun text(path: String): String =
        XbsSlashJsonPath.asText(XbsSlashJsonPath.resolve(root, path))

    @Test
    fun `positive index is one-based`() {
        assertEquals("first", text("data/items[1]/v"))
        assertEquals("second", text("data/items[2]/v"))
        assertEquals("third", text("data/items[3]/v"))
    }

    @Test
    fun `zero and overflow fall back to first element`() {
        // 越界回落是特性：列表页与详情页共用规则时，作者不区分「有没有第 2 项」
        assertEquals("first", text("data/items[0]/v"))
        assertEquals("first", text("data/items[99]/v"))
    }

    @Test
    fun `negative index counts from the end`() {
        assertEquals("third", text("data/items[-1]/v"))
        assertEquals("second", text("data/items[-2]/v"))
    }

    @Test
    fun `missing key resolves to null`() {
        assertNull(XbsSlashJsonPath.resolve(root, "data/nope/v"))
        assertNull(XbsSlashJsonPath.resolve(root, "nope"))
    }

    @Test
    fun `as text strips json quotes`() {
        // JsonPrimitive.toString() 会带上引号，直接用会让书名带引号进库
        val primitive = XbsSlashJsonPath.resolve(root, "data/items[1]/v")
        assertEquals("\"first\"", primitive.toString())
        assertEquals("first", XbsSlashJsonPath.asText(primitive))
    }

    @Test
    fun `dollar prefix marks standard jsonpath`() {
        assertTrue(XbsSlashJsonPath.isStandardJsonPath("$.data.items[0].v"))
        assertTrue(XbsSlashJsonPath.isStandardJsonPath("  $.a"))
        assertFalse(XbsSlashJsonPath.isStandardJsonPath("data/items[1]/v"))
    }

    @Test
    fun `whole array is reachable as a list`() {
        val list = XbsSlashJsonPath.resolve(root, "data/items")
        assertTrue(list is List<*>)
        assertEquals(3, (list as List<*>).size)
    }
}
