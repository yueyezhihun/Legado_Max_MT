package io.legado.app.model.xbs.rule

/**
 * 一条字段规则的**语法解析**结果。执行语义由 `XbsRuleEvaluator` 负责。
 *
 * 规格来源：`STANDARREADER_2561_KERNEL_SPEC.md` §8.2（`:773-807`）。
 * 内核把一条规则（如 `//a/@href || //a/text() | @replace:http://`）拆成「指令数组」，
 * 三种指令的执行语义**完全不同**：
 *
 * | 指令 | 执行条件 | 语义 |
 * | :-- | :-- | :-- |
 * | [Path] | **仅当当前 result 为空** | 短路或（fallback）：前一个 `@path:` 有值则后续相邻段直接跳过 |
 * | [Replace] | **仅当当前 result 非空** | 串行管道：正则替换，或 `%@result` 字符串拼接 |
 * | [Js] | **无条件执行** | 终极管道，且必须是整条链的最后一段 |
 *
 * 把「怎么切」和「怎么算」分成两个类，是为了让切分能纯逻辑单测
 * （真实语料里几百处规则全部过一遍，不需要网络也不需要 HTML）。
 */
sealed interface XbsRuleCommand {

    /** `@path:<expr>`：定位取值。带 `%@result` 时先把上一步结果替换进去再寻址。 */
    data class Path(val expr: String) : XbsRuleCommand

    /**
     * `@replace:<expr>`：字符串管道。
     *
     * [expr] 有两种合法形状（存的是**去掉段首 `@replace:` 之后**的部分）：
     * 1. `替换内容@replace:目标正则` —— 正则替换（大小写不敏感）；
     *    若整段都不含内层 `@replace:`，说明替换内容为空，即**删除匹配内容**；
     * 2. `https://www.example.com%@result` —— 先把 `%@result` 换成当前值，再作**寻址/拼接**用。
     */
    data class Replace(val expr: String) : XbsRuleCommand

    /** `@js:<body>`：交给 JS 运行时，body 是原文（不裁剪、不重建，见 [XbsRuleDivider]）。 */
    data class Js(val body: String) : XbsRuleCommand
}

/**
 * 规则切分器。**这是最容易抄错、且抄错了不报错的一层**（`SPEC:773-807`）。
 *
 * ## ① 两级切分：`||` 先切，再对每段按 `|` 切
 *
 * 规格给的例子是 `"//a/@href || //a/text() | @replace:http://"`，它必须被拆成**三段**。
 * 所以真实算法是两级：
 *
 * ```
 * 1) 含 "||"  → 先按 "||" 切成「组」
 * 2) 每组：含 "|" 且含 "@js:"/"@replace:"/"%@result" 之一 → 再按 "|" 切；否则整组不切
 * 3) 不含 "||" 时：整条当一个组，走同样的第 2 步
 * ```
 *
 * 第 2 步的「且」字是**故意的保护**：XPath 1.0 的联合运算符 `//a | //b`、正则里的 `a|b`
 * 都含单竖线，只有当这一段里出现了三种管道标记之一才认为单竖线是在当管道用。
 * 于是规格里那条黄金法则自动成立：
 *
 * ```
 * //div[@class="a"] | //div[@class="b"] || @replace:foo
 *    └──────── 一组，含 "|" 但没有管道标记 → 不切 ────────┘  └─ 第二组 ─┘
 * ```
 *
 * ## ② `@js:` 吞掉后面的一切
 *
 * 一旦出现**段首**的 `@js:`，它后面的原文全部是 JS 代码 —— 于是实现里**不去切它**，
 * 而是先在原始字符串上定位那个 `@js:` 的起点，前半段正常切、后半段原样当 body。
 * 这样 JS 里写 `if (a || b)`、正则里的 `|` 都不会被误切，且 body **逐字节保留**
 * （用「切完再拼回去」的写法会顺手吃掉首尾空白，对 JS 有实际影响）。
 *
 * 代价：**`@js:` 必须是整条链的最后一段**，写在中间会把后面的指令吃掉。
 *
 * ## ③ 段首指令前缀自动补全
 *
 * ```
 * 已以 @path: / @replace: / @js: 开头  → 原样
 * 含 "@replace:" 或 "%@result"        → 视为 @replace:
 * 其它（XPath / JSONPath / 正则）      → 视为 @path:
 * ```
 *
 * ## `@js:` 第三个参数（执行器要注意，不是切分器的活）
 *
 * - 前置段已有值 → 第 3 参传 `result`；
 * - 前置段无值 **且本段是第 0 段**（规则直接以 `@js:` 开头）→ 第 3 参传**当前节点**，
 *   所以 `//@js:result.content()` 这类写法才有意义；
 * - 前置段无值 **且本段不是第 0 段** → **不追加第 3 参**，JS 里 `result === undefined`。
 *   最后这条是关键：绝不能把整个 HTML 文档误传给后置 `@js:`。
 */
