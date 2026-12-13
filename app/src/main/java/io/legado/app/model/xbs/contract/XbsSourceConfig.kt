package io.legado.app.model.xbs.contract

import com.google.gson.JsonObject

/**
 * 一个 `.xbs` 书源的**类型化视图**（不是解析结果，解析归 T2）。
 *
 * ## 形状是固定的，这一点由 P1 保证
 *
 * `BookSource.xbsRaw` 里存的永远是「单 alias 的包装对象」文本：
 * `{ "<alias>": { ...sourceConfig } }`（见 `XbsBookSourceMapper.mapAll`）。
 * 包里多个 alias 时每人一条源、各带自己那份包装，所以内核**永远只需要看一个 alias**，
 * 不用处理「一包多源」的分支。
 *
 * ## 为什么不直接传 `JsonObject`
 *
 * 因为 `config` 与 `action config` 是两层不同的东西，混在一处最容易出错：
 * - **顶层 config**：`sourceName` / `sourceUrl` / `sourceType` / `weight` / `enable` /
 *   `requestInfo`（14 键）/ `moreKeys`（`SPEC:868-897`）/ `lastModifyTime` …
 * - **动作 config**：`config["searchBook"]` / `["bookDetail"]` / `["chapterList"]` /
 *   `["chapterContent"]` / `["bookWorld"]`，每个动作一份，键名是那 23 个规则键
 *   （`SPEC:747-760`）。同一个 JSON 键在两层里含义可能不同，所以必须显式区分。
 *
 * 实现（T2）持有一个 [JsonObject] 即可，**不要**把它复制成 Kotlin 数据类：
 * 香色源里未知键很多，丢掉任何一个都会静默改变行为。
 */
class XbsSourceConfig(
    /** 顶层 alias，例如 `小说`、`qishu`。运行报告与日志里用它定位源。 */
    val alias: String,
    /** 顶层包装：`{ "<alias>": {...} }`。 */
    private val root: JsonObject,
) {

    /** 该 alias 对应的 config 对象。 */
    fun config(): JsonObject = root.getAsJsonObject(alias)

    /**
     * 取某个动作的配置对象；该动作没配时返回 `null`（**不要**返回空 JsonObject，
     * 那会让调用方分不清「没配」与「配了空」）。
     */
    fun action(action: XbsAction): JsonObject? {
        val cfg = config()
        val element = cfg.get(action.id) ?: return null
        return element.takeIf { it.isJsonObject }?.asJsonObject
    }

    /** `moreKeys` 子树（`requestFilters` / `removeHtmlKeys` / `pageSize` / `maxPage` …）。 */
    fun moreKeys(): JsonObject? {
        val element = config().get("moreKeys") ?: return null
        return element.takeIf { it.isJsonObject }?.asJsonObject
    }

    /**
     * `config.host`（语料 18 次）。脚本拼 URL 的主力：`config.host + '/search/…'`。
     *
     * 与源根的 `sourceUrl` 不是一回事：`host` 可能带路径前缀、也可能指向另一个域名。
     * **不要拿 `bookSourceUrl` 冒充它** —— 那会让请求打到错误的主机。
     */
    fun host(): String = TODO("T2 实现：读 config.host，缺失时回退 sourceUrl 的 origin")

    /** 源级的 `validConfig`（语料 **20 次**，白皮书未收录）。M3 的源体检才用，P2 只需读得出来。 */
    fun validConfig(): JsonObject? = TODO("T2 实现")

    /**
     * 取某个动作的段视图（两级结构的操作入口）。
     *
     * 动作段缺失时返回一个「只有源根」的段视图而不是 `null`：香色源允许把规则写在源根上，
     * 靠动作段覆盖，调用方不该为「有没有这个段」写两套分支。
     */
    fun section(action: XbsAction): XbsSection = TODO("T2 实现")

    companion object {
        /**
         * 从 `BookSource.xbsRaw` 原文构造。
         *
         * 失败必须抛业务异常而不是返回 null：走到内核这一步说明 P1 已经接受过这个源，
         * 此刻解析不出来是**内核的 bug**，要让它显式炸出来并进 [XbsRunReport]，
         * 不能静默降级成「这个源没结果」。
         */
        fun fromRaw(xbsRaw: String): XbsSourceConfig =
            TODO("T2 实现：解析单 alias 包装，非法形状抛 XbsFormatException")
    }
}
