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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * XBS 内核的**端到端验收**：真 MockWebServer + 真 Rhino + 真 jsoup/XPath，
 * 用真实书源与真实抓包页跑 `search → bookDetail → chapterList → chapterContent`。
 *
 * ## 为什么这组用例非有不可
 *
 * 前面每条轨（`rule` / `parse` / `net` / `js`）的单测都是**用假实现互相隔离**的：
 * 切分器只看形状、解析层只看节点、JS 只看参数物化。它们全绿也证明不了「四个动作能串起来」——
 * 接口对得上不代表语义对得上。本类是全库**第一个** `XbsKernelService` 的调用方，
 * 所以它红了基本等于「M2 还不可用」，绿了才算 P2 主线通了。
 *
 * ## 语料来源（可复核）
 *
 * - 书源：`/root/workspace/analysis/corpus/95txt_source.json` 的 `九五小说-v0812`。
 *   该文件不在仓库里（CI checkout 没有 `analysis/`），所以下面按仓库既有惯例
 *   （`XbsRealRuleFixtureTest` / `Xbs95txtShapeTest` 同样做法）把**四段原文逐字节内嵌**。
 *   唯一没内嵌的是 `bookWorld`（17 个分类、占原文 80% 体积，M2 四段一律不用它）。
 * - 页面：`app/src/test/resources/xbs/95txt/{searchBook,bookDetail,chapterList,chapterContent}.html`，
 *   真实 URL 见同目录 `manifest.json`：
 *   `/fenlei/5/1/` → `/xs/201190075/`（详情与目录同页）→ `/xs/201190075/586082413.html`。
 *
 * ## 装配口径（为什么这么接）
 *
 * 源里 `requestInfo` 是 `@js:`，脚本用 `config.host + '/fenlei/5/1/'` 拼地址，所以
 * **只改写 `host` 一个字段**指向 MockWebServer（其余字段一个不动），否则请求会打到真站点。
 * `XbsKernelService` 是内核唯一实现，依赖五件套全部用生产实现，不塞任何桩：
 * `XbsSelectorExecutorImpl.Default`（jsoup + JAXP + 双轨 JSONPath）、
 * `XbsTransportImpl`（真 OkHttp）、`XbsResponseProcessor`、`XbsJsRequestInfoEvaluator` 背后的
 * `XbsRhinoJsRuntime`、`XbsRuleEvaluator`。宿主能力（缓存目录 / 日志 / KV）走自写的
 * [RecordingHostEnv]——**不 import 任何 `android.*`**（仓库没有 Robolectric）。
 *
 * ## 红了怎么读
 *
 * 断言消息里固定带 `errors` / `steps` / `jsFallbackReason` / hostEnv 日志，
 * 能直接看出卡在哪一段（`search:request` 之后没有 `search:response` 就是没收到响应）。
 * **不要**把这里的断言改成「允许为空」或给 `@Ignore`：这条链是发版门槛，不是参考样例。
 */
class XbsKernelE2ETest {

    private lateinit var server: MockWebServer
    private lateinit var hostEnv: RecordingHostEnv
    private lateinit var kernel: XbsKernelService
    private lateinit var config: XbsSourceConfig

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = SiteDispatcher()
        server.start()

        hostEnv = RecordingHostEnv()
        val selectors = XbsSelectorExecutorImpl.Default
        val jsRuntime = XbsRhinoJsRuntime(sourceKey = SOURCE_ALIAS)
        // 每个请求都要一个 client；测试里共用同一个即可（真实现按通道分池，那不是本用例的事）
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

    // ── 主链路：四段串跑 ────────────────────────────────────────────────

