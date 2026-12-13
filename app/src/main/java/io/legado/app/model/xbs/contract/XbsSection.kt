package io.legado.app.model.xbs.contract

import com.google.gson.JsonObject

/**
 * 「一个动作段」的视图：源根 config + 该动作自己的配置段。
 *
 * ## 为什么要单独一个类型
 *
 * 香色源是**两级**结构，同一个键在两级的含义不同，实测语料（Lead 解密的 6 份真实源）证明：
 * - `httpHeaders` **两层都有**（源根 4 次、动作段 4 次），脚本里 `config.httpHeaders` 直接当对象用
 *   ⇒ 求值时要能合并，且动作段优先；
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
     * 两级 `httpHeaders` 合并后的结果（动作段优先）。
     *
     * 脚本里写的是 `config.httpHeaders`，所以这个方法是 `requestInfo` 求值时注入
     * `config` 对象的依据 —— 两处必须用同一个合并规则，否则「请求头为什么没生效」会查很久。
     */
    fun httpHeaders(): Map<String, String>

    /**
     * 该动作的 `requestInfo` 规则原文（**通常以 `@js:` 开头**，24/24 实测如此）。
     *
     * 没有它就退化成「按 `searchUrl` 模板拼 URL」的老路子 —— 但香色源几乎不用那条路。
     */
    fun requestInfoRule(): String?

    /**
     * 该动作段里的**全部键名**。
     *
     * 留这个逃生口是为了 T2/T6 遇到语料里的新键时不至于「必须改契约才能继续」：
     * 白皮书之外还有 `validConfig` / `tocUrl` / `chapterListUrl` 这类键，
     * 以后大概率还会发现。**发现新键请提 PR 加常量，不要长期依赖裸字符串。**
     */
    fun actionKeys(): Set<String>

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
