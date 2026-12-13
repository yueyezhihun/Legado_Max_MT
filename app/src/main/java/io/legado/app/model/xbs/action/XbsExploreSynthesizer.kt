package io.legado.app.model.xbs.action

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.model.xbs.contract.XbsSourceConfig
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 把香色源的发现页（`config.bookWorld`）翻译成 Legado 发现页能直接渲染的形状。
 *
 * ## 为什么需要这一层
 *
 * 两边的模型不一样，硬套任一边都会丢东西：
 * - 香色：`bookWorld` 是**二级动作**——`{ "<分类名>": { 该分类的一整套规则 } }`，
 *   分类顺序靠分类配置里的 `_sIndex`；筛选写在每个分类自己的
 *   `moreKeys.requestFilters`（行式 `名::值` 或 JSON 数组两种写法）。
 * - Legado：发现页只认 `exploreUrl` → `List<ExploreKind>`（`url` 项是可点进的分组，
 *   `select` 项是筛选下拉），点击后带着 `exploreInfoMap` 里的选择去请求。
 *
 * 所以这里做三件事，**都不涉及规则翻译**（规则永远由 XBS 内核按 key 求值）：
 * 1. [build]：分类名列表 + 筛选组（显示名 → 源里实际取值）；
 * 2. [exploreUrlJson]：生成 `exploreUrl` 的 JSON（导入时写进源，发现页零改动就能显示）；
 * 3. [resolveWorldArgs]：把用户在芯片上选的显示名翻回内核参数
 *    （`filterValue` → `params.filter`，其余 → `params.filters`）。
 *
 * ## 分类 URL 的约定
 *
 * 分类项的 `url` 是 `xbs-bookworld://<URL 编码后的分类名>`。这是一条**只在内核路由里**识别的伪协议：
 * `WebBook.exploreBookAwait` 在 `isXbsSource()` 分支里截住它，绝不会落到 `AnalyzeUrl`。
 * 用伪协议而不是「分类名当 url」，是为了让「分类名里带 `?#/` 或空格」的源也不出歧义。
 */
object XbsExploreSynthesizer {

    /** 分类伪协议前缀。改它等于改已入库源的 `exploreUrl`，别轻易动。 */
    const val CATEGORY_SCHEME = "xbs-bookworld://"

    /** 一个筛选组。`key` 是 `requestFilters` 里的组名（也是 `infoMap` 的键）。 */
    data class FilterGroup(
        val key: String,
        /** 显示名 to 源里实际取值。芯片上显示前者，请求里用后者。 */
        val items: List<Pair<String, String>>,
    )

    /**
     * 一个源的发现页 UI 模型。
     *
     * [categoryGroup] 是「与分类列表同源」的那一组筛选（95txt 的 `category` 组）：
     * 它不进 [filterGroups]（分类已经由 `url` 项承担），但**决定 `filterValue`**。
     * 给默认值 `null` 是为了让调用方/测试只用前两个参数也能构造。
     */
    data class WorldUi(
        val categories: List<String>,
        val filterGroups: List<FilterGroup>,
        val categoryGroup: FilterGroup? = null,
    )

    /** 内核参数：`filterValue` 喂 `params.filter`，[filters] 喂 `params.filters`。 */
    data class ResolvedArgs(
        val filterValue: String?,
        val filters: Map<String, String>,
    )

    /**
     * 解析源的发现页模型；源没有发现页（或分类列表为空）返回 `null`。
     *
     * 筛选组取「**第一个带 `requestFilters` 的分类**」那一份：语料里同一份源的所有分类
     * `requestFilters` 完全一致（95txt 19 个分类逐字相同），逐分类合并反而会在
     * 「个别分类少一组」时造出用户点不动的位置。
     */
    fun build(config: XbsSourceConfig): WorldUi? {
        val categories = config.worldCategories()
        if (categories.isEmpty()) return null
        val groups = categories
            .asSequence()
            .mapNotNull { config.worldCategorySection(it)?.moreKeys()?.get("requestFilters") }
            .mapNotNull { element -> if (element.isJsonPrimitive) element.asString else element.toString() }
            .firstNotNullOfOrNull { raw -> parseRequestFilters(raw).takeIf { it.isNotEmpty() } }
            .orEmpty()
        val categoryGroup = groups.firstOrNull { isCategorySelector(it, categories) }
        return WorldUi(
            categories = categories,
            filterGroups = groups.filter { it !== categoryGroup },
            categoryGroup = categoryGroup,
        )
    }