    /**
     * 搜索 → 详情 → 目录 → 正文，全部用**上一步真实产出**喂下一步
     * （不硬编码详情地址与章节地址，那样就变成四段各测各的）。
     */
    @Test
    fun `95txt 四段全链路 search to chapterContent`() = runBlocking {
        // ① 搜索
        val search = runStep(STEP_SEARCH) { kernel.search(config, KEYWORD, 1) }
        assertStepOk(STEP_SEARCH, search.report)
        assertTrue(
            "$STEP_SEARCH: 结果为空，至少要有一本书\n${describe(STEP_SEARCH, search.report)}",
            search.items.isNotEmpty(),
        )
        val hit = search.items.first()
        assertTrue(
            "$STEP_SEARCH: 空结果之外还得有书名，实际=${hit}\n${describe(STEP_SEARCH, search.report)}",
            !hit["bookName"].isNullOrBlank(),
        )

        // ② 详情：地址取自搜索项（源里 detailUrl 与 url 同义，两者都看）
        val detailUrl = (hit["detailUrl"] ?: hit["url"]).orEmpty()
        assertTrue(
            "$STEP_SEARCH: 搜索项没带 detailUrl/url，实际=${hit}\n${describe(STEP_SEARCH, search.report)}",
            detailUrl.isNotBlank(),
        )
        val detail = runStep(STEP_DETAIL) { kernel.bookDetail(config, detailUrl, book = hit) }
        assertStepOk(STEP_DETAIL, detail.report)
        assertTrue(
            "$STEP_DETAIL: 详情为空字典，url=$detailUrl\n${describe(STEP_DETAIL, detail.report)}",
            detail.book.isNotEmpty(),
        )
        val bookName = detail.book["bookName"].orEmpty()
        assertTrue(
            "$STEP_DETAIL: 书名没取到，book=${detail.book}\n${describe(STEP_DETAIL, detail.report)}",
            bookName.isNotBlank(),
        )

        // ③ 目录：95txt 把目录内联在详情页，所以 inputUrl 与详情同地址
        val toc = runStep(STEP_TOC) { kernel.chapterList(config, detailUrl, book = detail.book) }
        assertStepOk(STEP_TOC, toc.report)
        assertTrue(
            "$STEP_TOC: 目录为空，url=$detailUrl\n${describe(STEP_TOC, toc.report)}",
            toc.chapters.size > MIN_CHAPTERS,
        )
        val chapter = toc.chapters.first()
        assertTrue(
            "$STEP_TOC: 首章没有 url，chapter=$chapter\n${describe(STEP_TOC, toc.report)}",
            chapter.url.isNotBlank(),
        )

        // ④ 正文：只抓第 1 页（MockWebServer 只挂了第 1 页；后续页 URL 会 404）。
        //    maxPageCount=1 是合法入参，内核按 limit 收敛，不是绕过分页逻辑。
        val content = runStep(STEP_CONTENT) {
            kernel.chapterContent(
                source = config,
                inputUrl = chapter.url,
                chapterTitle = chapter.title,
                maxPageCount = 1,
                book = detail.book,
                chapterVariables = emptyMap(),
            )
        }
        assertStepOk(STEP_CONTENT, content.report)
        assertContentIsReadable(STEP_CONTENT, content.title, content.content, content.report)
    }

    // ── 分步用例：主链路红的时候，用它们判断卡在哪一段 ──────────────────

    @Test
    fun `搜索段能拿到书单与书名`() = runBlocking {
        val result = runStep(STEP_SEARCH) { kernel.search(config, KEYWORD, 1) }
        assertStepOk(STEP_SEARCH, result.report)
        assertTrue(
            "$STEP_SEARCH: 结果为空\n${describe(STEP_SEARCH, result.report)}",
            result.items.isNotEmpty(),
        )
        assertTrue(
            "$STEP_SEARCH: 首项缺 bookName，实际=${result.items.first()}\n${describe(STEP_SEARCH, result.report)}",
            !result.items.first()["bookName"].isNullOrBlank(),
        )
    }

