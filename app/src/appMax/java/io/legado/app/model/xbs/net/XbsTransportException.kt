package io.legado.app.model.xbs.net

/**
 * 传输层错误。
 *
 * [HashSentinel] 不是「失败」，而是「上游给的地址是尾页伪链接，压根不该发请求」
 * （`XBSRequestBuilder.swift:62-65`）。调用方必须把它当 [io.legado.app.model.xbs.contract.XbsPaginationOutcome.HashSentinel] 处理，
 * 不要当网络故障重试或弹错误。
 */
sealed class XbsTransportException(message: String) : Exception(message) {

    class HashSentinel(val url: String) :
        XbsTransportException("nextPageUrl 是 # 哨兵，不应发起请求：$url")

    class MissingUrl : XbsTransportException("没有可请求的地址")

    class HttpStatus(val code: Int) : XbsTransportException("HTTP $code")

    /** `cachePolicy` 为「只读缓存」且没命中（原生 `XBSTransportError.cacheMiss`）。 */
    class CacheMiss : XbsTransportException("缓存中没有该响应（cachePolicy=cacheOnly）")

    class Network(cause: Throwable) :
        XbsTransportException("网络请求失败：${cause.message ?: cause.javaClass.simpleName}")
}
