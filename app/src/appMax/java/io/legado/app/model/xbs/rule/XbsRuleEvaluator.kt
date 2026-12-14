package io.legado.app.model.xbs.rule

import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsJsParams
import io.legado.app.model.xbs.contract.XbsJsResult
import io.legado.app.model.xbs.contract.XbsJsRuntime
import io.legado.app.model.xbs.contract.XbsNode
import io.legado.app.model.xbs.contract.XbsParsePhase
import io.legado.app.model.xbs.contract.XbsSection
import io.legado.app.model.xbs.contract.XbsSelectorExecutor
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

/**
 * 规则求值器：把一个节点 + 一条规则原文，算出字段值。
 *
 * 三个依赖都只是契约（[XbsSelectorExecutor] / [XbsJsRuntime] / [XbsSection]），
 * 所以本类**完全不认识 jsoup、Rhino、Gson 以外的任何实现**，可以用假实现做纯 JVM 单测。
 *
 * ## 执行循环（`STANDARREADER_2561_KERNEL_SPEC.md:800-807`）
 *
 * 维护一个 `result`，按 [XbsRuleDivider] 切出的指令顺序执行：
 *
 * | 指令 | 执行条件 | 效果 |
 * | :-- | :-- | :-- |
 * | `@path:` | **仅当 result 为空** | 短路或。求值落空（空串/空列表）时把 result 复位成空，好让下一个 `@path:` 继续试 |
 * | `@replace:` | **仅当 result 非空** | 串行管道（正则替换 / `%@result` 拼接） |
 * | `@js:` | **无条件** | 终极管道；第 3 参规则见下 |
 *
 * 「`@path:` 只在空时执行」是 fallback 语义的全部秘密：`//a/@href || //meta/@content`
 * 在第一个命中时第二个**根本不会执行**，而不是「先算两个再挑一个」——
 * 后者的差别在网络/性能上不明显，但当第二个 `@path:` 本身会抛异常时就是「能跑」和「报错」的差别。
 *
 * ## `@js:` 的第 3 个参数（最容易错的一处）
 *
 * - result 非空 → 传 result；
 * - result 为空 **且是第 0 段** → 传**当前节点**（所以 `//@js:return result.content()` 合法）；
 * - result 为空 **且不是第 0 段** → **不传第 3 参**（JS 里 `result === undefined`）。
 *
 * 最后一条尤其要命：后置 `@js:` 拿到整个 HTML 文档会让它「猜出」一个看起来像模像样的值，
 * 于是错误被埋进数据里而不是抛出。
 *
 * ## XPath 的 `//` 语义不在本类处理
 *
 * T3 的 `analysis/12-xbs-xpath-diff.md` §D1 已确认：香色的元素上下文里 `//dt/a`
 * **等价于 `.//dt/a`**（相对该元素），与 XPath 1.0 规范里 `//` 恒从文档根开始**不同**。
 * 这是解析层的「前置改写」职责，[XbsNode.select] 的实现负责，本类只负责调用 ——
 * **千万别在规则层再补一次 `//` → `.//` 改写**，那会把已经相对化的路径再相对化一次。
 */
