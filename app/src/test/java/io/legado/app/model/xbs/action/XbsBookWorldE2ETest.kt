package io.legado.app.model.xbs.action

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsRequestChannel
import io.legado.app.model.xbs.contract.XbsRunReport
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.model.xbs.js.XbsJsRequestInfoEvaluator
import io.legado.app.model.xbs.js.XbsRhinoJsRuntime
import io.legado.app.model.xbs.net.XbsHttpClientProvider
import io.legado.app.model.xbs.net.XbsResponseProcessor
import io.legado.app.model.xbs.net.XbsTransportImpl
import io.legado.app.model.xbs.parse.XbsSelectorExecutorImpl
import io.legado.app.model.xbs.rule.XbsRuleEvaluator
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * M3 发现页（`bookWorld`）的端到端验收：真 MockWebServer + 真 Rhino，从「分类 → 书列表」。
 *
 * ## 这组用例防什么回归
 *
 * M2 已经证明「四段主链路」通，但发现页走的是**另一条输入通路**：它没有关键字，
 * 靠 `params.filter` / `params.filters` / `params.pageIndex` 三个注入值让脚本自己拼 URL。
 * 这三个参数任何一个是 `undefined`，脚本都不会报错——它只会安静地落到默认分类或默认页码上，
 * 表现是「发现页永远只有第一页、永远是第一个分类」。**静默错位**才是这条通路的固有风险，
 * 而它只能靠「MockWebServer 到底收到了哪个 path」来钉住：`items` 非空并不代表参数进去了。
 * 所以本类的断言重心是**收到的请求路径**，不是「结果非空」。
 *
 * ## 语料与夹具
 *
 * - 源：`analysis/corpus/95txt_source.json` 的 `bookWorld["玄幻"]`，逐字节内嵌（`analysis/` 不在 CI checkout，
 *   沿用 `XbsKernelE2ETest` / `XbsRealRuleFixtureTest` 的内嵌惯例）。只内嵌 1 个分类：
 *   另外 18 段结构逐字相同，仅脚本里的默认 `cat` 不同，对本用例的断言没有增量。
 * - 页面：`app/src/test/resources/xbs/95txt/bookWorld.html` 是**合成夹具**——
 *   真站 `/fenlei/1/1/` 现在返 307 到 WAF 验证码页，抓不到真响应。夹具只保留规则命中的那 5 条
 *   XPath 所依赖的结构，见文件头注释与同目录 `manifest.json` 的 `synthetic: true` 条目。
 *
 * ## 一处刻意的偏离（必须知道）
 *
 * 语料里 `searchBook.requestInfo` 用 `config.host + '/fenlei/5/1/'`，改写 `host` 就能指向测试服务器；
 * 但 `bookWorld.requestInfo` 把域名**写死在脚本字面量里**（`return 'https://www.95txt.com/fenlei/' + ...`），
 * 只改 `host` 字段请求照样会打到真站。所以这里除了改 `host`（照任务口径），
 * 还把这**一处字面量**替换成 baseUrl，否则断言 1~3 无法离线验证。
 * 这属于源侧写法不一致（写死 host 让 `config.host` 失效），建议源作者改成 `config.host`，内核不必为此特判。
 */
class XbsBookWorldE2ETest {

    private lateinit var server: MockWebServer
    private lateinit var hostEnv: RecordingHostEnv
    private lateinit var kernel: XbsKernelService
    private lateinit var config: XbsSourceConfig

    /** MockWebServer 收到的请求路径，按到达顺序。断言「参数有没有进脚本」全靠它。 */
    private val requestedPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        requestedPaths.clear()
        server = MockWebServer()
        server.dispatcher = SiteDispatcher()
        server.start()

