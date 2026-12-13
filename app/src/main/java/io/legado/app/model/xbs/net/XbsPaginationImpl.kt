package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsPagination
import io.legado.app.model.xbs.contract.XbsPaginationOutcome

/**
 * 多页聚合状态机（对位 iOS `XBSActionPipeline.pageLoop`，`Core/XBSKernel/Action/XBSActionPipeline.swift:190-317`）。
 *
 * 这是「无限翻页」这类事故的唯一防线，所以每一条终止条件都必须可独立单测：
 *
 * | 顺序 | 条件 | 结局 |
 * |---|---|---|
 * | 1 | `nextPageUrl` 为空串 | [XbsPaginationOutcome.NoMorePage] |
 * | 2 | `nextPageUrl` 以 `#` 开头 | [XbsPaginationOutcome.HashSentinel] |
 * | 3 | 本页内容与上一页相同 | [XbsPaginationOutcome.DuplicateContent] |
 * | 4 | 配了 `maxPage` 且 `page >= maxPage` | [XbsPaginationOutcome.MaxPageReached] |
 * | 5 | 没配 `maxPage` 且 `page > 50` | [XbsPaginationOutcome.HardLimitReached] |
 *
 * 三个坑：
 *
 * - **`#` 哨兵发生在「发请求之前」**：原生在请求构造的上游 result 推导里判（`XBSRequestBuilder.swift:62-65`），
 *   所以命中哨兵时**一次网络请求都不能发**。这里的实现是在「拿到本页的 nextPageUrl 之后、
 *   请求下一页之前」判，效果等同；单测用请求计数钉死。
 * - **50 页上限是 `pageIndex > 50`**，即在**抓到第 51 页之后**才停（原生检查在页处理完的末尾），
 *   所以「每页都不同、永不结束」的源会发 **51** 次请求，不是 50 次。抄成 50 就少抓一页。
 * - **`pageSize` 短路不在这里**：单页条数不足时由 parse 侧把 `maxPage` 填成 1（原生 `:296` 注释），
 *   聚合层只消费 `page.maxPage`。契约里的 [XbsPaginationOutcome.PageSizeShortfall] 由调用方
 *   以 `maxPage = 1` 表达，本实现不主动产生该结局。
 */
class XbsPaginationImpl : XbsPagination {

    override suspend fun collect(
        maxPage: Int,
        fetchPage: suspend (page: Int) -> String?,
        merge: (page: Int, nextPageUrl: String?) -> Boolean,
    ): XbsPaginationOutcome {
        var page = 1
        while (true) {
            // 返回 null = 本页没拿到（取消 / 失败），不是「没有下一页」；后者是空串。
            val nextPageUrl = fetchPage(page) ?: return XbsPaginationOutcome.Cancelled
            val merged = merge(page, nextPageUrl)
            if (page > HARD_PAGE_LIMIT && maxPage < 1) {
                return XbsPaginationOutcome.HardLimitReached
            }
            if (!merged) return XbsPaginationOutcome.DuplicateContent
            if (nextPageUrl.isEmpty()) return XbsPaginationOutcome.NoMorePage
            if (nextPageUrl.startsWith("#")) return XbsPaginationOutcome.HashSentinel
            if (maxPage >= 1 && page >= maxPage) return XbsPaginationOutcome.MaxPageReached
            page++
        }
    }

    companion object {
        /**
         * 没配 `maxPage` 时的硬上限。原生判据是 `pageIndex > 50`，所以实际抓 51 页。
         * 外层还有调用方的 `pageLimit`（默认 100），由 [io.legado.app.model.xbs.contract.XbsKernelExecuting] 控制。
         */
        const val HARD_PAGE_LIMIT: Int = 50
    }
}
