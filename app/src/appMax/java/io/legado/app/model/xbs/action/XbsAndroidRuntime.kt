package io.legado.app.model.xbs.action

import android.content.Context
import io.legado.app.constant.AppLog
import io.legado.app.help.http.CookieManager.cookieJarHeader
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.okHttpClient
import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsKernelExecuting
import io.legado.app.model.xbs.contract.XbsRequestChannel
import io.legado.app.model.xbs.js.XbsJsRequestInfoEvaluator
import io.legado.app.model.xbs.js.XbsNativeTool
import io.legado.app.model.xbs.js.XbsRhinoJsRuntime
import io.legado.app.model.xbs.js.android.XbsWebViewJsRuntime
import io.legado.app.model.xbs.net.XbsHttpClientProvider
import io.legado.app.model.xbs.net.XbsResponseProcessor
import io.legado.app.model.xbs.net.XbsTransportImpl
import io.legado.app.model.xbs.parse.XbsSelectorExecutorImpl
import io.legado.app.model.xbs.rule.XbsRuleEvaluator
import splitties.init.appCtx
import java.io.File
import okhttp3.OkHttpClient

/**
 * XBS 内核的 **Android 装配层**：把四条轨的实现接上真实宿主能力。
 *
 * ## 为什么单独一个文件
 *
 * `model/xbs/` 里除本文件外**一律不准 import `android.*`** —— 仓库没有 Robolectric，
 * 一旦某条轨直接摸 `Context` / `Base64` / `Log`，那个文件就再也进不了 `./gradlew test`。
 * 所以 Android 能力的出口只有两处：
 * 1. [XbsHostEnv]（目录、日志、脚本级 KV）；
 * 2. [XbsHttpClientProvider]（OkHttp 客户端与 Cookie 语义）。
 *
 * 两条都由本文件实现，其余轨只认接口。要在单测里跑内核，把这两个换成内存实现即可
 * （`XbsTransportImplTest` 的 `NoopHostEnv`、`XbsResponseProcessorTest` 的 `TempHostEnv` 是先例）。
 */
class XbsAndroidHostEnv : XbsHostEnv {

    /**
     * 内核私有目录。**必须与 Legado 自己的缓存分开**：脚本能读写这里，
     * 而 Legado 的 cacheDir 里还有正文缓存、图片缓存，混在一起等于把书库交给书源脚本。
     */
    private val root: File by lazy {
        File(appCtx.cacheDir, "xbs").apply { mkdirs() }
    }

    /** 脚本沙箱根；`nativeTool` 的所有文件操作都以它为界。 */
    private val sandbox: File by lazy {
        File(root, "sandbox").apply { mkdirs() }
    }

    private val kv by lazy {
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Cookie 走 Legado 自己的存储（`CookieStore`），**不另建一份**：
     * 脚本 `login()` 拿到的会话必须和正常请求链路共用同一份 Cookie，
     * 否则「脚本登录成功了但正文请求还是游客」这类问题会无从查起。
     */
    override fun cookieValue(url: String, name: String): String? =
        cookieMap(url)[name]

    override fun cookieMap(url: String): Map<String, String> =
        CookieStore.cookieToMap(CookieStore.getCookie(url))

    override fun cacheDir(): File = root

    override fun sandboxRoot(): File = sandbox

    override fun log(tag: String, message: String) {
        // 走「书源日志」而不是应用日志：XBS 的调试信息量大，混进应用日志会淹掉真正的崩溃。
        // 拼 tag 前缀是为了在日志面板里能一眼分清是内核哪一层说的话。
        AppLog.putSource("[$tag] $message")
    }

    override fun kvGet(sourceKey: String, key: String): String? =
        kv.getString(kvKeyOf(sourceKey, key), null)

    override fun kvSet(sourceKey: String, key: String, value: String?) {
        val storageKey = kvKeyOf(sourceKey, key)
        val editor = kv.edit()
        if (value == null) {
            editor.remove(storageKey)
        } else {
            // 脚本可以往 KV 里写任意大小；SharedPreferences 是整份读进内存的，
            // 不设上限的话一个死循环 setCache 就能把 App 撑爆。超限直接丢弃并记日志。
            if (value.length > MAX_KV_VALUE_LENGTH) {
                log(TAG, "kvSet 值过大已丢弃: source=$sourceKey key=$key len=${value.length}")
                return
            }
            editor.putString(storageKey, value)
        }
        editor.apply()
    }

    private fun kvKeyOf(sourceKey: String, key: String): String = "$sourceKey\u0000$key"

    private companion object {
        const val TAG = "XbsHostEnv"
        const val PREFS_NAME = "xbs_kv"
        const val MAX_KV_VALUE_LENGTH = 256 * 1024
    }
}

/**
 * [XbsHttpClientProvider] 的 Android 实现：复用仓库已有的 `okHttpClient` 底座
 * （超时、代理、UA、charset 修复、unsafeSsl 都在里面配好了，另起一个等于把坑重踩一遍）。
 *
 * ## Cookie 的语义
 *
 * Legado 的 Cookie 不是 OkHttp 的 `CookieJar`，而是「请求头里带 `CookieJar` 标记 +
 * 网络拦截器按域读写 `CookieManager`」（`HttpHelper.kt:86-101`）。所以：
 * - [XbsHostEnv] 侧只有「要不要参与会话」这一个开关，实现方式是**加不加那个标记头**；
 * - `forbidCookie` 的客户端**不挂标记**，于是拦截器整段跳过 —— 源级 Cookie 不被读写，
 *   这正是 `XBSRequest.swift:127` 的意思（不是「把 Cookie 头删掉」）。
 */
class XbsAndroidHttpClients : XbsHttpClientProvider {

