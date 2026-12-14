package io.legado.app.model.xbs.contract

/**
 * 请求与响应契约。
 *
 * 对位香色的 `requestInfo` 14 键（`STANDARREADER_2561_KERNEL_SPEC.md:499-514`）。
 * 注意：这里只放**内核要用到的投影**，不是 14 键的 1:1 镜像 ——
 * `cacheKey` / `cachePolicy` 这些在实现里可能合并处理，契约只需要表达「有这个意图」。
 */
class XbsRequestSpec(
    val url: String,
    /**
     * 请求头。**是「取第一个有值的」，不是两级合并**。
     *
     * iOS 源码 `Request/XBSRequest.swift:5-7`（文件头注释）写死了取值链：
     * 「`requestInfo` 返回的字典 > 动作配置 > `moreKeys` > 书源顶层」取第一个有值的，
     * 且 `httpHeaders` **也一样整体覆盖、不合并：书源要叠加顶层请求头，会自己在脚本里读 `config.httpHeaders`**。
     *
     * ⇒ 实现别自作聪明去 merge。真实源也确实这么干：语料里 `config.httpHeaders` 出现 1447 处，
     * 脚本自己把顶层头拼进来。一旦内核也 merge，同一份头会被叠两遍或优先级倒挂。
     *
     * 属性名刻意叫 `httpHeaders` 而不是 `headers`：它必须与源里那个键、与脚本里的
     * `config.httpHeaders` **同名**，否则总有人要问「这个 headers 是不是那个 httpHeaders」。
     */
    val httpHeaders: Map<String, String> = emptyMap(),
    /** `method` 而不是 `isPost`：源里可能写 `POST` / `GET`，也可能缺省。 */
    val method: String = "GET",
    /** 表单（`requestCreateType=1`）或原始 body（`=2`）的最终文本，已编码。 */
    val body: String? = null,
    /** **请求体**字符集名，如 `GB18030`。来源是 `requestParamsEncode` 的 NSStringEncoding 数值。 */
    val charset: String? = null,
    /**
     * **响应**解码字符集名（`responseEncode`，`XBSRequest.swift:124`），与 [charset] 是两件事。
     *
     * 契约最初漏了这个字段 —— 没有它，请求层只能靠嗅探猜响应编码，而原生根本没有嗅探：
     * 显式 `responseEncode` → 否则 UTF-8 → 否则 GB18030 → 都失败才剥非法字节重试
     * （`Network/XBSText.swift:58-68`）。语料里配 `responseEncode` 的源是 0 个，
     * 所以走的就是这条兜底链，实现必须与它逐字一致，否则 GBK 站全变乱码。
     */
    val responseCharset: String? = null,
    /** `forbidCookie`：单次请求不带 Cookie（源级 CookieJar 不动）。 */
    val forbidCookie: Boolean = false,
    /** `requestDelay`：请求前等待毫秒。 */
    val requestDelayMs: Long = 0,
    /** `tryCount`，规格上限 5。 */
    val tryCount: Int = 1,
    val channel: XbsRequestChannel = XbsRequestChannel.Default,
    val responseFormat: XbsResponseFormat = XbsResponseFormat.Html,
    val cachePolicy: XbsCachePolicy = XbsCachePolicy.Default,
    /** `cacheTime`，秒。0 表示不缓存。 */
    val cacheTimeSeconds: Long = 0,
    /** `cacheKey`，缺省时由实现自算（含 URL + 方法 + body 摘要）。 */
    val cacheKey: String? = null,
)

/** `requestChannel` 0/1/2。 */
enum class XbsRequestChannel {
    /** iOS AFNetworking 会话（默认）→ Android 走仓库统一的 OkHttp client。 */
    Default,

    /** iOS 原生 NSURLRequest → Android 走 OkHttp 的最小配置（不挂拦截器）。 */
    Native,

    /** 绕过 AF → Android 走 Cronet（仓库已有，见 `help/http/Cronet.kt`）。 */
    Bypass,
}

/**
 * `responseFormatType` 的 7 种取值（`SPEC:613-621`）。
 *
 * ⚠ `Xml` 的坑：iOS 把 XML 转成 `NSDictionary` 后交给解析器，
 * 所以 `responseFormatType = "xml"` 时**后续规则要用 JSONPath 而不是 XPath**。
 */
enum class XbsResponseFormat {
    Html,
    Json,
    Xml,
    Text,
    Base64String,
    Data,
    FilePath,

    /**
     * 未配置或无法识别。**只解码成明文 `String`，不要当 HTML/JSON 再解析一次。**
     *
     * 原生 `default:` 分支就是 `XBSTextDecoder.decode(data, encoding:)` 然后直接返回文本
     * （`Network/XBSResponseProcessor.swift:70-73`）。语料里 `书旗小说㉘.chapterContent` 就是
     * `responseFormatType: ""`，它的 `@js` 直接 `String(result)` 拿正文 —— 正文明证。
     *
     * 契约最初写成「此时按 HTML 处理」是错的：那会让这条 `@js` 收到一个被解析过的对象，
     * `String(result)` 变成 `[object Object]`。
     */
    Unknown;

