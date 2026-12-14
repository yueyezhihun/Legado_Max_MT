package io.legado.app.web

import io.legado.app.api.ReturnData
import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON

/**
 * 局域网「导出书源」响应（`/getBookSources` / `/getBookSource`）的过滤与体积保护。
 *
 * ## 为什么 XBS 源要被整条丢掉
 *
 * XBS 源的 [BookSource.xbsRaw] 存的是整份原始源 JSON（一条几十 KB），而 [ReturnData] 会把整条实体
 * 序列化出去：局域网里任何一台设备访问这两个接口就能把全部 `xbsRaw` 拉走。后果有两层——几百 KB 的
 * 正常回包涨到几十 MB（网页端/手机端直接卡死或 OOM），以及源里可能夹带的账号类配置一起外泄。
 *
 * 但**不能只把 `xbsRaw` 置空**：XBS 源除元数据外没有任何 Legado 规则字段（`searchUrl`、`ruleSearch`
 * 等一律为 null），去掉载荷后剩下的"骨架源"一旦被对方导入，就是一条空规则的残废源——用户以为备份
 * 成功，实际把规则丢了。这比"体积小"危险得多，所以与 `BookSourceViewModel.saveToFile`（设备间交换
 * 格式导出时同样整条跳过 XBS 源）保持一致：**导出的列表里不出现 XBS 源**，单条查询则给一句可读的
 * 拒绝说明，让用户去走备份。
 *
 * ## 为什么不在 `BookSource.jsonSerializer` 里做
 *
 * 见 `utils/GsonExtensions.kt` 顶部那段 KDoc：备份/恢复走同一个 `GSON`，在那里剔字段会让换机恢复后
 * 的 XBS 源变成残废源，属于不可逆数据丢失。过滤只能放在对外交换的出口；`/backup` 依旧整包带
 * `xbsRaw`（恢复要靠它），那是有意为之，不要跟着改。
 *
 * ## 遗留（本轮不动，见交付说明）
 *
 * POST `/saveBookSources` 的回显、MCP `book_source_get` 仍会带 `xbsRaw`：前者是客户端自己刚发上来
 * 的原文，后者只跑在 loopback 且调试时看到原文反而有用。
 */
object BookSourceExportSanitizer {

    /**
     * 单次导出响应的体积上限（UTF-8 字节数，按实际序列化结果量）。
     *
     * 定在 8 MiB：一条普通源约 1~8 KB，500 个源也就几 MB，正常场景根本碰不到；能碰到就说明还有别的
     * 大字段（`jsLib`、登录脚本）或源数量失控，此时宁可给一句可读的拒绝，也不要吐一个几十 MB 的回包
     * 把客户端和内存一起拖死。
     */
    const val MAX_EXPORT_BYTES: Int = 8 * 1024 * 1024

    /** 单条查询命中 XBS 源时的拒绝说明。措辞要能让用户找到正确出口（备份）。 */
    const val XBS_SKIP_MESSAGE = "XBS 源不随导出返回（原始 JSON 体量过大），请用备份功能"

    /** 列表里没有任何可导出的源时的说明：否则客户端只会看到"空列表"，像是个 bug。 */
    const val ALL_XBS_SKIP_MESSAGE = "设备上没有可导出的源：$XBS_SKIP_MESSAGE"

    /**
     * 只留能完整导出的源：XBS 源（`xbsRaw` 非空）整条丢掉，其余原样（同一实例，不拷贝不改写）。
     *
     * 投给局域网的是"可以被对方直接导入使用"的源列表，残缺的源没有意义。
     */
    fun filterExportable(sources: List<BookSource>): List<BookSource> =
        sources.filter { it.xbsRaw.isNullOrEmpty() }

    /**
     * 过滤 + 体积保护，返回真正要写进响应体的 [ReturnData]。
     *
     * 超限时把整条响应换成错误回包，而不是截断 JSON——截断的回包客户端解析不了，只会得到一个更难
     * 排查的错（`HttpServer` 里那条 `try` 也会把它变成一句无上下文的异常）。
     *
     * 代价是有意的：判体积要把每条源都序列化一遍，之后 `HttpServer` 还会再序列化一次整包。换来的是
     * "上限按真实字节算"，而不是"按源数量估"这种迟早对不上的启发式。几百条源十几毫秒，这条路径本来
     * 就只有局域网导出会走。
     *
     * @param maxBytes 只给测试注入更小的上限，生产调用不要传
     */
    fun sanitizeResponse(
        returnData: ReturnData,
        maxBytes: Int = MAX_EXPORT_BYTES,
    ): ReturnData {
        when (val data = returnData.data) {
            // 单条导出（/getBookSource）：XBS 源给拒绝说明，普通源原样返回（连 ReturnData 都不用新建）
            is BookSource -> {
                return if (data.xbsRaw.isNullOrEmpty()) {
                    returnData
                } else {
                    ReturnData().setErrorMsg(XBS_SKIP_MESSAGE)
                }
            }

            is List<*> -> {
                // 非书源列表（错误回包、别的实体列表）不认识，原样放行
                if (data.any { it !is BookSource }) return returnData
                @Suppress("UNCHECKED_CAST")
                val kept = filterExportable(data as List<BookSource>)
                // 一条都没剩下：回空列表会让客户端以为"设备上没有源"，必须说清是被跳过
                if (kept.isEmpty() && data.isNotEmpty()) {
                    return ReturnData().setErrorMsg(ALL_XBS_SKIP_MESSAGE)
                }
                val bytes = serializedBytes(kept, maxBytes)
                return if (bytes > maxBytes) {
                    ReturnData().setErrorMsg(
                        "导出书源过大：过滤后仍有 ${bytes / 1024} KB，" +
                            "超过上限 ${maxBytes / 1024} KB，已拒绝本次导出以免撑爆响应"
                    )
                } else {
                    ReturnData().setData(kept)
                }
            }

            else -> return returnData
        }
    }

    /**
     * 逐条序列化累加，**不拼整串**：先拼出一个几十 MB 的字符串再量长度，正是本函数要防的事。
     * 一旦超过 [stopAbove] 立刻返回，后面那些源的序列化都省了。
     */
    private fun serializedBytes(sources: List<BookSource>, stopAbove: Int): Long {
        var total = 0L
        for (source in sources) {
            total += GSON.toJson(source).toByteArray(Charsets.UTF_8).size
            if (total > stopAbove) return total
        }
        return total
    }
}
