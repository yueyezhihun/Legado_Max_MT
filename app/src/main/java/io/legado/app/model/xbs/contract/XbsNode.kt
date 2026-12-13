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
     * ## 语义：`//` 在子节点上下文里是**相对**的（与 XPath 规范不同，但这是实测事实）
     *
     * 规范里 `//x` 等于 `/descendant-or-self::node()/child::x`，从**文档根**起算，与上下文节点无关。
     * 但香色在元素上求值子规则时，`//` 是**相对该元素**的。三处独立证据（T3 阶段 0，`analysis/12` §1）：
     * 1. 语料 `wcshuba.chapterList` = `list: //ul//a[@rel='chapter']` + `title: //text()` + `url: //@href`；
     *    若 `//` 绝对，每条章节标题都会变成「全页所有文本」。
     * 2. 香色官方规则文档 `XBS_JSON_CODING_RULES.md:677/679`：「子字段统一用绝对 XPath `//...`」，
     *    并**禁止**在 list 子字段写 `./` 或 `.//` —— 作者就是拿 `//` 当相对写法用的。
     * 3. 规格伪码 `SPEC:1311` `elements = el.search(xpath: subRule)`：直接把原串丢给元素求值。
     *
     * ⇒ 实现必须**前置改写**：在元素上下文里把每个顶层分支的 `//` 改写成 `.//`。
     * 不能靠「先全文求值再筛后代」的事后过滤：`[1]` / `[last()]` 在过滤前已按全文编号算完，
     * `.//dd[1]`（每个父下第一个 dd）与「全文 `//dd[1]` 再筛」结果不同，谓词语义只能靠改写保住。
     *
     * 在 [XbsDocument] 上调用时没有上下文节点，`//` 就是原义，不做改写。
     */
    fun select(xpath: String): List<XbsNode>
}

/**
 * 一个已解析的文档根。
 *
 * 单独留一个子接口而不是复用 [XbsNode]，是为了让 [select] 的实现能区分
 * 「根文档」与「子节点」：根文档要处理 `<html>` 包裹、编码嗅探、以及上面提到的
 * 「请在Child中使用」提示串。
 *
 * [isJson] 是**显式判别**而不是靠 `tagName()` 返回空串去猜：规则层（T2）要据此决定
 * 一条规则串落到 JSONPath 还是 XPath，猜错的后果是**静默判错文档类型**、结果全空但不报错。
 * 显式字段意味着 T3 换实现时编译器会提醒，隐式约定不会。
 */
interface XbsDocument : XbsNode {

    /** `true` = JSON 树（Gson），`false` = HTML/XML DOM。 */
    val isJson: Boolean
}
