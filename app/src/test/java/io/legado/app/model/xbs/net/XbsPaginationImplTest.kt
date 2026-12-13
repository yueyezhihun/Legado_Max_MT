package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsPaginationOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 多页聚合的硬断言：每个用例都**数请求次数**，而不是「跑完了没报错」。
 *
 * 对位 iOS `XBSActionPipeline.pageLoop`（`XBSActionPipeline.swift:190-317`）。
 * 这些用例是三起真实事故的最小复现：无限翻页（P4/P5）、`#` 哨兵被拼成地址（P2）、
 * 少抓一页（P5 的 51 次）。
 */
class XbsPaginationImplTest {

    private val pagination = XbsPaginationImpl()

    /** 按页码返回本页的 `nextPageUrl`，并记录调用次数与页码序列。 */
    private class FakePages(private val nextUrl: (Int) -> String?) {
        var calls = 0
        val pages = ArrayList<Int>()

        suspend fun fetch(page: Int): String? {
            calls++
            pages.add(page)
            return nextUrl(page)
        }
    }

    @Test
    fun `single page stops after exactly one request`() = runTest {
        val source = FakePages { "" }
        val outcome = pagination.collect(
            maxPage = 0,
            fetchPage = { source.fetch(it) },
            merge = { _, _ -> true },
        )
        assertEquals(XbsPaginationOutcome.NoMorePage, outcome)
        assertEquals(1, source.calls)
        assertEquals(listOf(1), source.pages)
    }

    @Test
    fun `hash sentinel stops before the next request`() = runTest {
        // 尾页伪链接：绝不能把 "#" 拼成 host + "#" 再发一次请求
        val source = FakePages { "#" }
        val outcome = pagination.collect(
            maxPage = 0,
            fetchPage = { source.fetch(it) },
            merge = { _, _ -> true },
        )
        assertEquals(XbsPaginationOutcome.HashSentinel, outcome)
        assertEquals(1, source.calls)
    }

    @Test
    fun `hash sentinel with trailing text also stops`() = runTest {
        val source = FakePages { "#page2" }
        assertEquals(
            XbsPaginationOutcome.HashSentinel,
            pagination.collect(0, { source.fetch(it) }, { _, _ -> true }),
        )
        assertEquals(1, source.calls)
    }

    @Test
    fun `two pages then empty next url`() = runTest {
        val source = FakePages { page -> if (page <= 2) "https://x.com/$page" else "" }
        val outcome = pagination.collect(0, { source.fetch(it) }, { _, _ -> true })
        assertEquals(XbsPaginationOutcome.NoMorePage, outcome)
        assertEquals(3, source.calls)
        assertEquals(listOf(1, 2, 3), source.pages)
    }

    @Test
    fun `identical page stops immediately instead of looping forever`() = runTest {
        // 服务端永远返回同一页且 nextPageUrl 永远有效：dedupe 必须在第 2 次就停
        val source = FakePages { "https://x.com/next" }
        val outcome = pagination.collect(
            maxPage = 0,
            fetchPage = { source.fetch(it) },
            merge = { page, _ -> page == 1 },
        )
        assertEquals(XbsPaginationOutcome.DuplicateContent, outcome)
        assertEquals(2, source.calls)
    }

    @Test
    fun `hard limit is 51 requests because native stops at page index over 50`() = runTest {
        // 原生判据是 pageIndex > 50，检查发生在页处理完之后，所以第 51 页会被真正抓下来
        val source = FakePages { "https://x.com/$it" }
        val outcome = pagination.collect(0, { source.fetch(it) }, { _, _ -> true })
        assertEquals(XbsPaginationOutcome.HardLimitReached, outcome)
        assertEquals(51, source.calls)
    }

    @Test
    fun `maxPage caps the page count`() = runTest {
        val source = FakePages { "https://x.com/$it" }
        val outcome = pagination.collect(3, { source.fetch(it) }, { _, _ -> true })
        assertEquals(XbsPaginationOutcome.MaxPageReached, outcome)
        assertEquals(3, source.calls)
        assertEquals(listOf(1, 2, 3), source.pages)
    }

    @Test
    fun `null from fetch means cancelled not no more pages`() = runTest {
        val source = FakePages { null }
        val outcome = pagination.collect(0, { source.fetch(it) }, { _, _ -> true })
        assertEquals(XbsPaginationOutcome.Cancelled, outcome)
        assertEquals(1, source.calls)
    }
}
