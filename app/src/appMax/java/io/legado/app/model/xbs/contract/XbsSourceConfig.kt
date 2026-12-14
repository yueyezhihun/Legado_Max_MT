package io.legado.app.model.xbs.contract

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.XbsFormatException

/**
 * 一个 `.xbs` 书源的**类型化视图**（不是解析结果，解析归 T2）。
 *
 * ## 形状是固定的，这一点由 P1 保证
 *
 * `BookSource.xbsRaw` 里存的永远是「单 alias 的包装对象」文本：
 * `{ "<alias>": { ...sourceConfig } }`（见 `XbsBookSourceMapper.mapAll`）。
 * 包里多个 alias 时每人一条源、各带自己那份包装，所以内核**永远只需要看一个 alias**，
 * 不用处理「一包多源」的分支。
 *
 * ## 为什么不直接传 `JsonObject`
 *
 * 因为 `config` 与 `action config` 是两层不同的东西，混在一处最容易出错：
 * - **顶层 config**：`sourceName` / `sourceUrl` / `sourceType` / `weight` / `enable` /
 *   `requestInfo`（14 键）/ `moreKeys`（`SPEC:868-897`）/ `lastModifyTime` …
 * - **动作 config**：`config["searchBook"]` / `["bookDetail"]` / `["chapterList"]` /
 *   `["chapterContent"]` / `["bookWorld"]`，每个动作一份，键名是那 23 个规则键
 *   （`SPEC:747-760`）。同一个 JSON 键在两层里含义可能不同，所以必须显式区分。
 *
 * 实现（T2）持有一个 [JsonObject] 即可，**不要**把它复制成 Kotlin 数据类：
 * 香色源里未知键很多，丢掉任何一个都会静默改变行为。
 */
