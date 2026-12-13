package io.legado.app.model.xbs.action

import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsSourceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发现页「分类 / 筛选」的翻译层单测：源里那坨 `requestFilters` 文本 → 界面要的数据结构 → URL。
 *
 * ## 这组用例防什么回归
 *
 * `moreKeys.requestFilters` 在真实语料里有**两种写法**（95txt 是「首行组名 + `名::值` 行」，
 * cuoceng 是 `[{"key":"category","items":[{title,value}]}]` 的 JSON 数组）。解析器只要按其中
 * 一种写死，另一种源的发现页就会变成「分类列表空 / 点进去 404」——而这类错误在真机上表现为
 * 「这个源没有发现页」，极难反查到解析层。更要紧的是第 3 个陷阱：**分类组不是筛选组**。
 * 分类组的值就是 URL 里那段路径，如果把它也当筛选组渲染出来，用户会看到两个「分类」下拉框，
 * 且两个都改 URL，谁生效取决于点击顺序。
 *
 * 另一条防的是「隐式空手道」：`resolveWorldArgs` 一边把界面上的显示名翻成源里的实际值
 * （`玄幻` → `1`，UUID 型源是 `玄幻` → `6b09b2…`），一边要保证**没选分类组时仍能按分类名解析**。
 * 翻错的表现是请求打到别的分类上，页面返回 200 + 一堆书，肉眼完全看不出错。
 *
 * ## 与 [XbsBookWorldE2ETest] 的分工
 *
 * 那个类验的是「参数进脚本、脚本拼出 path」；本类验的是**参数从哪来**。
 * 两者之间没有重复断言：这里一次网络请求都不发（纯 JVM，不起 MockWebServer）。
 */
class XbsExploreSynthesizerTest {

    // ── requestFilters 的两种写法 ────────────────────────────────────────

    /**
     * 95txt 的行式写法：首行是组名 `category`，之后每行 `显示名::实际值`。
     *
     * 断言 19 个 item 而不是「非空」：这个数字是网站分类的真实个数，写错了就说明
     * 空行 / 末行换行被当成了一个 item（末尾确实有一个 `\n`，非常容易多出一个空条目）。
     */
    @Test
    fun `行式 requestFilters 解析出一个分类组与 19 个 item`() {
        val groups = XbsExploreSynthesizer.parseRequestFilters(REQUEST_FILTERS_95TXT)
        assertEquals("行式写法应只有 1 个组，实际=$groups", 1, groups.size)
        val group = groups.single()
        assertEquals("首行 'category' 是组名，应成为组 key", "category", group.key)
        assertEquals("分类项个数（末尾换行不该多算一个），actual=${group.items}", 19, group.items.size)
        assertEquals("玄幻" to "1", group.items.first())
        assertEquals("二次元" to "24", group.items.last())
    }

    /** cuoceng 的 JSON 数组写法：`[{"key":"category","items":[{"title":…,"value":…}]}]`。 */
    @Test
    fun `JSON 数组式 requestFilters 解析出同样的组与 item`() {
        val groups = XbsExploreSynthesizer.parseRequestFilters(REQUEST_FILTERS_CUOCENG)
        assertEquals("JSON 数组写法应只有 1 个组，实际=$groups", 1, groups.size)
        val group = groups.single()
        assertEquals("key 字段就是组名", "category", group.key)
        assertEquals("cuoceng 的分类项个数，actual=${group.items}", 18, group.items.size)
        // 值不是数字而是 UUID —— 「显示名 → 实际值」这条翻译在这里最不可省
        assertEquals("玄幻" to "6b09b233-4d99-4f8f-aeb0-f9772e107d49", group.items.first())
        assertEquals("未删减" to "897f3934-b5b5-4bde-9b89-f5038595bc07", group.items.last())
    }

    /** 没配 `requestFilters` 的源不能炸（`null` 与空串都当「没有筛选」）。 */
    @Test
    fun `没有 requestFilters 时返回空列表而不是抛异常`() {
        assertTrue(
            "null 应解析成空列表",
            XbsExploreSynthesizer.parseRequestFilters(null).isEmpty(),
        )
        assertTrue(
            "空串应解析成空列表",
            XbsExploreSynthesizer.parseRequestFilters("").isEmpty(),
        )
    }

