package io.legado.app.model.xbs

import com.google.gson.JsonParser
import io.legado.app.constant.BookSourceType
import io.legado.app.help.book.isXbsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `.xbs` 明文 → [io.legado.app.data.entities.BookSource] 外壳的映射测试。
 *
 * 字段名取自 `xbs-booksource-workflow/docs/XBS_JSON_CODING_RULES.md` §1（顶层是
 * `{ "<alias>": { ...sourceConfig } }`）。这里只测元数据：规则一律不映射，`ruleSearch`
 * 等六个对象必须保持 null —— 若哪天有人「顺手」把规则塞进去，这些断言会先失败。
 */
class XbsBookSourceMapperTest {

    @Test
    fun `单 alias 映射元数据并整包保留原文`() {
        val raw = """
            {
              "站点名-v1": {
                "sourceName": "站点名-v1",
                "sourceUrl": "https://example.com/",
                "sourceType": "text",
                "enable": 1,
                "weight": "9999",
                "miniAppVersion": "1.0.0",
                "lastModifyTime": "1772463417",
                "searchBook": { "actionID": "searchBook", "parserID": "DOM" }
              }
            }
        """.trimIndent()

        val sources = XbsBookSourceMapper.mapAll(raw)

        assertEquals(1, sources.size)
        val source = sources.single()
        assertEquals("https://example.com/", source.bookSourceUrl)
        assertEquals("站点名-v1", source.bookSourceName)
        assertEquals(XbsBookSourceMapper.XBS_GROUP, source.bookSourceGroup)
        assertEquals(BookSourceType.default, source.bookSourceType)
        assertTrue(source.enabled)
        // P1 没有执行内核，发现页入口必须关掉，否则空规则会被当成声明式源真跑一遍
        assertFalse(source.enabledExplore)
        // 秒 -> 毫秒，否则导入比对会把 XBS 源判成 1970 年
        assertEquals(1772463417000L, source.lastUpdateTime)
        // XBS 默认满值 9999 不能搬进 Legado 智能排序权重
        assertEquals(0, source.weight)
        assertEquals(raw, source.xbsRaw)
        assertTrue(source.isXbsSource())
        assertTrue(source.bookSourceComment.orEmpty().contains("站点名-v1"))
        assertTrue(source.bookSourceComment.orEmpty().contains("miniAppVersion=1.0.0"))
    }

    @Test
    fun `规则字段一律不映射`() {
        val raw = """
            {"a":{"sourceName":"a","sourceUrl":"https://a.com/",
            "searchBook":{"actionID":"searchBook","parserID":"DOM","list":"//li"},
            "chapterContent":{"actionID":"chapterContent","parserID":"DOM","content":"//p"}}}
        """.trimIndent()

        val source = XbsBookSourceMapper.mapAll(raw).single()

        assertNull(source.ruleSearch)
        assertNull(source.ruleExplore)
        assertNull(source.ruleBookInfo)
        assertNull(source.ruleToc)
        assertNull(source.ruleContent)
        assertNull(source.mainJs)
    }

    @Test
    fun `weight 只有明确的非满值才保留`() {
        assertEquals(42, sourceWith(""""weight":"42"""").weight)
        assertEquals(1, sourceWith(""""weight":"1"""").weight)
        assertEquals(0, sourceWith(""""weight":"9999"""").weight)
        assertEquals(0, sourceWith(""""weight":"0"""").weight)
        assertEquals(0, sourceWith(""""weight":null""").weight)
        assertEquals(0, sourceWith(""""weight":"不是数字"""").weight)
    }

    @Test
    fun `enable 支持整型与布尔多态`() {
        assertFalse(sourceWith(""""enable":0""").enabled)
        assertFalse(sourceWith(""""enable":"0"""").enabled)
        assertFalse(sourceWith(""""enable":false""").enabled)
        assertTrue(sourceWith(""""enable":1""").enabled)
        assertTrue(sourceWith(""""enable":"1"""").enabled)
        assertTrue(sourceWith(""""enable":true""").enabled)
    }

    @Test
    fun `enable 缺失视为启用`() {
        assertTrue(XbsBookSourceMapper.mapAll("""{"a":{"sourceName":"a"}}""").single().enabled)
    }

    @Test
    fun `sourceType 映射到 Legado 类型`() {
        assertEquals(BookSourceType.audio, sourceWith(""""sourceType":"audio"""").bookSourceType)
        assertEquals(BookSourceType.video, sourceWith(""""sourceType":"video"""").bookSourceType)
        assertEquals(BookSourceType.file, sourceWith(""""sourceType":"file"""").bookSourceType)
        // 未知类型回落到文本，不能因为类型不认识就导入失败
        assertEquals(BookSourceType.default, sourceWith(""""sourceType":"unknown"""").bookSourceType)
    }

    @Test
    fun `缺少 sourceUrl 时用稳定 hash 兜底`() {
        val raw = """{"无地址源":{"sourceName":"无地址源","sourceType":"text"}}"""

        val first = XbsBookSourceMapper.mapAll(raw).single()
        val second = XbsBookSourceMapper.mapAll(raw).single()

        assertTrue(first.bookSourceUrl.startsWith(XbsBookSourceMapper.FALLBACK_KEY_PREFIX))
        // 重复导入同一份文件必须得到同一个主键，否则每次都会新增一条而不是覆盖
        assertEquals(first.bookSourceUrl, second.bookSourceUrl)
        assertEquals(XbsBookSourceMapper.FALLBACK_KEY_PREFIX.length + 16, first.bookSourceUrl.length)
    }

    @Test
    fun `多 alias 时每个源各自保留单 alias 包装`() {
        val raw = """{"甲":{"sourceName":"甲","sourceUrl":"https://a.com/"},
            "乙":{"sourceName":"乙","sourceUrl":"https://b.com/"}}"""

        val sources = XbsBookSourceMapper.mapAll(raw)

        assertEquals(2, sources.size)
        assertEquals(listOf("https://a.com/", "https://b.com/"), sources.map { it.bookSourceUrl })
        // P2 解析 xbsRaw 时形状恒定：永远是一个单 alias 包装对象
        sources.forEach { source ->
            val wrapperText = source.xbsRaw
            assertNotNull(wrapperText)
            val wrapper = JsonParser.parseString(wrapperText!!).asJsonObject
            assertEquals(1, wrapper.entrySet().size)
            val config = wrapper.entrySet().single().value.asJsonObject
            assertEquals(source.bookSourceUrl, config.get("sourceUrl").asString)
        }
    }

    @Test
    fun `非法明文抛 XbsFormatException`() {
        assertThrows(XbsFormatException::class.java) { XbsBookSourceMapper.mapAll("不是 JSON") }
        assertThrows(XbsFormatException::class.java) { XbsBookSourceMapper.mapAll("[]") }
        assertThrows(XbsFormatException::class.java) { XbsBookSourceMapper.mapAll("{}") }
        assertThrows(XbsFormatException::class.java) {
            XbsBookSourceMapper.mapAll("""{"a":"notObject"}""")
        }
    }

    private fun sourceWith(extraField: String) =
        XbsBookSourceMapper.mapAll("""{"a":{"sourceName":"a",$extraField}}""").single()
}