class XbsSourceConfig(
    /** 顶层 alias，例如 `小说`、`qishu`。运行报告与日志里用它定位源。 */
    val alias: String,
    /** 顶层包装：`{ "<alias>": {...} }`。 */
    private val root: JsonObject,
) {

    /** 该 alias 对应的 config 对象。 */
    fun config(): JsonObject = root.getAsJsonObject(alias)

    /**
     * 取某个动作的配置对象；该动作没配时返回 `null`（**不要**返回空 JsonObject，
     * 那会让调用方分不清「没配」与「配了空」）。
     */
    fun action(action: XbsAction): JsonObject? {
        val cfg = config()
        val element = cfg.get(action.id) ?: return null
        return element.takeIf { it.isJsonObject }?.asJsonObject
    }

    /** `moreKeys` 子树（`requestFilters` / `removeHtmlKeys` / `pageSize` / `maxPage` …）。 */
    fun moreKeys(): JsonObject? {
        val element = config().get("moreKeys") ?: return null
        return element.takeIf { it.isJsonObject }?.asJsonObject
    }

    /**
     * `config.host`（语料 18 次）。脚本拼 URL 的主力：`config.host + '/search/…'`。
     *
     * 与源根的 `sourceUrl` 不是一回事：`host` 可能带路径前缀、也可能指向另一个域名。
     * **不要拿 `bookSourceUrl` 冒充它** —— 那会让请求打到错误的主机。
     */
    fun host(): String {
        val configured = stringOf(config(), XbsTopKeys.HOST)
        if (!configured.isNullOrEmpty()) return configured.trimEnd('/')
        // 回退 origin 而不是空串：空串拼出来是相对路径，错误会被推迟到传输层才暴露。
        val origin = originOf(stringOf(config(), "sourceUrl").orEmpty())
        return origin
    }

    /** 源级的 `validConfig`（语料 **20 次**，白皮书未收录）。M3 的源体检才用，P2 只需读得出来。 */
    fun validConfig(): JsonObject? =
        config().get(XbsTopKeys.VALID_CONFIG)?.takeIf { it.isJsonObject }?.asJsonObject

    /**
     * 取某个动作的段视图（两级结构的操作入口）。
     *
     * 动作段缺失时返回一个「只有源根」的段视图而不是 `null`：香色源允许把规则写在源根上，
     * 靠动作段覆盖，调用方不该为「有没有这个段」写两套分支。
     */
    fun section(action: XbsAction): XbsSection =
        XbsSectionImpl(action, action(action) ?: EMPTY_OBJECT, config())

    /**
     * 二级动作（目前只有 [XbsAction.BookWorld]）的**分类名**，顺序照原版书城。
     *
     * 排序对位 `XBSSource.categoryOrder(of:)`（`mtsk/Core/XBSKernel/Model/XBSSource.swift:125-136`）：
     * 1. 先按名字升序 —— 原版从 `NSJSONSerialization` 出来本来就是无序字典，名字序是最稳的基线；
     * 2. **只有首个分类带 `_sIndex`**（官方编辑器保存时会统一写入）才改按 `_sIndex` 升序，
     *    缺的当 0，同序号保持名字序（结果稳定、可单测）。
     *
     * 为什么判「首个」而不是「任意一个」：只有部分分类带 `_sIndex` 说明这份源是手写的，
     * 此时按 `_sIndex` 排会把手写顺序打乱，反而不如名字序。
     */
    fun worldCategories(): List<String> {
        val world = action(XbsAction.BookWorld) ?: return emptyList()
        val names = world.entrySet()
            .filter { it.value.isJsonObject }
            .map { it.key }
            .sorted()
        if (names.isEmpty()) return emptyList()
        if (sIndex(world.getAsJsonObject(names.first())) == null) return names
        return names
            .withIndex()
            .sortedWith(compareBy({ sIndex(world.getAsJsonObject(it.value)) ?: 0 }, { it.index }))
            .map { it.value }
    }

    /**
     * 发现页某个分类的动作段视图（`config.bookWorld.<category>`）。
     *
     * 分类不存在返回 `null` 而不是空段：调用方（发现页路由）要能区分「源里没这个分类」
     * 与「分类存在但规则为空」，前者是用户点了不该出现的东西，后者才是源的问题。
     *
     * 注意这里的 `host` / `moreKeys` / `httpHeaders` 都取**分类自己那份**
     * （`mtsk/.../XBSSource.swift:188-194` 的 `setting(_:)`：动作字典顶层优先，其次 `moreKeys`），
     * 95txt 的 `pageSize` / `maxPage` / `requestFilters` 就写在分类的 `moreKeys` 里。
     */
    fun worldCategorySection(category: String): XbsSection? {
        val world = action(XbsAction.BookWorld) ?: return null
        val element = world.get(category) ?: return null
        val section = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return XbsSectionImpl(XbsAction.BookWorld, section, config())
    }

    /** 分类配置上的 `_sIndex`（官方编辑器写入的展示序号）；没有或不是整数返回 `null`。 */
    private fun sIndex(category: JsonObject): Int? {
        val element = category.get("_sIndex") ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isNumber && !primitive.isString) return null
        return runCatching { primitive.asInt }.getOrNull()
    }

    companion object {
        private val EMPTY_OBJECT = JsonObject()

        /**
         * 从 `BookSource.xbsRaw` 原文构造。
         *
         * 失败必须抛业务异常而不是返回 null：走到内核这一步说明 P1 已经接受过这个源，
         * 此刻解析不出来是**内核的 bug**，要让它显式炸出来并进 [XbsRunReport]，
         * 不能静默降级成「这个源没结果」。
         *
         * 形状是 `{ "<alias>": { ... } }`（`XbsBookSourceMapper.mapAll` 保证单 alias）。
         * 若真出现多 alias，取**第一个**并在报告层可见：这里不抛，是因为「能读出一个源」
         * 比「整包报错导致用户看不到任何书」更可接受；但要让它可发现，所以别名照样记进 [alias]。
         */
        fun fromRaw(xbsRaw: String): XbsSourceConfig {
            val element = runCatching { JsonParser.parseString(xbsRaw) }.getOrElse {
                throw XbsFormatException("XBS 源原文不是合法 JSON")
            }
            val wrapper = element as? JsonObject
                ?: throw XbsFormatException("XBS 源原文顶层不是对象")
            val entry = wrapper.entrySet().firstOrNull()
                ?: throw XbsFormatException("XBS 源原文没有任何书源")
            if (!entry.value.isJsonObject) {
                throw XbsFormatException("XBS 源「${entry.key}」的配置不是对象")
            }
            return XbsSourceConfig(entry.key, wrapper)
        }

        /**
         * 取一个**非空字符串**值；缺失 / 非字符串 / 空白都返回 `null`。
         *
         * 「空白算没有」是刻意的：香色源里 `"validConfig": ""`、`"requestInfo": ""`
         * 这类占位极多，把空串当有值会让上层拿去求值，得到一条空规则而不报错。
         */
        private fun stringOf(obj: JsonObject, key: String): String? {
            val element = obj.get(key) ?: return null
            if (!element.isJsonPrimitive) return null
            val primitive = element.asJsonPrimitive
            if (!primitive.isString) return null
            return primitive.asString.trim().takeIf { it.isNotEmpty() }
        }

        /**
         * `https://host[:port]/path...` → `https://host[:port]`；取不到返回空串。
         *
         * 不用 `java.net.URI`：语料里的 URL 常带中文/空格/未编码字符，`URI()` 会抛
         * `URISyntaxException`，而这里只是想要「协议 + 主机」两个片段。
         */
        private fun originOf(url: String): String {
            val schemeEnd = url.indexOf("://")
            if (schemeEnd <= 0) return ""
            val rest = url.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            val authority = if (slash < 0) rest else rest.substring(0, slash)
            if (authority.isEmpty()) return ""
            return url.substring(0, schemeEnd + 3) + authority
        }
    }
}