    /** 参与会话的客户端：带 CookieJar 标记，拦截器会补上/回收 Cookie。 */
    private val cookieClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header(cookieJarHeader, "1")
                    .build()
                chain.proceed(request)
            }
            .build()
    }

    override fun clientFor(channel: XbsRequestChannel, withCookies: Boolean): OkHttpClient {
        if (!withCookies) return okHttpClient
        // channel 目前不影响客户端选择：Native 的最小配置差异（不挂拦截器）在真实语料里没有源依赖，
        // 而 Bypass 走 Cronet 需要另建引擎、且 Cronet 未必在所有设备可用，等有源真的需要时再接。
        return cookieClient
    }
}

/**
 * 内核单例。**整个 App 只应该有一个**：Rhino 作用域、脚本 KV、Cookie 会话都带状态，
 * 多开会造成「同一个源两次搜索行为不一致」这种极难复现的问题。
 */
object XbsKernelProvider {

    /** 内核侧 KV / Cookie 分区键。单用户单实例，用一个常量分区即可。 */
    private const val XBS_SOURCE_KEY = "xbs"

    private val selectorExecutor by lazy { XbsSelectorExecutorImpl.Default }

    private val hostEnv by lazy { XbsAndroidHostEnv() }

    private val httpClients by lazy { XbsAndroidHttpClients() }

    private val jsRuntime by lazy {
        XbsRhinoJsRuntime(
            // nativeTool 的 Cookie / 沙箱 / KV 全部落到同一个 hostEnv，
            // 换成第二个实例就会出现「脚本读到的 Cookie 与请求链路用的不是一份」。
            nativeTool = XbsNativeTool(hostEnv, XBS_SOURCE_KEY, selectorExecutor),
        )
    }

    /**
     * `@js:` 规则的**逃生通道**：Rhino 跑不动的规则改在 WebView 的 V8 里跑。
     *
     * 只在 [XbsRuleEvaluator] 收到 `XbsJsResult.Unsupported` 时才被用到，因此不占常态开销；
     * WebView 本身是**懒创建**的（首次降级时才在主线程建），所以这里不需要在启动时预热。
     */
    private val webViewJsRuntime by lazy { XbsWebViewJsRuntime() }

    /**
     * 绑定逃生通道所需的 Context。**任意线程可调**，只存 `applicationContext`，不建 WebView。
     *
     * 必须在第一次降级之前调（App 启动的 IO 协程里就够）：没绑定的话 `evalRule` 只能抛
     * 「未绑定 Context」，而此时用户已经走到正文页了，报错等于这个源读不了。
     */
    fun bindJsFallback(context: Context) {
        webViewJsRuntime.bind(context.applicationContext ?: context)
    }

    /** [XbsKernelExecuting] 的唯一实例。装配顺序自下而上：宿主 → 网络 → 解析 → 规则 → 动作。 */
    val kernel: XbsKernelExecuting by lazy {
        XbsKernelService(
            selectors = selectorExecutor,
            transport = XbsTransportImpl(hostEnv, httpClients),
            responses = XbsResponseProcessor(selectorExecutor, hostEnv),
            requestInfo = XbsJsRequestInfoEvaluator(jsRuntime),
            // 规则层的第二个参数是 JS 运行时（`@js:` 规则求值用），不是 requestInfo evaluator。
            // 第三个参数是「Rhino 跑不动时改跑 V8」的逃生通道；为 null 时行为与接它之前完全一致。
            rules = XbsRuleEvaluator(selectorExecutor, jsRuntime, fallbackJsRuntime = webViewJsRuntime),
        )
    }
}
