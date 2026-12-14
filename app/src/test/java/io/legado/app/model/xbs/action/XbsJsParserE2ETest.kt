package io.legado.app.model.xbs.action

import com.google.gson.JsonObject
import io.legado.app.model.xbs.contract.XbsAction
import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsHostEnv
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsRawResponse
import io.legado.app.model.xbs.contract.XbsRequestInfoEvaluator
import io.legado.app.model.xbs.contract.XbsRequestSpec
import io.legado.app.model.xbs.contract.XbsResponseFormat
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.model.xbs.contract.XbsTransport
import io.legado.app.model.xbs.js.XbsRhinoJsRuntime
import io.legado.app.model.xbs.net.XbsResponseProcessor
import io.legado.app.model.xbs.rule.XbsRuleEvaluator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `JSParser` 端到端：真 Rhino + 真规则层 + 假网络/假 DOM。
 *
 * ## 为什么这条链路值得单独一组用例
 *
 * 香色源的 `JSParser` 是「parse1 之后用一个 JS 函数重排整页」。它一旦没接，
 * 表现**不是报错而是 0 结果**：`list` 规则没配、脚本没跑、也没有异常，用户看到的是
 * 「这个源搜不到书」。用户发来的《番茄小说-香色JS版》就是这种源 ——
 * searchBook / chapterList 只有 `requestInfo` + `JSParser`，chapterContent 的正文清洗也在脚本里。
 *
 * ## 脚本与数据的来源（必须知道的一处降级）
 *
 * 语料里的 `analysis/corpus/incoming/fanqie.json` 是**单行压缩**的 JSON（整份源一行），
 * 而本会话没有 shell，无法把它切出来逐字内嵌。所以这里的 JSParser 文本取自
 * `yida-booksource-workflow/assets/fanqie-loadjs.js:580-651` 里**同一套番茄协议**的可读移植
 * （`T_searchBooks` / `T_tocAllItems` / `T_html2text`），字段名与大厂 JSON 形状
 * （`data.ret_data[]`、`data.chapterListWithVolume[][]`、`<p>`/`<br>` 正文）逐字对位。
 *
 * 因此本用例证明的是**内核语义**（parse1 → JSParser → 取代 parse1；两种写法；字符串/字典两种返回），
 * 不是「番茄源端到端可用」—— 后者要真机跑，且还需要 `params.nativeTool`
 * （AES/MD5 解密与 `setCache`，见类尾「未实现」）。
 */
class XbsJsParserE2ETest {

    // ── 1) searchBook：原始 JSON → JSParser → {list:[…]} ─────────────────

    @Test
    fun `search without field rules hands raw response to jsparser`() = runBlocking {
        val transport = ScriptedTransport(listOf(SEARCH_JSON))
        val kernel = kernel(transport, htmlSelect = { _, _ -> emptyList() })

        val result = kernel.search(source(SEARCH_PARSER, withJsParser = true), "赘婿", 1)

        assertEquals(
            "JSParser 应把 3 条（第 2 条没有 book_id 被脚本跳过）变成 list，实际=${result.items}\n" +
                "steps=${result.report.steps}\nerrors=${result.report.errors}",
            2,
            result.items.size,
        )
        val first = result.items.first()
        assertEquals("重生之我在番茄写代码", first["bookName"])  // `</em>` 高亮标签与书名号被脚本剥掉
        assertEquals("辰东", first["author"])
        assertEquals("/book/700001/", first["detailUrl"])
        assertEquals("重生之我在番茄写代码", first["intro"])
        // 借闲置键 `html` 回显关键字：证明 JSParser 拿到的是**同一个 params**，不是只含 result 的新对象
        assertEquals("赘婿", first["html"])
        assertTrue("正常路径不该有 error：${result.report.errors}", result.report.errors.isEmpty())
        assertNull(result.report.jsFallbackReason)
    }

    // ── 2) chapterList：分卷二维数组 → 扁平化 + 空卷跳过 ─────────────────

