package io.legado.app.model.xbs.net

import io.legado.app.model.xbs.contract.XbsRequestChannel
import okhttp3.OkHttpClient

/**
 * 传输层拿 [OkHttpClient] 的唯一入口。
 *
 * 内核（`model.xbs.net`）**不允许**直接 import 仓库的 `help/http/HttpHelper`：
 * 那个文件连同 `CookieManager` 一起引了 `android.*`，内核一碰就再也跑不了纯 JVM 单测。
 * 所以客户端由 Android 装配层（T6）实现本接口注入，单测里换成指向 MockWebServer 的裸客户端。
 *
 * @param withCookies `false` 表示本次请求带 `forbidCookie`：实现方必须给一个**不挂 CookieJar**
 *   的客户端，而不是把请求头里的 `Cookie` 删掉（`forbidCookie` 的语义是「不参与会话」，
 *   源级 CookieJar 不动，见 `XBSRequest.swift:127`）。
 */
interface XbsHttpClientProvider {

    fun clientFor(channel: XbsRequestChannel, withCookies: Boolean): OkHttpClient
}
