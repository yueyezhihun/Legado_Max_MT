package io.legado.app.model.xbs.rule

/**
 * HTML 标签剥离：香色 `-[LCCommonTool removeHtml:regex:cacheRegex:]` 的等价实现
 * （`STANDARREADER_2561_KERNEL_SPEC.md:655-672`）。
 *
 * ## 为什么必须严格照这四步、顺序不能换
 *
 * 这四步看起来像「随手清一下标签」，其实每一步都在为下一步铺路：
 *
 * 1. **`&lt;` / `&gt;` 先反转义** —— 把被转义的标签暴露成真标签，
 *    否则第 2 步的 `<br.*?>` 匹配不到 `&lt;br/&gt;`（第 2 步的正则里专门带了这两个实体形式，
 *    正是为了让「上一轮已经反转过一次」的文本也能吃到）。
 * 2. **`<p>` / `<br>` / `&#13;` → `\n`** —— 这一步是**唯一产生换行的地方**。
 *    如果先做第 3 步（剥标签），段落边界会连同标签一起消失，正文变成一整段，
 *    而下一步再想恢复换行为时已无从判断。
 * 3. **剥掉剩余标签与空白实体** —— 默认正则 `<[^>]*>|&nbsp;|&ensp;|&emsp;`，可用源级
 *    `removeHtmlRegex` 覆盖（规格 `:668`）。
 * 4. **中文引号实体还原** —— 把 `&ldquo;` / `&amp;ldquo;` 换成 `“`，`&rdquo;` / `&amp;rdquo;` 换成 `”`。
 *    放到最后是因为它们本身就是实体，第 1 步只处理尖括号，不会碰它们。
 *
 * ## 不做的事
 *
 * **不 trim、不折叠空白**。规格的 `removeHtml` 只负责上面四步，首尾空白与多余空行
 * 由各源自己的 `@js` 用 `replace(/\s+/g,' ').trim()` 处理（95txt 的每个字符串字段都这么写）。
 * 在这里顺手 trim 会让「谁的空白被谁处理」变成两处逻辑，源作者改不动。
 *
 * 纯 JVM（只用 `Regex`/`String`），可单测。
 */
object XbsHtmlStripper {

    /** 规格 `:668` 的默认剥标签正则（源级 `removeHtmlRegex` 未配置时使用）。 */
    const val DEFAULT_TAG_REGEX = "<[^>]*>|&nbsp;|&ensp;|&emsp;"

    /**
     * 第 2 步：段落与换行标签 → `\n`。
     *
     * 规格原文就是 `<p.*?>|<br.*?>|&lt;br/&gt;|&lt;br&gt;|&#13;`，不区分大小写、
     * 使用惰性匹配（`.*?` 不能写成贪婪，否则 `<p>a</p><p>b</p>` 会被当成一个匹配整体）。
     */
    private val PARAGRAPH_REGEX = Regex(
        "<p.*?>|<br.*?>|&lt;br/&gt;|&lt;br&gt;|&#13;",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 执行完整的四步清洗。
     *
     * @param raw 待清洗文本（通常是 `chapterContent.content` 的 XPath 结果或 `@js` 的返回）。
     * @param customTagRegex 源级自定义剥标签正则；空白或 `null` 时用 [DEFAULT_TAG_REGEX]。
     * @return 清洗后的文本，**不 trim**。
     */
    fun strip(raw: String, customTagRegex: String? = null): String {
        if (raw.isEmpty()) return raw

        // 第 1 步：尖括号实体反转义，让被转义的标签暴露出来
        var text = raw.replace("&lt;", "<").replace("&gt;", ">")

        // 第 2 步：段落/换行标签 → 换行符（唯一产生 \n 的地方）
        text = PARAGRAPH_REGEX.replace(text, "\n")

        // 第 3 步：剥掉剩余标签与空白实体
        val tagRegex = customTagRegex?.takeIf { it.isNotBlank() } ?: DEFAULT_TAG_REGEX
        text = runCatching {
            Regex(tagRegex, RegexOption.IGNORE_CASE).replace(text, "")
        }.getOrDefault(text) // 自定义正则非法时不剥标签，也不打断正文

        // 第 4 步：中文引号实体还原
        text = text
            .replace("&ldquo;", "\u201c")
            .replace("&amp;ldquo;", "\u201c")
            .replace("&rdquo;", "\u201d")
            .replace("&amp;rdquo;", "\u201d")

        return text
    }
}
