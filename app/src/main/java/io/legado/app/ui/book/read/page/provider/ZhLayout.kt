package io.legado.app.ui.book.read.page.provider

import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.text.Layout
import android.text.TextPaint
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min

/**
 * 针对中文的断行排版处理-by hoodie13
 * 因为StaticLayout对标点处理不符合国人习惯，继承Layout
 *
 * 相邻标点挤压（mtsk kern 语义）**不在本类里做**，而是由 [PunctuationSqueeze] 在上游把挤压量
 * 直接扣进逐字宽度数组（`TextChapterLayout` 的 `widthsArray`），本类拿到的 [widths] 已经是压过的。
 * 理由：同一份宽度既喂本类断行、也喂 `TextChapterLayout` 逐列画字符，两处各算一次必然对不上
 * （夹在行界的标点对只会在一处被压），所以扣减点只能有一个。
 *
 * 两条会与挤压叠加、改动宽度时必须一起回归的路径：
 * - 九宫格「邻字外推」：`TextChapterLayout.computeNeighborPush` 的 `widthAdd` 加在挤压之后的
 *   宽度上，同一个字符会同时带上「挤压扣减」与「外推加宽」；
 * - 命中字距：断行宽度见 `layoutWidthsArray`（widthsArray + 命中留白副本），列坐标另按留白
 *   让位，挤压必须在两者分叉**之前**完成，否则断行位置与列坐标会打架。
 *
 * @param compressedCharWidths 逐字符挤压量（[PunctuationSqueeze] 的产物，按字符偏移索引）。
 *   本轮只写入不读取，留给档 3 的推入式避头尾复用：推入阶段需要知道「这个标点已经被压掉多少」
 *   才能判断还能不能再往里推进。
 * @param ignorePunctRules true = 无视中文标点禁则：行满时一律按宽度正常断行，
 *   收尾标点可出现在行首（连带放行：开引号可出现在行尾、不再做标点压缩）。
 *   默认 false，保持原有的行首/行尾禁则与压缩行为。
 * */