    @Test
    fun `详情段能拿到书名作者与封面`() = runBlocking {
        val result = runStep(STEP_DETAIL) { kernel.bookDetail(config, DETAIL_URL, book = emptyMap()) }
        assertStepOk(STEP_DETAIL, result.report)
        assertTrue(
            "$STEP_DETAIL: 详情为空字典\n${describe(STEP_DETAIL, result.report)}",
            result.book.isNotEmpty(),
        )
        assertTrue(
            "$STEP_DETAIL: bookName 为空，book=${result.book}\n${describe(STEP_DETAIL, result.report)}",
            !result.book["bookName"].isNullOrBlank(),
        )
        assertTrue(
            "$STEP_DETAIL: 书名应命真站点，实际=${result.book["bookName"]}\n${describe(STEP_DETAIL, result.report)}",
            result.book["bookName"].orEmpty().contains(EXPECTED_TITLE_KEY),
        )
        assertTrue(
            "$STEP_DETAIL: author 为空，book=${result.book}\n${describe(STEP_DETAIL, result.report)}",
            !result.book["author"].isNullOrBlank(),
        )
        // cover 是不带 @js 的纯 @path: 规则，专门用来区分「节点没变成文本」与「JS 那段坏了」
        assertTrue(
            "$STEP_DETAIL: cover 为空，book=${result.book}\n${describe(STEP_DETAIL, result.report)}",
            !result.book["cover"].isNullOrBlank(),
        )
    }

    @Test
    fun `目录段章节数超过 10 且首章带地址`() = runBlocking {
        val result = runStep(STEP_TOC) { kernel.chapterList(config, DETAIL_URL, book = emptyMap()) }
        assertStepOk(STEP_TOC, result.report)
        assertTrue(
            "$STEP_TOC: 章节数不足，实际=${result.chapters.size}（要求 > $MIN_CHAPTERS）\n${describe(STEP_TOC, result.report)}",
            result.chapters.size > MIN_CHAPTERS,
        )
        val first = result.chapters.first()
        assertTrue(
            "$STEP_TOC: 首章缺 title，chapter=$first\n${describe(STEP_TOC, result.report)}",
            first.title.isNotBlank(),
        )
        assertTrue(
            "$STEP_TOC: 首章缺 url，chapter=$first\n${describe(STEP_TOC, result.report)}",
            first.url.isNotBlank(),
        )
    }

    @Test
    fun `正文段超过 300 字且已剥掉标签`() = runBlocking {
        val result = runStep(STEP_CONTENT) {
            kernel.chapterContent(
                source = config,
                inputUrl = CONTENT_URL,
                chapterTitle = null,
                maxPageCount = 1,
                book = emptyMap(),
                chapterVariables = emptyMap(),
            )
        }
        assertStepOk(STEP_CONTENT, result.report)
        assertContentIsReadable(STEP_CONTENT, result.title, result.content, result.report)
    }

    // ── 断言工具 ────────────────────────────────────────────────────────

    /**
     * 跑内核的一段，把「内核直接抛异常」也变成**带上下文的断言失败**。
     *
     * 为什么需要它：内核在没跑通时往往不是「返回空结果」而是直接抛（例如 `@js` 拿到节点、
     * 请求构造失败），那样放在 `assertTrue` 里的失败消息根本没机会执行，
     * 排查只剩一句 `IllegalStateException`。这里**不吞异常**：照样让用例红，
     * 只是把 hostEnv 日志一并带出来。断言失败（[AssertionError]）原样冒泡，不被改写。
     */
    private suspend fun <T> runStep(step: String, block: suspend () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw AssertionError(
            "$step: 内核抛异常，说明这一段没跑完：${e.javaClass.simpleName}: ${e.message}\n" +
                "hostEnv.log=${hostEnv.dump()}",
            e,
        )
    }

