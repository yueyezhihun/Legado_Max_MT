package io.legado.app.model.xbs.parse

import org.jsoup.nodes.Comment
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document as JsoupDocument
import org.jsoup.nodes.Element as JsoupElement
import org.jsoup.nodes.Node as JsoupNode
import org.jsoup.nodes.TextNode
import java.util.IdentityHashMap
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathExpression
import javax.xml.xpath.XPathFactory
import org.w3c.dom.Document
import org.w3c.dom.Node

/**
 * jsoup 树到 W3C DOM 的镜像，以及建立在它上面的 JAXP XPath 求值。
 *
 * ## 为什么中间要过一层 W3C DOM
 *
 * 香色用 libxml2 的 XPath 1.0，而 JsoupXpath 只是 XPath 1.0 的**子集**，
 * 且把结果降维成它自己的 `JXNode`。JAXP（`javax.xml.xpath`）是完整的 1.0 实现，
 * 轴、函数、`position()` 语义全部与 libxml2 一致 —— 差异从「十几个函数逐条补」
 * 降成「零」（见 `analysis/12-xbs-xpath-diff.md` §2.1）。
 *
 * 代价就是这层镜像：jsoup 负责 HTML 容错解析（它的恢复能力比 libxml2 强），
 * W3C DOM 负责给 JAXP 提供标准节点。
 *
 * ## 一个必须钉死的细节：`namespaceAware = false`
 *
 * HTML 没有命名空间。若 DocumentBuilder 开了 `namespaceAware`，元素会被认为属于
 * XHTML 命名空间，而 XPath 1.0 里**无前缀的 name test 只匹配「无命名空间」的元素**
 * ⇒ `//div` 会全部落空，现象是「所有源都解析出空」。单测 `XbsHtmlParseTest` 钉住了这点。
 *
 * ## 第二个坑：W3C 的 `Document` 不是「什么都装得下」
 *
 * DOM 规定 `Document` 的子节点只能是**一个元素**加上注释 / PI / DTD：
 * 文本节点、以及第二个元素都会被拒绝（`HIERARCHY_REQUEST_ERR`）。
 * 而 jsoup 在真实响应上确实可能把**文档层的非元素节点**留给我（响应开头多一个换行
 * 或 BOM、`</html>` 之后的游离内容等）。所以镜像分两阶段：
 * **文档层只接受元素**，其它节点先攒着，等根元素建好之后再挂到根元素下。
 * 这样这类节点不可能再落在 `Document` 之下，也不会因为一棵异常页面丢掉整次解析。
 *
 * 反过来也要说明代价：被延后的节点在树里会落到根元素**末尾**而不是原位置。
 * 真实站点的正常页面不会产生这种节点（jsoup 已把它们归一进 body），
 * 所以这属于「坏页面也不炸」的兜底，不是常规路径。
 *
 * ## 内存
 *
 * 同一份页面会同时存在 jsoup 树与 W3C 树（约 2~3 倍内存）。P2 先按正确性优先；
 * 若真机上目录页出现内存压力，P3 可改成「只建 W3C 树 + 惰性回取 jsoup 节点」。
 */
internal object XbsXPath {

    /** 编译缓存上限。规则串高度重复（同一模板在 bookWorld 里复制几十份），缓存收益明显。 */
    private const val CACHE_LIMIT = 512

    /** 单例工厂：`XPathFactory` 本身无状态，可复用。 */
    private val factory: XPathFactory by lazy { XPathFactory.newInstance() }

    /** 编译结果**按线程**缓存：`XPathExpression` 不保证线程安全，共享会随机炸。 */
    private val compiledCache: ThreadLocal<HashMap<String, XPathExpression>> =
        ThreadLocal.withInitial { HashMap<String, XPathExpression>(32) }