@Suppress("MemberVisibilityCanBePrivate", "unused")
class ZhLayout(
    text: CharSequence,
    textPaint: TextPaint,
    width: Int,
    words: List<String>,
    widths: List<Float>,
    indentSize: Int,
    val compressedCharWidths: FloatArray? = null,
    private val ignorePunctRules: Boolean = false
) : Layout(text, textPaint, width, Alignment.ALIGN_NORMAL, 0f, 0f) {
    companion object {
        private val cnCharWidthCache = WeakHashMap<Paint, Float>()
    }

    private val defaultCapacity = 10
    var lineStart = IntArray(defaultCapacity)
    var lineWidth = FloatArray(defaultCapacity)
    private var lineCount = 0
    private val cnCharWidth = cnCharWidthCache[textPaint]
        ?: getDesiredWidth("我", textPaint).also {
            cnCharWidthCache[textPaint] = it
        }

    enum class BreakMod { NORMAL, BREAK_ONE_CHAR, BREAK_MORE_CHAR, CPS_1, CPS_2, CPS_3, }
    class Locate {
        var start: Float = 0f
        var end: Float = 0f
    }

    class Interval {
        var total: Float = 0f
        var single: Float = 0f
    }

    init {
        var line = 0
        var lineW = 0f
        var cwPre = 0f
        var length = 0
        words.forEachIndexed { index, s ->
            val cw = widths[index]
            var breakMod: BreakMod
            var breakLine = false
            lineW += cw
            var offset = 0f
            var breakCharCnt = 0

            if (lineW > width) {
                /*无视标点规则时：不区分标点，一律正常断行（标点可落在行首）*/
                breakMod = if (ignorePunctRules) {
                    BreakMod.NORMAL
                }
                /*禁止在行尾的标点处理*/
                else if (index >= 1 && isPrePanc(words[index - 1])) {
                    if (index >= 2 && isPrePanc(words[index - 2])) BreakMod.CPS_2//如果后面还有一个禁首标点则异常
                    else BreakMod.BREAK_ONE_CHAR //无异常场景
                }
                /*禁止在行首的标点处理*/
                else if (isPostPanc(words[index])) {
                    if (index >= 1 && isPostPanc(words[index - 1])) BreakMod.CPS_1//如果后面还有一个禁首标点则异常，不过三个连续行尾标点的用法不通用
                    else if (index >= 2 && isPrePanc(words[index - 2])) BreakMod.CPS_3//如果后面还有一个禁首标点则异常
                    else BreakMod.BREAK_ONE_CHAR //无异常场景
                } else {
                    BreakMod.NORMAL //无异常场景
                }

                /*判断上述逻辑解决不了的特殊情况*/
                var reCheck = false
                var breakIndex = 0
                if (breakMod == BreakMod.CPS_1 &&
                    (inCompressible(widths[index]) || inCompressible(widths[index - 1]))
                ) reCheck = true
                if (breakMod == BreakMod.CPS_2 &&
                    (inCompressible(widths[index - 1]) || inCompressible(widths[index - 2]))
                ) reCheck = true
                if (breakMod == BreakMod.CPS_3 &&
                    (inCompressible(widths[index]) || inCompressible(widths[index - 2]))
                ) reCheck = true
                if (breakMod > BreakMod.BREAK_MORE_CHAR
                    && index < words.lastIndex && isPostPanc(words[index + 1])
                ) reCheck = true

                /*特殊标点使用难保证显示效果，所以不考虑间隔，直接查找到能满足条件的分割字*/
                var breakLength = 0
                if (reCheck && index > 2) {
                    val startPos = if (line == 0) indentSize else getLineStart(line)
                    breakMod = BreakMod.NORMAL
                    for (i in (index) downTo 1 + startPos) {
                        if (i == index) {
                            breakIndex = 0
                            cwPre = 0f
                        } else {
                            breakIndex++
                            breakLength += words[i].length
                            cwPre += widths[i]
                        }
                        if (!isPostPanc(words[i]) && !isPrePanc(words[i - 1])) {
                            breakMod = BreakMod.BREAK_MORE_CHAR
                            break
                        }
                    }
                }

                when (breakMod) {
                    BreakMod.NORMAL -> {//模式0 正常断行
                        offset = cw
                        lineStart[line + 1] = length
                        breakCharCnt = 1
                    }

                    BreakMod.BREAK_ONE_CHAR -> {//模式1 当前行下移一个字
                        offset = cw + cwPre
                        lineStart[line + 1] = length - words[index - 1].length
                        breakCharCnt = 2
                    }

                    BreakMod.BREAK_MORE_CHAR -> {//模式2 当前行下移多个字
                        offset = cw + cwPre
                        lineStart[line + 1] = length - breakLength
                        breakCharCnt = breakIndex + 1
                    }

                    BreakMod.CPS_1 -> {//模式3 两个后置标点压缩
                        offset = 0f
                        lineStart[line + 1] = length + s.length
                        breakCharCnt = 0
                    }

                    BreakMod.CPS_2 -> { //模式4 前置标点压缩+前置标点压缩+字
                        offset = 0f
                        lineStart[line + 1] = length + s.length
                        breakCharCnt = 0
                    }

                    BreakMod.CPS_3 -> {//模式5 前置标点压缩+字+后置标点压缩
                        offset = 0f
                        lineStart[line + 1] = length + s.length
                        breakCharCnt = 0
                    }
                }
                breakLine = true
            }

            /*当前行写满情况下的断行*/
            if (breakLine) {
                lineWidth[line] = lineW - offset
                lineW = offset
                addLineArray(++line)
            }
            /*已到最后一个字符*/
            if ((words.lastIndex) == index) {
                if (!breakLine) {
                    offset = 0f
                    lineStart[line + 1] = length + s.length
                    lineWidth[line] = lineW - offset
                    lineW = offset
                    addLineArray(++line)
                }
                /*写满断行、段落末尾、且需要下移字符，这种特殊情况下要额外多一行*/
                else if (breakCharCnt > 0) {
                    lineStart[line + 1] = lineStart[line] + breakCharCnt
                    lineWidth[line] = lineW
                    addLineArray(++line)
                }
            }
            length += s.length
            cwPre = cw
        }

        lineCount = line

    }

    private fun addLineArray(line: Int) {
        if (lineStart.size <= line + 1) {
            lineStart = lineStart.copyOf(line + defaultCapacity)
            lineWidth = lineWidth.copyOf(line + defaultCapacity)
        }
    }

    private fun isPostPanc(string: String): Boolean {
        return PunctuationRules.isPostPunctuation(string)
    }

    private fun isPrePanc(string: String): Boolean {
        return PunctuationRules.isPrePunctuation(string)
    }

    private fun inCompressible(width: Float): Boolean {
        return width < cnCharWidth
    }

    fun getDesiredWidth(string: String, paint: TextPaint): Float {
        var width = paint.measureText(string)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            width += paint.letterSpacing * paint.textSize
        }
        return width
    }

    override fun getLineCount(): Int {
        return lineCount
    }

    override fun getLineTop(line: Int): Int {
        return 0
    }

    override fun getLineDescent(line: Int): Int {
        return 0
    }

    override fun getLineStart(line: Int): Int {
        return lineStart[line]
    }

    override fun getParagraphDirection(line: Int): Int {
        return 0
    }

    override fun getLineContainsTab(line: Int): Boolean {
        return true
    }

    override fun getLineDirections(line: Int): Directions? {
        return null
    }

    override fun getTopPadding(): Int {
        return 0
    }

    override fun getBottomPadding(): Int {
        return 0
    }

    override fun getLineWidth(line: Int): Float {
        return lineWidth[line]
    }

    override fun getEllipsisStart(line: Int): Int {
        return 0
    }

    override fun getEllipsisCount(line: Int): Int {
        return 0
    }

}

