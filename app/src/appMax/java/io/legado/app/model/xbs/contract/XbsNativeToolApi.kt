package io.legado.app.model.xbs.contract

/**
 * `params.nativeTool` 的完整 API 面：**24 个方法，不是白皮书的 23 个**。
 *
 * 第 24 个是 `Base64DecodeToString(base64, key, transformation, iv)`，白皮书没有，但真机在用
 * （iOS `XBSNativeTool.swift:39`，1084 个真实源里 **7 个源**依赖它）。
 * 漏了它这 7 个源直接失败，所以它进契约。
 *
 * ## 名字就是契约
 *
 * JS 里写的是 `params.nativeTool.base64Encode(x)`。Rhino 通过反射按方法名分派，
 * 所以 **Kotlin 方法名必须逐字等于 JS 名**，一个都不许「顺手改个更 Kotlin 的名字」。
 * Swift 的 `deviceIdWithTemplate(_:withSeparator:)` 在 JS 侧就是 `deviceIdWithTemplate` 两参调用，
 * 对应本接口的 `deviceIdWithTemplate(template, separator)`。
 *
 * ## 实现放哪
 *
 * 实现类 `model.xbs.js.XbsNativeTool`（T5）。它**必须**被暴露成宿主对象，
 * 且暴露方式只有一种合法姿势：
 *
 * ```kotlin
 * RhinoClassShutter.withHostObjectClassAccess(XbsNativeTool::class.java) { … }
 * ```
 *
 * **禁止**把实现类加进 `RhinoClassShutter.bookSourceDirectClassImports` 白名单 ——
 * 那是一张「所有存量 Legado 书源都能直接 new 的类」表（见该文件 `:54-55` 的注释与 `:278-284`
 * 的策略分支），加进去等于给既有 JS 书源开新口子。宿主注入对象走
 * `withHostObjectClassAccess` 才对（`:275-277` 命中即放行），现成范例见
 * `model/jsSource/JsSourceSandbox.kt:50`。
 *
 * ## 两极难度
 *
 * 23 个是 JDK 直出（`MessageDigest` / `Cipher` / `java.util.zip` / `java.util.Base64`），
 * **只有 `unzipFileWithPassword` 是硬骨头**：Android 没有带密码的 zip API。
 * 已决定（Lead 批）：M1/M2 期间它返回 `null` 并在 [XbsRunReport] 记一条，
 * 报错文案必须说清是「密码保护压缩包暂不支持」，不能让用户以为源格式坏了；真实现排 P3-4。
 */
interface XbsNativeToolApi {

    // ── 第一组：日志与对象 ──────────────────────────────────────────────

    /** `log(val)`。 */
    fun log(message: String?)

    /** `logWithKey(val, key)`。key 进日志前缀，便于在调试面板里按源筛。 */
    fun logWithKey(message: String?, key: String?)

    /**
     * `stringByObject(obj)` —— 把任意值转成文本。
     *
     * 必须同时认：`ByteArray`（按 UTF-8/GB18030 探编码解码）、`NativeJavaArray`（Rhino 包装的字节数组）、
     * 数字、`Map`/`List`（转 JSON）。AES 系列返回的是字节数据，脚本一律再接
     * `stringByObject(...)` 才拿到文本，所以这个方法是 24 个里调用频率最高的一个。
     */
    fun stringByObject(obj: Any?): String

    // ── 第二组：设备与编码 ──────────────────────────────────────────────

    /**
     * `deviceId()` —— 32 位十六进制字符串。
     *
     * ⚠ **不读 ANDROID_ID**。iOS 原版就是「首次随机生成后缓存」（`XBSNativeTool.swift:175`），
     * 语义是「同一台设备上的同一份 App 稳定」，用 `XbsHostEnv` 的 KV 存一次即可，
     * 不需要任何设备标识权限 —— 这一点别在实现时「优化」掉。
     */
    fun deviceId(): String

    /** `deviceIdWithTemplate(template, separator)` —— 按模板字母表逐位替换。 */
    fun deviceIdWithTemplate(template: String?, separator: String?): String

    fun base64Encode(text: String?): String

    fun base64EncodeWithData(data: ByteArray?): String

    /** 解码为字节。脚本通常再接 [stringByObject]。 */
    fun base64Decode(text: String?): ByteArray?

    fun md5Encode(text: String?): String

    fun sha1Encode(text: String?): String

    // ── 第三组：AES 解密（4 个入口，同一套向量） ────────────────────────

    /**
     * `dataByAesDecryptWithData(data, key, iv)`。
     *
     * 原版的 transformation 字符串就是 Java 名 `"AES/CBC/PKCS5Padding"`
     * （`XBSNativeTool.swift:210`），key/iv 取 UTF-8 字节 —— 安卓侧 `Cipher.getInstance` 直出。
     */
    fun dataByAesDecryptWithData(data: ByteArray?, key: String?, iv: String?): ByteArray?

    fun dataByAesDecryptWithBase64String(base64: String?, key: String?, iv: String?): ByteArray?

    fun dataByAesDecryptWithBase64Data(data: ByteArray?, key: String?, iv: String?): ByteArray?

    /**
     * `Base64DecodeToString(base64, key, transformation, iv)` —— **白皮书外的第 24 个**。
     *
     * transformation 由脚本指定，非法名字返回 `null`（不要抛异常打断整条规则）。
     */
    fun Base64DecodeToString(
        base64: String?,
        key: String?,
        transformation: String?,
        iv: String?,
    ): String?

    // ── 第四组：Cookie、缓存、文件 ──────────────────────────────────────

    /** `cookieByKey(name)`：只读本源的 Cookie 分区（不能读到别的源的）。 */
    fun cookieByKey(name: String?): String?

    /** `cookiesByUrl(url)`：返回 `[{name, value}]` 形状的列表。 */
    fun cookiesByUrl(url: String?): Any?

    fun getCache(key: String?): Any?

    fun setCache(key: String?, value: Any?)

    /** `readFile(path)`：受 `XbsHostEnv.sandboxRoot()` 约束。 */
    fun readFile(path: String?): ByteArray?

    fun readTxtFile(path: String?): String?

    /**
     * `unzipFile(path)`：解到 `<path>_uzip` 并**删掉原压缩包**，返回解压目录。
     *
     * `_uzip` 这个命名是硬约定，后续 `readTxtFile` 会拼这个路径（`SPEC:1559`）。
     */
    fun unzipFile(path: String?): String?

    /** `unzipFileWithPassword(path, password)`：M1/M2 返回 `null` + 报告里记一条，见类注释。 */
    fun unzipFileWithPassword(path: String?, password: String?): String?

    fun allFilesAtPath(path: String?): List<String>

    /**
     * `XPathParserWithSource(html)` —— 返回宿主节点对象。
     *
     * 该对象在 JS 侧**只暴露 5 个方法**（见 [XbsNode]），没有属性。
     * 74 个真实源写的是 `queryWithXPath(...)[0].content()`。
     */
    fun XPathParserWithSource(html: String?): XbsNode?
}