        hostEnv = RecordingHostEnv()
        val selectors = XbsSelectorExecutorImpl.Default
        val jsRuntime = XbsRhinoJsRuntime(sourceKey = SOURCE_ALIAS)
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        kernel = XbsKernelService(
            selectors = selectors,
            transport = XbsTransportImpl(
                hostEnv = hostEnv,
                clients = object : XbsHttpClientProvider {
                    override fun clientFor(channel: XbsRequestChannel, withCookies: Boolean) = client
                },
            ),
            responses = XbsResponseProcessor(selectors, hostEnv),
            requestInfo = XbsJsRequestInfoEvaluator(jsRuntime),
            rules = XbsRuleEvaluator(selectors, jsRuntime),
        )
        config = sourceConfig()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
    }

    // ── 断言 1~3：参数注入 → 脚本拼出的 path ────────────────────────────

    /**
     * 断言 1（M3 的核心证据）：`filterValue = "1"` 必须进 `params.filter`。
     *
     * 为什么这条最要紧：脚本 `var cat = '1'` 有默认值，参数没注入时 URL 仍然是 `/fenlei/1/1/`——
     * 也就是说**结果看起来是对的**，只有「换一个分类值再看」才分得清真假。
     * 所以第二条（`filters.category` 回退，期望 `/fenlei/5/1/`）与它是成对出现的：
     * 两条一起绿，才能排除「参数其实没进脚本、只是撞上了默认值」。
     */
    @Test
    fun `filterValue 进 params filter 拼出 fenlei 1 1`() = runBlocking {
        runStep(WORLD_STEP) {
            kernel.bookWorld(config, CATEGORY, filterValue = "1", page = 1)
        }
        assertEquals(
            "$WORLD_STEP: 脚本没拿到 params.filter（或 URL 模板被改），收到的 path 不对\n${describe()}",
            "/fenlei/1/1/",
            requestedPath(),
        )
    }

    /** 断言 2：`filterValue` 缺席时走 `params.filters.category` 回退分支（源里 `else if` 那一条）。 */
    @Test
    fun `filters 里的 category 走回退分支拼出 fenlei 5 1`() = runBlocking {
        runStep(WORLD_STEP) {
            kernel.bookWorld(
                config,
                CATEGORY,
                filterValue = null,
                filters = mapOf("category" to "5"),
                page = 1,
            )
        }
        assertEquals(
            "$WORLD_STEP: params.filters.category 没进脚本（或 filter 传了空串顶掉分支），收到的 path 不对\n${describe()}",
            "/fenlei/5/1/",
            requestedPath(),
        )
    }

    /** 断言 3：`page` 必须进 `params.pageIndex`（源里读的是 `pageIndex`，不是 `page`）。 */
    @Test
    fun `page 2 进 params pageIndex 拼出 fenlei 1 2`() = runBlocking {
        runStep(WORLD_STEP) {
            kernel.bookWorld(config, CATEGORY, filterValue = "1", page = 2)
        }
        assertEquals(
            "$WORLD_STEP: params.pageIndex 没进脚本，收到的 path 不对\n${describe()}",
            "/fenlei/1/2/",
            requestedPath(),
        )
    }

    // ── 断言 4：列表项字段 ──────────────────────────────────────────────

    /**
     * 断言 4：列表三项齐全，`bookName` 非空，`detailUrl` 是「能以 baseUrl 补全的相对地址」。
     *
     * 关于「绝对地址」：内核这一层**不做 URL 补全**（补全属于 T6 模型映射层，见
     * `XbsKernelService.parseFields` 只做字符串求值）。所以这里钉两件事：
     * 1. 规则取出来的是站内相对路径（以 `/xs/` 开头，与真站抓包一致）；
     * 2. 拿 baseUrl 解析后是**本测试服务器**上的绝对地址 —— 这才是上层补全后能用的形态。
     * 直接在夹具里写死绝对地址是不可行的：MockWebServer 的端口是启动时随机的。
     */
    @Test
    fun `列表三项书名非空且 detailUrl 能补全成 mock 上的绝对地址`() = runBlocking {
        val result = runStep(WORLD_STEP) {
            kernel.bookWorld(config, CATEGORY, filterValue = "1", page = 1)
        }
        assertEquals(
            "$WORLD_STEP: 夹具 3 个 div.item 应产出 3 条（多了说明 list 规则跨项串了，少了说明被过滤）\n${describe(result.report)}",
            3,
            result.items.size,
        )
        val baseUrl = baseUrl()
        result.items.forEachIndexed { index, item ->
            assertTrue(
                "$WORLD_STEP: 第 $index 条缺 bookName，item=$item\n${describe(result.report)}",
                !item["bookName"].isNullOrBlank(),
            )
            val detailUrl = item["detailUrl"].orEmpty()
            assertTrue(
                "$WORLD_STEP: 第 $index 条 detailUrl 应以 /xs/ 开头，实际=$detailUrl\n${describe(result.report)}",
                detailUrl.startsWith("/xs/"),
            )
            assertTrue(
                "$WORLD_STEP: 第 $index 条 detailUrl=$detailUrl 补全后不在测试服务器 $baseUrl 上\n${describe(result.report)}",
                server.url(detailUrl).toString().startsWith("$baseUrl/xs/"),
            )
        }
    }

    // ── 断言 5：报告要能指出卡在哪一步 ──────────────────────────────────

    /**
     * 断言 5：正常路径 `errors` 必须为空；分类不存在时**必须报错**，不许静默返回空。
     *
     * 后者是「发现页」最容易骗过测试的地方：源里没这个分类时，任何一环拿到空节点都会算出
     * 「0 条书」，用户看到的是「这个分类没书」而不是「源/内核有问题」。
     * 内核的正确反应是 `worldCategorySection(category)` 取不到 → 记一条 error。
     */
    @Test
    fun `正常路径 errors 为空而分类不存在要报错`() = runBlocking {
        val ok = runStep(WORLD_STEP) {
            kernel.bookWorld(config, CATEGORY, filterValue = "1", page = 1)
        }
        assertTrue(
            "$WORLD_STEP: 正常路径 report.errors 必须为空，实际=${ok.report.errors}\n${describe(ok.report)}",
            ok.report.errors.isEmpty(),
        )
        assertTrue(
            "$WORLD_STEP: 正常路径不该走逃生通道，jsFallbackReason 实际=${ok.report.jsFallbackReason}\n${describe(ok.report)}",
            ok.report.jsFallbackReason == null,
        )

        val missing = runStep(WORLD_STEP) {
            kernel.bookWorld(config, MISSING_CATEGORY, filterValue = "1", page = 1)
        }
        assertTrue(
            "$WORLD_STEP: 分类「$MISSING_CATEGORY」不存在，应返回空 items，实际=${missing.items}\n${describe(missing.report)}",
            missing.items.isEmpty(),
        )
        assertTrue(
            "$WORLD_STEP: 分类「$MISSING_CATEGORY」不存在却没有任何 error —— 静默空是最难查的一种\n${describe(missing.report)}",
            missing.report.errors.isNotEmpty(),
        )
    }

    // ── 断言工具 ────────────────────────────────────────────────────────

    /**
     * 跑一次内核调用，把「直接抛异常」也变成带上下文的断言失败。
     *
     * **不吞异常**（用例照样红）：只是把 hostEnv 日志一并带出来，否则排查只剩一句
     * `XbsActionException`，看不出请求到底发没发出去。`AssertionError` 原样冒泡。
     */
    private suspend fun <T> runStep(step: String, block: suspend () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw AssertionError(
            "$step: 内核抛异常，说明这一段没跑完：${e.javaClass.simpleName}: ${e.message}\n" +
                "requestedPaths=$requestedPaths\n${describe()}",
            e,
        )
    }

    private fun requestedPath(): String {
        assertTrue(
            "$WORLD_STEP: MockWebServer 一个请求都没收到 —— 内核没走到 transport（原因看下面的日志）\n${describe()}",
            requestedPaths.isNotEmpty(),
        )
        return requestedPaths.last()
    }

    /** 失败消息的统一上下文：收到过的 path、steps、errors、逃逸原因、宿主日志。 */
    private fun describe(report: XbsRunReport? = null): String = buildString {
        appendLine("requestedPaths=$requestedPaths")
        if (report != null) {
            appendLine("steps=${report.steps}")
            appendLine("errors=${report.errors}")
            appendLine("jsFallbackReason=${report.jsFallbackReason}")
        }
        append("hostEnv.log=")
        append(hostEnv.dump())
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    // ── 站点替身 ────────────────────────────────────────────────────────

    /**
     * 发现页只有一种响应形状，所以不看 path 一律回同一份夹具；但**收到什么都记下来**，
     * 断言 1~3 就是对着这份记录做的。这样凑巧 404 或凑巧命中默认分类都不会被误判成绿。
     */
    private inner class SiteDispatcher : Dispatcher() {
        private val page: String = fixture("bookWorld.html")

        override fun dispatch(request: RecordedRequest): MockResponse {
            requestedPaths.add(request.path.orEmpty())
            return MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(page)
        }
    }

    // ── 语料 → 源 ───────────────────────────────────────────────────────

    private fun fixture(name: String): String {
        javaClass.getResourceAsStream("/xbs/95txt/$name")?.let { stream ->
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        for (file in listOf(
            File("src/test/resources/xbs/95txt/$name"),
            File("app/src/test/resources/xbs/95txt/$name"),
        )) {
            if (file.isFile) return file.readText(Charsets.UTF_8)
        }
        throw AssertionError("缺少测试资源 xbs/95txt/$name")
    }

    /**
     * 内嵌源 → [XbsSourceConfig]：`host` 改成 baseUrl（每个分类各有一份 `host`，逐个改），
     * 另外把 `requestInfo` 里写死的站点域名也替换掉（见类注释「一处刻意的偏离」）。
     */
    private fun sourceConfig(): XbsSourceConfig {
        val wrapper = JsonParser.parseString(BOOKWORLD_SOURCE_JSON).asJsonObject
        val baseUrl = baseUrl()
        val world = wrapper.get(SOURCE_ALIAS)?.asJsonObject?.getAsJsonObject(KEY_BOOK_WORLD)
            ?: error("内嵌源里没有 bookWorld 段")
        world.entrySet().forEach { (_, element) ->
            val section = element.asJsonObject
            section.addProperty(KEY_HOST, baseUrl)
            section.get(KEY_REQUEST_INFO)?.takeIf { it.isJsonPrimitive }?.asString?.let { rule ->
                section.addProperty(KEY_REQUEST_INFO, rule.replace(REAL_HOST, baseUrl))
            }
        }
        return XbsSourceConfig.fromRaw(wrapper.toString())
    }

    // ── 宿主能力替身（零 android.*）────────────────────────────────────

    /**
     * 自写的宿主能力：临时目录 + 日志收集 + 内存 KV。
     *
     * 不 import `android.*`（仓库没接 Robolectric，JVM 单测里任何 `android.*` 调用都会
     * `Method ... not mocked`），所以 [XbsHostEnv] 的实现必须在测试里手写。
     */
    private class RecordingHostEnv : XbsHostEnv {
        private val root: File =
            File(System.getProperty("java.io.tmpdir"), "xbs-world-${UUID.randomUUID()}")
        private val kv = HashMap<String, String>()
        private val logs = ConcurrentLinkedQueue<String>()

        override fun cacheDir(): File = root.also { it.mkdirs() }

        override fun sandboxRoot(): File = cacheDir()

        override fun log(tag: String, message: String) {
            logs.add("[$tag] $message")
        }

        override fun kvGet(sourceKey: String, key: String): String? = kv[key(sourceKey, key)]

        override fun kvSet(sourceKey: String, key: String, value: String?) {
            if (value == null) kv.remove(key(sourceKey, key)) else kv[key(sourceKey, key)] = value
        }

        private fun key(sourceKey: String, key: String) = "$sourceKey::$key"

        fun dump(): String = if (logs.isEmpty()) "(empty)" else logs.joinToString("\n")
    }

    private companion object {
        const val SOURCE_ALIAS = "九五小说-v0812"
        const val KEY_BOOK_WORLD = "bookWorld"
        const val KEY_HOST = "host"
        const val KEY_REQUEST_INFO = "requestInfo"

        /** 语料里被写死在 `bookWorld.requestInfo` 脚本里的站点域名。 */
        const val REAL_HOST = "https://www.95txt.com"

        const val CATEGORY = "玄幻"
        const val MISSING_CATEGORY = "不存在"
        const val WORLD_STEP = "world"

        /**
         * `analysis/corpus/95txt_source.json` 的 `bookWorld["玄幻"]`，逐字节内嵌。
         *
         * 唯一被测试改写的两处：`host`（指向 MockWebServer）与 `requestInfo` 里写死的域名。
         * `nextPageUrl` 原样保留（含它引用的未定义变量 `curcat`）——发现页列表解析不读它，
         * 但它是语料的真实缺陷，留着比抹掉更好复查。
         */
        val BOOKWORLD_SOURCE_JSON = """
{
  "九五小说-v0812": {
    "sourceName": "九五小说",
    "sourceUrl": "https://www.95txt.com/",
    "sourceType": "text",
    "enable": 1,
    "weight": "9999",
    "miniAppVersion": "2.53.2",
    "lastModifyTime": "1783350000",
    "desc": "DOM 书源；站方已关闭搜索功能，searchBook 降级为都市分类浏览；详情页内联目录，支持目录分页与同章分页",
    "httpHeaders": {
      "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1",
      "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
      "Accept-Language": "zh-CN,zh;q=0.9"
    },
    "bookWorld": {
      "玄幻": {
        "actionID": "bookWorld",
        "parserID": "DOM",
        "validConfig": "",
        "host": "https://www.95txt.com",
        "responseFormatType": "html",
        "requestInfo": "@js:\nvar cat = '1';\nif (params && params.filter) cat = String(params.filter);\nelse if (params && params.filters && params.filters.category) cat = String(params.filters.category);\nvar page = parseInt(params.pageIndex || 1, 10);\nif (!page || page < 1) page = 1;\nreturn 'https://www.95txt.com/fenlei/' + cat + '/' + page + '/';",
        "list": "//div[contains(@class,'item')]",
        "bookName": "//dl/dt/a/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
        "author": "//dl/dt/span/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
        "detailUrl": "//div[contains(@class,'image')]/a/@href||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
        "url": "//div[contains(@class,'image')]/a/@href||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
        "desc": "//dd/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
        "cover": "//div[contains(@class,'image')]/a/img/@src||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
        "nextPageUrl": "//a[contains(@href,'/fenlei/') and not(contains(@href,'/fenlei/' + curcat + '/1/'))][last()]/@href||@js:\nvar cur = String(params.responseUrl || '');\nvar nxt = String(result || '').trim().split(/\\s+/)[0] || '';\nif (!nxt) return '';\nvar cm = cur.match(/\\/fenlei\\/(\\d+)\\/(\\d+)\\//);\nvar nm = nxt.match(/\\/fenlei\\/(\\d+)\\/(\\d+)\\//);\nif (!cm || !nm) return '';\nif (cm[1] !== nm[1]) return '';\nvar cp = parseInt(cm[2] || '1', 10);\nvar np = parseInt(nm[2] || '1', 10);\nif (np <= cp) return '';\nreturn nxt;",
        "moreKeys": {
          "pageSize": 70,
          "maxPage": 3,
          "requestFilters": "category\n玄幻::1\n奇幻::2\n武侠::3\n仙侠::4\n都市::5\n军事::6\n历史::7\n游戏::8\n竞技::9\n科幻::10\n悬疑::11\n灵异::12\n其他::13\n古代::14\n现代::16\n浪漫::17\nBL::22\nGL::23\n二次元::24\n"
        }
      }
    }
  }
}
        """.trimIndent()
    }
}