    // ── 组装出界面要的数据 ──────────────────────────────────────────────

    /**
     * 分类组被识别成「分类组」，所以**不出现在 `filterGroups` 里**。
     *
     * `categories` 里已经有它了；再进 `filterGroups` 就是两个都能改 URL 的下拉框。
     */
    @Test
    fun `分类组不进 filterGroups`() {
        val ui = buildUi()
        assertEquals(
            "分类列表（照 XBSSource.categoryOrder：无 _sIndex 时按名字升序）",
            setOf("二次元", "玄幻"),
            ui.categories.toSet(),
        )
        assertTrue(
            "分类组（key=category）不能被当成筛选组，实际=${ui.filterGroups}",
            ui.filterGroups.none { it.key == CATEGORY_GROUP_KEY },
        )
    }

    // ── 界面选择 → 内核入参 ─────────────────────────────────────────────

    /**
     * `resolveWorldArgs` 把分类显示名翻成源里的实际值。
     *
     * 两种 `chosen` 都要能出 `filterValue = "1"`：
     * 1. 显式选了分类组（`category → 玄幻`）；
     * 2. **只选了别的筛选组**，分类取自 `categoryLabel` 参数 —— 这条是发现页的真实调用形态：
     *    用户点分类进来时，`chosen` 里只有「状态/字数」这类筛选，分类在参数上。
     */
    @Test
    fun `resolveWorldArgs 把分类显示名翻成源里的实际值`() {
        val ui = buildUi()

        val onlyCategory = XbsExploreSynthesizer.resolveWorldArgs(
            ui,
            categoryLabel = "玄幻",
            chosen = mapOf(CATEGORY_GROUP_KEY to "玄幻"),
        )
        assertEquals("玄幻 应翻成 1", "1", onlyCategory.filterValue)
        assertTrue(
            "只选分类时不该产生额外筛选，实际=${onlyCategory.filters}",
            onlyCategory.filters.isEmpty(),
        )

        val withOther = XbsExploreSynthesizer.resolveWorldArgs(
            ui,
            categoryLabel = "玄幻",
            chosen = mapOf("状态" to "完结"),
        )
        assertEquals("只选了别的筛选组时，分类仍要按 categoryLabel 翻成 1", "1", withOther.filterValue)
        assertEquals("完结", withOther.filters["状态"])
    }

    // ── Legado 发现页入口 ───────────────────────────────────────────────

    /**
     * `exploreUrlJson` 是喂给 Legado 发现页的：必须是 JSON 数组，每项有 `title` 与 `url`，
     * `url` 走 `xbs-bookworld://` 深链（由 T6 解析回这里的分类名）。
     */
    @Test
    fun `exploreUrlJson 产出 xbs-bookworld 深链数组`() {
        val json = XbsExploreSynthesizer.exploreUrlJson(config95txt())
        assertNotNull("有 bookWorld 的源必须产出发现页入口", json)
        val array = JsonParser.parseString(json!!).asJsonArray
        assertTrue("应至少产出一个分类入口，实际=$array", array.size() > 0)
        array.forEach { element ->
            val entry = element.asJsonObject
            assertTrue("每项都要有非空 title，实际=$entry", !entry.get("title")?.asString.isNullOrBlank())
            val url = entry.get("url")?.asString.orEmpty()
            assertTrue("url 应是 xbs-bookworld 深链，实际=$url", url.startsWith(WORLD_DEEP_LINK))
        }
    }

    /** 没有 `bookWorld` 的源：发现页要能识别出「这个源没有发现页」，不能给空壳入口。 */
    @Test
    fun `没有 bookWorld 的源 build 与 exploreUrlJson 都是 null`() {
        val config = XbsSourceConfig.fromRaw(SAMPLE_HTTP_SOURCE_JSON)
        assertNull("没有 bookWorld 时 build 必须返回 null", XbsExploreSynthesizer.build(config))
        assertNull("没有 bookWorld 时 exploreUrlJson 必须返回 null", XbsExploreSynthesizer.exploreUrlJson(config))
    }

    // ── 语料 ────────────────────────────────────────────────────────────

