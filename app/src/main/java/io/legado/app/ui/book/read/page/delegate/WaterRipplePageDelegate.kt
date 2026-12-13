package io.legado.app.ui.book.read.page.delegate

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import io.legado.app.ui.book.read.page.ReadView
import io.legado.app.ui.book.read.page.entities.PageDirection
import io.legado.app.utils.dpToPx
import io.legado.app.utils.screenshot
import kotlin.math.hypot

/**
 * 水波翻页：以屏幕中心为圆心，一圈同心涟漪扩散开，涟漪扫过的地方换成目标页。
 *
 * ## 视觉效果
 * 当前页打底，目标页被裁在一个半径随进度增长的圆里，所以画面是「中心先变、边缘最后变」；
 * 波前一串宽度递增、alpha 递减的描边圆环 + 波后两圈余波，让硬裁圆的边缘看起来像水纹，
 * 这也是低版本 Canvas 路径的全部代价（一条 clipPath + 若干 drawCircle，无离屏层）。
 *
 * API 33+（TIRAMISU）优先走 [RippleShaderRenderer]：`RuntimeShader`（AGSL）整流一张全屏，把两张页
 * 位图当 `uniform shader` 采样，波前附近做径向折射位移 + 高光，观感比 Canvas 版更接近 mtsk 的
 * `CAShapeLayer` 同心环。AGSL 编译/采样有任何异常都会**永久回退**到 Canvas 路径（`shaderDisabled`），
 * 不会每帧重试，也不会闪退。若线上发现 API 33+ 画面异常，把 [USE_RUNTIME_SHADER] 置 false 即可全局
 * 退回 Canvas 路径，两条路径都完整可用。
 *
 * 注意门槛是 **API 33 而不是 31**：`RuntimeShader` 类本身是 API 31 加的，但
 * `setInputShader` / `setFloatUniform` 是 API 33 才有的（API 31/32 上只能 `setInputBuffer`），
 * 这里的 shader 需要把两张页位图当采样器传进去，所以实际最低门槛是 33。
 *
 * ## 性能约束（改这个类之前先读）
 * - **动画期间只用两张已渲染的页位图合成**，不碰 `PageView`：不重新测量、不重排正文，
 *   因此动画中途正文不会跳行/变字号。
 * - Canvas 路径**不 `saveLayer`**：整屏离屏层在低端机上每帧要吃一块全屏纹理，是掉帧主因。
 * - shader 与 `BitmapShader` 只在位图对象变化时重建；每帧只 `setFloatUniform`。
 *
 * ## 进度来源
 * 与 [LightWipePageDelegate] 一样，进度取自基类 `Scroller` 的位移（位移 / 屏宽），
 * 点击翻页走完整 0→1，拖动跟手、回弹归零。中断、`abortAnim`、九宫格点击、长按选择全部沿用
 * [HorizontalPageDelegate] 的既有约定，本类不拦截触摸事件。
 *
 * ## 真机验证
 * 1. 阅读页 → 翻页动画选「水波」，点击/音量键/拖动各翻 20 页；重点看页尾/页首无下一页时只弹
 *    snackbar、不出动画。
 * 2. 关键帧：把 [AnimDurationForDebugMs] 改成 `3000` 编译一份并录屏，逐帧确认圆心、扩散方向、
 *    波前环形高光都对，且正文不跳动；再切一次「上一页」，确认反向也是从中心扩散（不是反转的顺序）。
 * 3. 两种实现都要验：API 33+ 机器覆盖 shader 路径；API 23~30（或把 [USE_RUNTIME_SHADER] 置 false）
 *    覆盖 Canvas 路径，两者观感和时长应一致，不允许一条能跑一条黑屏。
 * 4. 掉帧：`adb shell dumpsys gfxinfo <包名> reset` → 翻 50 页 → `dumpsys gfxinfo`，
 *    看 `Janky frames`（目标 < 5%）与 `95th percentile`（目标 < 16ms）；再用
 *    `adb shell dumpsys meminfo <包名>` 确认翻页过程中 Graphics/Java heap 没有单调增长
 *    （增长 = 位图或 RuntimeShader 泄漏）。
 */
class WaterRipplePageDelegate(readView: ReadView) : HorizontalPageDelegate(readView) {

    private var curBitmap: Bitmap? = null

    /** 目标页（后翻是下一页，前翻是上一页） */
    private var targetBitmap: Bitmap? = null

