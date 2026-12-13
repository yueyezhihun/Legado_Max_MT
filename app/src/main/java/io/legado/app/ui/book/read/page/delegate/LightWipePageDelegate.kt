package io.legado.app.ui.book.read.page.delegate

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import androidx.core.graphics.withClip
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.entities.PageDirection

/**
 * 光扫翻页：像一道扫光从一侧推过去，扫过的地方换成目标页。
 *
 * ## 视觉效果
 * 目标页在整屏打底，当前页只保留「还没被扫到」的一侧；两者交界处是一条带宽固定（屏宽的
 * [bandRatio]）的软过渡带：当前页在带内按线性渐变从全不透明淡到全透明（`PorterDuff.DST_IN`），
 * 过渡带上再叠一道 3 段式高光（中间最亮）和一道极淡的阴影缝，让交界看起来像「光扫过纸面」
 * 而不是硬切。前翻（[PageDirection.PREV]）整条逻辑左右镜像。
 *
 * mtsk 原版是 `CAGradientLayer` 当遮罩做扫描；这里等价的做法是「固定宽度的渐变遮罩 + 平移」，
 * 只是把遮罩的平移量绑到 scroller 的 touchX 上（见下）。
 *
 * ## 性能约束（改这个类之前先读）
 * - **动画期间只合成两张已录制好的页位图**（[HorizontalPageDelegate.curRecorder] / next /
 *   prev），不碰 `PageView`，不重新测量、不重排正文：每帧只有 3~4 个 draw 调用。
 * - 软过渡带只在带宽范围内 `saveLayer`（一块「屏宽 10% × 屏高」的小层），不是整屏层；
 *   整屏 `saveLayer` 在低端机上会每帧新申请大纹理，是这类特效最常见的掉帧来源。
 * - 三个 `LinearGradient` 只在 [setViewSize] 里建一次，每帧只用 `setLocalMatrix` 平移，
 *   避免每帧 new 渐变对象造成 GC 抖动。
 *
 * ## 进度来源
 * 不自己起 ValueAnimator，沿用基类的 `Scroller`：翻页进度 = 位移 / 屏宽。
 * 点击翻页时基类会从 [ReadView.startX] 滑到起点 ∓ 屏宽，正好走完整 0→1；
 * 手指拖动时进度跟着手指；拖动中途松手回弹（[isCancel]）时进度回到 0，
 * 中断/点击翻页的既有约定（[abortAnim]、`onScroll`、九宫格与长按选择）完全交给基类。
 *
 * ## 真机验证
 * 1. 阅读页 → 翻页动画选「光扫」，点击/音量键/拖动三种方式各翻 20 页：
 *    - 拖动时画面跟手、松手回弹不闪回旧内容；
 *    - 页首/页尾（无上一页/下一页）只弹 snackbar，不出动画、不白屏。
 * 2. 关键帧：临时把 [AnimDurationForDebugMs] 改成 `3000` 编译一份，用系统录屏 60fps
 *    逐帧看：交界带应该是「当前页渐隐 + 一条亮缝」，不带锯齿、不带黑色硬边；
 *    顺手确认正文没有在动画中途跳动（跳到别的行/字号变化 = 有人误在 onDraw 里做了排版）。
 * 3. 掉帧：`adb shell dumpsys gfxinfo <包名> reset`，翻 50 页后再 `dumpsys gfxinfo`，
 *    看 `Janky frames` 与 `95th percentile`：目标 jank < 5%，95th < 16ms。
 *    另开 `adb shell dumpsys SurfaceFlinger --latency` 或 Studio Profiler 的 GPU 视图，
 *    确认没有「layer 数量/帧」的持续增长（增长 = saveLayer 没 restore 或每帧新建层）。
 */
class LightWipePageDelegate(readView: ReadView) : HorizontalPageDelegate(readView) {

    /** 软过渡带宽度占屏宽的比例 */
    private val bandRatio = 0.10f

    /** 过渡带宽度（px），随 [setViewSize] 更新 */
    private var bandWidth = 0f

    /** 当前页在过渡带内的淡出遮罩（左→右 alpha 0→1），本地坐标 [0, bandWidth] */
    private var maskShader: LinearGradient? = null

    /** 同上，反方向（左→右 alpha 1→0），用于前翻 */
    private var maskShaderReverse: LinearGradient? = null

    /** 过渡带高光（中间最亮的 3 段式白） */
    private var glowShader: LinearGradient? = null

    /** 过渡带阴影缝，让白纸底色上也能看出扫过的边界 */
    private var shadeShader: LinearGradient? = null

