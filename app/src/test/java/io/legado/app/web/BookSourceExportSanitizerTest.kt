package io.legado.app.web

import io.legado.app.api.ReturnData
import io.legado.app.constant.BookSourceType
import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BookSourceExportSanitizer] 的纯 JVM 测试。
 *
 * 策略是「**跳过 XBS 源**」而不是「输出骨架源」：XBS 源除元数据外没有任何 Legado 规则字段，
 * 剥掉 `xbsRaw` 的骨架被对方导入就是一条空规则的残废源——用户以为导出成功、实际丢了规则。
 * 所以这里钉死三件事：
 * 1. 列表里**不出现** XBS 源（既没有 `xbsRaw` 这个键，也没有那条源）；
 * 2. 单条查 XBS 源给可读的拒绝说明（指路备份），`data` 留空；普通源原样返回；
 * 3. 过滤后体积仍超限时给可读的拒绝回包，不是截断的 JSON。
 *
 * `HttpServer` 本身（NanoHTTPD + Android）跑不了 JVM 单测，所以路由接线靠 code review：
 * `/getBookSource`、`/getBookSources` 两条都必须经过 [BookSourceExportSanitizer.sanitizeResponse]。
 */
class BookSourceExportSanitizerTest {

    /** 造一条 XBS 源：`xbsRaw` 用填充字符撑到 [rawChars] 个字符，贴近真实"整份源 JSON"。 */
    private fun xbsSource(index: Int, rawChars: Int = 20_000) = BookSource(
        bookSourceUrl = "https://xbs.example.com/$index",
        bookSourceName = "香色源$index",
        bookSourceGroup = "香色闺阁",
        bookSourceType = BookSourceType.default,
        enabled = index % 2 == 0,
        xbsRaw = """{"香色源$index":{"sourceName":"香色源$index",""" +
            """"pad":"${"x".repeat(rawChars)}"}}"""
    )

    private fun plainSource(index: Int = 1) = BookSource(
        bookSourceUrl = "https://plain.example.com/$index",
        bookSourceName = "普通源$index",
        bookSourceGroup = "自建",
        searchUrl = "https://plain.example.com/search?q={{key}}"
    )

    private fun jsonBytes(any: Any): Int = GSON.toJson(any).toByteArray(Charsets.UTF_8).size

    // ── 过滤 ────────────────────────────────────────────────────────────

    @Test
    fun `XBS 源整条被过滤掉`() {
        val plain = plainSource()
        val kept = BookSourceExportSanitizer.filterExportable(
            listOf(xbsSource(1), plain, xbsSource(2))
        )

        assertEquals("只剩非 XBS 源", 1, kept.size)
        // 过滤不该复制实体：普通源还是 Room 查出来的那个对象
        assertSame(plain, kept.single())
    }

    @Test
    fun `回包里既没有 xbsRaw 也没有 XBS 源`() {
        val json = GSON.toJson(
            BookSourceExportSanitizer.filterExportable(
                listOf(xbsSource(1, 200), plainSource(1))
            )
        )
        assertFalse("不该出现 xbsRaw：$json", json.contains("xbsRaw"))
        assertFalse("XBS 源整条都不该出现：$json", json.contains("香色源1"))
        assertTrue("普通源要留着", json.contains("https://plain.example.com/1"))
        assertTrue("普通源要留着", json.contains("bookSourceName"))
    }

    // ── 单条导出 ────────────────────────────────────────────────────────

    @Test
    fun `单条查 XBS 源给可读拒绝并留空 data`() {
        val result = BookSourceExportSanitizer.sanitizeResponse(
            ReturnData().setData(xbsSource(9, 500))
        )

        assertFalse("XBS 源不能当作导出结果返回", result.isSuccess)
        assertNull("拒绝时不带任何源数据", result.data)
        assertTrue("要说明不随导出返回：${result.errorMsg}", result.errorMsg.contains("XBS 源不随导出返回"))
        assertTrue("要指路备份：${result.errorMsg}", result.errorMsg.contains("备份功能"))
    }

    @Test
    fun `单条查普通源原样返回`() {
        val response = ReturnData().setData(plainSource())

        assertSame(
            "普通源没必要重建 ReturnData",
            response,
            BookSourceExportSanitizer.sanitizeResponse(response)
        )
    }

    // ── 全被过滤 / 体积上限 ─────────────────────────────────────────────

    @Test
    fun `全是 XBS 源时给可读拒绝而不是空列表`() {
        val result = BookSourceExportSanitizer.sanitizeResponse(
            ReturnData().setData(listOf(xbsSource(1, 100), xbsSource(2, 100)))
        )

        assertFalse("一条都没剩下要明说，不能回空列表让客户端以为设备没源", result.isSuccess)
        assertNull(result.data)
        assertTrue("要说清是被跳过：${result.errorMsg}", result.errorMsg.contains("XBS 源不随导出返回"))
    }

    @Test
    fun `未超限时返回过滤后的列表`() {
        val plain = (1..2).map { plainSource(it) }
        val response = ReturnData().setData((1..3).map { xbsSource(it) } + plain)

        val result = BookSourceExportSanitizer.sanitizeResponse(response, maxBytes = 1 shl 20)

        assertTrue("未超限应成功：${result.errorMsg}", result.isSuccess)
        val list = requireNotNull(result.data as? List<*>) { "data 应该是列表" }
        assertEquals("只剩两条普通源", 2, list.size)
        assertTrue("列表里不许有 XBS 源", list.all { (it as BookSource).xbsRaw == null })
    }

    @Test
    fun `过滤后仍超限时换成可读的拒绝回包`() {
        val response = ReturnData().setData((1..50).map { plainSource(it) })

        val result = BookSourceExportSanitizer.sanitizeResponse(response, maxBytes = 4 * 1024)

        assertFalse("超限必须失败", result.isSuccess)
        assertNull("拒绝时不带半截数据", result.data)
        assertTrue("错误说明要可读：${result.errorMsg}", result.errorMsg.contains("超过上限"))
        assertTrue("要说明是拒绝导出：${result.errorMsg}", result.errorMsg.contains("拒绝"))
    }

    // ── 不可识别 ────────────────────────────────────────────────────────

    @Test
    fun `错误回包原样返回`() {
        val errorResponse = ReturnData().setErrorMsg("设备源列表为空")
        assertSame(
            "没有 data 就不要动它",
            errorResponse,
            BookSourceExportSanitizer.sanitizeResponse(errorResponse)
        )
    }
}
