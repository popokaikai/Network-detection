package pk.wanloucs.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import pk.wanloucs.R
import kotlin.math.PI
import kotlin.math.sin

/**
 * 带波浪的下载进度条。
 *
 * 为什么自己画：Material 的 LinearProgressIndicator 是直边，需求要「波浪」。
 * 波浪用正弦采样连成 Path，相位用 ValueAnimator 匀速推进 —— 不重建 View、
 * 不改 textSize（那会让字形逐帧重栅格化，看起来在抖）。
 *
 * 总长度未知时不要假装知道进度：调 [setIndeterminate] 进入不确定态，
 * 界面会显示一段来回漂的波浪，而不是卡在 50%。
 */
class WaveProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 0f~1f。 */
    private var progress = 0f

    /** 总长未知时走不确定态。 */
    private var indeterminate = false

    private val density = resources.displayMetrics.density
    private val amplitude = 5.5f * density
    private val corner = 14f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.brand_primary)
        alpha = 30
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.brand_primary)
    }

    private val wavePaint2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.accent_cyan)
        alpha = 110
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.state_idle)
        textAlign = Paint.Align.CENTER
        textSize = 12f * resources.displayMetrics.scaledDensity
    }

    private val rect = RectF()
    private val clip = Path()
    private val wave = Path()

    /** 波浪相位，0~2π 循环。 */
    private var phase = 0f

    private var animator: ValueAnimator? = null

    init {
        isClickable = false
    }

    fun setProgress(value: Float) {
        val v = value.coerceIn(0f, 1f)
        if (v == progress && !indeterminate) return
        progress = v
        indeterminate = false
        // 0 和 1 都是静止画面，没必要继续跑动画
        if (v > 0f && v < 1f) startAnim() else stopAnim()
        invalidate()
    }

    /** 总长未知：波浪来回漂，不显示百分比。 */
    fun setIndeterminate() {
        if (indeterminate) return
        indeterminate = true
        startAnim()
        invalidate()
    }

    private fun startAnim() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
            duration = 1600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopAnim() {
        animator?.cancel()
        animator = null
    }

    override fun onDetachedFromWindow() {
        // 页面离开必须停，否则 ValueAnimator 一直持有 View 的引用
        stopAnim()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (indeterminate || progress > 0f) startAnim()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        rect.set(0f, 0f, w, h)

        // 轨道底色
        canvas.drawRoundRect(rect, corner, corner, trackPaint)

        clip.reset()
        clip.addRoundRect(rect, corner, corner, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)

        if (indeterminate) {
            // 一块宽 40% 的波浪来回漂：位置本身也走正弦，看起来才自然
            val travel = 0.6f * w
            val left = travel * (0.5f + 0.5f * sin(phase))
            val right = left + 0.4f * w
            drawWaveBand(canvas, left, right, h * 0.55f, h)
        } else {
            val level = h * (1f - progress)
            drawWaveBand(canvas, 0f, w, level, h)

            // 百分比：进度有意义时才显示
            val label = "${(progress * 100).toInt()}%"
            val baseline = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, w / 2f, baseline, textPaint)
        }

        canvas.restore()
    }

    /**
     * 在 [left, right] 之间画一条上沿是波浪的水面，底边到 [bottom]。
     *
     * [level] 是水面的基准高度（y 越小越高）。
     */
    private fun drawWaveBand(canvas: Canvas, left: Float, right: Float, level: Float, bottom: Float) {
        if (right <= left) return
        val span = right - left
        if (span < 1f) return

        // 波长跟控件宽度挂钩，窄屏也不会出现「半条波」看着像锯齿
        val waveLen = width / 2.4f
        val step = 4f * density

        drawOneWave(canvas, left, right, level, bottom, waveLen, phase, wavePaint, step)

        // 第二条错开半个相位、略高一点，叠出层次
        drawOneWave(
            canvas, left, right, level - amplitude * 0.8f, bottom,
            waveLen * 1.35f, phase + PI.toFloat(), wavePaint2, step
        )
    }

    private fun drawOneWave(
        canvas: Canvas,
        left: Float,
        right: Float,
        level: Float,
        bottom: Float,
        waveLen: Float,
        ph: Float,
        paint: Paint,
        step: Float
    ) {
        wave.reset()
        wave.moveTo(left, bottom)
        var x = left
        while (x <= right) {
            val y = level + amplitude * sin((x / waveLen) * 2f * PI.toFloat() + ph)
            wave.lineTo(x, y)
            x += step
        }
        val yEnd = level + amplitude * sin((right / waveLen) * 2f * PI.toFloat() + ph)
        wave.lineTo(right, yEnd)
        wave.lineTo(right, bottom)
        wave.close()
        canvas.drawPath(wave, paint)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize((220 * density).toInt(), widthMeasureSpec)
        val h = resolveSize((56 * density).toInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }
}