    /** 每步都必须「零 errors + 走主路」。逃到 V8 也算没跑通（95txt 0 处 nativeTool）。 */
    private fun assertStepOk(step: String, report: XbsRunReport) {
        val context = describe(step, report)
        assertTrue("$step: report.errors 必须为空，实际=${report.errors}\n$context", report.errors.isEmpty())
        assertTrue(
            "$step: 这条源不该走逃生通道，jsFallbackReason 应为 null，实际=${report.jsFallbackReason}\n$context",
            report.jsFallbackReason == null,
        )
    }

    private fun assertContentIsReadable(step: String, title: String, content: String, report: XbsRunReport) {
        val context = describe(step, report)
        assertTrue("$step: 正文标题为空\n$context", title.isNotBlank())
        assertTrue(
            "$step: 正文太短（${content.length} 字，要求 > $MIN_CONTENT_CHARS）\n$context",
            content.length > MIN_CONTENT_CHARS,
        )
        // 源里 content 的 @js 自己剥标签：走到这里还有 &nbsp; / < 说明剥标签那段没生效
        assertTrue("$step: 正文里残留 &nbsp;\n$context", !content.contains("&nbsp;"))
        assertTrue("$step: 正文里残留标签 <\n$context", !content.contains("<"))
    }

    /** 失败消息的统一上下文：卡在哪一段、errors、逃逸原因、宿主日志。 */
    private fun describe(step: String, report: XbsRunReport): String = buildString {
        appendLine("step=$step")
        appendLine("steps=${report.steps}")
        appendLine("errors=${report.errors}")
        appendLine("jsFallbackReason=${report.jsFallbackReason}")
        append("hostEnv.log=")
        append(hostEnv.dump())
    }

    // ── 站点替身 ────────────────────────────────────────────────────────