    /**
     * 生成 Legado `exploreUrl` 的 JSON 数组文本；没有发现页时返回 `null`。
     *
     * 形状必须是 `ExploreKind` 的字段名（Gson 按属性名反序列化）：
     * 分类项 `{"title":分类名,"url":"xbs-bookworld://…","type":"url"}`；
     * 筛选项 `{"title":组名,"type":"select","chars":[显示名…],"default":首个显示名}`。
     *
     * `chars` 只放**显示名**：Legado 的芯片点击只是把显示名写进 `infoMap[title]`，
     * 显示名到取值的翻译由 [resolveWorldArgs] 在路由层做——这样 Legado 侧一行都不用改。
     */
    fun exploreUrlJson(config: XbsSourceConfig): String? {
        val ui = build(config) ?: return null
        val array = JsonArray()
        ui.categories.forEach { label ->
            array.add(JsonObject().apply {
                addProperty("title", label)
                addProperty("url", categoryUrl(label))
                addProperty("type", "url")
            })
        }
        ui.filterGroups.forEach { group ->
            array.add(JsonObject().apply {
                addProperty("title", group.key)
                // 必须是 `select` 而不是 `text`：`text` 在发现页里是**自由输入框**
                // （`ExploreKindsContent.kt` 的 `Type.text -> ExploreKindTextField`），
                // 用户得自己把「完结」两个字打进去；`select` 才会把 `chars` 渲染成候选。
                addProperty("type", "select")
                add("chars", JsonArray().apply { group.items.forEach { add(it.first) } })
                group.items.firstOrNull()?.let { addProperty("default", it.first) }
            })
        }
        return array.toString()
    }

    /** 分类名 → 伪协议 URL。 */
    fun categoryUrl(label: String): String =
        CATEGORY_SCHEME + URLEncoder.encode(label, "UTF-8")

    /**
     * 从伪协议 URL 里取回分类名；不是分类 URL 返回 `null`。
     *
     * 兼容带尾巴的写法（`xbs-bookworld://玄幻/2` 或 query 串）：只取第一段路径，
     * 因为发现页翻页用的是 `exploreBookAwait` 的 `page` 参数，不靠 url 自带页码。
     */
    fun categoryOf(url: String): String? {
        if (!url.startsWith(CATEGORY_SCHEME)) return null
        val raw = url.removePrefix(CATEGORY_SCHEME)
        val head = raw.substringBefore('/').substringBefore('?')
        if (head.isEmpty()) return null
        return runCatching { URLDecoder.decode(head, "UTF-8") }.getOrDefault(head)
    }

    /**
     * 解析 `moreKeys.requestFilters` 原文。两种真实写法都要认：
     *
     * 1. 行式（95txt / wcshuba）：首行是组名，其余每行 `显示名::取值`；
     * 2. JSON 数组（cuoceng）：`[{"key":"category","items":[{"title":"玄幻","value":"6b09…"}]}]`，
     *    也接受对象写法 `{"组名":{"显示名":"取值"}}`。
     *
     * 首行若自己就带 `::`（没有组名行），组名回落 `category` —— 这是原版编辑器的默认写法。
     */
    fun parseRequestFilters(raw: String?): List<FilterGroup> {
        val text = raw?.replace("\r\n", "\n")?.replace('\r', '\n')?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        if (text.startsWith("[") || text.startsWith("{")) {
            val parsed = parseJsonFilters(text)
            if (parsed.isNotEmpty()) return parsed
        }
        return parseLineFilters(text)
    }