/**
 * 相邻标点精确挤压（对齐 mtsk `CJK.swift:171-197` 的 kern 语义，见 `analysis/08-typeset-alignment.md` §2.2）。
 *
 * 做法与 Legado 原先的「行满溢出 → `exceed()` 整行均摊」完全不同：
 * - 旧的：一行排不下才动，把溢出量 `溢出/行字数` 摊到整行每一处，单字约 0.05em —— 整行发虚；
 * - 本对象：排之前就按字形包围盒算出这一对标点之间真正可压的留白，一次压 0.2em~0.5em，
 *   只落在标点这一处。断行因此更早多进字，而两端对齐补回的空隙均摊到所有缝隙，于是
 *   「这处比别处窄一截」的相对关系被保留（这正是 kern 的语义，不是「把宽度改小」）。
 *
 * 为什么必须在宽度数组上扣、而不是在 [ZhLayout] 里扣：断行与逐列绘制用的是同一份逐字宽度，
 * 挤压只能有一个扣减点（详见 [ZhLayout] 类注释）。
 *
 * 公式（`em = textPaint.textSize`）：
 * ```
 * rightBlank(a) = max(0, advance(a) - ink(a).right)   // advance < 0.85em 的比例宽标点取 0
 * leftBlank(b)  = max(0, ink(b).left)                // 同上
 * amount = min(0.5em, rightBlank(a) + leftBlank(b) - 0.12em)，且要求 >= 0.2em
 * ```
 * `0.12em` 是最小留白（mtsk 的 `0.12em`，旧代码里 `cnCharWidth / 12.75 ≈ 0.078em` 是历史值），
 * `0.2em` 是触发门槛，`0.5em` 是单处上限（全角压到半角为止）。
 */
internal object PunctuationSqueeze {

    /** 推进量小于这个比例（相对 em）的字符视为半角/比例宽标点，不参与挤压 */
    private const val PROPORTIONAL_EM = 0.85f