    @Test
    fun `chapter list flattens volumes and skips empty ones`() = runBlocking {
        val transport = ScriptedTransport(listOf(TOC_JSON))
        val kernel = kernel(transport, htmlSelect = { _, _ -> emptyList() })

        val result = kernel.chapterList(source(TOC_PARSER, withJsParser = true), INPUT_URL, emptyMap())

        assertEquals(
            "三卷（第二卷是空数组）应扁平化成 3 章，实际=${result.chapters}\n" +
                "steps=${result.report.steps}\nerrors=${result.report.errors}",
            listOf("第1章 开局", "第2章 打脸", "第3章 收网"),
            result.chapters.map { it.title },
        )
        assertEquals(
            listOf("/read/900001", "/read/900002", "/read/900003"),
            result.chapters.map { it.url },
        )
        assertTrue(result.report.errors.isEmpty())
    }

    // ── 3) chapterContent：parse1 保留 HTML，JSParser 返回字符串 ─────────

    @Test
    fun `chapter content jsparser returns the final string`() = runBlocking {
        val transport = ScriptedTransport(listOf(CONTENT_HTML))
        val kernel = kernel(transport, htmlSelect = { xpath, _ ->
            when (xpath) {
                "//v" -> listOf(FakeNode(text = CONTENT_HTML))
                "//t" -> listOf(FakeNode(text = "第1章 开局"))
                else -> emptyList()
            }
        })

        val result = kernel.chapterContent(
            source(CONTENT_PARSER, withJsParser = true), INPUT_URL, null, 1, emptyMap(), emptyMap(),
        )

        val content = result.content
        assertTrue("正文不该为空：steps=${result.report.steps}", content.isNotEmpty())
        assertTrue(
            "JSParser 必须拿到 parse1 里的**原始 HTML**（Parse1 不剥标签），否则脚本的 <p>/<br> 正则无事可做：\n$content",
            content.contains("第一段") && content.contains("第二段"),
        )
        assertTrue("正文里不该残留标签：\n$content", !content.contains("<p>") && !content.contains("<br>"))
        assertTrue("段落之间应保留换行：\n$content", content.contains("\n"))
        assertEquals("第1章 开局", result.title)
    }

    // ── 4) 没有 JSParser 的源：行为完全不变 ──────────────────────────────

    @Test
    fun `source without jsparser behaves exactly as before`() = runBlocking {
        val transport = ScriptedTransport(listOf(LIST_HTML))
        val kernel = kernel(transport, htmlSelect = { xpath, _ ->
            when (xpath) {
                "//item" -> listOf(item("书名A", "/b/1"), item("书名B", "/b/2"))
                else -> emptyList()
            }
        })

        val result = kernel.search(source(null, withJsParser = false), "x", 1)

        assertEquals(
            "没有 JSParser 时必须走原来的字段规则路径，实际=${result.items}",
            listOf("书名A" to "/b/1", "书名B" to "/b/2"),
            result.items.map { it["bookName"] to it["detailUrl"] },
        )
        assertTrue(
            "没有 JSParser 时不该出现任何 jsParser 步骤：${result.report.steps}",
            result.report.steps.none { it.contains("jsParser") },
        )
    }

    // ── 装配 ─────────────────────────────────────────────────────────────

    private fun kernel(
        transport: XbsTransport,
        htmlSelect: (xpath: String, text: String) -> List<XbsNode>,
    ): XbsKernelService {
        val selectors = FakeSelectorExecutor(htmlSelect)
        val js = XbsRhinoJsRuntime(sourceKey = "fanqie-probe")
        return XbsKernelService(
            selectors = selectors,
            transport = transport,
            responses = XbsResponseProcessor(selectors, RecordingHostEnv()),
            requestInfo = FakeRequestInfo,
            rules = XbsRuleEvaluator(selectors, js),
        )
    }