    private val maskPaint = Paint().apply {
        isAntiAlias = true
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 只改平移量，避免每帧新建渐变 */
    private val shaderMatrix = Matrix()

    override fun setViewSize(width: Int, height: Int) {
        super.setViewSize(width, height)
        val newBand = width * bandRatio
        if (newBand <= 0f) return
        if (newBand == bandWidth && maskShader != null) return
        bandWidth = newBand
        val colorsFadeIn = intArrayOf(Color.TRANSPARENT, Color.BLACK)
        val positionsFadeIn = floatArrayOf(0f, 1f)
        maskShader = LinearGradient(
            0f, 0f, bandWidth, 0f, colorsFadeIn, positionsFadeIn, Shader.TileMode.CLAMP
        )
        maskShaderReverse = LinearGradient(
            0f, 0f, bandWidth, 0f,
            intArrayOf(Color.BLACK, Color.TRANSPARENT), positionsFadeIn, Shader.TileMode.CLAMP
        )
        val colorsGlow = intArrayOf(0x00FFFFFF, 0x46FFFFFF, 0x00FFFFFF)
        glowShader = LinearGradient(
            0f, 0f, bandWidth, 0f, colorsGlow, THREEPOINT, Shader.TileMode.CLAMP
        )
        val colorsShade = intArrayOf(0x00000000, 0x14000000, 0x00000000)
        shadeShader = LinearGradient(
            0f, 0f, bandWidth, 0f, colorsShade, THREEPOINT, Shader.TileMode.CLAMP
        )
    }

    override fun onAnimStart(animationSpeed: Int) {
        // 调试挡位见 AnimDurationForDebugMs
        val speed = if (AnimDurationForDebugMs > 0) AnimDurationForDebugMs else animationSpeed
        val distanceX: Float
        when (mDirection) {
            PageDirection.NEXT -> distanceX =
                if (isCancel) {
                    var dis = viewWidth - startX + touchX
                    if (dis > viewWidth) {
                        dis = viewWidth.toFloat()
                    }
                    viewWidth - dis
                } else {
                    -(touchX + (viewWidth - startX))
                }

            else -> distanceX =
                if (isCancel) {
                    -(touchX - startX)
                } else {
                    viewWidth - (touchX - startX)
                }
        }
        startScroll(touchX.toInt(), 0, distanceX.toInt(), 0, speed)
    }

    override fun onAnimStop() {
        if (!isCancel) {
            readView.fillPage(mDirection)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!isRunning || viewWidth <= 0 || viewHeight <= 0) return
        val offsetX = touchX - startX
        // 与 CoverPageDelegate 一致：拖到"反方向"时画面保持当前页，不叠加特效
        if ((mDirection == PageDirection.NEXT && offsetX > 0)
            || (mDirection == PageDirection.PREV && offsetX < 0)
        ) {
            return
        }
        val rawProgress = when (mDirection) {
            PageDirection.NEXT -> -offsetX / viewWidth
            PageDirection.PREV -> offsetX / viewWidth
            else -> return
        }
        if (rawProgress <= 0f) return
        val progress = if (rawProgress > 1f) 1f else rawProgress

        val w = viewWidth.toFloat()
        val h = viewHeight.toFloat()
        val band = bandWidth
        if (band <= 0f) return
        val fromLeft = mDirection == PageDirection.NEXT
        // 目标页：后翻用下一页，前翻用上一页（均由基类 setBitmap 录好）
        val target = if (fromLeft) nextRecorder else prevRecorder
        // 扫掠边界（过渡带中心）从屏幕外进、到屏幕外出，保证首尾都干净
        val edge = if (fromLeft) {
            -band / 2f + progress * (w + band)
        } else {
            w + band / 2f - progress * (w + band)
        }
        val bandLeft = edge - band / 2f
        val bandRight = edge + band / 2f
        val clipLeft = if (bandLeft < 0f) 0f else bandLeft
        val clipRight = if (bandRight > w) w else bandRight

        // 1. 目标页整屏打底（一次纹理绘制，比先 clip 再画更便宜）
        target.draw(canvas)

        // 2. 没被扫到的那一侧换成当前页（硬边，靠下面的过渡带柔化）
        if (fromLeft) {
            if (bandRight < w) {
                canvas.withClip(bandRight, 0f, w, h) {
                    curRecorder.draw(this)
                }
            }
        } else {
            if (bandLeft > 0f) {
                canvas.withClip(0f, 0f, bandLeft, h) {
                    curRecorder.draw(this)
                }
            }
        }

        if (clipLeft >= clipRight) return

        // 3. 过渡带：当前页按渐变淡出（只在这条带内开层）
        val mask = if (fromLeft) maskShader else maskShaderReverse
        if (mask != null) {
            canvas.saveLayer(clipLeft, 0f, clipRight, h, null)
            curRecorder.draw(canvas)
            shaderMatrix.setTranslate(bandLeft, 0f)
            mask.setLocalMatrix(shaderMatrix)
            maskPaint.shader = mask
            canvas.drawRect(clipLeft, 0f, clipRight, h, maskPaint)
            canvas.restore()
        }

        // 4. 阴影缝 + 高光：白纸底色上也能看清扫过的边界
        shaderMatrix.setTranslate(bandLeft, 0f)
        shadeShader?.let {
            it.setLocalMatrix(shaderMatrix)
            shadePaint.shader = it
            canvas.drawRect(clipLeft, 0f, clipRight, h, shadePaint)
        }
        glowShader?.let {
            it.setLocalMatrix(shaderMatrix)
            glowPaint.shader = it
            canvas.drawRect(clipLeft, 0f, clipRight, h, glowPaint)
        }
    }

    companion object {
        private val THREEPOINT = floatArrayOf(0f, 0.5f, 1f)

        /** 仅调试用：改成 3000 可把动画放慢到 3s 便于肉眼确认关键帧，提交前必须改回 0 */
        private const val AnimDurationForDebugMs = 0
    }

}
