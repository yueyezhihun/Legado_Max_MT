package io.legado.app.model.xbs.js

import io.legado.app.model.xbs.contract.XbsNativeToolApi
import io.legado.app.model.xbs.contract.XbsNode

/**
 * `params.nativeTool` 的**空实现**：M1/M2 期间用它顶住 `params.nativeTool.xxx` 的调用。
 *
 * ## 现状（M3 之后）
 *
 * 真实现是 [XbsNativeTool]（24 个 API 全部落地），装配时优先用它。
 * 本类保留给两种场合：
 * 1. 只跑 JS 逻辑、没有 `XbsHostEnv` 的场合（例如纯引擎冒烟测试）；
 * 2. 需要一个**明确说「暂未支持」**的替身，让失败原因一眼可见。
 *
 * ## 为什么要留一个"全抛"的类，而不是干脆不注入
 *
 * `params.nativeTool` 一旦缺席，脚本里写 `params.nativeTool.log(...)` 会得到
 * `TypeError: Cannot read property "log" from undefined` —— 这条错误看起来像"参数没传对"，
 * 而真相是"这个能力还没实现"。注入一个明确报错的宿主对象，`.get()` 也能安全短路
 * （`params.nativeTool?.log` 在我们这边不会崩，因为对象存在）。
 *
 * ## 一条安全约定
 *
 * 本类（以及任何 nativeTool 实现）只允许通过
 * `RhinoClassShutter.withHostObjectClassAccess(实现类::class.java) { … }` 暴露给脚本
 * （见 [XbsRhinoScope]）。**任何情况下都不要**把实现类加进
 * `RhinoClassShutter.bookSourceDirectClassImports` —— 那是所有存量 JS 书源的公共白名单。
 */
class XbsNativeToolStub(
    private val reason: String = "暂未支持（未注入 XbsHostEnv，用 XbsNativeToolStub 顶替）",
) : XbsNativeToolApi {

    private fun unsupported(name: String): Nothing =
        throw XbsUnsupportedException("nativeTool.$name $reason")

    // ── 第一组：日志与对象 ──────────────────────────────────────────────

    override fun log(message: String?) = unsupported("log")

    override fun logWithKey(message: String?, key: String?) = unsupported("logWithKey")

    override fun stringByObject(obj: Any?): String = unsupported("stringByObject")

    // ── 第二组：设备与编码 ──────────────────────────────────────────────

    override fun deviceId(): String = unsupported("deviceId")

    override fun deviceIdWithTemplate(template: String?, separator: String?): String =
        unsupported("deviceIdWithTemplate")

    override fun base64Encode(text: String?): String = unsupported("base64Encode")

    override fun base64EncodeWithData(data: ByteArray?): String = unsupported("base64EncodeWithData")

    override fun base64Decode(text: String?): ByteArray? = unsupported("base64Decode")

    override fun md5Encode(text: String?): String = unsupported("md5Encode")

    override fun sha1Encode(text: String?): String = unsupported("sha1Encode")

    // ── 第三组：AES 解密 ────────────────────────────────────────────────

    override fun dataByAesDecryptWithData(data: ByteArray?, key: String?, iv: String?): ByteArray? =
        unsupported("dataByAesDecryptWithData")

    override fun dataByAesDecryptWithBase64String(
        base64: String?,
        key: String?,
        iv: String?,
    ): ByteArray? = unsupported("dataByAesDecryptWithBase64String")

    override fun dataByAesDecryptWithBase64Data(
        data: ByteArray?,
        key: String?,
        iv: String?,
    ): ByteArray? = unsupported("dataByAesDecryptWithBase64Data")

    override fun Base64DecodeToString(
        base64: String?,
        key: String?,
        transformation: String?,
        iv: String?,
    ): String? = unsupported("Base64DecodeToString")

    // ── 第四组：Cookie、缓存、文件 ──────────────────────────────────────

    override fun cookieByKey(name: String?): String? = unsupported("cookieByKey")

    override fun cookiesByUrl(url: String?): Any? = unsupported("cookiesByUrl")

    override fun getCache(key: String?): Any? = unsupported("getCache")

    override fun setCache(key: String?, value: Any?) = unsupported("setCache")

    override fun readFile(path: String?): ByteArray? = unsupported("readFile")

    override fun readTxtFile(path: String?): String? = unsupported("readTxtFile")

    override fun unzipFile(path: String?): String? = unsupported("unzipFile")

    override fun unzipFileWithPassword(path: String?, password: String?): String? =
        unsupported("unzipFileWithPassword")

    override fun allFilesAtPath(path: String?): List<String> = unsupported("allFilesAtPath")

    override fun XPathParserWithSource(html: String?): XbsNode? = unsupported("XPathParserWithSource")
}
