package io.legado.app.model.xbs.contract

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/**
 * 「一个动作段」的视图：源根 config + 该动作自己的配置段。
 *
 * ## 为什么要单独一个类型
 *
 * 香色源是**两级**结构，同一个键在两级的含义不同，实测语料（Lead 解密的 6 份真实源）证明：
 * - `httpHeaders` **两层都有**（源根 4 次、动作段 4 次），脚本里 `config.httpHeaders` 直接当对象用
 *   ⇒ 求值时按「动作段 > `moreKeys` > 源根」取第一个有值的，**整体覆盖、不合并**；
 * - `requestInfo` 每个动作都可能不同，且**实测 24/24 全是 `@js:` 规则串**，返回一个对象
 *   （`{'url': …, 'httpHeaders': …}`），不是字段包；
 * - `url` 与 `tocUrl` / `chapterListUrl` 是**分开的两件事**（详见 [XbsTopKeys]）。
 *
 * 把这些歧义收在这一个接口里，规则层（T2）与请求层（T4）就别再各自判断「该读哪一层」了。
 *
 * 纯 JVM：只暴露 Gson 树与 `Map<String, String>`。
 */
interface XbsSection {

    /** 当前动作。 */
    val action: XbsAction

    /**
     * 取**动作段**里的规则原文；没配返回 `null`。
     *
     * 键名是那 23 个规则键（`SPEC:747-760`），另外还有未进白皮书但真机在用的
     * `tocUrl` / `chapterListUrl`（见 [XbsTopKeys]）。
     */
    fun rule(key: String): String?

    /** 取**源根** config 上的同名键；没配返回 `null`。 */
    fun rootRule(key: String): String?

    /**
     * 注入给 `@js` 的 `config.httpHeaders`（**整体覆盖，不合并**，见 [XbsRequestSpec]）。
     *
     * 取值链与 [XbsRequestSpec] 一致：`requestInfo` 返回的字典 > 动作段 > `moreKeys` > 源根。
     * **判据是「键存不存在」，不是「取到的字典空不空」**（`Request/XBSRequestBuilder.swift:44-50`
     * 的 `if config.setting("httpHeaders") == nil`）：动作段声明 `"httpHeaders": {}` 就是
     * 「我这个动作不要任何请求头」，此时**不得**回落源根。
     * **不要 merge 两级** —— iOS 明确写了「整体覆盖」，
     * 书源要叠加顶层请求头时会自己在脚本里读 `config.httpHeaders`（语料 1447 处）。
     *
     * 两处（注入给 JS 的 `config`、以及最终 [XbsRequestSpec]）必须用同一条链，
     * 否则「请求头为什么没生效」会查很久。
     */
    fun httpHeaders(): Map<String, String>

    /**
     * 该动作的 `requestInfo` 规则原文（**通常以 `@js:` 开头**，24/24 实测如此）。
     *
     * 没有它就退化成「按 `searchUrl` 模板拼 URL」的老路子 —— 但香色源几乎不用那条路。
     */
    fun requestInfoRule(): String?

    /**
     * `moreKeys.removeHtmlKeys`：**保留 HTML（不清洗）的字段名单**。
     *
     * 名字起反了 —— 它不是「要移除 HTML 的键」，而是「**不要**移除 HTML 的键」
     * （`Parse/XBSResponseParser.swift:6` 的注释原文：「`moreKeys.removeHtmlKeys` 是「保留 HTML」的字段名单
     * （名字起反了，§11.3 第 10 条）」）。写反的后果是正文被提前剥标签，`@js` 拿不到隐藏属性。
     *
     * 值为换行分隔的字段名清单（源里常写成多行字符串）。
     */
    fun removeHtmlKeys(): Set<String>

    /**
     * 该动作段的 `moreKeys` 子树（`requestFilters` / `pageSize` / `maxPage` /
     * `removeHtmlKeys` / `legadoDisplayName` …）；两级都没有时返回 `null`。
     *
     * 取值链是 **动作段 > 源根**（`mtsk/Core/XBSKernel/Model/XBSSource.swift:188-194`
     * 的 `setting(_:)`）。暴露这一层是因为发现页要靠 `moreKeys.maxPage` 决定「还翻不翻页」，
     * 而它不在 23 个规则键之列。
     */
    fun moreKeys(): JsonObject?

    /**
     * 该动作段里的**全部键名**。
     *
     * 留这个逃生口是为了 T2/T6 遇到语料里的新键时不至于「必须改契约才能继续」：
     * 白皮书之外还有 `validConfig` / `tocUrl` / `chapterListUrl` 这类键，
     * 以后大概率还会发现。**发现新键请提 PR 加常量，不要长期依赖裸字符串。**
     */
    fun actionKeys(): Set<String>