object XbsRuleDivider {

    private const val SPLIT_DOUBLE = "||"
    private const val SPLIT_SINGLE = "|"

    private const val PATH_PREFIX = "@path:"
    private const val REPLACE_PREFIX = "@replace:"
    private const val JS_PREFIX = "@js:"

    /** 出现这三个标记之一，才认为单竖线是在当管道用，而不是 XPath/正则的一部分。 */
    private val PIPE_MARKERS = arrayOf(JS_PREFIX, REPLACE_PREFIX, "%@result")

    /**
     * 把一条规则拆成指令数组。
     *
     * @return 空规则返回空列表；**不做任何求值**，也不验证表达式合法性 ——
     *   非法 XPath/JSONPath 要留到执行期按 `@path:` 的「落空」语义处理，
     *   在切分阶段抛异常会让整条链连 fallback 都走不到。
     */
    fun parse(rule: String): List<XbsRuleCommand> {
        val text = rule.trim()
        if (text.isEmpty()) return emptyList()

        val jsAt = findJsSegmentStart(text)
        if (jsAt >= 0) {
            val head = text.substring(0, jsAt)
            val body = text.substring(jsAt + JS_PREFIX.length)
            return parseHead(head) + XbsRuleCommand.Js(body)
        }
        return parseHead(text)
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    private fun parseHead(text: String): List<XbsRuleCommand> {
        // head 可能带着 @js: 前面的分隔符残留（"a ||" 或 "a |"），去掉再切。
        val trimmed = text.trim().trimEnd('|').trim()
        if (trimmed.isEmpty()) return emptyList()

        val groups = if (trimmed.contains(SPLIT_DOUBLE)) {
            trimmed.split(SPLIT_DOUBLE)
        } else {
            listOf(trimmed)
        }

        val segments = ArrayList<String>()
        for (group in groups) {
            segments.addAll(splitBySinglePipe(group.trim()))
        }
        // 真实源的链尾常带分隔符：`"…/@href||@js:…"` 在被 `@js:` 截断后，head 是以 `"||"` 结尾的，
        // 切出来会多一个空段。空段必须丢掉，否则会多出一条 `Path("")` 指令，
        // 而 `Path("")` 在求值期会「落空」，看起来无害，实际会把 `@path:` 的短路语义搅乱。
        return segments.filter { it.isNotEmpty() }.map(::normalize)
    }

    /** 组内按 `|` 切的前提：真的含 `|`，且这一段里出现了管道标记。 */
    private fun splitBySinglePipe(group: String): List<String> {
        if (!group.contains(SPLIT_SINGLE)) return listOf(group)
        if (PIPE_MARKERS.none { group.contains(it) }) return listOf(group)
        return group.split(SPLIT_SINGLE).map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** ③ 段首指令前缀自动补全。 */
    private fun normalize(segment: String): XbsRuleCommand = when {
        segment.startsWith(PATH_PREFIX) ->
            XbsRuleCommand.Path(segment.substring(PATH_PREFIX.length))

        segment.startsWith(REPLACE_PREFIX) ->
            XbsRuleCommand.Replace(segment.substring(REPLACE_PREFIX.length))

        PIPE_MARKERS.any { segment.contains(it) } ->
            XbsRuleCommand.Replace(segment)

        else -> XbsRuleCommand.Path(segment)
    }

    /**
     * 找「段首 `@js:`」的位置；没有返回 -1。
     *
     * 段首的判定：`@js:` 前面跳过空白后**要么是字符串开头，要么紧邻 `|`**
     * （`|` 或 `||` 的第二个字符都满足）。这样 `@replace:x@js:y` 里那个「不是段首」的
     * `@js:` 不会被误当成终极管道。
     */
    private fun findJsSegmentStart(text: String): Int {
        var searchFrom = 0
        while (true) {
            val at = text.indexOf(JS_PREFIX, searchFrom)
            if (at < 0) return -1
            var cursor = at - 1
            while (cursor >= 0 && text[cursor].isWhitespace()) cursor--
            if (cursor < 0 || text[cursor] == '|') return at
            searchFrom = at + JS_PREFIX.length
        }
    }
}