    /** 截图复用的 Canvas，避免每帧 new */
    private val shotCanvas: Canvas = Canvas()

    private val circlePath = Path()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    /** 圆心到屏幕最远角的距离，进度 1 时圆必须盖满全屏 */
    private var maxRadius = 0f

    /** 波前柔光环的间距与描边宽度（px） */
    private var ringGap = 0f
    private var ringStroke = 0f

    /** API 33+ 的 AGSL 渲染器，类型故意放宽成 Any，避免 minSdk 23 下的类型/lint 问题 */
    private var shaderRenderer: Any? = null

    /** shader 路径一旦失败就永久关闭，不在每帧重试 */
    private var shaderDisabled = false

    override fun setViewSize(width: Int, height: Int) {
        super.setViewSize(width, height)
        maxRadius = hypot(width / 2f, height / 2f)
        ringGap = 9f.dpToPx()
        ringStroke = 1.5f.dpToPx()
    }

    override fun setBitmap() {
        when (mDirection) {
            PageDirection.PREV -> {
                targetBitmap = prevPage.screenshot(targetBitmap, shotCanvas)
                curBitmap = curPage.screenshot(curBitmap, shotCanvas)
            }

            PageDirection.NEXT -> {
                targetBitmap = nextPage.screenshot(targetBitmap, shotCanvas)
                curBitmap = curPage.screenshot(curBitmap, shotCanvas)
            }

            else -> Unit
        }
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
        // 与 CoverPageDelegate 一致：拖到反方向时保持当前页，不叠加特效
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
        // 先快后慢：涟漪刚起势时扩散快，收尾时变慢，比线性更像水波
        val eased = 1f - (1f - progress) * (1f - progress)
        val cx = viewWidth * 0.5f
        val cy = viewHeight * 0.5f
        val radius = eased * maxRadius
        if (USE_RUNTIME_SHADER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!shaderDisabled && drawWithShader(canvas, cx, cy, radius)) return
        }
        drawWithCanvas(canvas, cx, cy, radius)
    }

    override fun onDestroy() {
        super.onDestroy()
        // 位图与本类同生共死；shader 引用先清掉再释放位图
        shaderRenderer = null
        curBitmap?.recycle()
        curBitmap = null
        targetBitmap?.recycle()
        targetBitmap = null
    }

    /**
     * Canvas 路径（所有版本都可用，也是低版本的兜底）：
     * 当前页打底 → 波前柔光环 → 圆内换目标页 → 波后余波。
     */
    private fun drawWithCanvas(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val curr = curBitmap ?: return
        val target = targetBitmap ?: return
        canvas.drawBitmap(curr, 0f, 0f, null)
        drawWaveFront(canvas, cx, cy, radius)
        if (radius > 0f) {
            circlePath.reset()
            circlePath.addCircle(cx, cy, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(circlePath)
            canvas.drawBitmap(target, 0f, 0f, null)
            canvas.restore()
        }
        drawTrailingRings(canvas, cx, cy, radius)
    }

    /** 波前一串由内到外、越来越宽越来越淡的圆环，把硬裁圆的边缘柔化 */
    private fun drawWaveFront(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        for (i in WAVE_FRONT_ALPHA.indices) {
            ringPaint.color = WAVE_FRONT_ALPHA[i]
            ringPaint.strokeWidth = ringStroke * (i + 1)
            canvas.drawCircle(cx, cy, radius + ringGap * i, ringPaint)
        }
    }

    /** 波后的同心余波，半径按比例内缩，营造水面回响 */
    private fun drawTrailingRings(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        if (radius <= ringGap * 3) return
        for (i in TRAILING_ALPHA.indices) {
            ringPaint.color = TRAILING_ALPHA[i]
            ringPaint.strokeWidth = ringStroke * 2
            canvas.drawCircle(cx, cy, radius * (1f - 0.12f * (i + 1)), ringPaint)
        }
    }

    /**
     * API 33+ 的 AGSL 路径。返回 true 表示已经画完；返回 false 表示本帧走 Canvas 路径。
     * 任何异常都会被就地咽掉并永久关闭 shader 路径：RuntimeShader 的编译失败是设备相关的，
     * 不能让它把翻页卡成 crash 循环。
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawWithShader(canvas: Canvas, cx: Float, cy: Float, radius: Float): Boolean {
        val curr = curBitmap ?: return false
        val target = targetBitmap ?: return false
        val result = runCatching {
            val renderer = shaderRenderer as? RippleShaderRenderer
                ?: RippleShaderRenderer().also { shaderRenderer = it }
            renderer.draw(
                canvas = canvas,
                width = viewWidth.toFloat(),
                height = viewHeight.toFloat(),
                curr = curr,
                target = target,
                centerX = cx,
                centerY = cy,
                radius = radius,
                waveWidth = ringGap * 2f,
            )
            true
        }
        if (result.isFailure) {
            shaderDisabled = true
            shaderRenderer = null
            Log.w(
                TAG,
                "RuntimeShader 水波渲染失败，永久回退 Canvas 路径",
                result.exceptionOrNull()
            )
            return false
        }
        return result.getOrDefault(false)
    }

    /**
     * AGSL 涟漪：两张位图各自采样后按「圆内取目标页」混合，波前附近沿径向做轻微折射位移，
     * 波前再加一圈高光；`radius` 在进度 1 时覆盖全屏，所以最后一帧直接是完整目标页。
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class RippleShaderRenderer {

        private var shader: RuntimeShader? = null
        private var currShader: BitmapShader? = null
        private var targetShader: BitmapShader? = null
        private var currSource: Bitmap? = null
        private var targetSource: Bitmap? = null
        private val paint = Paint()

        fun draw(
            canvas: Canvas,
            width: Float,
            height: Float,
            curr: Bitmap,
            target: Bitmap,
            centerX: Float,
            centerY: Float,
            radius: Float,
            waveWidth: Float,
        ) {
            val runtimeShader = shader ?: RuntimeShader(AGSL_RIPPLE).also { shader = it }
            if (currSource !== curr) {
                currShader = BitmapShader(curr, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                currSource = curr
                runtimeShader.setInputShader("pageCurr", currShader!!)
            }
            if (targetSource !== target) {
                targetShader = BitmapShader(target, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                targetSource = target
                runtimeShader.setInputShader("pageTarget", targetShader!!)
            }
            runtimeShader.setFloatUniform("center", centerX, centerY)
            runtimeShader.setFloatUniform("radius", radius)
            runtimeShader.setFloatUniform("waveWidth", waveWidth)
            paint.shader = runtimeShader
            canvas.drawRect(0f, 0f, width, height, paint)
        }
    }

    companion object {
        private const val TAG = "AppTag.WaterRipplePageDelegate"

        /** API 33+ 是否启用 AGSL 路径；线上一旦发现该路径画面异常，置 false 即全量回退 Canvas */
        private const val USE_RUNTIME_SHADER = true

        /** 仅调试用：改成 3000 可把动画放慢到 3s 便于肉眼确认关键帧，提交前必须改回 0 */
        private const val AnimDurationForDebugMs = 0

        /** 波前 4 道柔光环，由内到外越来越淡 */
        private val WAVE_FRONT_ALPHA = intArrayOf(
            0x2AFFFFFF, 0x1CFFFFFF, 0x12FFFFFF, 0x0AFFFFFF
        )

        /** 波后 2 圈余波 */
        private val TRAILING_ALPHA = intArrayOf(
            0x16FFFFFF, 0x0CFFFFFF
        )

        /**
         * AGSL 程序。坐标是设备像素（drawRect 全屏、位图同尺寸 1:1 采样）。
         * 采样点沿径向朝圆心方向推一点，制造波前的「水纹折射」错位。
         */
        private const val AGSL_RIPPLE = """
            uniform shader pageCurr;
            uniform shader pageTarget;
            uniform float2 center;
            uniform float radius;
            uniform float waveWidth;

            half4 main(float2 coord) {
                float2 toCenter = coord - center;
                float dist = length(toCenter);
                float safeDist = max(dist, 0.001);
                // 波前附近的强度，1 在半径处、向外向内指数衰减
                float band = exp(-abs(dist - radius) / max(waveWidth, 0.001));
                float2 dir = toCenter / safeDist;
                float2 uv = coord - dir * band * waveWidth * 0.6;
                half4 curr = pageCurr.eval(uv);
                half4 target = pageTarget.eval(uv);
                float reveal = 1.0 - smoothstep(radius - 2.0, radius + 2.0, dist);
                half amount = half(reveal);
                half4 base = mix(curr, target, amount);
                half glow = half(band * 0.35);
                return half4(base.rgb + glow, half(1.0));
            }
        """
    }

}
