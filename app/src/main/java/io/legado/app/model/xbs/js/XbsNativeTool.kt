package io.legado.app.model.xbs.js

import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsNativeToolApi
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import org.htmlunit.corejs.javascript.Scriptable
import org.htmlunit.corejs.javascript.Undefined
import org.htmlunit.corejs.javascript.VarScope
import org.htmlunit.corejs.javascript.Wrapper
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.floor

/**
 * `params.nativeTool` 的**真实现**：24 个 API 全部落到纯 JVM 代码上。
 *
 * ## 依赖方向
 *
 * 一个 `android.*` import 都没有（`XbsHostEnv` KDoc 必须遵守的那条）：日志、KV、沙箱根、
 * 缓存目录全部经 [XbsHostEnv]；加密/压缩/编码全在 `java.*` 里；HTML 解析只认
 * [XbsSelectorExecutor]（T3 的实现由 T6 装配）。所以整个类能在纯 JVM 单测里跑。
 *
 * ## 与 iOS 原版逐条对齐的地方（都已取证，别"优化"）
 *
 * - `deviceId()` = 32 位小写 hex，**不读任何设备标识**，首次随机生成后按来源存 KV
 *   （`XBSNativeTool.swift:175` + `XBSScriptStore.deviceID`）。
 * - `deviceIdWithTemplate` 的字母表按**每段首字符**选，且**持久化键只含模板**，
 *   后续换 `separator` 仍返回第一次生成的值（`XBSNativeTool.swift:96-122`）。
 * - key / iv 的截断补零规则见 [XbsCipher]（短 key 能跑通全靠它）。
 * - `unzipFile` 解到 `<path>_uzip`、**删原包**、返回目录绝对路径（`SPEC:1559` 硬约定）。
 * - `setCache` 的 `null` / `undefined` **不写**（iOS 用 `NSNull` 判断）。
 *
 * ## 有意与 iOS 不同的三处（都写在汇报里）
 *
 * 1. `cookieByKey(name)` 的契约没有 url 入参，而宿主能力是按 url 查的，所以它用
 *    「最近一次 `cookiesByUrl(u)` 的 u」定位分区；没有 url 上下文时返回 `null` 并记日志
 *    （iOS 是「本源 Cookie 存储里按名字找第一条」，该存储没有 URL 维度）。
 * 2. `unzipFileWithPassword` 返回 `null` + 记一条日志（Lead 已批，P3-4，不自写 ZipCrypto）。
 * 3. `base64Decode` 返回**字节**而不是文本：契约这么定的（`XbsNativeToolApi.kt:77`），
 *    脚本会再喂给 `stringByObject` 拿文本。
 */
