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
 * 只镜像 XPath 需要的东西：元素（含属性）、文本、`script`/`style` 的数据节点。
 * 注释与文档类型跳过：`xmlNodeGetContent` 本来也不把它们算进文本，
 * 而语料里没有任何一条规则用 `comment()` / `processing-instruction()`。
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
        for (child in source.childNodes()) {
            copyInto(child, document, index, 0)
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

    private fun copyInto(
        source: JsoupNode,
        parent: Node,
        index: IdentityHashMap<Node, JsoupNode>,
        depth: Int,
    ) {
        if (depth > MAX_DEPTH) return
        val owner: Document = if (parent.nodeType == Node.DOCUMENT_NODE) {
            parent as Document
        } else {
            parent.ownerDocument ?: return
        }
        when (source) {
            is JsoupElement -> {
                val element = owner.createElement(safeElementName(source.tagName()))
                copyAttributes(source, element)
                parent.appendChild(element)
                index[element] = source
                for (child in source.childNodes()) {
                    copyInto(child, element, index, depth + 1)
                }
            }

            is TextNode -> {
                val text = source.wholeText
                if (text.isNotEmpty()) parent.appendChild(owner.createTextNode(text))
            }

            is DataNode -> {
                // script / style 的正文。libxml2 把它当普通文本节点算进 xmlNodeGetContent，
                // 这里必须同样保留，否则 `//div` 的取值会比 iOS 少一段。
                val data = source.wholeData
                if (data.isNotEmpty()) parent.appendChild(owner.createTextNode(data))
            }

            is Comment -> {
                val data = source.data
                // XML 注释里不能出现连续两个连字符；出现就跳过（XPath 用不到注释）
                if (data.isNotEmpty() && !data.contains("--")) {
                    parent.appendChild(owner.createComment(data))
                }
            }

            else -> Unit
        }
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