    /**
     * 按 manifest 的真实路径挂四份抓包页。
     *
     * 用 [Dispatcher] 而不是 `enqueue`：详情与目录是**同一个 URL**
     * （`/xs/201190075/`，95txt 目录内联在详情页里），
     * 靠入队顺序会变成「谁先请求谁拿到」，一改链路顺序就莫名其妙红。
     */
    private inner class SiteDispatcher : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            val body = when {
                path.startsWith(SEARCH_PATH) -> fixture("searchBook.html")
                path == DETAIL_PATH -> fixture("bookDetail.html")
                path.startsWith(CONTENT_PATH) -> fixture("chapterContent.html")
                else -> null
            }
            return if (body == null) {
                MockResponse().setResponseCode(404).setBody("unmapped path: $path")
            } else {
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody(body)
            }
        }
    }

    /** 先走 classpath；个别 AGP 配置不把 `src/test/resources` 打进单测 classpath，退化成直读文件（同既有用例）。 */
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
        throw AssertionError("缺少测试资源 xbs/95txt/$name（manifest.json 里记的原始 URL 见同目录）")
    }

    // ── 书源构造 ────────────────────────────────────────────────────────

    /**
     * 内嵌语料 → 把 `host` 改写成 mock 地址 → [XbsSourceConfig.fromRaw]。
     *
     * 只改 `host`：`requestInfo` 的 `@js` 全部靠 `config.host` 拼地址，
     * 它是唯一会把请求带出 mock 的字段；`sourceUrl` 留着原样（`host()` 只在 `host` 缺失时才回落它）。
     */
    private fun sourceConfig(): XbsSourceConfig {
        val wrapper = JsonParser.parseString(CORPUS_SOURCE_JSON).asJsonObject
        rewriteHost(wrapper, server.url("/").toString().trimEnd('/'))
        return XbsSourceConfig.fromRaw(wrapper.toString())
    }

    /**
     * 把源里所有动作段的 `host` 换成 mock 基地址。
     *
     * 两层都要走：动作段是一层对象（`searchBook` / `bookDetail` / `chapterList` / `chapterContent`），
     * `bookWorld` 是「分类名 → 动作段」的二级表（本用例不内嵌它，但源里真出现时也要改，
     * 否则将来给 bookWorld 补验收会打真站）。
     */
    private fun rewriteHost(wrapper: JsonObject, baseUrl: String) {
        val root = wrapper.get(SOURCE_ALIAS)?.asJsonObject ?: return
        if (root.has(KEY_HOST)) root.addProperty(KEY_HOST, baseUrl)
        for ((_, value) in root.entrySet()) {
            val action = value as? JsonObject ?: continue
            if (action.has(KEY_HOST)) action.addProperty(KEY_HOST, baseUrl)
            for ((_, child) in action.entrySet()) {
                val nested = child as? JsonObject ?: continue
                if (nested.has(KEY_HOST)) nested.addProperty(KEY_HOST, baseUrl)
            }
        }
    }

    // ── 宿主替身（零 android.*）──────────────────────────────────────────

    /**
     * 内核唯一的 Android 能力出口的测试实现：临时目录 + 日志收集 + 内存 KV。
     *
     * 内核的四条轨都不许直接 import `android.*`（没有 Robolectric），
     * 所以这里用 `java.io` / `java.util` 就能满足；日志留在内存里只为一个用途：
     * 断言失败时把「内核打过什么」一并打进消息。
     */
    private class RecordingHostEnv : XbsHostEnv {
        private val root: File =
            File(System.getProperty("java.io.tmpdir") ?: ".", "xbs-e2e-" + UUID.randomUUID())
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
        const val KEY_HOST = "host"
        const val KEYWORD = "赘婿"

        /** manifest.json 里的真实路径（mock 上原样挂，不做任何改写）。 */
        const val SEARCH_PATH = "/fenlei/5/1/"
        const val DETAIL_PATH = "/xs/201190075/"
        const val CONTENT_PATH = "/xs/201190075/586082413"
        const val DETAIL_URL = "/xs/201190075/"
        const val CONTENT_URL = "/xs/201190075/586082413.html"

        const val STEP_SEARCH = "search"
        const val STEP_DETAIL = "detail"
        const val STEP_TOC = "toc"
        const val STEP_CONTENT = "content"

        const val MIN_CHAPTERS = 10
        const val MIN_CONTENT_CHARS = 300

        /** 抓包页里那本书的名字前缀，用来确认书名不是「空壳占位」而是真命中了 og:meta。 */
        const val EXPECTED_TITLE_KEY = "扫我出门"

        /**
         * `analysis/corpus/95txt_source.json` 的 `九五小说-v0812` 原文（逐字节内嵌）。
         *
         * 删掉的只有 `bookWorld`（17 个分类，M2 四段不用）；其余键、键序、字符串里的
         * `\n` / `\\s` / `\\/` 转义全部保持原样 —— 这些转义正是 `XbsRuleDivider` 要处理的形状，
         * 「顺手格式化成可读 JSON」会让它不再是被验收的那份源。
         */
        val CORPUS_SOURCE_JSON = """
{
  "九五小说-v0812": {
    "sourceName": "九五小说",
    "sourceUrl": "https://www.95txt.com/",
    "sourceType": "text",
    "enable": 1,
    "weight": "9999",
    "desc": "DOM 书源；站方已关闭搜索功能，searchBook 降级为都市分类浏览；详情页内联目录，支持目录分页与同章分页",
    "miniAppVersion": "2.53.2",
    "lastModifyTime": "1783350000",
    "httpHeaders": {
      "User-Agent": "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1",
      "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
      "Accept-Language": "zh-CN,zh;q=0.9"
    },
    "searchBook": {
      "actionID": "searchBook",
      "parserID": "DOM",
      "validConfig": "",
      "host": "https://www.95txt.com",
      "responseFormatType": "html",
      "requestInfo": "@js:return {'url': config.host + '/fenlei/5/1/', 'httpHeaders': config.httpHeaders};",
      "list": "//div[contains(@class,'item')]",
      "bookName": "//dl/dt/a/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "author": "//dl/dt/span/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "detailUrl": "//div[contains(@class,'image')]/a/@href||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
      "url": "//div[contains(@class,'image')]/a/@href||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
      "desc": "//dd/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "cover": "//div[contains(@class,'image')]/a/img/@src||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
      "nextPageUrl": "//a[contains(@href,'/fenlei/5/') and not(contains(@href,'/fenlei/5/1/'))][last()]/@href||@js:\nvar cur = String(params.responseUrl || '');\nvar nxt = String(result || '').trim().split(/\\s+/)[0] || '';\nif (!nxt) return '';\nvar cm = cur.match(/\\/fenlei\\/(\\d+)\\/(\\d+)\\//);\nvar nm = nxt.match(/\\/fenlei\\/(\\d+)\\/(\\d+)\\//);\nif (!cm || !nm) return '';\nif (cm[1] !== nm[1]) return '';\nvar cp = parseInt(cm[2] || '1', 10);\nvar np = parseInt(nm[2] || '1', 10);\nif (np <= cp) return '';\nreturn nxt;"
    },
    "bookDetail": {
      "actionID": "bookDetail",
      "parserID": "DOM",
      "validConfig": "",
      "host": "https://www.95txt.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nvar u = '';\nif (params && params.queryInfo) u = params.queryInfo.detailUrl || params.queryInfo.url || '';\nif (!u && typeof result === 'string') u = result;\nif (!u && result && result.detailUrl) u = result.detailUrl;\nif (!u && result && result.url) u = result.url;\nif (!u && params && params.responseUrl) u = params.responseUrl;\nu = String(u).trim().split(/\\s+/)[0] || '';\nif (u && u.indexOf('http') !== 0) u = config.host + u;\nreturn {'url': u, 'httpHeaders': config.httpHeaders};",
      "detailUrl": "@js:\nif (params && params.queryInfo) {\n  if (params.queryInfo.detailUrl) return params.queryInfo.detailUrl;\n  if (params.queryInfo.url) return params.queryInfo.url;\n}\nif (typeof result === 'string') return result;\nif (result && result.detailUrl) return result.detailUrl;\nif (result && result.url) return result.url;\nreturn '';",
      "bookName": "//meta[@property='og:novel:book_name']/@content||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "author": "//meta[@property='og:novel:author']/@content||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "cover": "//meta[@property='og:image']/@content",
      "cat": "//meta[@property='og:novel:category']/@content||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "status": "//meta[@property='og:novel:status']/@content||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "desc": "//meta[@property='og:description']/@content||@js:\nvar t = String(result || '').replace(/\\s+/g, ' ').trim();\nt = t.replace(/^.*?简介[：:]/, '').replace(/^.*?簡介[：:]/, '');\nreturn t;",
      "lastChapterTitle": "//meta[@property='og:novel:lastest_chapter_name']/@content||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "updateTime": "//meta[@property='og:novel:update_time']/@content||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "url": "@js:\nif (params && params.queryInfo) {\n  if (params.queryInfo.detailUrl) return params.queryInfo.detailUrl;\n  if (params.queryInfo.url) return params.queryInfo.url;\n}\nif (typeof result === 'string') return result;\nif (result && result.detailUrl) return result.detailUrl;\nif (result && result.url) return result.url;\nreturn '';"
    },
    "chapterList": {
      "actionID": "chapterList",
      "parserID": "DOM",
      "validConfig": "",
      "host": "https://www.95txt.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nvar host = String(config.host || 'https://www.95txt.com');\nvar u = '';\nif (params && params.queryInfo) u = params.queryInfo.url || params.queryInfo.detailUrl || '';\nif (!u && typeof result === 'string') u = result;\nif (!u && result && result.url) u = result.url;\nif (!u && result && result.detailUrl) u = result.detailUrl;\nif (!u && params && params.responseUrl) u = params.responseUrl;\nu = String(u).trim().split(/\\s+/)[0] || '';\nvar m = u.match(/\\/xs\\/(\\d+)\\//);\nif (m) u = host + '/xs/' + m[1] + '/';\nelse if (u && u.indexOf('http') !== 0) u = host + u;\nreturn {'url': u, 'httpHeaders': config.httpHeaders};",
      "list": "//ul[contains(@class,'section-list')]/li/a",
      "title": "//text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "url": "//@href||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
      "detailUrl": "//@href||@js:return String(result || '').trim().split(/\\s+/)[0] || '';",
      "moreKeys": {
        "maxPage": 8
      },
      "nextPageUrl": "//a[contains(@href,'/xs/') and contains(@href,'/2/')][1]/@href||@js:\nvar cur = String(params.responseUrl || '');\nvar nxt = String(result || '').trim().split(/\\s+/)[0] || '';\nif (!nxt) return '';\nvar cm = cur.match(/\\/xs\\/(\\d+)\\/(\\d+)?\\/?$/);\nvar nm = nxt.match(/\\/xs\\/(\\d+)\\/(\\d+)\\//);\nif (!cm || !nm) return '';\nif (cm[1] !== nm[1]) return '';\nvar cp = parseInt(cm[2] || '1', 10);\nvar np = parseInt(nm[2] || '1', 10);\nif (!np || np <= cp) return '';\nreturn nxt;"
    },
    "chapterContent": {
      "actionID": "chapterContent",
      "parserID": "DOM",
      "validConfig": "",
      "host": "https://www.95txt.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nvar host = String(config.host || 'https://www.95txt.com');\nvar u = '';\nif (params && params.queryInfo) u = params.queryInfo.url || params.queryInfo.detailUrl || '';\nif (!u && params && params.lastResponse && params.lastResponse.nextPageUrl) u = params.lastResponse.nextPageUrl;\nif (!u && typeof result === 'string') u = result;\nif (!u && result && result.url) u = result.url;\nif (!u && result && result.detailUrl) u = result.detailUrl;\nif (!u && params && params.responseUrl) u = params.responseUrl;\nu = String(u).trim().split(/\\s+/)[0] || '';\nif (u && u.indexOf('http') !== 0) u = host + u;\nreturn {'url': u, 'httpHeaders': config.httpHeaders};",
      "title": "//h1/text()||@js:return String(result || '').replace(/\\s+/g, ' ').trim();",
      "content": "//div[@id='content']||@js:\nvar html = String(result || '');\nhtml = html.replace(/<script[\\s\\S]*?<\\/script>/gi, '');\nhtml = html.replace(/<style[\\s\\S]*?<\\/style>/gi, '');\nhtml = html.replace(/<br\\s*\\/?\\s*>/gi, '\\n');\nhtml = html.replace(/<\\/p>/gi, '\\n');\nhtml = html.replace(/<p[^>]*>/gi, '');\nhtml = html.replace(/<[^>]+>/g, '');\nhtml = html.replace(/\\r/g, '');\nhtml = html.replace(/\\n{3,}/g, '\\n\\n');\nhtml = html.replace(/^[\\s\\n]+/, '');\nhtml = html.replace(/[\\s\\n]+$/, '');\nreturn html.trim();",
      "nextPageUrl": "//a[contains(text(),'下一页')]/@href||@js:\nvar nxt = String(result || '').trim().split(/\\s+/)[0] || '';\nif (!nxt) return '';\nif (nxt.indexOf('/xs/') < 0) return '';\nvar cur = String(params.responseUrl || '');\nvar cm = cur.match(/\\/xs\\/(\\d+)\\/([\\d_]+)\\.html/);\nvar nm = nxt.match(/\\/xs\\/(\\d+)\\/([\\d_]+)\\.html/);\nif (!cm || !nm) return '';\nif (cm[1] !== nm[1]) return '';\nif (nm[2] === cm[2]) return '';\nreturn nxt;"
    }
  }
}
        """.trimIndent()
    }
}