    /**
     * 把用户的芯片选择翻成内核参数。
     *
     * - `filterValue`：分类组里**该分类名**对应的取值（95txt 玄幻 → `1`）；分类组不存在时为 `null`
     *   （书旗这类「一个分类一个写死 URL」的源正好不需要它）；
     * - `filters`：其余组的选择，键是组名、值是源里声明的取值。空/映射不到的一律不传，
     *   避免 `params.filters.xxx` 取到空串把 URL 拼坏。
     */
    fun resolveWorldArgs(
        ui: WorldUi,
        categoryLabel: String,
        chosen: Map<String, String?>,
    ): ResolvedArgs {
        val categoryGroup = ui.categoryGroup
        val chosenCategory = categoryGroup?.let { chosen[it.key] }?.takeIf { it.isNotBlank() }
        val effectiveCategory = chosenCategory ?: categoryLabel
        val filterValue = categoryGroup
            ?.items
            ?.firstOrNull { it.first == effectiveCategory }
            ?.second
            ?.takeIf { it.isNotBlank() }
        val filters = LinkedHashMap<String, String>(ui.filterGroups.size)
        val knownKeys = HashSet<String>(ui.filterGroups.size)
        ui.filterGroups.forEach { group ->
            knownKeys.add(group.key)
            val label = chosen[group.key]?.takeIf { it.isNotBlank() } ?: group.items.firstOrNull()?.first
            val value = group.items.firstOrNull { it.first == label }?.second
            if (!value.isNullOrBlank()) filters[group.key] = value
        }
        // `chosen` 里认得、但这一版源里已经没有的组，按**原值**透传。
        //
        // `exploreInfoMap` 是**按 sourceUrl 持久化**的：源更新过（筛选组被改名/删掉）之后，
        // map 里仍会留着上一版的选择。全部丢掉的话，用户的筛选会静默失效；
        // 全部透传又可能把显示名当取值塞进 URL。折中：这一版认得的组一律**翻成取值**，
        // 认不得的原样带上 —— 认不得说明我们没有映射表，原值就是用户当时存的那个字符串。
        val categoryKey = categoryGroup?.key
        chosen.forEach { (key, label) ->
            if (key in knownKeys || key == categoryKey) return@forEach
            if (!label.isNullOrBlank()) filters[key] = label
        }
        return ResolvedArgs(filterValue = filterValue, filters = filters)
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    /**
     * 判某组是不是「分类选择器」：它的候选项覆盖了全部分类名。
     *
     * 用「覆盖」而不是「完全相等」：语料里出现过分类组多一项「全部」的写法
     * （`全部::0`），完全相等会把它判成普通筛选组，用户就会看到两组重复的分类芯片。
     */
    private fun isCategorySelector(group: FilterGroup, categories: List<String>): Boolean {
        if (group.key.equals("category", ignoreCase = true) || group.key == "分类") return true
        val labels = group.items.mapTo(HashSet()) { it.first }
        return categories.all { it in labels }
    }

    private fun parseLineFilters(text: String): List<FilterGroup> {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()
        var groupKey = "category"
        var body = lines
        if (!lines.first().contains("::")) {
            groupKey = lines.first()
            body = lines.drop(1)
        }
        val items = body.mapNotNull { line ->
            val index = line.indexOf("::")
            if (index <= 0) return@mapNotNull null
            val label = line.substring(0, index).trim()
            val value = line.substring(index + 2).trim()
            if (label.isEmpty() || value.isEmpty()) null else label to value
        }
        if (items.isEmpty()) return emptyList()
        return listOf(FilterGroup(groupKey, items))
    }

    private fun parseJsonFilters(text: String): List<FilterGroup> {
        val root = runCatching { JsonParser.parseString(text) }.getOrNull() ?: return emptyList()
        return when {
            root.isJsonArray -> root.asJsonArray.mapNotNull { element ->
                val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val key = obj.stringOrNull("key") ?: obj.stringOrNull("title") ?: return@mapNotNull null
                val itemArray = obj.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: return@mapNotNull null
                val items = itemArray.mapNotNull { item ->
                    val itemObj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val title = itemObj.stringOrNull("title") ?: itemObj.stringOrNull("name")
                        ?: return@mapNotNull null
                    val value = itemObj.stringOrNull("value") ?: itemObj.stringOrNull("id") ?: title
                    if (title.isEmpty()) null else title to value
                }
                if (items.isEmpty()) null else FilterGroup(key, items)
            }

            root.isJsonObject -> root.asJsonObject.entrySet().mapNotNull { (key, element) ->
                val itemsObj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val items = itemsObj.entrySet().mapNotNull { (label, value) ->
                    val text = if (value.isJsonPrimitive) value.asString else null
                    if (text.isNullOrBlank()) null else label to text
                }
                if (items.isEmpty()) null else FilterGroup(key, items)
            }

            else -> emptyList()
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val element = get(key) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        if (!primitive.isString) return null
        return primitive.asString.trim().takeIf { it.isNotEmpty() }
    }
}
