package io.legado.app.model.xbs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.constant.BookSourceType
import io.legado.app.data.entities.BookSource
import io.legado.app.model.xbs.action.XbsExploreSynthesizer
import io.legado.app.model.xbs.contract.XbsSourceConfig
import java.security.MessageDigest

/**
 * `.xbs` 明文 JSON → [BookSource] 外壳的元数据映射。
 *
 * ## 为什么只映射外壳，不映射规则
 *
 * XBS 的 23 个规则键是**按 key 分派求值**的（同一段文本在不同键下行为不同），且
 * `moreKeys` / `removeHtmlKeys` / 斜杠轨 JSONPath / `@path:` 链式命令在 Legado 的
 * `analyzeRule` 里那六个规则对象里没有任何对应位置。硬塞进去只会得到「看起来能存、实际跑不对」
 * 的源，而且会在导入期静默丢掉上述信息。因此本映射**只取元数据**，规则整包原文进
 * [BookSource.xbsRaw]，由 P2 的 XBS 内核在运行时按 key 解释。
 *
 * 同理，这里绝不调用 `getSearchRule()` 等会自动 new 空规则并回写的 getter —— 那会让
 * XBS 源凭空长出一套空规则，被 `WebBook` 当成声明式源执行。
 *
 * ## 字段来源
 *
 * 字段名以 `xbs-booksource-workflow/docs/XBS_JSON_CODING_RULES.md` §1 为准，顶层是
 * `{ "<sourceAlias>": { ...sourceConfig } }`。XBS 规格里没有「分组」「备注」字段，
 * 分组统一标成 [XBS_GROUP]，原始元信息写进 `bookSourceComment`，方便用户在源编辑器里
 * 看懂「为什么规则是空的」。
 *
 * 纯 Kotlin + Gson 的 JSON 树 API，不依赖 Android，可直接 JVM 单测。
 */
object XbsBookSourceMapper {

    /** 源管理里的固定分组名：XBS 规格没有分组字段，用固定值让用户能一眼筛出来。 */
    const val XBS_GROUP = "XBS"

    /** 无 `sourceUrl` 时生成主键的前缀，与 `BaseSource` 里 `auto_task:` 虚拟 key 同思路。 */
    const val FALLBACK_KEY_PREFIX = "xbs:"

    private const val HEX = "0123456789abcdef"

    /**
     * XBS `weight` 的默认满值。XBS 里「越大越优先」且新版本以 `"9999"` 为默认，
     * 而 Legado 的 `weight` 是智能排序权重（0 为中性）。两者语义不同：直接搬运会让
     * 所有 XBS 源在用户已有的几百个书源里无条件置顶，所以在 [legadoWeight] 里归零。
     */
    private const val XBS_WEIGHT_DEFAULT = 9999

    /** XBS `sourceType` → Legado `bookSourceType`。 */
    private val SOURCE_TYPES = mapOf(
        "text" to BookSourceType.default,
        "audio" to BookSourceType.audio,
        "image" to BookSourceType.image,
        "file" to BookSourceType.file,
        "video" to BookSourceType.video,
    )

    /**
     * 把一个 `.xbs` 解密后的整包明文映射成若干 [BookSource]。
     *
     * @param plainJson `.xbs` 解密后的 JSON 原文，形状为 `{ "<alias>": { ... } }`。
     * @return 每个 alias 一条源。`xbsRaw` 统一是**单 alias 的包装对象**文本：
     *   包里只有一个 alias 时逐字节保留原文，多个 alias 时按各自包装重新序列化
     *   （JSON 树重排空白，数据无损）。这样 P2 解析 `xbsRaw` 时形状恒定。
     * @throws XbsFormatException 明文不是顶层对象，或某个 alias 的值不是对象。
     */
    fun mapAll(plainJson: String): List<BookSource> {
        val root = parseRoot(plainJson)
        val entries = root.entrySet()
        if (entries.isEmpty()) throw XbsFormatException("XBS 书源包里没有任何书源")
        val single = entries.size == 1
        return entries.map { (alias, element) ->
            val config = element.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw XbsFormatException("XBS 书源「$alias」的配置不是对象")
            val raw = if (single) {
                plainJson
            } else {
                JsonObject().apply { add(alias, config) }.toString()
            }
            mapOne(alias, config, raw)
        }
    }

