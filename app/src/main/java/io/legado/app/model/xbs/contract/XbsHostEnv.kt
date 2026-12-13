package io.legado.app.model.xbs.contract

import java.io.File

/**
 * 内核唯一的 Android 能力出口。
 *
 * ## 为什么非要有这个接口
 *
 * 仓库**没有 Robolectric**（`app/build.gradle` 的 testImplementation 只有 junit + mockk），
 * 所以 `app/src/test` 里的代码一旦 import `android.*`，单测就会以
 * `RuntimeException: Method ... not mocked` 失败。而 XBS 内核的四条轨里
 * 到处都要 `Context`（缓存目录）、`Base64`、`Zip`、`Log`、`CookieManager`。
 *
 * 解法：这些能力全部经本接口注入，内核代码只依赖 [File] / [String] 这种纯 JVM 类型。
 * 生产实现 `XbsHostEnvImpl`（Android 侧，T6 装配），测试实现 `FakeXbsHostEnv`（内存）。
 *
 * **这条约束是 T2/T3/T4/T5 能用单测验收的唯一前提**。破坏它的方式很朴素：
 * 某个类图省事写了 `import android.util.Base64`，然后那个文件就再也测不了，
 * 而它往往正是最容易出错的文件。
 */
interface XbsHostEnv {

    /**
     * 内核私有缓存目录（对应 iOS 的 `Cache/lp fileCache/`）。
     *
     * 脚本通过 `nativeTool.readFile` / `unzipFile` / `allFilesAtPath` 拿到的路径，
     * **全部必须落在本目录之下**。
     */
    fun cacheDir(): File

    /**
     * 脚本可访问的文件沙箱根。
     *
     * 等价于 iOS `XBSNativeTool.allowedPath`（`XBSHTML…` 同目录的 `XBSNativeTool.swift:303-311`）：
     * 只放行内核缓存目录内的路径。**这是安全边界，不是可选优化** ——
     * 少了它，一条 `readFile('/data/data/.../databases/app.db')` 就能读库。
     */
    fun sandboxRoot(): File

    /** 运行日志。⚠ 必须脱敏：源文本里可能含 Cookie / token。 */
    fun log(tag: String, message: String)

    /**
     * 脚本级 KV（`nativeTool.getCache` / `setCache`）。
     *
     * 键空间**必须按书源隔离**，不同源的 key 撞车会互相读到对方的数据。
     * 值统一按 JSON 文本存（iOS 侧也是「不能存属性列表就转 JSON」，`XBSNativeTool.swift:261-266`）。
     */
    fun kvGet(sourceKey: String, key: String): String?

    fun kvSet(sourceKey: String, key: String, value: String?)

    /**
     * 某 URL 下的一条 Cookie 值（`nativeTool.cookieByKey`）。
     *
     * 返回**值本身**：不带 `Cookie:` 前缀、不做 percent-encoding、按 UTF-8 原样。
     * 香色源常把 `_csrf` 一类的值直接拼进 URL/body，包装成什么形状由脚本决定，
     * 宿主替它编码过一次就再也还原不回来。该 URL 下没有这个键 → `null`，
     * **不是空串**：脚本写 `if (v)` 判存在，空串会被当成「有值但为空」。
     *
     * 默认实现返回 `null`，让测试假实现不必为一个用不到的能力补方法。
     */
    fun cookieValue(url: String, name: String): String? = null

    /**
     * 某 URL 下的全部 Cookie（`nativeTool.cookiesByUrl`）。
     *
     * 没有 Cookie → **空 map**（脚本普遍写 `Object.keys(cookiesByUrl(u))`，null 会直接抛）。
     */
    fun cookieMap(url: String): Map<String, String> = emptyMap()
}