class XbsRuleEvaluator(
    private val selectors: XbsSelectorExecutor,
    private val jsRuntime: XbsJsRuntime,
    /**
     * 备用 JS 运行时（WebView/V8 逃生通道），默认 `null` = 关闭降级。
     *
     * 默认值必须是 `null`：主路（Rhino）能跑绝大多数规则，只有明确接了逃生通道的场景
     * 才该把一条 `@js:` 送进第二个引擎 —— 那里每次调用都贵得多，而且两端引擎的差异
     * 会让「同一个源在两台设备上算出不同的值」这种最难查的问题出现。
     *
     * 只认契约 [XbsJsRuntime]，本类不认识它的具体实现。
     */
    private val fallbackJsRuntime: XbsJsRuntime? = null,
) {

    /**
     * 最近一次「已降级到备用运行时」的原因，供上层写进 `XbsRunReport.jsFallbackReason`。
     *
     * `@Volatile`：一次动作的求值可能落在不同线程（协程调度），上层读完即清。
     */
    @Volatile
    private var fallbackReason: String? = null

    /**
     * 读走并清空降级原因；没有降级过返回 `null`。
     *
     * **读后清空**是刻意的：上层在一段动作结束后取一次就够了，若不清空，下一段动作
     * 会继承上一段的「降级过」标记，用户看到的是一个早已修好的告警。
     * 一次动作里多次降级只保留**第一条** —— 真正要传达的信息是「这个源在 Rhino 上跑不完整」，
     * 而不是逐条列举哪几条规则走了慢路径。
     */
    fun consumeFallbackReason(): String? {
        val reason = fallbackReason ?: return null
        fallbackReason = null
        return reason
    }

    /**
     * 求值一条规则。
     *
     * @param root 本次解析所属的文档根。**只为了取 [XbsDocument.isJson]**：
     *   契约把该判别放在 `XbsDocument` 而非 `XbsNode`（列表项是普通元素节点，答不了这个问题），
     *   所以由调用方把文档传下来，比给每个节点各带一份布尔值可靠。
     * @param node 求值上下文节点（列表项、详情页节点或根文档本身）。
     * @param rule 规则原文（未切分）。
     * @param section 当前动作段，`@js:` 的 `config` 与 `removeHtmlKeys` 从它取。
     * @param params 现有参数；本方法只会替换其中的 `result`。
     * @param phase 解析阶段，决定是否清洗 HTML（见 [XbsNormalRuleKeys.shouldRemoveHtml]）。
     * @param key 当前规则键名（`bookName` / `list` / `content` …）。**不是装饰参数**：
     *   `@path:` 命中后怎么归一完全取决于它 —— `list` 返回节点数组、
     *   `content` 走「剥标签 + `&amp;` 还原」、属性步取属性值、其余取文本或原文。
     *   留空表示「按普通字段处理」。
     */
    suspend fun evaluate(
        root: XbsDocument,
        node: XbsNode,
        rule: String,
        section: XbsSection,
        params: XbsJsParams,
        phase: XbsParsePhase = XbsParsePhase.Parse1,
        key: String = "",
    ): Any? {
        val commands = XbsRuleDivider.parse(rule)
        if (commands.isEmpty()) return null

        var result: Any? = null
        commands.forEachIndexed { index, command ->
            when (command) {
                is XbsRuleCommand.Path -> {
                    if (isEmptyResult(result)) {
                        val resolved = resolvePath(root, node, command.expr, result, key, section, phase)
                        result = if (isEmptyResult(resolved)) null else resolved
                    }
                }

                is XbsRuleCommand.Replace -> {
                    if (result != null) {
                        result = applyReplace(result, command.expr)
                    }
                }

                is XbsRuleCommand.Js -> {
                    result = runJs(node, command.body, section, params, result, index, key)
                }
            }
        }
        return result
    }

    // ── 各指令实现 ───────────────────────────────────────────────────────

    /**
     * 取一个字段的最终文本 —— **M2 正文链路的主入口**。
     *
     * 两件事，顺序不能换：
     * 1. 用 `section.rule(key)` 取规则原文（动作段 > 源根；没有就是空串）；
     * 2. 走 [evaluate] 的指令链，并把 `key` 一路带下去 —— **归一在 path 阶段就完成**。
     *
     * 为什么要在这里把 `key` 传下去、而不是让调用方自己判：调用方拿到的是「已经算完的字符串」，
     * 它没有 `section`、也没有 `phase`，一旦让它猜，就会出现「列表页剥了、正文没剥」这种
     * 只在某些源上暴露的差异。
     *
     * @return 永不为 `null`；规则缺失 / 求值落空时是空串。
     *
     * **本方法不再自己剥 HTML**：归一（`list` 返回节点 / 属性取值 / 正文剥标签 / 其余取
     * `text()` 或 `raw()`）已经在 [resolvePath] 里按「path 命中就当场归一」完成。
     * 这里再 strip 一次是双重清洗：第 1 步会把 `&lt;` 还原成 `<`，第二次清洗就会把它当标签删掉，
     * 正文里那些本该保留的字面量会静默消失。
     */
    suspend fun evaluateField(
        root: XbsDocument,
        node: XbsNode,
        key: String,
        section: XbsSection,
        params: XbsJsParams,
        phase: XbsParsePhase,
    ): String {
        val rule = section.rule(key)
        if (rule.isNullOrBlank()) return ""
        return textOf(evaluate(root, node, rule, section, params, phase, key))
    }

    /**
     * 正文的便捷入口：等价于 `evaluateField(..., key = content, ...)`。
     *
     * 默认 [XbsParsePhase.Parse2] —— 正文**必须**在清洗之后再交给排版，
     * 否则读者看到的是满屏 `<br>`。`Parse1` 只用于「正文里还要再抠一次数据」的源。
     */
    suspend fun evaluateContent(
        root: XbsDocument,
        node: XbsNode,
        section: XbsSection,
        params: XbsJsParams,
        phase: XbsParsePhase = XbsParsePhase.Parse2,
    ): String = evaluateField(
        root = root,
        node = node,
        key = XbsNormalRuleKeys.CONTENT,
        section = section,
        params = params,
        phase = phase,
    )

    /**
     * 正文/目录的分页「下一页」。
     *
     * 只做取值与规范化（空白 → `null`），**判断题留给 T4 的 `XbsPagination`**：
     * 以 `#` 开头的伪链接要原样返回，让聚合层按 `HashSentinel` 终止 ——
     * 规则层如果自己把 `#` 吃掉，聚合层就再也分不清「没有下一页」和「本页是尾页伪链接」。
     */
    suspend fun evaluateNextPageUrl(
        root: XbsDocument,
        node: XbsNode,
        section: XbsSection,
        params: XbsJsParams,
    ): String? {
        val rule = section.rule(XbsNormalRuleKeys.NEXT_PAGE_URL)
        if (rule.isNullOrBlank()) return null
        val text = textOf(
            evaluate(
                root = root,
                node = node,
                rule = rule,
                section = section,
                params = params,
                phase = XbsParsePhase.Parse1,
                key = XbsNormalRuleKeys.NEXT_PAGE_URL,
            )
        )
        return text.ifBlank { null }
    }

    /**
     * 跑 `JSParser` —— 香色的「parse1 结束之后，用一个 JS 函数重排整页」。
     *
     * 语义照 `Parse/XBSResponseParser.swift:43-51`：**parse1 的结果作为第 3 参**，
     * 脚本的返回值**取代** parse1（可以是字典，也可以是字符串）。
     *
     * @param parse1 类型是 `Any?` 而不是 Map，因为两种来源不同：
     *   配了字段规则 / `list` / `content` 时是「按 23 键求值出的字典」；
     *   一条规则都没配时是**原始响应文本**（`SPEC:915`，`list: '|'` 的源就靠脚本自己解析整段文本）。
     * @param params **同一个** params 实例的数据：脚本要读 `params.keyWord` / `params.pageIndex` /
     *   `params.nativeTool.setCache`（番茄 searchBook 真在用），所以这里只替换 `result`，
     *   绝不新建一个「只含 result」的 params —— 那样前半页脚本会全部退化成 `undefined`。
     * @return 脚本返回值；`null` 表示**没有 JSParser 规则**（或脚本返回了空值），
     *   调用方此时保持 parse1 不变。有规则但脚本明确返回 `null` 时也走这条，
     *   因为「后处理返回空」对调用方没有可用信息，保留 parse1 至少能给出空列表而不是崩。
     */
    suspend fun evaluateJsParser(
        section: XbsSection,
        params: XbsJsParams,
        parse1: Any?,
    ): Any? {
        val rule = section.rule(XbsNormalRuleKeys.JS_PARSER)
        if (rule.isNullOrBlank()) return null
        val body = XbsJsParser.prepare(rule)
        if (body.isEmpty()) return null
        val callParams = XbsJsParams(params.configJson, params.paramsJson, parse1)
        return callJs(section, body, callParams, XbsNormalRuleKeys.JS_PARSER)
    }

    /** 该动作段有没有 `JSParser`（调用方据此决定 parse1 要不要走 Parse1/原始响应）。 */
    fun hasJsParser(section: XbsSection): Boolean =
        !section.rule(XbsNormalRuleKeys.JS_PARSER).isNullOrBlank()

    /**
     * 源级自定义剥标签正则（规格 `:668`）。
     *
     * 只从**源根**读，不从动作段读：它是清洗策略而不是字段规则，
     * 一个源里各动作共用一套；按动作段覆盖只会让「同一个正文在两个入口清洗方式不同」。
     */
    private fun customTagRegex(section: XbsSection): String? =
        section.rootRule("removeHtmlRegex")?.takeIf { it.isNotBlank() }

    /**
     * 单路径求值。
     *
     * JSON 文档走斜杠/标准 JSONPath；DOM 文档走 [XbsNode.select]。
     * 判别用 [XbsDocument.isJson] —— **不要**用 `tagName()` 是否为空去猜（见契约注释）。
     */
    private fun resolvePath(
        root: XbsDocument,
        node: XbsNode,
        expr: String,
        previous: Any?,
        key: String,
        section: XbsSection,
        phase: XbsParsePhase,
    ): Any? {
        val path = substituteResult(expr, previous).trim()

        if (root.isJson) {
            if (path.isEmpty()) return null
            // 两条 JSON 轨都由 T3 的 executor 分派：`$` 开头走标准 JSONPath，
            // 否则在它内部调用 [XbsSlashJsonPath]（1-based + 越界回落首元素）。
            // 本类不自己取 JSON 原文再解析一遍 —— 那等于把 JSON 树序列化→反序列化，
            // 既浪费又要求 `raw()` 对 JSON 节点有约定。
            return selectors.jsonPath(node, path)
        }

        // 空 path：元素上下文直通当前节点（iOS `valueForPath` 的 `elements = [element]`）。
        // 根文档那条分支（取 rootElement）在契约里没有对应能力，见类尾 TODO。
        val hits: List<XbsNode> = if (path.isEmpty()) listOf(node) else node.select(path)
        if (hits.isEmpty()) return null

        // `list` 是唯一允许把「元素数组」往下传的键：它是容器定位，不是字段值。
        if (key == XbsNormalRuleKeys.LIST) return hits

        val isAttribute = path.substringAfterLast('/').startsWith("@")
        val removeHtml = XbsNormalRuleKeys.shouldRemoveHtml(key, section, phase)
        val pieces = hits.mapNotNull { hit ->
            val piece = when {
                // 属性：`//@href` 的命中是 **W3C Attr 节点**，属性节点上没有 `attributes()`
                // 可查（`XbsHtmlDocument.attributes()` 只对 Element 从 jsoup 取值，Attr 返回空表），
                // 所以查属性名恒为 null。它的 `text()` 就是属性值本身（iOS 同样取 `element.content`）。
                isAttribute -> textOf(hit)

                // 正文：**只在需要剥的相位**才剥（`shouldRemoveHtml` 对 content 在 Parse2 恒真、
                // Parse1 恒假）。Parse1 必须把原始 HTML 交出去 —— 配了 `JSParser` 的源要靠
                // `result.content` 里的标签做正则提取（`SPEC:1552` 陷阱 9），提前剥掉等于毁掉它的输入。
                key == XbsNormalRuleKeys.CONTENT && removeHtml ->
                    XbsHtmlStripper.strip(hit.raw(), customTagRegex(section)).replace("&amp;", "&")

                // 其余字段：text() 已是纯文本，**这里不再 strip**，否则会把字面量 `<` 改坏
                removeHtml -> hit.text()

                else -> hit.raw()
            }
            piece.ifEmpty { null }
        }
        if (pieces.isEmpty()) return null
        return pieces.joinToString("\n")
    }

    /**
     * 取 `list` 键命中的元素数组（**唯一返回节点而不是文本的入口**）。
     *
     * 为什么要单独开一个方法而不是让调用方自己从 [evaluate] 里强转：`list` 是容器定位，
     * 语义上就是「给我节点，我不关心文本」；而其余所有键在离开 path 阶段前**已经归一成字符串**
     * （iOS `valueForPath` 就这么做）。露出一个 `List<XbsNode>` 返回类型，
     * 调用方就不可能再把节点误塞进 `@js` 的第三参。
     */
    suspend fun evaluateNodes(
        root: XbsDocument,
        node: XbsNode,
        rule: String,
        section: XbsSection,
        params: XbsJsParams,
    ): List<XbsNode> {
        val value = evaluate(
            root = root,
            node = node,
            rule = rule,
            section = section,
            params = params,
            phase = XbsParsePhase.Parse1,
            key = XbsNormalRuleKeys.LIST,
        )
        return when (value) {
            null -> emptyList()
            is XbsNode -> listOf(value)
            is List<*> -> value.filterIsInstance<XbsNode>()
            else -> emptyList()
        }
    }

    /**
     * 把求值结果转成文本。
     *
     * **不能直接用 [XbsSlashJsonPath.asText]**：DOM 轨的路径结果可能是 `XbsNode` 或其列表，
     * `asText` 走到 `else` 分支会打印成 `Foo$fakeNode$1@1a2b3c` —— 正确结果是它的 `text()`。
     * 页面规则里 `//div||@replace:\s` 这种写法极多，错了就是整列书名变成对象地址。
     */
    private fun textOf(value: Any?): String = when (value) {
        null -> ""
        is XbsNode -> value.text()
        is List<*> -> value.joinToString("\n") { textOf(it) }
        else -> XbsSlashJsonPath.asText(value)
    }

    /**
     * 字符串管道。
     *
     * 三种形状：`替换内容@replace:目标正则`、`目标正则`（删除匹配）、`…%@result…`（拼接）。
     * 正则替换大小写不敏感（规格 `NSRegularExpressionCaseInsensitive`）。
     */
    private fun applyReplace(previous: Any?, expr: String): Any? {
        val text = textOf(previous)
        val inner = expr.indexOf(REPLACE_TOKEN)
        if (inner >= 0) {
            val replacement = expr.substring(0, inner)
            val pattern = expr.substring(inner + REPLACE_TOKEN.length)
            return replaceIgnoreCase(text, pattern, replacement)
        }
        if (expr.contains(RESULT_TOKEN)) {
            return expr.replace(RESULT_TOKEN, text)
        }
        return replaceIgnoreCase(text, expr, "")
    }

    private suspend fun runJs(
        node: XbsNode,
        body: String,
        section: XbsSection,
        params: XbsJsParams,
        previous: Any?,
        index: Int,
        key: String,
    ): Any? {
        val third = when {
            previous != null -> previous
            index == 0 -> node
            else -> null // 约定：null 表示「第 3 参不传」，由 JS 运行时物化成 undefined
        }
        return callJs(section, body, XbsJsParams(params.configJson, params.paramsJson, third), key)
    }

    /**
     * 真正调一次脚本（含 [fallbackJsRuntime] 降级）。
     *
     * 抽出来是因为 `JSParser` 与字段 `@js:` 用的是**同一套**降级语义：主运行时说
     * 「这条规则我跑不了」就交给 V8 重跑，脚本自己抛错则原样上抛。分两份实现的话，
     * 「JSParser 走不走逃生通道」会变成第二个要维护的分支，迟早与字段规则不一致。
     */
    private suspend fun callJs(
        section: XbsSection,
        body: String,
        callParams: XbsJsParams,
        key: String,
    ): Any? {
        val functionName = jsFunctionName(section, body)

        val unsupported = when (val primary = jsRuntime.evalRule(functionName, body, callParams)) {
            is XbsJsResult.Value -> return primary.value
            // **只有 `Unsupported` 才是降级信号**。脚本自己 throw 是源的问题，
            // 换 V8 跑一样错，那种异常在主运行时调用处就抛出去了，不会走到这里。
            is XbsJsResult.Unsupported -> primary
        }

        // 没有备用运行时：与引入降级之前**逐字节一致**（reason 原样上抛）。
        val fallback = fallbackJsRuntime
            ?: throw XbsJsFallbackRequiredException(unsupported.reason)

        val retry = try {
            fallback.evalRule(functionName, body, callParams)
        } catch (e: CancellationException) {
            throw e // 取消不是失败，绝不能包成「两条路都不支持」
        } catch (e: Throwable) {
            throw XbsJsFallbackRequiredException(
                "主运行时与备用运行时都不支持：「$key」" +
                    "主=${unsupported.reason}；备用=${e.message ?: e.javaClass.simpleName}"
            )
        }
        return when (retry) {
            is XbsJsResult.Value -> {
                recordFallbackReason(key, unsupported.reason)
                retry.value
            }

            // 两条路都不行时，**两边的原因都要带上**：只报主运行时的，
            // 用户分不清「引擎不支持」和「脚本本身写错」，也就不知道该换源还是升级 App。
            is XbsJsResult.Unsupported -> throw XbsJsFallbackRequiredException(
                "主运行时与备用运行时都不支持：「$key」" +
                    "主=${unsupported.reason}；备用=${retry.reason}"
            )
        }
    }

    /** 只记第一条：一次动作里多次降级，用户需要知道的是「这个源在 Rhino 上跑不完整」。 */
    private fun recordFallbackReason(key: String, primaryReason: String) {
        if (fallbackReason != null) return
        val label = key.ifEmpty { "?" }
        fallbackReason =
            "「$label」在 Rhino 侧不受支持（原因：${primaryReason.take(80)}），已改用 V8 执行"
    }

    // ── 工具 ────────────────────────────────────────────────────────────

    private fun substituteResult(expr: String, previous: Any?): String =
        if (previous == null || !expr.contains(RESULT_TOKEN)) {
            expr
        } else {
            expr.replace(RESULT_TOKEN, textOf(previous))
        }

    private fun replaceIgnoreCase(text: String, pattern: String, replacement: String): String {
        if (pattern.isEmpty()) return text
        return runCatching {
            // 必须用 lambda 形式：`Regex.replace(input, replacement)` 会把 replacement 里的 `$`
            // 当成分组引用，而香色的替换内容常是带 `$` 的 URL 片段，会静默改坏结果。
            Regex(pattern, RegexOption.IGNORE_CASE).replace(text) { replacement }
        }.getOrElse { text } // 非法正则：原样返回，不打断整条链（规格：libxml 静默不命中）
    }

    /** 「空」的判定统一放这里：`null` / 空串 / 空列表 都算空，其余算有值。 */
    private fun isEmptyResult(value: Any?): Boolean = when (value) {
        null -> true
        is String -> value.isEmpty()
        is Collection<*> -> value.isEmpty()
        is Array<*> -> value.isEmpty()
        else -> false
    }

    /**
     * `@js:` 的确定性函数名。
     *
     * 必须同时含「源」与「脚本体」两个要素（Lead 要求）：只 hash 脚本体的话，
     * 两个源里的同名脚本会撞名，排查时看到同一个名字却对应两份不同的规则。
     *
     * 用 SHA-256 前 16 个十六进制字符：碰撞概率可忽略，且名字短到能塞进日志。
     */
    private fun jsFunctionName(section: XbsSection, body: String): String {
        val sourceKey = runCatching {
            section.rootConfig().get("sourceUrl")?.asString.orEmpty()
        }.getOrDefault("")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((sourceKey + "\u0000" + body).toByteArray(Charsets.UTF_8))
        val hex = buildString(16) {
            for (i in 0 until 8) {
                val byte = digest[i].toInt() and 0xFF
                append(HEX[byte ushr 4]).append(HEX[byte and 0x0F])
            }
        }
        return "xbsJs_$hex"
    }

    private companion object {
        const val HEX = "0123456789abcdef"
        const val REPLACE_TOKEN = "@replace:"
        const val RESULT_TOKEN = "%@result"
    }
}