class XbsNativeTool(
    private val env: XbsHostEnv,
    private val sourceKey: String,
    private val selector: XbsSelectorExecutor? = null,
) : XbsNativeToolApi, XbsJsScopeAware {

    private var jsScope: VarScope? = null
    private var jsEval: ((String) -> Any?)? = null

    /** 最近一次 [cookiesByUrl] 的 url，给没有 url 入参的 [cookieByKey] 定位 Cookie 分区。 */
    private var lastCookieUrl: String? = null

    override fun attachJsScope(scope: VarScope, evalScript: (String) -> Any?) {
        jsScope = scope
        jsEval = evalScript
    }

    // ── 第一组：日志与对象 ──────────────────────────────────────────────

    override fun log(message: String?) {
        logWithKey(message, null)
    }

    override fun logWithKey(message: String?, key: String?) {
        val text = stringByObject(message).take(MAX_LOG_CHARS)
        env.log(TAG, if (key.isNullOrEmpty()) text else "[$key] $text")
    }

    override fun stringByObject(obj: Any?): String = when (val value = unwrapValue(obj)) {
        null -> ""
        is Undefined -> ""
        is String -> value
        is CharSequence -> value.toString()
        is ByteArray -> XbsTextCodec.decode(value)
        is Boolean -> value.toString()
        is Float, is Double -> numberText(value as Number)
        is Number -> value.toString()
        is Map<*, *>, is Collection<*>, is Array<*> -> XbsJsJson.toJson(value) ?: value.toString()
        is Scriptable -> XbsJsJson.toJson(XbsJsJson.fromScriptable(value)) ?: value.toString()
        else -> value.toString()
    }

    // ── 第二组：设备与编码 ──────────────────────────────────────────────

    override fun deviceId(): String = deviceIdByTemplate(DEFAULT_DEVICE_TEMPLATE, "").orEmpty()

    override fun deviceIdWithTemplate(template: String?, separator: String?): String {
        // iOS：模板不是字符串或超过 128 个 UTF-16 单元 → 回落 deviceId()
        if (template == null || template.length > MAX_DEVICE_TEMPLATE_LENGTH) return deviceId()
        // iOS 对空模板返回 nil；契约声明非空 String，这里给空串（见类注释"有意不同"）
        if (template.isEmpty()) return ""
        return deviceIdByTemplate(template, separator ?: "") ?: ""
    }

    override fun base64Encode(text: String?): String =
        XbsBase64.encode((text ?: "").toByteArray(Charsets.UTF_8))

    override fun base64EncodeWithData(data: ByteArray?): String =
        XbsBase64.encode(data ?: ByteArray(0))

    override fun base64Decode(text: String?): ByteArray? = XbsBase64.decode(text)

    override fun md5Encode(text: String?): String = digestHex("MD5", text)

    override fun sha1Encode(text: String?): String = digestHex("SHA-1", text)

    // ── 第三组：AES 解密 ────────────────────────────────────────────────

    override fun dataByAesDecryptWithData(data: ByteArray?, key: String?, iv: String?): ByteArray? =
        XbsCipher.decrypt(data, key, iv)

    override fun dataByAesDecryptWithBase64String(
        base64: String?,
        key: String?,
        iv: String?,
    ): ByteArray? = XbsCipher.decrypt(XbsBase64.decode(base64), key, iv)

    override fun dataByAesDecryptWithBase64Data(
        data: ByteArray?,
        key: String?,
        iv: String?,
    ): ByteArray? = XbsCipher.decrypt(XbsBase64.decode(data?.let(XbsTextCodec::decode)), key, iv)

    override fun Base64DecodeToString(
        base64: String?,
        key: String?,
        transformation: String?,
        iv: String?,
    ): String? {
        val plain = XbsCipher.decrypt(XbsBase64.decode(base64), key, iv, transformation) ?: return null
        return XbsTextCodec.decode(plain)
    }

    // ── 第四组：Cookie、缓存、文件 ──────────────────────────────────────

    /**
     * `cookieByKey(name)` —— iOS 语义是「本源的 Cookie 存储里按名字找第一条」（`XBSNativeTool.swift:242-245`），
     * **不带 URL**；而宿主能力是按 URL 查的（[XbsHostEnv.cookieValue]）。两者靠
     * [lastCookieUrl] 接上：脚本里 `cookieByKey` 总是跟在一次请求/`cookiesByUrl(u)` 之后。
     *
     * 没 url 可用时返回 `null`（JS 侧 `undefined`，源里普遍写 `if (!c) …`）并记一条日志 ——
     * 不能返回空串，否则「没有」和「有值为空」分不开。
     */
    override fun cookieByKey(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val url = lastCookieUrl
        if (url == null) {
            env.log(TAG, "cookieByKey($name) 前没有 url 上下文（先在脚本里调 cookiesByUrl(url)）⇒ 返回 undefined")
            return null
        }
        return runCatching { env.cookieValue(url, name) }.getOrNull()
    }

    /**
     * `cookiesByUrl(url)` —— 返回 `[{name, value}]`（`XBSNativeTool.swift:247-250`）。
     *
     * 只吐 `name` / `value` 两个键，不吐 domain/path/expires：源里只读这两个，多给会让
     * `JSON.stringify` 出来的对象和 iOS 不一致。空 → 空数组（不是 null）。
     *
     * 返回值必须是**真 JS 数组**：源里普遍写 `cookiesByUrl(u).length` / `Object.keys(...)`，
     * 这些在 Rhino 的 Java 包装对象上语义不对，所以走一次 `eval("([…])")`（JSON 字面量
     * 就是合法 JS）；没有 JS 作用域时（纯 JVM 单测）退回 Kotlin 列表。
     */
    override fun cookiesByUrl(url: String?): Any? {
        if (url.isNullOrBlank()) return emptyList<Any?>()
        lastCookieUrl = url
        val cookies = runCatching { env.cookieMap(url) }.getOrDefault(emptyMap())
        val pairs = cookies.map { (name, value) -> mapOf("name" to name, "value" to value) }
        return toJsValue(pairs)
    }

    /** JSON 文本化后的值用 `eval` 变成真 JS 值；没有作用域或求值失败时退回 Kotlin 值。 */
    private fun toJsValue(value: Any?): Any? = runCatching {
        val evaluate = jsEval ?: return value
        val json = XbsJsJson.toJson(value) ?: return value
        evaluate("($json)") ?: value
    }.getOrDefault(value)

    override fun getCache(key: String?): Any? {
        if (key == null) return null
        return XbsJsJson.fromJson(env.kvGet(sourceKey, CACHE_PREFIX + key))
    }

    override fun setCache(key: String?, value: Any?) {
        if (key == null) return
        // iOS：value 为 nil / NSNull 直接不写（不是写一个 null 进去）
        if (value == null || value is Undefined) return
        val json = XbsJsJson.toJson(XbsJsJson.fromScriptable(value)) ?: return
        env.kvSet(sourceKey, CACHE_PREFIX + key, json)
    }

    override fun readFile(path: String?): ByteArray? {
        val file = allowedFile(path) ?: return null
        if (!file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    override fun readTxtFile(path: String?): String? =
        readFile(path)?.let(XbsTextCodec::decode)

    override fun unzipFile(path: String?): String? {
        val archive = allowedFile(path) ?: return null
        if (!archive.isFile) return null
        val destination = File(archive.path + UZIP_SUFFIX)
        val destinationPath = runCatching { destination.canonicalPath }.getOrNull() ?: return null
        return try {
            if (destination.exists()) destination.deleteRecursively()
            destination.mkdirs()
            ZipFile(archive).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val target = File(destination, entry.name)
                    val targetPath = target.canonicalPath
                    // zip-slip：条目名可以是 ../../x，解析后必须仍落在解压目录内
                    if (targetPath != destinationPath &&
                        !targetPath.startsWith(destinationPath + File.separator)
                    ) {
                        continue
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
            archive.delete()
            destination.absolutePath
        } catch (e: Exception) {
            env.log(TAG, "unzipFile 失败：$path（${e.javaClass.simpleName}）")
            null
        }
    }

    override fun unzipFileWithPassword(path: String?, password: String?): String? {
        env.log(TAG, "unzipFileWithPassword 暂不支持（密码保护压缩包，排 P3-4），按约定返回 null：$path")
        return null
    }

    override fun allFilesAtPath(path: String?): List<String> {
        val directory = allowedFile(path) ?: return emptyList()
        if (!directory.isDirectory) return emptyList()
        return runCatching {
            directory.walkTopDown().filter { it.isFile }.map { it.absolutePath }.toList()
        }.getOrDefault(emptyList())
    }

    override fun XPathParserWithSource(html: String?): XbsNode? {
        if (html == null) return null
        val executor = selector ?: throw XbsJsBridgeException(
            "nativeTool.XPathParserWithSource 需要选择器后端：装配时要注入 XbsSelectorExecutor"
        )
        val scope = jsScope
        val eval = jsEval
        if (scope == null || eval == null) throw XbsJsBridgeException(
            "nativeTool.XPathParserWithSource 缺少 JS 作用域：node 视图只能由 XbsRhinoJsRuntime 注入"
        )
        return XbsJsNodeObject(executor.parseHtml(html), scope, eval)
    }

    // ── 内部实现 ────────────────────────────────────────────────────────

    /**
     * `deviceId()` / `deviceIdWithTemplate()` 的共同实现。
     *
     * 持久化键**只含模板**（不含 separator），与 iOS `XBSScriptStore` 一致：
     * 同一模板换分隔符后仍取到首次生成的值。
     */
    private fun deviceIdByTemplate(template: String, separator: String): String? {
        val storageKey = DEVICE_ID_PREFIX + template
        (XbsJsJson.fromJson(env.kvGet(sourceKey, storageKey)) as? String)
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        val segments = if (separator.isEmpty()) listOf(template) else template.split(separator)
        val generated = segments.joinToString(separator) { segment ->
            val alphabet = alphabetFor(segment)
            buildString(segment.length) {
                repeat(segment.length) { append(alphabet[random.nextInt(alphabet.length)]) }
            }
        }
        env.kvSet(sourceKey, storageKey, XbsJsJson.toJson(generated))
        return generated
    }

    /** 字母表按**每段首字符**选（`XBSNativeTool.swift:97-105` 原样搬运）。 */
    private fun alphabetFor(segment: String): String = when (segment.firstOrNull()?.code) {
        '0'.code -> DIGITS
        'a'.code -> LOWER
        'A'.code -> UPPER
        'B'.code -> HEX_UPPER
        else -> HEX_LOWER
    }

    private fun digestHex(algorithm: String, text: String?): String {
        val bytes = (text ?: "").toByteArray(Charsets.UTF_8)
        return try {
            MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") {
                ((it.toInt() and 0xFF) + 0x100).toString(16).substring(1)
            }
        } catch (e: Exception) {
            ""
        }
    }

    /** 整数值的浮点（`1.0`）输出 `"1"`，与 iOS 的 `NSNumber` 文本化一致。 */
    private fun numberText(value: Number): String {
        val double = value.toDouble()
        return if (!double.isInfinite() && double == floor(double) && abs(double) < MAX_EXACT_DOUBLE) {
            double.toLong().toString()
        } else {
            value.toString()
        }
    }

    /**
     * 剥掉 Rhino 的 Java 包装，拿到真值（`NativeJavaArray` → `ByteArray` 等）。
     *
     * AES 系列返回字节，源里紧接着 `stringByObject(...)`；这一步不 unwrap 就永远只拿到
     * `NativeJavaObject@{…}` 这种文本（`analysis/14` §3.3）。
     */
    private fun unwrapValue(value: Any?): Any? {
        var current = value
        var guard = 0
        while (guard < MAX_UNWRAP_DEPTH) {
            // 用 as? 收进局部 val：`current` 是可变变量，在 lambda 里拿不到智能转型
            val wrapper = current as? Wrapper ?: break
            val unwrapped = runCatching { wrapper.unwrap() }.getOrNull() ?: break
            if (unwrapped === current) break
            current = unwrapped
            guard++
        }
        return current
    }

    /**
     * 路径沙箱：只放行 [XbsHostEnv.sandboxRoot] 之内的路径。
     *
     * 比较必须**带分隔符**：只比 `startsWith(root)` 会被 `…/xbs-evil` 这种兄弟目录穿透
     * （`analysis/14` §3.2）。iOS 用的 `resolvingSymlinksInPath` 等价于 [File.getCanonicalFile]。
     */
    private fun allowedFile(path: String?): File? {
        if (path.isNullOrBlank()) return null
        val root = runCatching { env.sandboxRoot().canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val rootPath = root.path
        val inside = target.path == rootPath || target.path.startsWith(rootPath + File.separator)
        return if (inside) target else null
    }

    private companion object {
        const val TAG = "AppTag.XbsNativeTool"

        /** iOS `String(repeating: "b", count: 32)`：小写 hex 字母表（`'b'` 落到 default 分支）。 */
        const val DEFAULT_DEVICE_TEMPLATE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val MAX_DEVICE_TEMPLATE_LENGTH = 128

        const val DEVICE_ID_PREFIX = "deviceId.v2."
        const val CACHE_PREFIX = "cache."
        const val UZIP_SUFFIX = "_uzip"

        /** 日志会被宿主写进日志文件，超长会拖慢写入；源里的 `log` 偶尔会打印整页 HTML。 */
        const val MAX_LOG_CHARS = 1000
        const val MAX_UNWRAP_DEPTH = 4
        const val MAX_EXACT_DOUBLE = 1e15

        const val DIGITS = "0123456789"
        const val LOWER = "abcdefghijklmnopqrstuvwxyz"
        const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        const val HEX_UPPER = "0123456789ABCDEF"
        const val HEX_LOWER = "0123456789abcdef"

        val random = SecureRandom()
    }
}