    /**
     * 在 [context] 上求值，返回命中的节点列表（**不返回 null**）。
     *
     * 表达式非法、变量未绑定、求值抛异常一律吞成空列表：
     * iOS 侧遇到坏表达式同样是「静默不命中」，若这里抛异常，一条坏规则会炸掉整个 Action。
     */
    fun select(context: Node, expr: String): List<Node> {
        if (expr.isBlank()) return emptyList()
        val compiled = compile(expr) ?: return emptyList()
        return try {
            val nodes = compiled.evaluate(context, XPathConstants.NODESET) as? org.w3c.dom.NodeList
                ?: return emptyList()
            val result = ArrayList<Node>(nodes.length)
            for (i in 0 until nodes.length) {
                nodes.item(i)?.let { result.add(it) }
            }
            result
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun compile(expr: String): XPathExpression? {
        val cache: HashMap<String, XPathExpression> = compiledCache.get()
        cache[expr]?.let { return it }
        val compiled = try {
            factory.newXPath().compile(expr)
        } catch (e: Exception) {
            return null
        }
        if (cache.size >= CACHE_LIMIT) cache.clear()
        cache[expr] = compiled
        return compiled
    }
}

/**
 * jsoup 树 → W3C DOM 的镜像器。
 *
 * 只镜像 XPath 需要的东西：元素（含属性）、文本、`script`/`style` 的数据节点、注释。
 * 文档类型跳过：`xmlNodeGetContent` 本来也不算它，
 * 而语料里没有任何一条规则用 `comment()` / `processing-instruction()`。
 *
 * 每次解析都新建 Mirror（**不做 thread-local 复用**）：DOM 节点带父指针，
 * 复用会让上一次解析的父指针污染这一次。
 */
internal object XbsW3cDom {

    /** 递归深度上限，纯防御（真实页面极少超过 100 层）。 */
    private const val MAX_DEPTH = 256

    /** 合法元素名：字母或下划线开头，后续字母/数字/下划线/点/连字符。 */
    private val ELEMENT_NAME = Regex("^[A-Za-z_][A-Za-z0-9_.-]*$")

    /** 合法属性名：多允许一个冒号（`xml:lang` 这类）。 */
    private val ATTRIBUTE_NAME = Regex("^[A-Za-z_][A-Za-z0-9_.:-]*$")

    /**
     * 镜像结果：W3C 文档 + 「W3C 节点 → jsoup 节点」的反查表。
     *
     * 反查表必须用 `IdentityHashMap`：DOM 节点的 `equals` 由实现自由定义，
     * 用普通 `HashMap` 可能把两个不同元素算成一个。
     */
    class Mirror(
        val document: Document,
        val jsoupByW3c: IdentityHashMap<Node, JsoupNode>,
    )

    fun mirror(source: JsoupDocument): Mirror {
        val document = newDocument()
        val index = IdentityHashMap<Node, JsoupNode>(256)
        val deferred = ArrayList<Node>(2)
        for (child in source.childNodes()) {
            if (child is JsoupElement) {
                val element = buildElement(child, document, index, 0) ?: continue
                val root = document.documentElement
                if (root == null) {
                    // 第一个元素成为文档元素
                    document.appendChild(element)
                } else {
                    // jsoup 理论上不会给两个文档层元素；真给了就挂到已有根下，
                    // 保留整棵子树（丢掉比位置偏移严重得多）
                    root.appendChild(element)
                }
            } else {
                // 文本 / script 数据 / 注释：Document 不接受，延后挂到根元素下
                buildLeaf(child, document)?.let { deferred.add(it) }
            }
        }
        val root = document.documentElement
        if (root != null) {
            for (node in deferred) root.appendChild(node)
        }
        return Mirror(document, index)
    }

    private fun newDocument(): Document {
        val factory = DocumentBuilderFactory.newInstance()
        // 关键：HTML 无命名空间，开了它 `//div` 全部落空
        factory.isNamespaceAware = false
        factory.isValidating = false
        return factory.newDocumentBuilder().newDocument()
    }

    /**
     * 建元素及其整棵子树。**只往元素上挂东西**，所以不可能触发层级异常。
     */
    private fun buildElement(
        source: JsoupElement,
        owner: Document,
        index: IdentityHashMap<Node, JsoupNode>,
        depth: Int,
    ): org.w3c.dom.Element? {
        if (depth > MAX_DEPTH) return null
        val element = owner.createElement(safeElementName(source.tagName()))
        copyAttributes(source, element)
        index[element] = source
        for (child in source.childNodes()) {
            if (child is JsoupElement) {
                buildElement(child, owner, index, depth + 1)?.let { element.appendChild(it) }
            } else {
                buildLeaf(child, owner)?.let { element.appendChild(it) }
            }
        }
        return element
    }

    /**
     * 建叶子节点：文本 / script 数据 / 注释。文档类型与未知节点返回 `null`。
     *
     * `script` / `style` 的正文必须保留：libxml2 把它当普通文本节点算进
     * `xmlNodeGetContent`，少了它 `//div` 的取值会比 iOS 少一段。
     */
    private fun buildLeaf(source: JsoupNode, owner: Document): Node? = when (source) {
        // CDataNode 继承 TextNode，wholeText 已包含其数据
        is TextNode -> source.wholeText
            .takeIf { it.isNotEmpty() }
            ?.let { owner.createTextNode(it) }

        is DataNode -> source.wholeData
            .takeIf { it.isNotEmpty() }
            ?.let { owner.createTextNode(it) }

        is Comment -> source.data
            // XML 注释里不能出现连续两个连字符；出现就跳过
            .takeIf { it.isNotEmpty() && !it.contains("--") }
            ?.let { owner.createComment(it) }

        else -> null
    }

    private fun copyAttributes(source: JsoupElement, target: org.w3c.dom.Element) {
        for (attribute in source.attributes().asList()) {
            val name = attribute.key
            // jsoup 接受任意属性名（`@click`、`[x]`），DOM 不接受；
            // 过滤掉的属性在 XPath 里本来也查不到，而 attributes() 走 jsoup 侧，不丢信息。
            if (name.isNotEmpty() && ATTRIBUTE_NAME.matches(name)) {
                target.setAttribute(name, attribute.value)
            }
        }
    }

    /**
     * 元素名消毒：jsoup 的 tagName 一般是合法的，但残缺 HTML 里可能出现 `3d`、`a@b`。
     * DOM 的 createElement 遇到非法名会抛 DOMException，这里就地修成合法名，
     * 保证**节点与它的子树都还在**（丢一个节点比改个名严重得多）。
     */
    private fun safeElementName(name: String): String {
        if (ELEMENT_NAME.matches(name)) return name
        val buffer = StringBuilder(name.length.coerceAtLeast(1))
        for (c in name) {
            buffer.append(if (c.isLetterOrDigit() || c == '_' || c == '-' || c == '.') c else '_')
        }
        if (buffer.isEmpty()) return "span"
        if (!buffer[0].isLetter() && buffer[0] != '_') buffer.insert(0, 'x')
        return buffer.toString()
    }
}