/**
 * `@js:` 命中了「本运行时跑不了」——调用方应把同一条规则降级到 WebView/V8 逃生通道重试
 * （见 `analysis/10-xbs-p2-runtime.md` §5 与 `XbsJsResult.Unsupported`）。
 *
 * 用异常而不是返回值，是因为它必须能穿过几层嵌套求值（列表项 → 字段 → 管道）
 * 一路上浮到动作层，而中间层没有能力处理它。**捕获它的位置只有一处**（T6 的动作流水线）。
 */
class XbsJsFallbackRequiredException(val reason: String) :
    RuntimeException("XBS 的 @js 规则需要逃生通道：$reason")

/**
 * 23 个常规字段键（`SPEC:747-760`，`_dicNormalRuleKey`）。
 *
 * 内核只认这些键：**自己发明一个键名，`parseNormalNode` 会直接忽略、不做求值**（`SPEC:769`）。
 * 想给 `@js:` 多传数据，只能借闲置键（`html` / `subTitle` / `id`）或走 `config`。
 */
object XbsNormalRuleKeys {

    val ALL: Set<String> = linkedSetOf(
        "author", "bookId", "bookName", "cat", "commentsCount", "cover", "date", "desc",
        "detailUrl", "free", "html", "id", "lastChapterTitle", "maxPage", "more", "score",
        "status", "subTitle", "title", "total", "updateTime", "url", "wordCount",
    )

    /** 结构控制键：`list` / `content` / `nextPageUrl` / `JSParser`（`SPEC:762-766`）。 */
    const val LIST = "list"
    const val CONTENT = "content"
    const val NEXT_PAGE_URL = "nextPageUrl"
    const val JS_PARSER = "JSParser"

    /**
     * 该字段本轮要不要清洗 HTML。
     *
     * 两处容易搞反：
     * 1. **`Parse1` 一律不清洗** —— `@js:` 要从原始 HTML 里抠隐藏属性/图片地址，
     *    提前剥标签等于把它的输入毁掉（`SPEC:1552` 陷阱 9）；
     * 2. **`moreKeys.removeHtmlKeys` 是「保留 HTML」的白名单**，名字起反了
     *    （`XbsSection.removeHtmlKeys()` 的 KDoc 有原文出处）。写成「这些键才清洗」会让正文变纯文本。
     */
    fun shouldRemoveHtml(key: String, section: XbsSection, phase: XbsParsePhase): Boolean {
        if (phase == XbsParsePhase.Parse1) return false
        if (key == CONTENT) return true // 正文在 Parse2 一律清洗
        return key !in section.removeHtmlKeys()
    }
}
