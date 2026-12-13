package io.legado.app.ui.book.read.page.provider

/**
 * 中文标点禁则的字符分类。
 *
 * 抽出来是为了让它成为**可单元测试的纯逻辑**：[ZhLayout] 继承 android.text.Layout，
 * 无法在 JVM 单测里实例化，而"哪些字符算禁首/禁尾标点"正是排版的业务语义所在。
 *
 * 四张表分两层语义，不要混用（依据 `analysis/08-typeset-alignment.md` §2.6）：
 *
 * | 表 | 语义 | 使用者 |
 * |---|---|---|
 * | [NO_LINE_START] | 不得出现在**行首**（避头） | [ZhLayout] 断行判定 [isPostPunctuation] |
 * | [NO_LINE_END] | 不得出现在**行尾**（避尾） | [ZhLayout] 断行判定 [isPrePunctuation] |
 * | [COMPRESSIBLE_CLOSE] | 可参与**相邻挤压**的收尾标点 | 挤压对齐阶段（暂未接进断行主循环） |
 * | [COMPRESSIBLE_OPEN] | 可参与**相邻挤压**的起首标点 | 同上 |
 *
 * 避头集合比可压集合大：`：；？！` 与省略号/破折号/间隔号只避头、不参与挤压（mtsk 注释说明
 * 这些标点的字面位置随字体变化大，硬压容易压出重叠）；反之开引号 `“ ‘` 要避尾但不算可压起首。
 * 因此**不能**用一张表同时当"避头"和"可压"用——旧实现就是这样，挤压力度与避头范围互相绑死。
 *
 * 半角 ASCII 标点属于西文排版规则，中文禁则本来不该管它们；但 Legado 多年来把
 * `, . ? ! : ; ) > ] }` / `( < [ {` 也当禁则处理，中英混排的书依赖了这个行为。
 * 所以用 [LATIN_IN_CJK_RULES] 单开一个开关并**保持默认 true**，等排版对齐验收完成后再评估
 * 是否切到 false（切掉后英文标点可以自由落在行首行尾，中文避头尾不受影响）。
 *
 * 当 `ZhLayout` 以「无视标点规则」模式构造时（见 `ignorePunctRules`），这些判定整体跳过，
 * 收尾标点即可出现在行首。
 */
object PunctuationRules {

    /**
     * 半角 ASCII 标点是否同样参与中文禁则判定。
     *
     * 默认 true = 与旧版本行为一致（避免既有书的断行突然变化）；语义上中文禁则只管全角标点。
     * 改成 false 时 [isPostPunctuation] / [isPrePunctuation] 只认全角集合。
     */
    const val LATIN_IN_CJK_RULES: Boolean = true

    /**
     * 可压·收尾标点（不得出现在行首，且允许与相邻标点挤压）。
     *
     * 句读 `，。、．` + 各类收尾括号/引号：`」』）》〉】〕〗］｝`。
     * 对应 mtsk `CJK.swift:45` 的 closeSet。
     */
    val COMPRESSIBLE_CLOSE: Set<String> = hashSetOf(
        "，", "。", "、", "．",
        "」", "』", "）", "》", "〉", "】", "〕", "〗", "］", "｝",
    )

    /**
     * 可压·起首标点（不得出现在行尾，且允许与相邻标点挤压）。
     *
     * 开引号 + 各类开括号：`「『（《〈【〔〖［｛`。
     * 注意 `“` `‘` 不在此列 —— 它们只避尾不参与挤压，见 [NO_LINE_END]。
     */
    val COMPRESSIBLE_OPEN: Set<String> = hashSetOf(
        "「", "『", "（", "《", "〈", "【", "〔", "〖", "［", "｛",
    )

    /** 只避头、**不参与挤压**的标点：`：；？！`（字面位置随字体变化大）+ 省略号/破折号/间隔号 */
    private val NO_LINE_START_ONLY: Set<String> = hashSetOf(
        "：", "；", "？", "！", "…", "—", "·", "・",
    )

    /** 收尾引号：要避头，但不是可压收尾标点 */
    private val CLOSING_QUOTES: Set<String> = hashSetOf("”", "’")

    /** 开引号：要避尾，但不是可压起首标点 */
    private val OPENING_QUOTES: Set<String> = hashSetOf("“", "‘")

    /** 半角收尾标点（仅在 [LATIN_IN_CJK_RULES] 为 true 时参与避头） */
    private val LATIN_NO_LINE_START: Set<String> =
        hashSetOf(",", ".", "?", "!", ":", ";", ")", ">", "]", "}")

    /** 半角起首标点（仅在 [LATIN_IN_CJK_RULES] 为 true 时参与避尾） */
    private val LATIN_NO_LINE_END: Set<String> = hashSetOf("(", "<", "[", "{")

    /** 不得出现在行首的标点 = 可压收尾 ∪ 只避头标点 ∪ 收尾引号（全角部分） */
    val NO_LINE_START: Set<String> = COMPRESSIBLE_CLOSE + NO_LINE_START_ONLY + CLOSING_QUOTES

    /** 不得出现在行尾的标点 = 可压起首 ∪ 开引号（全角部分） */
    val NO_LINE_END: Set<String> = COMPRESSIBLE_OPEN + OPENING_QUOTES

    /**
     * 是否为收尾标点（行首禁则），即查 [NO_LINE_START]。
     *
     * [latinInCjkRules] 默认取 [LATIN_IN_CJK_RULES]，只在单测里显式传另一种取值做对照。
     */
    fun isPostPunctuation(string: String, latinInCjkRules: Boolean = LATIN_IN_CJK_RULES): Boolean =
        isNoLineStart(string, latinInCjkRules)

    /**
     * 是否为起首标点（行尾禁则），即查 [NO_LINE_END]。
     *
     * [latinInCjkRules] 默认取 [LATIN_IN_CJK_RULES]，只在单测里显式传另一种取值做对照。
     */
    fun isPrePunctuation(string: String, latinInCjkRules: Boolean = LATIN_IN_CJK_RULES): Boolean =
        isNoLineEnd(string, latinInCjkRules)

    /** 该字符不得出现在行首（避头）。语义化别名，新代码优先用它。 */
    fun isNoLineStart(string: String, latinInCjkRules: Boolean = LATIN_IN_CJK_RULES): Boolean {
        if (NO_LINE_START.contains(string)) return true
        return latinInCjkRules && LATIN_NO_LINE_START.contains(string)
    }

    /** 该字符不得出现在行尾（避尾）。语义化别名，新代码优先用它。 */
    fun isNoLineEnd(string: String, latinInCjkRules: Boolean = LATIN_IN_CJK_RULES): Boolean {
        if (NO_LINE_END.contains(string)) return true
        return latinInCjkRules && LATIN_NO_LINE_END.contains(string)
    }

    /** 是否为可压收尾标点（相邻标点挤压阶段用，见 [COMPRESSIBLE_CLOSE]） */
    fun isCompressibleClose(string: String): Boolean = COMPRESSIBLE_CLOSE.contains(string)

    /** 是否为可压起首标点（相邻标点挤压阶段用，见 [COMPRESSIBLE_OPEN]） */
    fun isCompressibleOpen(string: String): Boolean = COMPRESSIBLE_OPEN.contains(string)
}
