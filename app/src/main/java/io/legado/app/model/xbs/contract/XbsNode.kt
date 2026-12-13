package io.legado.app.model.xbs.contract

/**
 * 内核的节点抽象：**HTML 文档 / XML 节点 / JSON 节点共用一套**。
 *
 * ## 为什么是这 5 个方法，一个都不多
 *
 * iOS 侧暴露给 JS 的 `XBSHTML` 对象**只有 5 个方法**：
 * `raw()` / `content()` / `tagName()` / `attributes()` / `queryWithXPath(xpath)`
 * （`Core/XBSKernel/HTML/XBSHTML+JSExport.swift:16-22`）。
 *
 * 白皮书 §11.3 第 18 条写的 `searchWithXPathQuery` 在真机上**根本不存在** ——
 * 1084 个真实源里有 74 个源写 `queryWithXPath(...)[0].content()`，
 * `searchWithXPathQuery` 一次都没出现过（同文件 `:10` 的实测注释）。
 * 所以：**照这张接口抄，不要照白皮书抄。**
 *
 * 另有一条别自作聪明：对**根文档**调 `content()` / `raw()` / `tagName()` 时，
 * iOS 返回固定提示串「请在Child中使用」（`XBSHTML+JSExport.swift:25`）。
 * 这是给源作者的诊断信息，不是错误 —— 必须原样复刻，否则同一条规则在两端得到
 * 一个提示串 vs 一段空串，diff 就对不上。
 *
 * ## 纯 JVM
 *
 * 本接口不许 import `android.*`：HTML 后端是 jsoup（`libs.jsoup` 1.16.2），
 * JSON 后端是 Gson 树，两者都是纯 JVM，可单测。
 */
interface XbsNode {

    /**
     * 节点自身及其子节点的纯文本，等价于 libxml2 的 `xmlNodeGetContent`。
     *
     * ⚠ 空白处理是与 iOS 对齐的最大不确定项（换行、缩进、`&nbsp;`），
     * 由 T3 用 golden 向量定标，**不要在别处各自 `trim()`**。
     */
    fun text(): String

    /**
     * 节点的原始 HTML 片段，等价于 `TFHppleElement.raw`。
     *
     * `chapterContent.content` 键在 `parse1` 阶段走的就是它（不是 [text]）：
     * 香色源要靠 `@js` 从原始 HTML 里抠隐藏属性，提前剥标签会让 `@js` 拿不到东西
     * （规格陷阱 9，`STANDARREADER_2561_KERNEL_SPEC.md:1552`）。
     */
    fun raw(): String

    /** 标签名，小写。JSON 节点返回空串。 */
    fun tagName(): String

    /** 全部属性。JSON 节点返回空 map。 */
    fun attributes(): Map<String, String>

    /** 单属性快捷方式。 */
    fun attribute(name: String): String? = attributes()[name]

    /**
     * 在本节点下执行 XPath 1.0，返回命中节点列表（可能为空，**不返回 null**）。
     *
     * 语义是「相对本节点」，与 iOS 的 `queryWithXPath` 一致：`//div` 在子节点上调用
     * 仍然是全文档搜索（XPath 的 `//` 本身就是绝对路径），`.//div` 才是相对。
     */
    fun select(xpath: String): List<XbsNode>
}

/**
 * 一个已解析的文档根。
 *
 * 单独留一个子接口而不是复用 [XbsNode]，是为了让 [select] 的实现能区分
 * 「根文档」与「子节点」：根文档要处理 `<html>` 包裹、编码嗅探、以及上面提到的
 * 「请在Child中使用」提示串。
 */
interface XbsDocument : XbsNode
