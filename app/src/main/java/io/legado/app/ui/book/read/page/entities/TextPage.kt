package io.legado.app.ui.book.read.page.entities

import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import androidx.annotation.Keep
import androidx.core.graphics.withTranslation
import io.legado.app.R
import io.legado.app.help.PaintPool
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.ui.book.read.page.ContentTextView
import io.legado.app.ui.book.read.page.entities.TextChapter.Companion.emptyTextChapter
import io.legado.app.ui.book.read.page.entities.column.TextBaseColumn
import io.legado.app.ui.book.read.page.entities.column.TextColumn
import io.legado.app.ui.book.read.page.provider.ChapterProvider
import io.legado.app.model.tts.ReadAloudHighlight
import io.legado.app.utils.canvasrecorder.CanvasRecorderFactory
import io.legado.app.utils.canvasrecorder.recordIfNeeded
import io.legado.app.utils.dpToPx
import splitties.init.appCtx
import java.text.DecimalFormat
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 页面信息
 */
@Keep
@Suppress("unused", "MemberVisibilityCanBePrivate")
data class TextPage(
    var index: Int = 0,
    var text: String = appCtx.getString(R.string.data_loading),
    var title: String = appCtx.getString(R.string.data_loading),
    private val textLines: ArrayList<TextLine> = arrayListOf(),
    var chapterSize: Int = 0,
    var chapterIndex: Int = 0,
    var height: Float = 0f,
    var leftLineSize: Int = 0,
    var renderHeight: Int = 0,
) {

    companion object {
        val readProgressFormatter = DecimalFormat("0.0%")
        val emptyTextPage = TextPage()

        /** 段间距在页底均摊里的相对权重（对齐 mtsk 的段间 3 : 行间 1） */
        private const val PARAGRAPH_GAP_WEIGHT = 3f
    }

    val lines: List<TextLine> get() = textLines
    val lineSize: Int get() = textLines.size
    val charSize: Int get() = text.length.coerceAtLeast(1)
    val chapterPosition: Int get() = textLines.first().chapterPosition
    val searchResult = hashSetOf<TextBaseColumn>()
    var isMsgPage: Boolean = false
    var canvasRecorder = CanvasRecorderFactory.create(true)
    var doublePage = false
    var paddingTop = ChapterProvider.paddingTop
    var isCompleted = false
    var hasReadAloudSpan = false
    /** 本页是否有「朗读已读」底色的列；false 时清理/刷新可以整页跳过 */
    var hasReadAloudColumn = false
    var hasAnimatedContent = false
    var isResumed = false

    @JvmField
    var textChapter = emptyTextChapter
    val pageSize get() = textChapter.pageSize

    val paragraphs by lazy {
        paragraphsInternal
    }

    val paragraphsInternal: ArrayList<TextParagraph>
        get() {
            val paragraphs = arrayListOf<TextParagraph>()
            val lines = textLines.filter { it.paragraphNum > 0 }
            // 整页没有属于段落的行（例如这一页只排了一行空行）时返回空表，
            // 否则下面的 first() 会抛 NoSuchElementException
            if (lines.isEmpty()) return paragraphs
            val offset = lines.first().paragraphNum - 1
            lines.forEach { line ->
                if (paragraphs.lastIndex < line.paragraphNum - offset - 1) {
                    paragraphs.add(TextParagraph(0))
                }
                paragraphs[line.paragraphNum - offset - 1].textLines.add(line)
            }
            return paragraphs
        }

    fun addLine(line: TextLine) {
        line.textPage = this
        if (line.hasAnimatedColumn) {
            hasAnimatedContent = true
        }
        if (line.hasReadAloudColumn) {
            hasReadAloudColumn = true
        }
        textLines.add(line)
    }

    fun getLine(index: Int): TextLine = textLines.getOrElse(index) {
        textLines.lastOrNull() ?: TextLine.emptyTextLine
    }

    /**
     * 底部对齐更新行位置。
     *
     * 语义对齐 mtsk 精排的 vertical justify（`analysis/08-typeset-alignment.md` §2.5）：
     * - 含块级插图的页整页不摊：图片高度不可拉伸，拉开行间反而难看；
     * - 不足 3 行的页不摊；
     * - 剩余高度按"段间 3 : 行间 1"的权重摊开，段落节奏不被抹平；
     * - 首行不动，末行拿到剩余高度的全部（末行贴住页底）；双页左右两栏各自摊。
     *
     * 只改行的 y 坐标，不动断行与字符偏移。
     */
    fun upLinesPosition() {
        if (!ReadBookConfig.textBottomJustify) return
        if (textLines.any { it.isImage }) return
        if (textLines.size < 3) return
        if (leftLineSize == 0) {
            leftLineSize = lineSize
        }
        spreadLinesToBottom(1, leftLineSize, addToPageHeight = true)
        if (leftLineSize == lineSize) return
        // 双页右栏同理：栏首行与左栏首行一样不动，从它的下一行开始摊
        spreadLinesToBottom(leftLineSize + 1, textLines.size, addToPageHeight = false)
    }

    /**
     * 把页底剩余高度摊到 [startIndex] 到 [endExclusive]（不含）的各行上。
     *
     * 权重看"这一行上面那行是不是段落结尾"：是则 3、否则 1，与 mtsk 的段间/行间 3 : 1 一致；
     * 权重归一后末行正好拿到剩余高度的全部。
     *
     * 剩余高度超过两个行高就跳过：Legado 的排版是逐行贪心填充，正常页的剩余恒小于一个行高，
     * 超过两个行高基本是章末页、后面紧跟大图或 [newpage] 强制分页——这些页面本就该留白，
     * 拉伸只会把几行字摊得很松（mtsk 那边是靠"章末页不摊"单独挡掉的，Legado 拿不到这个信息）。
     */
    private fun spreadLinesToBottom(startIndex: Int, endExclusive: Int, addToPageHeight: Boolean) {
        val count = endExclusive - startIndex
        if (count <= 0) return
        val lastLine = textLines[endExclusive - 1]
        val lastLineHeight = lastLine.lineBottom - lastLine.lineTop
        if (lastLineHeight <= 0f) return
        val surplus = ChapterProvider.visibleBottom - lastLine.lineBottom
        // 剩余不足半像素（本来就贴底）或超过两个行高都不拉伸
        if (surplus <= 0.5f || surplus > lastLineHeight * 2f) return
        if (addToPageHeight) height += surplus
        var totalWeight = 0f
        for (index in 0 until count) {
            totalWeight += gapWeightBefore(startIndex + index)
        }
        if (totalWeight <= 0f) return
        var shift = 0f
        for (index in 0 until count) {
            shift += surplus * gapWeightBefore(startIndex + index) / totalWeight
            val line = textLines[startIndex + index]
            line.lineTop += shift
            line.lineBase += shift
            line.lineBottom += shift
        }
    }

    /**
     * 第 [lineIndex] 行上方那个间距的权重：上一行是段落结尾算段间（3），否则算行间（1）。
     * 分摊时按权重归一，段落节奏因此不会被页底均摊抹平（对齐 mtsk 的段间 3 : 行间 1）。
     */
    private fun gapWeightBefore(lineIndex: Int): Float =
        if (textLines[lineIndex - 1].isParagraphEnd) PARAGRAPH_GAP_WEIGHT else 1f

    /**
     * 计算文字位置,只用作单页面内容
     */
    @Suppress("DEPRECATION")
    fun format(): TextPage {
        if (textLines.isEmpty()) isMsgPage = true
        if (isMsgPage && ChapterProvider.viewWidth > 0) {
            textLines.clear()
            val visibleWidth = ChapterProvider.visibleRight - ChapterProvider.paddingLeft
            val paint = ChapterProvider.contentPaint
            val layout = StaticLayout(
                text,
                paint,
                visibleWidth,
                Layout.Alignment.ALIGN_NORMAL,
                1f,
                0f,
                false,
            )
            val letterSpacing = paint.letterSpacing * paint.textSize
            var y = (ChapterProvider.visibleHeight - layout.height) / 2f
            if (y < 0) y = 0f
            for (lineIndex in 0 until layout.lineCount) {
                val textLine = TextLine()
                textLine.lineTop = ChapterProvider.paddingTop + y + layout.getLineTop(lineIndex)
                textLine.lineBase =
                    ChapterProvider.paddingTop + y + layout.getLineBaseline(lineIndex)
                textLine.lineBottom =
                    ChapterProvider.paddingTop + y + layout.getLineBottom(lineIndex)
                var x = ChapterProvider.paddingLeft +
                    (visibleWidth - layout.getLineMax(lineIndex)) / 2
                textLine.text =
                    text.substring(layout.getLineStart(lineIndex), layout.getLineEnd(lineIndex))
                for (i in textLine.text.indices) {
                    val char = textLine.text[i].toString()
                    var cw = StaticLayout.getDesiredWidth(char, paint)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        cw += letterSpacing
                    }
                    val x1 = x + cw
                    textLine.addColumn(
                        TextColumn(start = x, end = x1, char),
                    )
                    x = x1
                }
                addLine(textLine)
            }
            height = ChapterProvider.visibleHeight.toFloat()
            upRenderHeight()
            invalidate()
            isCompleted = true
        }
        return this
    }

    /**
     * 移除朗读标志
     */
    fun removePageAloudSpan(): TextPage {
        if (!hasReadAloudSpan) {
            return this
        }
        hasReadAloudSpan = false
        for (i in textLines.indices) {
            textLines[i].isReadAloud = false
        }
        return this
    }

    /**
     * 更新朗读标志
     * @param aloudSpanStart 朗读文字开始位置
     */
    fun upPageAloudSpan(aloudSpanStart: Int) {
        removePageAloudSpan()
        var lineStart = 0
        for (index in textLines.indices) {
            val textLine = textLines[index]
            val lineLength = textLine.text.length + if (textLine.isParagraphEnd) 1 else 0
            if (aloudSpanStart >= lineStart && aloudSpanStart < lineStart + lineLength) {
                for (i in index - 1 downTo 0) {
                    if (textLines[i].isParagraphEnd) {
                        break
                    } else {
                        textLines[i].isReadAloud = true
                    }
                }
                for (i in index until textLines.size) {
                    if (textLines[i].isParagraphEnd) {
                        textLines[i].isReadAloud = true
                        break
                    } else {
                        textLines[i].isReadAloud = true
                    }
                }
                break
            }
            lineStart += lineLength
        }
    }

    /**
     * 按章内字符区间给本页「朗读中·已读」的列打底色标记（T11 运行期通道）。
     *
     * 映射全部现算：行的章内偏移取 [TextLine.chapterPosition]，列→字符按
     * [TextBaseColumn.charData] 的长度累加。**不缓存任何页号/行号/像素**，
     * 所以字体、字号、行距改动引发整章重排后，下一次调用会重新映射到同一段字上。
     *
     * 只改列标记（纯绘制状态），不写数据库、不改用户高亮规则。
     *
     * @param range 章内字符区间（含首不含尾）；`null` 表示清空本页标记
     * @return 是否有列标记发生变化（调用方据此决定是否重绘）
     */
    fun applyReadAloudHighlight(range: IntRange?): Boolean {
        if (textLines.isEmpty()) {
            val cleared = hasReadAloudColumn
            hasReadAloudColumn = false
            return cleared
        }
        val pageStart = chapterPosition
        val pageEnd = pageStart + text.length
        val visible = ReadAloudHighlight.intersects(range, pageStart, pageEnd)
        if (!visible && !hasReadAloudColumn) return false
        val first = if (visible) range!!.first else Int.MAX_VALUE
        val last = if (visible) range!!.last else Int.MIN_VALUE
        var changed = false
        var marked = false
        for (line in textLines) {
            var offset = line.chapterPosition
            for (column in line.columns) {
                val textColumn = column as? TextBaseColumn
                if (textColumn == null) {
                    // 图片/气泡等非文字列在行文本里占一个占位字符
                    offset += 1
                    continue
                }
                val length = textColumn.charData.length
                val hit = visible && length > 0 && textColumn.charData.isNotBlank() &&
                    offset + length > first && offset <= last
                if (textColumn.isReadAloud != hit) {
                    textColumn.isReadAloud = hit
                    changed = true
                }
                if (hit) marked = true
                offset += length
            }
        }
        hasReadAloudColumn = marked
        return changed
    }

    /**
     * 阅读进度
     */
    val readProgress: String
        get() {
            val df = readProgressFormatter
            if (chapterSize == 0 || pageSize == 0 && chapterIndex == 0) {
                return "0.0%"
            } else if (pageSize == 0) {
                return df.format((chapterIndex + 1.0f) / chapterSize.toDouble())
            }
            var percent =
                df.format(chapterIndex * 1.0f / chapterSize + 1.0f / chapterSize * (index + 1) / pageSize.toDouble())
            if (percent == "100.0%" && (chapterIndex + 1 != chapterSize || index + 1 != pageSize)) {
                percent = "99.9%"
            }
            return percent
        }

    /**
     * 根据行和列返回字符在本页的位置
     * @param lineIndex 字符在第几行
     * @param columnIndex 字符在第几列
     * @return 字符在本页位置
     */
    fun getPosByLineColumn(lineIndex: Int, columnIndex: Int): Int {
        var length = 0
        val maxIndex = min(lineIndex, lineSize - 1)
        for (index in 0 until maxIndex) {
            length += textLines[index].charSize
            if (textLines[index].isParagraphEnd) {
                length++
            }
        }
        val columns = textLines[maxIndex].columns
        for (index in 0 until columnIndex) {
            val column = columns[index]
            if (column is TextBaseColumn) {
                length += column.charData.length
            }
        }
        return length
    }

    /**
     * @return 页面所在章节
     */
    fun getTextChapter(): TextChapter = textChapter

    /**
     * 判断章节字符位置是否在这一页中
     *
     * @param chapterPos 章节字符位置
     * @return
     */
    fun containPos(chapterPos: Int): Boolean {
        val line = lines.first()
        val startPos = line.chapterPosition
        val endPos = startPos + charSize
        return chapterPos in startPos..<endPos
    }

    fun draw(view: ContentTextView, canvas: Canvas, relativeOffset: Float) {
        if (AppConfig.optimizeRender && !hasAnimatedContent) {
            render(view)
            canvas.withTranslation(0f, relativeOffset) {
                canvasRecorder.draw(this)
            }
        } else {
            canvas.withTranslation(0f, relativeOffset) {
                drawPage(view, this)
            }
        }
    }

    private fun drawDebugInfo(canvas: Canvas) {
        ChapterProvider.run {
            val paint = PaintPool.obtain()
            paint.style = Paint.Style.STROKE
            canvas.drawRect(
                paddingLeft.toFloat(),
                0f,
                (paddingLeft + visibleWidth).toFloat(),
                height - 1.dpToPx(),
                paint,
            )
            PaintPool.recycle(paint)
        }
    }

    private fun drawPage(view: ContentTextView, canvas: Canvas) {
        for (i in lines.indices) {
            val line = lines[i]
            canvas.withTranslation(0f, line.lineTop) {
                line.draw(view, this)
            }
        }
    }

    fun render(view: ContentTextView): Boolean {
        if (!isCompleted) return false
        if (hasAnimatedContent) return false
        return canvasRecorder.recordIfNeeded(view.width, renderHeight + 10.dpToPx()) {
            // 高度留余，避免图片过高时被截断 下划线最远10dp
            drawPage(view, this)
        }
    }

    fun invalidate() {
        canvasRecorder.invalidate()
    }

    fun invalidateAll() {
        for (i in lines.indices) {
            lines[i].invalidateSelf()
        }
        invalidate()
    }

    fun recycleRecorders() {
        canvasRecorder.recycle()
        for (i in lines.indices) {
            lines[i].recycleRecorder()
        }
    }

    fun hasImageOrEmpty(): Boolean = textLines.any { it.isImage } || textLines.isEmpty()

    fun upRenderHeight() {
        renderHeight = ceil(lines.last().lineBottom).toInt()
        if (leftLineSize > 0 && leftLineSize != lines.size) {
            val leftHeight = ceil(lines[leftLineSize - 1].lineBottom).toInt()
            renderHeight = max(renderHeight, leftHeight)
        }
    }
}
