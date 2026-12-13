package io.legado.app.model.xbs.parse

import io.legado.app.model.xbs.contract.XbsDocument
import io.legado.app.model.xbs.contract.XbsNode
import org.jsoup.Jsoup
import org.jsoup.nodes.Element as JsoupElement
import org.w3c.dom.Attr
import org.w3c.dom.Node

/**
 * HTML 后端：jsoup 负责容错解析，W3C 镜像 + JAXP 负责 XPath 1.0。
 *
 * ## 三个与 iOS 对齐的关键语义（都不是"随便实现"）
 *
 * **1. 取文本 = libxml2 的 `xmlNodeGetContent`。**
 * 递归拼接全部后代文本，**不插空格、不做块级分隔、不 trim**，`<br>` 不产生任何字符，
 * `script`/`style` 的正文**算进去**。用 W3C 的 `Node.textContent` 恰好是这个语义；
 * jsoup 的 `Element.text()`（折叠空白 + 块间插空格）与 `wholeText()`（`<br>` 变换行）**都不能用**。
 *
 * **2. 取原文 = `TFHppleElement.raw`。**
 * 走 jsoup 的 `outerHtml()`，不用 `Transformer` 序列化 W3C 节点（后者会输出 XML 的
 * 自闭合标签 `<br/>`，把 `@js` 里的正则坑死）。
 * `chapterContent.content` 在 parse1 阶段取的就是它（规格陷阱 9）。
 *
 * **3. 根文档的四个取值方法返回固定提示串「请在Child中使用」。**
 * 这是香色给源作者的诊断信息，不是错误。必须原样复刻，否则同一条规则在两端
 * 一个得到提示串、一个得到空串，diff 就对不上（`XBSHTML+JSExport.swift:25`）。
 */
class XbsHtmlDocument internal constructor(
    private val mirror: XbsW3cDom.Mirror,
) : XbsDocument {

    /** HTML/XML 文档：规则串走 XPath，不走 JSONPath。 */
    override val isJson: Boolean = false

    override fun text(): String = ROOT_ONLY_HINT

    override fun raw(): String = ROOT_ONLY_HINT

    override fun tagName(): String = ROOT_ONLY_HINT

    override fun attributes(): Map<String, String> = mapOf("title" to ROOT_ONLY_HINT)

    /**
     * 在**文档根**上执行 XPath。
     *
     * 文档上下文里 `//` 本来就是绝对的，与 iOS 一致，**不做锚定改写**。
     * 空表达式按 libxml2 的 `/` 语义返回根元素（规格 8.3 第 4 条）。
     */
    override fun select(xpath: String): List<XbsNode> {
        // 空表达式 = `/` = **根元素**（规格 8.3 第 4 条），不是「根节点的子节点集」。
        // DOM 的 `/` 求值返回的是 Document 节点本身，tagName() 会是 `#document`，
        // 所以这里直接给 documentElement，等价于 libxml2 的 `xmlDocGetRootElement`。
        if (xpath.isBlank()) {
            val root = mirror.document.documentElement
            return if (root == null) emptyList() else listOf(XbsHtmlNode(root, mirror))
        }
        return XbsHtmlSelection.select(mirror, mirror.document, xpath, scoped = false)
    }

    /** 供 T5 的 JS 桥与 T2 直接拿 W3C 根用（不额外暴露 jsoup 类型）。 */
    internal fun w3cRoot(): Node = mirror.document

    companion object {

        /** 根对象取值时的固定提示串（`XBSHTML+JSExport.swift:25`）。 */
        const val ROOT_ONLY_HINT: String = "请在Child中使用"

        /**
         * 解析 HTML 响应体。
         *
         * 用 `Jsoup.parse` 而不是 `parseBodyFragment`：libxml2 会补 `<html>/<body>`，
         * 这里保持同样的树形，`/html/body/div` 这类显式绝对路径才能对上。
         */
        fun parse(html: String): XbsHtmlDocument {
            val source = Jsoup.parse(html)
            return XbsHtmlDocument(XbsW3cDom.mirror(source))
        }
    }
}

/**
 * HTML 节点：元素 / 属性 / 文本三类共用一个类，差异只在取值方法里分派。
 *
 * 属性节点（`//@href`）必须 trim：iOS 侧对属性命中结果做了
 * `stringByTrimmingCharactersInSet:whitespaceAndNewlineCharacterSet`
 * （规格 8.3 第 2 条），而 JAXP 返回原值。不 trim 的话 URL、书名会带换行。
 * 注意不能用 Kotlin 的 `String.trim()` —— 它只裁 `<= ' '`，裁不掉全角空格 U+3000。
 */
class XbsHtmlNode internal constructor(
    private val node: Node,
    private val mirror: XbsW3cDom.Mirror,
) : XbsNode {

    override fun text(): String = when (node.nodeType) {
        Node.ATTRIBUTE_NODE -> trimXmlWhitespace(node.nodeValue ?: "")
        Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> node.nodeValue ?: ""
        else -> node.textContent ?: ""
    }

    override fun raw(): String {
        if (node.nodeType == Node.ATTRIBUTE_NODE) return text()
        val jsoupNode = mirror.jsoupByW3c[node]
        if (jsoupNode is JsoupElement) return jsoupNode.outerHtml()
        return text()
    }

    override fun tagName(): String = when (node.nodeType) {
        Node.ATTRIBUTE_NODE -> (node as? Attr)?.name ?: ""
        Node.ELEMENT_NODE -> (node as? org.w3c.dom.Element)?.tagName?.lowercase() ?: ""
        Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> "text"
        else -> ""
    }

    override fun attributes(): Map<String, String> {
        val jsoupNode = mirror.jsoupByW3c[node] as? JsoupElement ?: return emptyMap()
        val attributes = jsoupNode.attributes()
        val result = LinkedHashMap<String, String>(attributes.size())
        for (attribute in attributes.asList()) {
            result[attribute.key] = attribute.value
        }
        return result
    }

    /**
     * 在**本节点**上执行 XPath，`//` 相对本节点（香色语义，见 [XbsAnchoring]）。
     */
    override fun select(xpath: String): List<XbsNode> =
        XbsHtmlSelection.select(mirror, node, xpath, scoped = true)

    override fun toString(): String = "XbsHtmlNode(${tagName()}, ${text().length} 字)"

    private fun trimXmlWhitespace(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && value[start].isWhitespace()) start++
        while (end > start && value[end - 1].isWhitespace()) end--
        return value.substring(start, end)
    }
}

/** 选择器执行：唯一决定「要不要做锚定改写」的地方。 */
internal object XbsHtmlSelection {

    fun select(
        mirror: XbsW3cDom.Mirror,
        context: Node,
        xpath: String,
        scoped: Boolean,
    ): List<XbsNode> {
        val effective = if (scoped) XbsAnchoring.childScoped(xpath) else xpath
        val nodes = XbsXPath.select(context, effective)
        return nodes.map { XbsHtmlNode(it, mirror) }
    }
}
