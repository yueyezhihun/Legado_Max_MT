package io.legado.app.model.xbs.parse

/**
 * 上下文锚定改写：把「香色语义的 XPath」改写成「标准 XPath 1.0」。
 *
 * ## 为什么需要它（这是本层唯一的实质兼容层）
 *
 * XPath 1.0 规定：表达式以 `//` 开头时，等价于 `/descendant-or-self::node()/`，
 * **恒从文档根**开始，与上下文节点无关。而香色闺阁在**元素**上求值子规则时，
 * `//` 是**相对该元素**的（等价于 `.//`）。
 *
 * 三条独立证据（详见 `analysis/12-xbs-xpath-diff.md` §D1）：
 * 1. 真实源这么写：`list = //ul//a[@rel='chapter']` + `title = //text()`，
 *    若 `//` 绝对，每条章节标题都会变成「全页所有文本」；
 * 2. 工程规范 `XBS_JSON_CODING_RULES.md` 第 677/679 行：子字段统一用 `//`，
 *    **禁止**在 list 子字段用 `./` 或 `.//` —— 作者把 `//` 当相对写法在用；
 * 3. 规格伪码 `el.search(xpath: subRule)`：元素上直接跑原串，归一化在魔改版 TFHpple 里。
 *
 * 所以必须**前置改写**：在元素上下文里把每个顶层分支的 `//` 前缀换成 `.//`。
 *
 * ## 为什么不能用「跑完再过滤结果」的后置补丁
 *
 * 后置只能筛「是不是本元素的后代」，但 `[1]` / `[last()]` 在筛选之前就已经按
 * **全文编号**算完了：`.//dd[1]` 是「每个父节点下的第一个 dd」，
 * 而「全文 `//dd[1]` 再筛」是「全文第一个 dd」。**前置改写保住谓词语义，后置保不住。**
 *
 * ## 改写要绕开的三个坑
 *
 * - 引号里的 `//` 不能动：`contains(@href,'//x')` 这类字面量里有斜杠；
 * - union `a | b` 的**每一支**都要改（并集里的绝对分支各自锚定）；
 * - 单斜杠 `/html/body/div` 是显式绝对路径，**保持原意**不动。
 *
 * 本对象是纯函数、无状态，可单测。
 */
object XbsAnchoring {

    /**
     * 把 [expr] 改写成「以当前节点为根」的等价表达式。
     *
     * 只把**顶层分支开头**的 `//` 换成 `.//`，其余原样返回；
     * 文档上下文（`XbsDocument`）不该调用本方法。
     */
    fun childScoped(expr: String): String {
        val trimmed = expr.trim()
        if (trimmed.isEmpty()) return expr
        val branches = splitTopLevelUnion(trimmed)
        if (branches.size == 1) return scopeBranch(trimmed)
        return branches.joinToString(separator = "|") { scopeBranch(it) }
    }

    /**
     * 按**顶层** `|` 切分并集，跳过引号内与方括号/圆括号内的竖线。
     *
     * 正则里的 `a|b`（源作者有时把正则直接写进规则）也因此不会被误切，
     * 因为正则通常整体落在 `@js:` 段里，不会走到本层；这里只做防御。
     */
    private fun splitTopLevelUnion(expr: String): List<String> {
        val parts = ArrayList<String>(2)
        val buffer = StringBuilder(expr.length)
        var quote: Char? = null
        var brackets = 0
        var parens = 0
        for (c in expr) {
            if (quote != null) {
                buffer.append(c)
                if (c == quote) quote = null
                continue
            }
            when (c) {
                '\'', '"' -> {
                    quote = c
                    buffer.append(c)
                }

                '[' -> {
                    brackets++
                    buffer.append(c)
                }

                ']' -> {
                    if (brackets > 0) brackets--
                    buffer.append(c)
                }

                '(' -> {
                    parens++
                    buffer.append(c)
                }

                ')' -> {
                    if (parens > 0) parens--
                    buffer.append(c)
                }

                '|' -> if (brackets == 0 && parens == 0) {
                    parts.add(buffer.toString())
                    buffer.setLength(0)
                } else {
                    buffer.append(c)
                }

                else -> buffer.append(c)
            }
        }
        parts.add(buffer.toString())
        return parts
    }

    private fun scopeBranch(branch: String): String {
        val trimmed = branch.trim()
        if (trimmed.isEmpty()) return trimmed
        if (!trimmed.startsWith("//")) return trimmed
        return "." + trimmed
    }
}