    /**
     * 单个 alias 的配置 → [BookSource]。
     *
     * @param alias 顶层键名，`sourceName` 缺失时用它兜底。
     * @param config 该 alias 对应的配置对象。
     * @param xbsRaw 要原样存进 [BookSource.xbsRaw] 的包装 JSON 文本。
     */
    fun mapOne(alias: String, config: JsonObject, xbsRaw: String): BookSource {
        val name = config.string("sourceName").ifBlank { alias }
        val worldExploreJson = worldExploreJsonOf(config)
        return BookSource(
            bookSourceUrl = config.string("sourceUrl").ifBlank { fallbackKey(alias, name) },
            bookSourceName = name,
            bookSourceGroup = XBS_GROUP,
            bookSourceType = SOURCE_TYPES[config.string("sourceType").lowercase()]
                ?: BookSourceType.default,
            enabled = config.enableFlag(),
            // 发现页入口由「源里到底有没有 bookWorld 分类」决定。写成空规则是 P1 的做法
            // （那时内核还没接），现在发现页已路由到内核，有分类就该让用户点得进去。
            enabledExplore = worldExploreJson != null,
            // XBS 源没有 `exploreUrl` 这个概念，但 Legado 的发现页只认它。这里把
            // `bookWorld` 的分类与筛选翻译成 ExploreKind 的 JSON 写进去（见 XbsExploreSynthesizer），
            // 好处是发现页 UI、源管理里的「发现」标记、`hasExploreUrl` 判定全都不用改。
            exploreUrl = worldExploreJson,
            bookSourceComment = buildComment(config, alias),
            lastUpdateTime = config.lastModifyTimeMillis(),
            weight = config.legadoWeight(),
            xbsRaw = xbsRaw,
        )
    }

    /**
     * 从导入期的配置对象里算出 `exploreUrl`（发现页分类 + 筛选芯片）。
     *
     * 失败不抛：发现页是增强功能，一个源的 `bookWorld` 写得奇怪不该让整份源导不进来。
     * 拿不到就返回 `null`（= 该源在发现页里不出现），并把原因留在源备注的调用方那一层。
     */
    private fun worldExploreJsonOf(config: JsonObject): String? {
        return runCatching {
            val wrapper = JsonObject().apply { add("_", config) }
            val sourceConfig = XbsSourceConfig.fromRaw(wrapper.toString())
            XbsExploreSynthesizer.exploreUrlJson(sourceConfig)
        }.getOrNull()
    }

    private fun parseRoot(plainJson: String): JsonObject {
        val element = runCatching { JsonParser.parseString(plainJson) }.getOrElse {
            throw XbsFormatException("XBS 明文不是合法 JSON")
        }
        return element as? JsonObject ?: throw XbsFormatException("XBS 明文顶层不是对象")
    }

    private fun JsonObject.string(key: String): String {
        val element = get(key) ?: return ""
        if (!element.isJsonPrimitive) return ""
        return runCatching { element.asString.trim() }.getOrDefault("")
    }

    /** XBS `enable` 允许 `1/0`、`"1"/"0"`、`true/false` 多态；缺失视为启用。 */
    private fun JsonObject.enableFlag(): Boolean {
        val element = get("enable") ?: return true
        if (!element.isJsonPrimitive) return true
        val primitive = element.asJsonPrimitive
        if (primitive.isBoolean) return primitive.asBoolean
        return when (primitive.asString.trim().lowercase()) {
            "0", "false" -> false
            else -> true
        }
    }

    /**
     * XBS `lastModifyTime` 是 Unix **秒**字符串（如 `"1772463417"`），Legado 的
     * `lastUpdateTime` 是毫秒。不换算的话，导入比对（`ImportBookSourceViewModel` 用
     * `lastUpdateTime` 判新增还是更新）会把 1970 年当成「比现有源更旧」而永远走更新分支。
     */
    private fun JsonObject.lastModifyTimeMillis(): Long {
        val seconds = string("lastModifyTime").toLongOrNull() ?: return 0L
        if (seconds <= 0L) return 0L
        return seconds * 1000L
    }

    /** 见 [XBS_WEIGHT_DEFAULT]：满值/缺失/非法一律归 0，只有明确的非满值才保留。 */
    private fun JsonObject.legadoWeight(): Int {
        val value = string("weight").toIntOrNull() ?: return 0
        return if (value > 0 && value < XBS_WEIGHT_DEFAULT) value else 0
    }

    private fun buildComment(config: JsonObject, alias: String): String = buildString {
        append("香色闺阁 XBS 书源（唯一标识 ")
        append(alias)
        append("）；P1 仅入库，规则未映射到 Legado 规则字段，需 XBS 执行内核")
        config.string("miniAppVersion").takeIf { it.isNotEmpty() }?.let {
            append("；miniAppVersion=").append(it)
        }
        config.string("lastModifyTime").takeIf { it.isNotEmpty() }?.let {
            append("；lastModifyTime=").append(it)
        }
        config.string("weight").takeIf { it.isNotEmpty() }?.let {
            append("；weight=").append(it)
        }
    }

    /**
     * 生成稳定主键。`sourceUrl` 缺失时才用（规格里它是必填，正常不会走到），
     * 取 alias + name 的 SHA-256 前 8 字节，重复导入同一个文件得到同一个 key，
     * 才能命中 `SourceHelp.insertBookSource` 的覆盖分支而不是每次新增一条。
     */
    private fun fallbackKey(alias: String, name: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$alias|$name".toByteArray(Charsets.UTF_8))
        val hex = buildString {
            for (index in 0 until 8) {
                val byte = digest[index].toInt() and 0xFF
                append(HEX[byte ushr 4]).append(HEX[byte and 0x0F])
            }
        }
        return FALLBACK_KEY_PREFIX + hex
    }
}