    /**
     * 源配置。`JSParser = null` 表示不配这个键（用来验证「行为完全不变」）。
     *
     * `searchBook` 与 `chapterList` **都不写任何字段规则** —— 这正是番茄源的形态，
     * 也是 parse1 落回「原始响应」的那条分支。
     */
    private fun source(jsParser: String?, withJsParser: Boolean): XbsSourceConfig {
        val search = JsonObject().apply {
            addProperty("actionID", "searchBook")
            addProperty("parserID", "DOM")
            addProperty("host", HOST)
            addProperty("responseFormatType", if (withJsParser) "json" else "html")
            addProperty("requestInfo", "@js:return {'url': config.host};")
            if (withJsParser) {
                addProperty(NAME, jsParser)
            } else {
                addProperty("list", "//item")
                addProperty("bookName", "//name")
                addProperty("detailUrl", "//url")
            }
        }
        val toc = JsonObject().apply {
            addProperty("actionID", "chapterList")
            addProperty("parserID", "DOM")
            addProperty("host", HOST)
            addProperty("responseFormatType", "json")
            addProperty("requestInfo", "@js:return {'url': config.host};")
            jsParser?.let { addProperty(NAME, it) }
        }
        val content = JsonObject().apply {
            addProperty("actionID", "chapterContent")
            addProperty("parserID", "DOM")
            addProperty("host", HOST)
            addProperty("responseFormatType", "html")
            addProperty("requestInfo", "@js:return {'url': config.host};")
            addProperty("content", "//v")
            addProperty("title", "//t")
            jsParser?.let { addProperty(NAME, it) }
        }
        val wrapper = JsonObject().apply {
            add(ALIAS, JsonObject().apply {
                add("searchBook", search)
                add("chapterList", toc)
                add("chapterContent", content)
            })
        }
        return XbsSourceConfig.fromRaw(wrapper.toString())
    }

    // ── 假实现 ───────────────────────────────────────────────────────────

    private class FakeSelectorExecutor(
        private val htmlSelect: (xpath: String, text: String) -> List<XbsNode>,
    ) : XbsSelectorExecutor {

        override fun parseHtml(html: String): XbsDocument = FakeDoc(html, htmlSelect, isJson = false)

        override fun parseJson(json: String): XbsNode = FakeDoc(json, htmlSelect, isJson = true)

        override fun jsonPath(document: XbsNode, path: String): Any? =
            throw UnsupportedOperationException("本用例的源只配 requestInfo + JSParser，不该走 JSONPath")
    }

    private class FakeDoc(
        private val text: String,
        private val htmlSelect: (xpath: String, text: String) -> List<XbsNode>,
        override val isJson: Boolean,
    ) : XbsDocument {
        // `raw()` 必须回原文：parse1 落回「原始响应」时，脚本拿到的是这段 JSON 文本
        override fun raw(): String = text
        override fun text(): String = text
        override fun tagName(): String = "#document"
        override fun attributes(): Map<String, String> = emptyMap()
        override fun select(xpath: String): List<XbsNode> = htmlSelect(xpath, text)
    }

    private class FakeNode(
        private val text: String = "",
        private val fields: Map<String, XbsNode> = emptyMap(),
    ) : XbsNode {
        override fun text(): String = text
        override fun raw(): String = text
        override fun tagName(): String = "div"
        override fun attributes(): Map<String, String> = emptyMap()
        override fun select(xpath: String): List<XbsNode> = listOfNotNull(fields[xpath])
    }

    private fun item(name: String, url: String): XbsNode = FakeNode(
        fields = mapOf("//name" to FakeNode(text = name), "//url" to FakeNode(text = url)),
    )

    private class ScriptedTransport(private val bodies: List<String>) : XbsTransport {
        private var index = 0

        override suspend fun execute(spec: XbsRequestSpec): XbsRawResponse {
            if (index >= bodies.size) throw AssertionError("请求次数超出预期（只准备了 ${bodies.size} 页）")
            val body = bodies[index++]
            return XbsRawResponse(
                url = spec.url,
                code = 200,
                headers = emptyMap(),
                bytes = body.toByteArray(Charsets.UTF_8),
            )
        }
    }

    private object FakeRequestInfo : XbsRequestInfoEvaluator {
        override suspend fun buildRequestInfo(section: XbsSection, params: XbsJsParams): XbsRequestSpec {
            // 跟随夹具源自己声明的 `responseFormatType`：写成固定值会让「无 JSParser」那条用例
            // 把 HTML 夹具当 JSON 解析，直接掉进 JSONPath 分支（真实内核按 spec 分派，不会走错）。
            val format = when (section.rule("responseFormatType")) {
                "html" -> XbsResponseFormat.Html
                else -> XbsResponseFormat.Json
            }
            return XbsRequestSpec(url = "$HOST/x", responseFormat = format)
        }
    }

    private class RecordingHostEnv : XbsHostEnv {
        private val root = File(System.getProperty("java.io.tmpdir"), "xbs-jsparser")
        private val kv = HashMap<String, String>()

