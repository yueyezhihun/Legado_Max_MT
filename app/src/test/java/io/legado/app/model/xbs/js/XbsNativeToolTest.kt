package io.legado.app.model.xbs.js

import io.legado.app.model.xbs.contract.XbsHostEnv
import org.junit.Assert
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 24 个 `nativeTool` API 的**纯 JVM** 单测（真实现 [XbsNativeTool]）。
 *
 * 全部不碰引擎、不碰 `android.*`：宿主能力由 [FakeToolEnv] 注入，文件落在临时目录。
 * 引擎侧的接线（宿主对象只读、`params.nativeTool` 可调）在
 * `XbsJsNodeAndNativeToolTest` 里用真 Rhino 测，两份互补。
 */
class XbsNativeToolTest {

    // ── 1/2 日志 ────────────────────────────────────────────────────────

    @Test
    fun logAndLogWithKeyGoToHost() {
        val env = FakeToolEnv(newRoot())
        val tool = XbsNativeTool(env, "src")
        tool.log("普通日志")
        tool.logWithKey("带键", "k1")
        Assert.assertEquals(2, env.logs.size)
        Assert.assertTrue("值在前、键在后（iOS 参数序）：${env.logs[1]}", env.logs[1].endsWith("[k1] 带键"))
        Assert.assertTrue("log 应带统一 tag：${env.logs[0]}", env.logs[0].startsWith("AppTag.XbsNativeTool|"))
    }

    // ── 3 stringByObject ────────────────────────────────────────────────