    /**
     * 95txt 的最小源：只内嵌 2 个分类（`玄幻` / `二次元`），其余 17 段与本类断言无关。
     *
     * `requestFilters` 用 [REQUEST_FILTERS_95TXT_ESCAPED] 插值，保证这里的文本与
     * [REQUEST_FILTERS_95TXT]（被测字符串）**同一份来源**，不会出现「JSON 里抄错一个字」。
     */
    private fun config95txt(): XbsSourceConfig = XbsSourceConfig.fromRaw(
        """
{
  "九五小说-v0812": {
    "sourceName": "九五小说",
    "sourceUrl": "https://www.95txt.com/",
    "sourceType": "text",
    "enable": 1,
    "weight": "9999",
    "miniAppVersion": "2.53.2",
    "lastModifyTime": "1783350000",
    "bookWorld": {
      "玄幻": {
        "actionID": "bookWorld",
        "parserID": "DOM",
        "host": "https://www.95txt.com",
        "responseFormatType": "html",
        "requestInfo": "@js:\nvar cat = '1';\nif (params && params.filter) cat = String(params.filter);\nelse if (params && params.filters && params.filters.category) cat = String(params.filters.category);\nvar page = parseInt(params.pageIndex || 1, 10);\nif (!page || page < 1) page = 1;\nreturn 'https://www.95txt.com/fenlei/' + cat + '/' + page + '/';",
        "list": "//div[contains(@class,'item')]",
        "bookName": "//dl/dt/a/text()",
        "moreKeys": {
          "pageSize": 70,
          "maxPage": 3,
          "requestFilters": "$REQUEST_FILTERS_95TXT_ESCAPED"
        }
      },
      "二次元": {
        "actionID": "bookWorld",
        "parserID": "DOM",
        "host": "https://www.95txt.com",
        "responseFormatType": "html",
        "requestInfo": "@js:\nvar cat = '24';\nif (params && params.filter) cat = String(params.filter);\nelse if (params && params.filters && params.filters.category) cat = String(params.filters.category);\nvar page = parseInt(params.pageIndex || 1, 10);\nif (!page || page < 1) page = 1;\nreturn 'https://www.95txt.com/fenlei/' + cat + '/' + page + '/';",
        "list": "//div[contains(@class,'item')]",
        "bookName": "//dl/dt/a/text()",
        "moreKeys": {
          "pageSize": 70,
          "maxPage": 3,
          "requestFilters": "$REQUEST_FILTERS_95TXT_ESCAPED"
        }
      }
    }
  }
}
        """.trimIndent(),
    )

    private fun buildUi(): XbsExploreSynthesizer.WorldUi {
        val ui = XbsExploreSynthesizer.build(config95txt())
        assertNotNull("95txt 有 bookWorld，build 不该返回 null", ui)
        return ui!!
    }