        override fun cacheDir(): File = root.also { it.mkdirs() }
        override fun sandboxRoot(): File = cacheDir()
        override fun log(tag: String, message: String) = Unit
        override fun kvGet(sourceKey: String, key: String): String? = kv["$sourceKey::$key"]
        override fun kvSet(sourceKey: String, key: String, value: String?) {
            if (value == null) kv.remove("$sourceKey::$key") else kv["$sourceKey::$key"] = value
        }
    }

    private companion object {
        const val ALIAS = "番茄小说-香色JS版"
        const val HOST = "https://mock.local"
        const val INPUT_URL = "$HOST/book/700001/"
        const val NAME = "JSParser"
        /** 官方导出样本的形态：**完整函数声明**（对应 `XbsJsParser.prepare` 的追加调用分支）。 */
        val SEARCH_PARSER = """
function searchParser(config, params, result) {
    var j = result;
    if (typeof j === 'string') { try { j = JSON.parse(j); } catch (e) { j = null; } }
    if (!j || !j.data || !j.data.ret_data) return { list: [] };
    var arr = j.data.ret_data, out = [], i, b, id;
    for (i = 0; i < arr.length; i++) {
        b = arr[i] || {};
        id = b.book_id || b.bookId;
        if (!id) continue;
        out.push({
            bookName: String(b.book_name || b.title || '').replace(/<\/?em>/g, '').replace(/[《》]/g, ''),
            author: String(b.author || '').replace(/<\/?em>/g, ''),
            detailUrl: '/book/' + id + '/',
            url: '/book/' + id + '/',
            intro: b.abstract || '',
            html: String(params.keyWord || '')
        });
    }
    return { list: out };
}
        """.trim()

        /** 老式「裸函数体」形态（对应包装器直接包分支），顺带覆盖分卷扁平化与空卷跳过。 */
        val TOC_PARSER = """
@js:
var j = result;
if (typeof j === 'string') { try { j = JSON.parse(j); } catch (e) { j = null; } }
var vols = (j && j.data && j.data.chapterListWithVolume) || [];
var out = [];
for (var v = 0; v < vols.length; v++) {
    var vol = vols[v];
    if (!vol || !vol.length) continue;
    for (var k = 0; k < vol.length; k++) {
        var it = vol[k];
        if (!it) continue;
        var id = it.item_id || it.itemId;
        if (!id) continue;
        out.push({ title: String(it.title || ('第' + (k + 1) + '章')), url: '/read/' + id });
    }
}
return { list: out };
        """.trim()

        /** 返回**字符串**的清洗型脚本（对位 `fanqie-loadjs.js:638-650` 的 `T_html2text`）。 */
        val CONTENT_PARSER = """
var t = String((result && result.content != null) ? result.content : (result || ''));
t = t.replace(/<\s*br\s*\/?\s*>/gi, '\n')
     .replace(/<\s*\/?\s*(p|div)[^>]*>/gi, '\n')
     .replace(/<[^>]+>/g, '')
     .replace(/&nbsp;/g, ' ')
     .replace(/&amp;/g, '&')
     .replace(/[ \t]+/g, ' ')
     .replace(/ *\n+ */g, '\n');
return t;
        """.trim()

        val SEARCH_JSON = """
{"code":0,"data":{"ret_data":[
  {"book_id":"700001","book_name":"《重生之我在番茄写代码》","author":"辰东","abstract":"重生之我在番茄写代码",
   "thumb_url":"//p9.example/cover.jpg","last_chapter_title":"第1章 开局","word_number":12345},
  {"book_name":"没有 id 的脏数据","author":"无名"},
  {"book_id":"700002","title":"<em>赘婿</em>","author":"愤怒的香蕉","abstract":"穿越成赘婿"}
]}}
        """.trim()

        val TOC_JSON = """
{"code":0,"data":{"chapterListWithVolume":[
  [{"item_id":900001,"title":"第1章 开局","volume_name":"第一卷"}],
  [],
  [{"item_id":900002,"title":"第2章 打脸"},{"item_id":900003,"title":"第3章 收网"}]
]}}
        """.trim()

        const val CONTENT_HTML = "<p>第一段</p><p>第二段&amp;结局</p>"

        const val LIST_HTML = "<div>无字段规则时不看这段</div>"
    }
}