    @Test
    fun stringByObjectHandlesAllShapes() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        Assert.assertEquals("", tool.stringByObject(null))
        Assert.assertEquals("文本", tool.stringByObject("文本"))
        Assert.assertEquals("文本", tool.stringByObject("文本".toByteArray(Charsets.UTF_8)))
        // GBK/GB18030 的字节必须靠回落解码。这里刻意用 0xB0 0xA1（GBK 的「啊」）：
        // 大多数 GBK 双字节**恰好是合法 UTF-8**（如 D6D0 = 「中」的 GBK），会静默解成乱码、
        // 永远走不到回落分支；0xB0 是 UTF-8 的续字节，做首字节必然解码失败，才能真的测到回落。
        Assert.assertEquals("啊", tool.stringByObject(byteArrayOf(0xB0.toByte(), 0xA1.toByte())))
        Assert.assertEquals("1", tool.stringByObject(1.0))
        Assert.assertEquals("1.5", tool.stringByObject(1.5))
        Assert.assertEquals("""{"a":1}""", tool.stringByObject(mapOf("a" to 1)))
        Assert.assertEquals("""["a","b"]""", tool.stringByObject(listOf("a", "b")))
    }

    // ── 4/5 deviceId ────────────────────────────────────────────────────

    @Test
    fun deviceIdIsStableLowerHex() {
        val env = FakeToolEnv(newRoot())
        val tool = XbsNativeTool(env, "src")
        val first = tool.deviceId()
        Assert.assertEquals(32, first.length)
        Assert.assertTrue("必须是小写 hex：$first", first.matches(Regex("[0-9a-f]{32}")))
        // 同一实例 / 同一来源再取一次必须一样（持久化在 KV 里）
        Assert.assertEquals(first, tool.deviceId())
        Assert.assertEquals(first, XbsNativeTool(env, "src").deviceId())
        // 不同来源各自一份，互不影响
        Assert.assertNotEquals(first, XbsNativeTool(env, "another").deviceId())
    }

    @Test
    fun deviceIdWithTemplatePicksAlphabetByFirstCharacter() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        Assert.assertTrue(tool.deviceIdWithTemplate("00000000", "").matches(Regex("[0-9]{8}")))
        Assert.assertTrue(tool.deviceIdWithTemplate("aaaaaaaa", "").matches(Regex("[a-z]{8}")))
        Assert.assertTrue(tool.deviceIdWithTemplate("AAAAAAAA", "").matches(Regex("[A-Z]{8}")))
        Assert.assertTrue(tool.deviceIdWithTemplate("BBBBBBBB", "").matches(Regex("[0-9A-F]{8}")))
        // 分隔符按段切开，逐段按首字符选字母表
        val segmented = tool.deviceIdWithTemplate("0000-0000", "-")
        Assert.assertTrue("段分隔符要保留：$segmented", segmented.matches(Regex("[0-9]{4}-[0-9]{4}")))
        // 模板 > 128 → 回落 32 位 deviceId
        Assert.assertEquals(32, tool.deviceIdWithTemplate("a".repeat(129), "").length)
        // 空模板：iOS 返回 nil，契约非空 ⇒ 空串
        Assert.assertEquals("", tool.deviceIdWithTemplate("", ""))
        // 同模板永远同值（持久化键只含模板，不含 separator）
        Assert.assertEquals(
            tool.deviceIdWithTemplate("0000-0000", "-"),
            tool.deviceIdWithTemplate("0000-0000", "-"),
        )
    }

    // ── 6/7/8 Base64 ────────────────────────────────────────────────────

    @Test
    fun base64RoundTrip() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        val encoded = tool.base64Encode("中文abc")
        Assert.assertEquals("5Lit5paHYWJj", encoded)
        Assert.assertEquals("中文abc", XbsTextCodec.decode(tool.base64Decode(encoded)!!))
        Assert.assertEquals(encoded, tool.base64EncodeWithData("中文abc".toByteArray(Charsets.UTF_8)))
        // 空值约定：编码 null → ""；解码 null → null
        Assert.assertEquals("", tool.base64Encode(null))
        Assert.assertNull(tool.base64Decode(null))
        // 结构性错误（%4==1）返回 null，不给半截字节
        Assert.assertNull(tool.base64Decode("5"))
    }

    @Test
    fun base64DecodeIgnoresUnknownCharacters() {
        // iOS 用 .ignoreUnknownCharacters：换行/空格要跳过，不能报错
        Assert.assertEquals("中文abc", XbsTextCodec.decode(XbsBase64.decode("5Lit\n5paH YWJj")!!))
        // URL-safe 字母表也认（真源里两种都出现过）：3 个字符 = 2 字节
        Assert.assertEquals(2, XbsBase64.decode("-_8")!!.size)
    }

    // ── 9/10 摘要 ───────────────────────────────────────────────────────

    @Test
    fun digestMatchesKnownVectors() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        Assert.assertEquals("900150983cd24fb0d6963f7d28e17f72", tool.md5Encode("abc"))
        Assert.assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", tool.sha1Encode("abc"))
        // 大写字距：必须小写 hex（iOS 的 %02x）
        Assert.assertEquals(tool.md5Encode("abc"), tool.md5Encode("abc")?.lowercase())
        Assert.assertEquals("d41d8cd98f00b204e9800998ecf8427e", tool.md5Encode(null))
    }

    // ── 11/12/13/14 AES 四入口 ──────────────────────────────────────────

    @Test
    fun aesDecryptsAllFourEntries() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        val key = "0123456789abcdef"
        val iv = "abcdef0123456789"
        val cipherBytes = aesEncrypt("hello 香色", key, iv)

        Assert.assertEquals(
            "hello 香色",
            XbsTextCodec.decode(tool.dataByAesDecryptWithData(cipherBytes, key, iv)!!),
        )
        Assert.assertEquals(
            "hello 香色",
            XbsTextCodec.decode(
                tool.dataByAesDecryptWithBase64String(XbsBase64.encode(cipherBytes), key, iv)!!,
            ),
        )
        Assert.assertEquals(
            "hello 香色",
            XbsTextCodec.decode(
                tool.dataByAesDecryptWithBase64Data(
                    XbsBase64.encode(cipherBytes).toByteArray(Charsets.UTF_8), key, iv,
                )!!,
            ),
        )
        // 第 24 个：Base64 → 解密 → 文本
        Assert.assertEquals(
            "hello 香色",
            tool.Base64DecodeToString(
                XbsBase64.encode(cipherBytes), key, "AES/CBC/PKCS5Padding", iv,
            ),
        )
    }

    @Test
    fun aesEdgeCasesReturnNullInsteadOfThrowing() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        val cipherBytes = aesEncrypt("x", "0123456789abcdef", "abcdef0123456789")
        // 没有 key / 数据不是密文 / 非法 transformation：一律 null（不打断整条规则）
        Assert.assertNull(tool.dataByAesDecryptWithData(cipherBytes, null, null))
        Assert.assertNull(tool.dataByAesDecryptWithData(null, "k", "iv"))
        Assert.assertNull(
            tool.Base64DecodeToString(XbsBase64.encode(cipherBytes), "k", "AES/XYZ/Nope", "iv"),
        )
        // 空 iv 等价于全 0 IV（iOS normalizedSymmetricIV），不能因此抛异常
        val zeroIv = aesEncrypt("y", "0123456789abcdef", "")
        Assert.assertEquals(
            "y",
            XbsTextCodec.decode(tool.dataByAesDecryptWithData(zeroIv, "0123456789abcdef", "")!!),
        )
    }

    // ── 17/18 缓存 ──────────────────────────────────────────────────────

    @Test
    fun cacheRoundTripKeepsShape() {
        val env = FakeToolEnv(newRoot())
        val tool = XbsNativeTool(env, "src")
        tool.setCache("k", mapOf("a" to 1, "b" to listOf("x")))
        Assert.assertEquals(mapOf("a" to 1, "b" to listOf("x")), tool.getCache("k"))
        // 字符串也要能原样回来（不是被当 JSON 解析成别的）
        tool.setCache("s", "abc")
        Assert.assertEquals("abc", tool.getCache("s"))
        // iOS：null / undefined 不写
        tool.setCache("d", null)
        Assert.assertNull(tool.getCache("d"))
        // 按来源隔离：另一个来源读不到
        Assert.assertNull(XbsNativeTool(env, "another").getCache("k"))
    }

    // ── 19/20 文件 ──────────────────────────────────────────────────────

    @Test
    fun fileAccessStaysInsideSandbox() {
        val root = newRoot()
        val tool = XbsNativeTool(FakeToolEnv(root), "src")
        val inside = File(root, "a.txt").apply { writeText("inside") }
        Assert.assertEquals("inside", XbsTextCodec.decode(tool.readFile(inside.path)!!))
        Assert.assertEquals("inside", tool.readTxtFile(inside.path))

        // 沙箱外的真实文件必须读不到（存在也不放行）
        val outsider = File(root.parentFile, root.name + "-evil").apply { mkdirs() }
        val outside = File(outsider, "secret.txt").apply { writeText("secret") }
        try {
            Assert.assertNull(tool.readFile(outside.path))
            Assert.assertNull(tool.readTxtFile(outside.path))
            // 兄弟目录前缀穿透的经典写法
            Assert.assertNull(tool.readFile(outside.path.replace(outsider.name, root.name)))
        } finally {
            outsider.deleteRecursively()
        }
    }

    @Test
    fun readTxtFileDecodesGb18030() {
        val root = newRoot()
        val tool = XbsNativeTool(FakeToolEnv(root), "src")
        // 0xB0 0xA1 = GBK 的「啊」，且不是合法 UTF-8 ⇒ 只有回落分支能解对
        val file = File(root, "gbk.txt").apply { writeBytes(byteArrayOf(0xB0.toByte(), 0xA1.toByte())) }
        Assert.assertEquals("啊", tool.readTxtFile(file.path))
    }

    // ── 21 解压 ────────────────────────────────────────────────────────

    @Test
    fun unzipExtractsToUzipAndDeletesArchive() {
        val root = newRoot()
        val tool = XbsNativeTool(FakeToolEnv(root), "src")
        val archive = File(root, "pack.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("dir/a.txt"))
            zip.write("hi".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            // zip-slip：这个条目解析后落在解压目录之外，必须被跳过
            zip.putNextEntry(ZipEntry("../escape.txt"))
            zip.write("bad".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }

        val extracted = tool.unzipFile(archive.path)
        Assert.assertNotNull(extracted)
        val directory = requireNotNull(extracted) { "解压失败：$extracted" }
        Assert.assertTrue("解压目录必须是 <path>_uzip：$directory", directory.endsWith("pack.zip_uzip"))
        Assert.assertEquals("hi", File(directory, "dir/a.txt").readText())
        Assert.assertFalse("原压缩包要删掉（SPEC:1559）", archive.exists())
        Assert.assertFalse("zip-slip 条目不许落盘", File(root, "escape.txt").exists())
    }

    @Test
    fun unzipFileWithPasswordReturnsNullAndLogs() {
        val env = FakeToolEnv(newRoot())
        val tool = XbsNativeTool(env, "src")
        Assert.assertNull(tool.unzipFileWithPassword("/tmp/pw.zip", "1234"))
        Assert.assertEquals(1, env.logs.size)
        Assert.assertTrue("要记一条可读原因：${env.logs[0]}", env.logs[0].contains("暂不支持"))
    }

    // ── 23 allFilesAtPath ──────────────────────────────────────────────

    @Test
    fun allFilesAtPathListsOnlyFiles() {
        val root = newRoot()
        val tool = XbsNativeTool(FakeToolEnv(root), "src")
        File(root, "x").mkdirs()
        File(root, "a.txt").writeText("a")
        File(root, "x/b.txt").writeText("b")
        val files = tool.allFilesAtPath(root.path)
        Assert.assertEquals(2, files.size)
        Assert.assertTrue("只列文件、不列目录", files.all { File(it).isFile })
        // 不存在 / 沙箱外 → 空列表（契约非空）
        Assert.assertTrue(tool.allFilesAtPath(File(root.parentFile, "nope").path).isEmpty())
    }

    // ── 15/16 Cookie（宿主契约 `cookieValue` / `cookieMap`）──────────────

    /** `cookiesByUrl` 只吐 `{name,value}`，值原样（无前缀、不编码、不 trim）。 */
    @Test
    fun cookiesByUrlReturnsNameValuePairs() {
        val env = FakeToolEnv(newRoot())
        env.jar["https://a.com/x"] = linkedMapOf("token" to "t1", "sid" to " 有 空格 ")
        val tool = XbsNativeTool(env, "src")

        @Suppress("UNCHECKED_CAST")
        val cookies = tool.cookiesByUrl("https://a.com/x") as List<Map<String, String>>
        Assert.assertEquals(
            listOf(
                mapOf("name" to "token", "value" to "t1"),
                mapOf("name" to "sid", "value" to " 有 空格 "),
            ),
            cookies,
        )
        // cookieByKey 借最近一次 url 定位分区；值同样原样
        Assert.assertEquals("t1", tool.cookieByKey("token"))
        Assert.assertEquals(" 有 空格 ", tool.cookieByKey("sid"))
        Assert.assertNull("没有这个键必须是 null（JS 侧 undefined）", tool.cookieByKey("nope"))
    }

    /** 没命中 / 没 url 上下文：`null` + 空数组，不许退化成空串。 */
    @Test
    fun missingCookieStaysNullOrEmptyArray() {
        val env = FakeToolEnv(newRoot())
        val tool = XbsNativeTool(env, "src")
        // ① 还没调过 cookiesByUrl：拿不到 url，返回 null 并记一条日志
        Assert.assertNull(tool.cookieByKey("token"))
        Assert.assertEquals(1, env.logs.size)
        // ② 有 url 但宿主没有 Cookie：空数组，且不记日志
        Assert.assertTrue("空 Cookie 必须是空数组", (tool.cookiesByUrl("https://a.com") as List<*>).isEmpty())
        Assert.assertEquals(1, env.logs.size)
        // ③ 空/缺 url 也走空数组（契约非 null）
        Assert.assertTrue((tool.cookiesByUrl("") as List<*>).isEmpty())
        Assert.assertTrue((tool.cookiesByUrl(null) as List<*>).isEmpty())
        // ④ 空键名 → null
        Assert.assertNull(tool.cookieByKey(""))
        Assert.assertNull(tool.cookieByKey(null))
    }

    // ── 24 XPathParserWithSource 的装配约束 ────────────────────────────

    @Test
    fun xpathParserRequiresSelectorAndScope() {
        val tool = XbsNativeTool(FakeToolEnv(newRoot()), "src")
        Assert.assertNull(tool.XPathParserWithSource(null))
        val noSelector = try {
            tool.XPathParserWithSource("<html/>"); null
        } catch (e: XbsJsBridgeException) {
            e
        }
        Assert.assertNotNull("缺选择器后端要给可读硬错误", noSelector)
    }

    // ── 辅助 ───────────────────────────────────────────────────────────

    private fun newRoot(): File =
        File(System.getProperty("java.io.tmpdir"), "xbs-tool-" + System.nanoTime())
            .apply { mkdirs() }

    private fun aesEncrypt(plain: String, key: String, iv: String): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keyBytes = key.toByteArray(Charsets.UTF_8).let { if (it.size >= 16) it.copyOf(16) else it + ByteArray(16 - it.size) }
        val ivBytes = iv.toByteArray(Charsets.UTF_8).let { if (it.size >= 16) it.copyOf(16) else it + ByteArray(16 - it.size) }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        return cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    /** 内存版宿主：日志进列表，KV 按来源分区，Cookie 按 url 分区，沙箱根就是临时目录。 */
    private class FakeToolEnv(private val root: File) : XbsHostEnv {

        val logs = ArrayList<String>()
        private val store = HashMap<String, String>()

        /** url → (name → value)；生产实现走 `CookieStore`，这里只模拟「按 url 查得到/查不到」。 */
        val jar = HashMap<String, Map<String, String>>()

        override fun cacheDir(): File = root

        override fun sandboxRoot(): File = root

        override fun log(tag: String, message: String) {
            logs.add("$tag|$message")
        }

        override fun kvGet(sourceKey: String, key: String): String? = store["$sourceKey::$key"]

        override fun kvSet(sourceKey: String, key: String, value: String?) {
            if (value == null) store.remove("$sourceKey::$key") else store["$sourceKey::$key"] = value
        }

        override fun cookieValue(url: String, name: String): String? = jar[url]?.get(name)

        override fun cookieMap(url: String): Map<String, String> = jar[url] ?: emptyMap()
    }
}