    /** 标点之间必须保留的最小留白，mtsk 取 0.12em */
    private const val MIN_GAP_EM = 0.12f

    /** 单处最多压到半角 */
    private const val MAX_SQUEEZE_EM = 0.5f

    /** 小于这个量就别压了，压了也看不出来，还平白打乱断行 */
    private const val MIN_APPLY_EM = 0.2f

    /** 段首叠标点：让掉缩进后必须给标点留的最小留白，mtsk 取 0.04em */
    private const val START_MIN_GAP_EM = 0.04f

    /** 段首叠标点：小于这个量就不处理，mtsk 取 0.1em */
    private const val START_MIN_APPLY_EM = 0.1f

    /**
     * 参与挤压的标点 BMP 查表（收尾 ∪ 起首）。
     *
     * 两档都进表是因为 mtsk 的判定是 `isPunctuation(a) && isPunctuation(b)`（收尾 ∪ 起首），
     * a 只要求「是标点」而不限定收尾类。第二字符也必须是标点：标点后跟汉字时那段留白是句读的
     * 正常间距，压掉就成了「逗号贴字」，比不压更难看。用 BooleanArray 而不是 `Set<String>`：
     * 这段循环每段正文每个字符都要跑一次，单字符 `toString()` + 哈希会持续制造垃圾。
     */
    private val squeezePunct: BooleanArray = BooleanArray(Char.MAX_VALUE.code + 1).also { table ->
        (PunctuationRules.COMPRESSIBLE_CLOSE + PunctuationRules.COMPRESSIBLE_OPEN).forEach { punct ->
            if (punct.length == 1) table[punct[0].code] = true
        }
    }

    /**
     * 把挤压量扣进 [widths]（逐字符推进量，0 表示代理对/组合符的续位），并返回逐字符挤压量。
     *
     * @return 长度与 [text] 相同的挤压量数组；这一段落一处都没压时返回 null（调用方零成本）。
     *   数组按字符偏移索引，档 3 的推入式避头尾要靠它判断「这个标点还剩多少余量」。
     */
    fun applyToCharWidths(text: String, widths: FloatArray, paint: TextPaint): FloatArray? {
        if (text.length < 2) return null
        val em = paint.textSize
        if (em <= 0f) return null
        val minGap = MIN_GAP_EM * em
        val maxSqueeze = MAX_SQUEEZE_EM * em
        val minApply = MIN_APPLY_EM * em
        // 每段落只 new 一个 Rect，循环里复用；别每字符新建造成 GC 抖动
        val rect = Rect()
        var compressed: FloatArray? = null
        var index = 0
        while (index < text.length - 1) {
            val code = text[index].code
            if (code >= squeezePunct.size || !squeezePunct[code]) {
                index++
                continue
            }
            val advanceA = widths[index]
            if (advanceA <= 0f) {
                index++
                continue
            }
            // 下一个「簇的基字」：跳过宽度为 0 的续位（代理对低半、组合符）与零宽字符
            var next = index + 1
            while (next < text.length && (widths[next] <= 0f || isZeroWidthChar(text[next]))) next++
            if (next >= text.length) break
            // 只有「标点 + 标点」这一对才压（mtsk 同口径），标点后跟汉字不动
            val nextCode = text[next].code
            if (nextCode >= squeezePunct.size || !squeezePunct[nextCode]) {
                index++
                continue
            }
            val rightBlank = trailingBlank(paint, text, index, advanceA, em, rect)
            val leftBlank = leadingBlank(paint, text, next, widths[next], em, rect)
            val amount = min(maxSqueeze, rightBlank + leftBlank - minGap)
            if (amount >= minApply) {
                widths[index] = advanceA - amount
                val target = compressed ?: FloatArray(text.length).also { compressed = it }
                target[index] = amount
            }
            index++
        }
        return compressed
    }