    /**
     * 注入给 `@js` 的 `config` 对象的 JSON 文本。
     *
     * 三层语义全部照 iOS `XBSRequestBuilder.swift:44-53`（`scriptConfig`）：
     * 1. 基座是**动作段**，不是源根 —— `config.raw` 就是那一段的对象本身，
     *    源根键不会自动出现在脚本的 `config` 里；
     * 2. 动作段没写 `host`（写成空串也算没写）时，回落源根的 `host`；
     * 3. `httpHeaders` 用已定稿的 [httpHeaders]，与传输层带出去的**同一份**。
     *
     * 为什么必须收成这一个方法（而不是每层自己拼）：脚本里的 `config.httpHeaders`
     * 与传输层真正带出去的头若不是同一份，差别只在「动作段声明空 `httpHeaders`」、
     * 「`moreKeys` 里也有 `httpHeaders`」这类源上出现，表现是「脚本以为带头、实际没带」，
     * 只在特定源复现，极难查。同理，`requestInfo` 的脚本与正文/字段的 `@js` 规则
     * 拿到的 `config` 也必须一模一样，否则同一条源里两种规则看到两个世界。
     *
     * 给默认实现是刻意的：假实现（单测里的 FakeSection）不必再抄一遍这条链，
     * 也就不会出现「测试里合并、生产里覆盖」这种自欺欺人的绿 —— 单测覆盖的就是生产那份。
     */
    fun configJson(): String {
        val config = JsonObject()
        actionConfig().entrySet().forEach { (key, value) -> config.add(key, value) }
        val host = config.get(XbsTopKeys.HOST)
        if (host == null || (host is JsonPrimitive && host.asString.isBlank())) {
            rootRule(XbsTopKeys.HOST)?.takeIf { it.isNotBlank() }?.let {
                config.addProperty(XbsTopKeys.HOST, it)
            }
        }
        val headers = JsonObject()
        httpHeaders().forEach { (key, value) -> headers.addProperty(key, value) }
        config.add(XbsTopKeys.HTTP_HEADERS, headers)
        return config.toString()
    }

    /** 动作段原始对象，给确实需要嵌套结构的场景（如 `moreKeys` 子树）。 */
    fun actionConfig(): JsonObject

    /** 源根 config 原始对象。 */
    fun rootConfig(): JsonObject
}

/**
 * 源根 config 上的已知键（含白皮书外、语料实测存在的）。
 *
 * 括号里是 6 份真实源里的出现次数（Lead 实测），不是估计值 ——
 * **出现次数 = 这个键在 M1/M2 里的优先级**。
 */
object XbsTopKeys {

    /** 请求主机名（18 次）。脚本里 `config.host + '/search/…'`，是拼 URL 的主要来源。 */
    const val HOST = "host"

    /** 两级请求头（源根 4 次、动作段 4 次）。 */
    const val HTTP_HEADERS = "httpHeaders"

    /** 请求信息规则串（24/24 全是 `@js:`）。 */
    const val REQUEST_INFO = "requestInfo"

    /** 目录入口 URL 规则（2 次）。**与 `url` 分开**：详情页与目录页不是同一个地址时才配。 */
    const val TOC_URL = "tocUrl"

    /** 目录列表 URL 规则（2 次）。与 [TOC_URL] 并存，语义由规则层判定优先级。 */
    const val CHAPTER_LIST_URL = "chapterListUrl"

    /**
     * 源有效性校验配置（**20 次**，白皮书未收录）。
     *
     * 用在「源体检 / 导入校验」，不是执行主链路的一部分。P2 只需要**读得出来、不报错**，
     * 具体校验语义排 M3（源审计）。
     */
    const val VALID_CONFIG = "validConfig"

    /** 子键集合：`requestFilters` / `removeHtmlKeys` / `pageSize` / `maxPage` …（`SPEC:868-897`）。 */
    const val MORE_KEYS = "moreKeys"
}

/**
 * 解析阶段：香色的「两阶段 removeHtml」。
 *
 * - [Parse1]：`removeHtml = NO`，**原始 HTML 交给规则**。`chapterContent.content` 就走这一阶段，
 *   香色源常用 `@js` 从原始片段里抠隐藏属性和加密参数，提前剥标签会让脚本拿不到东西
 *   （规格陷阱 9，`STANDARREADER_2561_KERNEL_SPEC.md:1552`）。
 * - [Parse2]：`removeHtml = YES`，清洗字符串字段的 HTML，但 **`moreKeys.removeHtmlKeys` 名单里的字段除外**
 *   （`Action/XBSActionFormatter.swift:6`）。
 *
 * 由调用方（T6 的动作流水线）决定，不由规则层自己猜 —— 同一段规则在两阶段的结果本来就不同。
 */
enum class XbsParsePhase {
    Parse1,
    Parse2,
}