    private companion object {
        const val CATEGORY_GROUP_KEY = "category"
        const val WORLD_DEEP_LINK = "xbs-bookworld://"

        /**
         * `analysis/corpus/95txt_source.json` 的 `bookWorld.*.moreKeys.requestFilters`，原样内嵌。
         *
         * 注意**末尾有一个换行**：19 个分类项 + 首行组名，解析时不能被那个空行多算一项。
         */
        val REQUEST_FILTERS_95TXT_ESCAPED = """category\n玄幻::1\n奇幻::2\n武侠::3\n仙侠::4\n都市::5\n军事::6\n历史::7\n游戏::8\n竞技::9\n科幻::10\n悬疑::11\n灵异::12\n其他::13\n古代::14\n现代::16\n浪漫::17\nBL::22\nGL::23\n二次元::24\n"""

        /** 同一份内容的「真换行」形态 —— 也就是源文件里那个字符串被 JSON 解析后的样子。 */
        val REQUEST_FILTERS_95TXT = REQUEST_FILTERS_95TXT_ESCAPED.replace("\\n", "\n")

        /** `analysis/corpus/cuoceng_source.json` 的 `bookWorld["分类"].moreKeys.requestFilters` 原样内嵌。 */
        val REQUEST_FILTERS_CUOCENG = """
[
  {
    "key": "category",
    "items": [
      {"title": "玄幻", "value": "6b09b233-4d99-4f8f-aeb0-f9772e107d49"},
      {"title": "仙侠", "value": "c91e0ef9-ad94-480e-a629-4cbddcdd1e3f"},
      {"title": "都市", "value": "951b15a8-ba9f-4fbd-9790-6df513be5343"},
      {"title": "历史", "value": "fa7b085f-64ff-4763-a9b9-d0f4f8b98585"},
      {"title": "科幻", "value": "f7ba5880-1f1e-4938-adb6-ebf4b2217e24"},
      {"title": "军事", "value": "322eb578-6830-4080-9c54-66a06869aa90"},
      {"title": "言情", "value": "ed26a15a-9704-459c-9098-532d5edb6b28"},
      {"title": "轻小说", "value": "b7854bea-86da-4e4e-a530-39075be915df"},
      {"title": "悬疑", "value": "5456c937-4501-4328-b3b9-c101249539ec"},
      {"title": "奇幻", "value": "c19ac87c-fad1-4924-8d9f-5d0d6445a62e"},
      {"title": "游戏", "value": "5ebd2d1f-6efb-478a-b5f9-628aba9146f9"},
      {"title": "诸天无限", "value": "8dcf411a-99c9-4348-a924-990474f67296"},
      {"title": "武侠", "value": "258cfd48-26ec-4f2d-9faa-4ffe2310dcb7"},
      {"title": "重生", "value": "c4f8bd09-5cfa-4098-b31f-a55528cda380"},
      {"title": "体育", "value": "ccf0bf05-03ae-45f3-8126-ee4670819a5c"},
      {"title": "现实", "value": "a1c1c751-8804-4c40-964e-85cdb6c2f8d5"},
      {"title": "穿越", "value": "b96517a8-4171-455f-9cff-89aea91f52d6"},
      {"title": "未删减", "value": "897f3934-b5b5-4bde-9b89-f5038595bc07"}
    ]
  }
]
        """.trimIndent()

        /** `analysis/corpus/sample_http_source.json`：只有四段主链路、**没有** `bookWorld`。 */
        val SAMPLE_HTTP_SOURCE_JSON = """
{
  "sample_http_dom": {
    "sourceName": "样例HTTP站点",
    "sourceUrl": "http://example.com",
    "sourceType": "text",
    "enable": 1,
    "weight": "8000",
    "miniAppVersion": "1.0.0",
    "lastModifyTime": "1774000000",
    "searchBook": {
      "actionID": "searchBook",
      "parserID": "DOM",
      "host": "http://example.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nvar kw = encodeURIComponent(String(params.keyWord || ''));\nreturn config.host + '/search?q=' + kw;",
      "list": "//div[contains(@class,'book-item')]",
      "bookName": "//h3/a/text()",
      "detailUrl": "//h3/a/@href",
      "author": "//p[contains(@class,'author')]/text()",
      "desc": "//p[contains(@class,'intro')]//text()"
    },
    "bookDetail": {
      "actionID": "bookDetail",
      "parserID": "DOM",
      "host": "http://example.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nreturn typeof result === 'string' ? result : (params.queryInfo ? params.queryInfo.url : '');",
      "title": "//h1/text()",
      "author": "//span[contains(@class,'author')]/text()",
      "desc": "//div[@id='intro']//text()",
      "chapterListUrl": "//a[contains(@href,'chapters')]/@href"
    },
    "chapterList": {
      "actionID": "chapterList",
      "parserID": "DOM",
      "host": "http://example.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nreturn typeof result === 'string' ? result : (params.queryInfo ? params.queryInfo.url : '');",
      "list": "//div[@id='list']//a",
      "title": "//text()",
      "url": "//@href"
    },
    "chapterContent": {
      "actionID": "chapterContent",
      "parserID": "DOM",
      "host": "http://example.com",
      "responseFormatType": "html",
      "requestInfo": "@js:\nreturn typeof result === 'string' ? result : (params.queryInfo ? params.queryInfo.url : '');",
      "title": "//h1/text()",
      "content": "//div[@id='content']",
      "nextPageUrl": "//a[contains(@class,'next-page')]/@href"
    }
  }
}
        """.trimIndent()
    }
}