    companion object {
        /**
         * `responseFormatType` 文本 → 枚举（`SPEC:613-621`）。
         *
         * 未配置 / 空串 / 认不出的一律 [Unknown]（只解码成明文），**不要**默认成 [Html]：
         * 认不出时按 HTML 解析，会让 `@js` 拿到一棵被解析过的树，`String(result)` 变成
         * `[object Object]` —— `书旗小说㉘` 的正文规则正是这种情况。
         */
        fun fromType(raw: String?): XbsResponseFormat {
            return when (raw?.trim()?.lowercase().orEmpty()) {
                "html" -> Html
                "json" -> Json
                "xml" -> Xml
                "text", "string" -> Text
                "base64string", "base64" -> Base64String
                "data", "bytes" -> Data
                "filepath" -> FilePath
                else -> Unknown
            }
        }
    }
}

/** `cachePolicy` 0/1/2/3。 */
enum class XbsCachePolicy {
    Default,
    Refresh,
    OfflineFirst,
    OfflineOnly,
}

/**
 * 一次请求的原始结果。
 *
 * 用普通 class 而不是 data class：[bytes] 是数组，data class 的 `equals` 会退化成引用比较且
 * 编译器会告警，容易让人误以为能直接比较两次响应（比较请在多页聚合里按文本摘要做）。
 */
class XbsRawResponse(
    /** 最终 URL（跟随重定向之后）。香色源大量依赖 `nextPageUrl` 的相对路径解析。 */
    val url: String,
    val code: Int,
    val headers: Map<String, String>,
    val bytes: ByteArray,
) {
    /** 已按 [XbsResponseFormat] 与字符集修复后的文本；`Data`/`FilePath` 格式下为空串。 */
    var text: String = ""

    override fun toString(): String = "XbsRawResponse($code, ${bytes.size}B, $url)"
}

/**
 * 把「一个动作段」变成一次具体请求。
 *
 * ## 为什么它必须是独立契约，而不是 methods on XbsTransport
 *
 * 实测：`requestInfo` **24/24 全是 `@js:` 规则串**，返回的是一个对象而不是字段包，例如
 *
 * ```js
 * @js:return {'url': config.host + '/search/?searchkey=' + encodeURIComponent(params.keyWord),
 *             'httpHeaders': config.httpHeaders};
 * ```
 *
 * 也就是说 **请求层离不开 JS 桥**：T4（请求/响应）没法自己去算 URL。
 * 把这条依赖显式化成这个 fun interface，T4 只依赖接口、不知道 Rhino 存在；
 * T5 提供实现；测试里可以塞一个返回固定 spec 的假实现。
 *
 * 这也是为什么 T4 不能等 T5 —— 只要接口在，两条轨可以并行，联调时才接线。
 */
fun interface XbsRequestInfoEvaluator {

    /**
     * @param section 当前动作段（`config` 对象的来源：`host` / `httpHeaders` 等，
     *   取值链是「`requestInfo` 返回的字典 > 动作配置 > `moreKeys` > 书源顶层」，见 [XbsRequestSpec]）。
     * @param params 与 `@js:` 规则同一份参数（`params.queryInfo` 等，见 [XbsJsParams]）。
     */
    suspend fun buildRequestInfo(section: XbsSection, params: XbsJsParams): XbsRequestSpec
}

/**
 * 传输层。唯一实现是 `model.xbs.net.XbsTransportImpl`（T4）。
 *
 * 契约里**不出现 OkHttp 类型**：这样 T2/T5/T6 都能用假传输层做单测，
 * 也避免将来换通道（Cronet / WebView）时改动扩散。
 */
interface XbsTransport {

    /**
     * 执行一次请求。
     *
     * 实现方负责：Cookie 存取、重定向、编码修复、`tryCount` 重试、`requestDelay`、
     * 缓存命中。**不负责**：翻页（那是 [XbsPagination] 的活）。
     */
    suspend fun execute(spec: XbsRequestSpec): XbsRawResponse
}

/**
 * 多页聚合状态机（M2，T4）。
 *
 * 单独成接口是因为它是「无限翻页」这类事故的唯一防线，必须能独立单测与独立审计。
 * 规则（`SPEC:691-710`）：
 * 1. `nextPageUrl` 以 `#` 开头 → 立即终止（尾页伪链接）；
 * 2. 本页解析结果与上一页完全相同 → 终止（防死循环）；
 * 3. 配了 `maxPage` 且 `pageIndex >= maxPage` → 终止；
 * 4. 没配 `maxPage` 且 `pageIndex > 50` → 强制终止（硬上限）；
 * 5. 列表 Action 单页条数 < `pageSize` → 主动置 `maxPage = 1`（提前终止）。
 */
interface XbsPagination {

    /**
     * @param fetchPage 拉取第 N 页（从 1 开始）的回调。
     * @param merge 合并一页结果；返回 `false` 表示「与上一页相同」，应终止。
     * @return 是否因为触发了某个终止条件而停下（供运行报告记录原因）。
     */
    suspend fun collect(
        maxPage: Int,
        fetchPage: suspend (page: Int) -> String?,
        merge: (page: Int, nextPageUrl: String?) -> Boolean,
    ): XbsPaginationOutcome
}

/** 聚合停止原因，进 [XbsRunReport] 用。 */
enum class XbsPaginationOutcome {
    /** 没有下一页了（`nextPageUrl` 为空）。 */
    NoMorePage,

    /** `#` 哨兵。 */
    HashSentinel,

    /** 内容与上一页相同。 */
    DuplicateContent,

    /** 达到 `maxPage`。 */
    MaxPageReached,

    /** 达到 50 页硬上限。 */
    HardLimitReached,

    /** 单页条数不足 `pageSize`。 */
    PageSizeShortfall,

    /** 调用方主动取消（用户离开）。 */
    Cancelled,
}