    /** 收尾标点右侧的真实留白（字形墨水盒右缘到推进量之间） */
    private fun trailingBlank(
        paint: Paint,
        text: String,
        index: Int,
        advance: Float,
        em: Float,
        rect: Rect,
    ): Float {
        if (advance < PROPORTIONAL_EM * em) return 0f
        paint.getTextBounds(text, index, index + 1, rect)
        return max(0f, advance - rect.right)
    }

    /** 起首标点左侧的真实留白 */
    private fun leadingBlank(
        paint: Paint,
        text: String,
        index: Int,
        advance: Float,
        em: Float,
        rect: Rect,
    ): Float {
        if (advance < PROPORTIONAL_EM * em) return 0f
        paint.getTextBounds(text, index, index + 1, rect)
        return max(0f, rect.left.toFloat())
    }

    /**
     * 段首叠标点压缩（对齐 mtsk `compressParagraphStartOpening`，见 `analysis/08-typeset-alignment.md`
     * §2.3）。
     *
     * 段首第一个非空白字符若是可压起首标点（`PunctuationRules.COMPRESSIBLE_OPEN`：`「『（《〈【〔〖［｛`），
     * 把它左侧的留白让掉：整段首行左移 `amount = min(0.5em, leftBlank(该字) - 0.04em)`，
     * 要求 `amount > 0.1em`。
     *
     * **不压这个标点的字形宽度** —— 只让掉它前面的缩进，等价于 iOS 的
     * `firstLineHeadIndent -= amount`。Legado 的段首缩进是正文里真实的「　」，所以落成
     * 「把最后一个缩进字符的推进量减掉 amount」：断行与逐列绘制读的是同一份宽度，首行内容因此
     * 整体左移 amount，而两端对齐会把行尾照旧拉回正文列右边界。
     *
     * 没有缩进的段落（被图片分割出的续段、标题、用户把段首缩进关掉）不处理：没有可让的缩进，
     * 硬让只会把正文排进页边距里。
     *
     * @param widths 逐字符推进量（**会被就地修改**：扣掉最后一个缩进字符的宽度）
     * @return 本次让掉的量（像素）；不处理时返回 0
     */
    fun paragraphStartOpening(
        text: String,
        widths: FloatArray,
        paint: TextPaint,
        indentLength: Int,
    ): Float {
        val em = paint.textSize
        if (em <= 0f) return 0f
        // 必须有缩进才有可让的东西（无缩进的续段/标题/用户关掉缩进都不处理）
        if (indentLength <= 0 || indentLength >= text.length) return 0f
        // 段首第一个非空白字符（缩进之后还可能跟着空白）
        var first = indentLength
        while (first < text.length && isIndentBlank(text[first])) first++
        if (first >= text.length) return 0f
        if (!PunctuationRules.isCompressibleOpen(text[first].toString())) return 0f
        val advance = widths[first]
        if (advance <= 0f) return 0f
        val blank = leadingBlank(paint, text, first, advance, em, Rect())
        val amount = min(MAX_SQUEEZE_EM * em, blank - START_MIN_GAP_EM * em)
        if (amount <= START_MIN_APPLY_EM * em) return 0f
        // 缩进字符本身不够宽时放弃，别把推进量减成负数
        val indentIndex = indentLength - 1
        if (widths[indentIndex] <= amount) return 0f
        widths[indentIndex] -= amount
        return amount
    }

    /** 段首缩进用的空白（mtsk 同口径：半角空格、表意空格、制表符、不换行空格） */
    private fun isIndentBlank(char: Char): Boolean {
        val code = char.code
        return code == 0x20 || code == 0x3000 || code == 0x09 || code == 0xA0
    }

    /** 与 `TextChapterLayout.isZeroWidthChar` 同口径：这些字符不占宽度，找下一簇时要跳过 */
    private fun isZeroWidthChar(char: Char): Boolean {
        val code = char.code
        return code == 8203 || code == 8204 || code == 8205 || code == 8288
    }
}
