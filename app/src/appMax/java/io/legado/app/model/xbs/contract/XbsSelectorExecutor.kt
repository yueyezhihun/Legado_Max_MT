package io.legado.app.model.xbs.contract

/**
 * 选择器执行后端。规则层（T2）**只认这个接口**，不认识 jsoup，也不认识 JSONPath 库。
 *
 * 这样切的好处：T2 的规则切分与管道求值可以用假后端做纯逻辑单测（不需要真 HTML），
 * T3 的 XPath 校准可以独立迭代（改引擎不影响 T2 的用例），两条轨真正并行。
 */
interface XbsSelectorExecutor {

    /**
     * 解析 HTML 响应体。
     *
     * 必须容忍残缺 HTML：香色源大量使用未闭合标签，iOS 用 libxml2 的
     * `HTML_PARSE_RECOVER`，jsoup 的容错树一般更强，但**容错结果的树形可能不同**，
     * 这是 T3 差异表的重点之一。
     */
    fun parseHtml(html: String): XbsDocument

    /**
     * 解析 JSON 响应体。
     *
     * 根节点要能同时服务于两条 JSONPath 轨：`$` 开头走标准 JSONPath（0-based），
     * 不以 `$` 开头走香色内置的斜杠引擎（**正整数下标 `idx>=1` 访问 `arr[idx-1]`**，
     * 负数 `count+idx`，`0` 或越界回落首元素）。
     * 规格：`STANDARREADER_2561_KERNEL_SPEC.md:853-862`、`:1396`、陷阱 7（`:1550`）。
     */
    fun parseJson(json: String): XbsNode

    /**
     * 在文档/节点上执行一条 JSONPath 或斜杠路径。
     *
     * 返回值刻意是 `Any?`：香色的规则既可以取标量（书名）、也可以取列表（搜索结果数组），
     * 还可以取字典。**形状由路径决定，不在这里归一化** —— 归一化是 T2 的活，
     * 放在这里会让「`a/b[1]` 与 `$.a.b[0]` 等价」这种用例无法断言。
     *
     * ## 归属：本方法做**唯一分派**，斜杠轨只有一份实现
     *
     * 分派规则：`$` 开头 → 标准 JSONPath 库（`json-path`，0-based）；否则 → 直接委托
     * [`io.legado.app.model.xbs.rule.XbsSlashJsonPath`]（1-based 斜杠轨，带单测）。
     *
     * **不要在本实现里再写一份 1-based / 越界回落逻辑**：那会让同一条路径在两个调用点
     * 得到两种结果，而香色的 `[0]`/越界复用首元素是**特性**，两份实现必然漂移。
     * 规则层（T2）也不重复判断斜杠语义，它只调本方法。
     */
    fun jsonPath(document: XbsNode, path: String): Any?
}
