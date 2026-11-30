package pk.wanloucs

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 胶囊导航的五个入口页。
 * 顺序即胶囊内从左到右的排列顺序，设置固定在最中间。
 */
enum class NavTab(val title: String, val glyph: String, val target: Class<out Activity>) {
    DETECT("检测", "⚡", MainActivity::class.java),
    SATELLITE("卫星", "🛰", SatelliteActivity::class.java),
    SETTINGS("设置", "⚙", SettingsActivity::class.java),
    NR5G("5G-A", "5G", Nr5gActivity::class.java),
    WIFI("WiFi", "📶", WifiActivity::class.java)
}

/**
 * 跨页交接：点击导航时把「胶囊当前所在格子」暂存到进程内存，
 * 新页面 attach 时取走，让胶囊从上一页的位置滑入。
 *
 * 用内存单例而不是 Intent extra，原因是 REORDER_TO_FRONT 复用旧实例时
 * 不会走 onNewIntent，Intent 传递在这种路径下会失效；内存交接两种路径都覆盖。
 */
private object NavHandoff {
    private var pending = -1
    private var stamp = 0L
    private const val TTL_MS = 1500L

    fun arm(index: Int) {
        pending = index
        stamp = SystemClock.uptimeMillis()
    }

    /** 取走交接值；过期或从未设置过返回 -1。 */
    fun take(): Int {
        val v = pending
        pending = -1
        if (v < 0) return -1
        if (SystemClock.uptimeMillis() - stamp > TTL_MS) return -1
        return v
    }

}

/**
 * 悬浮磨砂玻璃胶囊导航栏（全自绘）。
 *
 * 设计要点：
 * 1. **真模糊胶囊**：把背后的兄弟视图录进 RenderNode、用 RenderEffect 做真高斯模糊，
 *    再压一层极淡的底色 —— 透出来的是被糊过的内容，而不是一层盖上去的白；
 * 2. **滑动指示器**：选中胶囊在两格之间做 260ms 标准曲线位移，而不是瞬间跳色；
 * 3. **文字两遍绘制、几何裁切**：胶囊之外用未选中色画一遍、胶囊之內用白色再画一遍，
 *    颜色切换点永远是胶囊的物理边缘。绝不按距离做透明度渐变 ——
 *    那样胶囊还没滑到字上，字就先变白了，在暗玻璃上等于「闪一下消失」，
 *    等胶囊真滑过去又变白，来回就是用户看到的字体闪烁；
 * 4. **贴合放大**：胶囊贴到哪一格，那一格的图标与标题就放大到 1.10×（[TAB_SCALE]）。
 *    放大是 canvas.scale 的整体变换，textSize 全程不变 —— 改字号会让字形
 *    逐帧重新栅格化、字宽也跟着变（旧版 0.90× 就是这么「抖」的），
 *    现在是同一套字形被整体胀大一圈，字宽、字重、栅格化次数都不变；
 * 5. **跨页正确性**：点击时**不**改写当前页高亮，高亮只由宿主 Activity 自己声明
 *    （onCreate + onWindowFocusChanged），彻底消除「点击后导航栏高亮跑到别的页面」。
 *
 * 交互：跨页跳转使用 REORDER_TO_FRONT 复用已有界面，避免反复重建导致扫描/连接状态丢失。
 * 注：不使用 overridePendingTransition —— 该 API 自 targetSdk 34 起已失效。
 * 主题里 windowAnimationStyle 置为 @ 彻底关闭系统转场（避免新旧页交叉绘制导致残影）。
 * **本应用不做切页动画**：页面内容瞬时切换，只有本控件内部的胶囊指示器会滑动，
 * 用来交代「你从哪一格来」，而不是给切页加演出。
 */
class GlassNavBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private companion object {
        /**
         * 真实高斯模糊的半径（dp）。
         *
         * 12dp 在 3x 屏上约等于 36px：底下的字已经糊开、认不出是什么，
         * 但还看得出「那里原本有字 / 有一个控件」—— 刚好是磨砂的尺度。
         * 调大 = 更像毛玻璃膏，字迹彻底消失；调小 = 像隔了一层薄油纸。
         */
        const val BLUR_RADIUS_DP = 12f

        /**
         * 选中格的字号倍率：胶囊贴上来时，图标 + 标题整体放大到 1.10×。
         *
         * 关键：放大用 canvas.scale 做**几何变换**，绝不去改 textSize。
         * 改字号会让字形逐帧重新栅格化、字宽也跟着变（旧版 0.90× 就是这么「抖」的）。
         * 这里字形的位置、字号、字宽全程恒定，只是被整体放大了一点。
         */
        const val TAB_SCALE = 1.10f

    }

    private val tabs = NavTab.values()

    // ---- 状态 ----
    /** 指示器当前停留的格子（动画终点）。 */
    private var activeIndex = 0
    /** 指示器动画起点格子。 */
    private var fromIndex = 0
    /** 0f = 完全在 fromIndex，1f = 完全在 activeIndex。 */
    private var fraction = 1f
    private var slideAnimator: ValueAnimator? = null
    private var pressedIndex = -1

    /** 按压高亮的 0..1 进度，用动画驱动，避免「按下就瞬间出现、抬起又瞬间消失」的硬跳。 */
    private var pressProgress = 0f
    private var pressAnimator: ValueAnimator? = null
    /** 是否有一次「跨页接力」滑动待执行（等布局完成后启动）。 */
    private var pendingSlide = false
    /** 等待布局完成后要滑向的格子。 */
    private var pendingTarget = -1

    // ---- 尺寸 ----
    // 整体比初版放大一号：外胶囊更高、格子内边距更松、选中胶囊更宽。
    // 胶囊是页面上唯一的常驻交互控件，做得太小会让手指落点变窄，
    // 视觉上也会显得像贴边的一条细缝，而不是一块「可以按的东西」。
    private val pad = dp(6f)
    private val labelGap = dp(3f)

    /** 选中胶囊左右相对格子宽度的内缩量：越小胶囊越宽。 */
    private val capsuleInsetH = dp(7f)
    private val itemPadV = dp(12f)

    private var iconBlock = 0f
    private var labelBlock = 0f

    // ---- 画笔 ----
    private val shellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val shellStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val capsuleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = ContextCompat.getColor(context, R.color.nav_capsule_stroke)
    }

    // 关掉 SUBPIXEL_TEXT_FLAG：LCD 次像素抗锯齿要求文字不透明且背景稳定，
    // 而这里的字是半透明的、底色又在逐帧移动，开着它会让字形边缘冒出
    // 彩色描边并且每帧颜色不同 —— 视觉上就是“字在闪”。灰度抗锯齿反而更干净。
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = sp(16f)
        typeface = Typeface.DEFAULT
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = sp(11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val colorDim = ContextCompat.getColor(context, R.color.nav_text_dim)

    /**
     * 选中态文字/图标颜色。
     *
     * 注意：这个不能复用 nav_text —— 浅色主题里 nav_text 是黑色，而选中文字正好压在
     * 蓝色胶囊上，黑字压蓝底会糊成一片。所以两套主题的选中态统一用白色。
     */
    private val colorActive = ContextCompat.getColor(context, R.color.nav_text_active)

    // ---- 玻璃与胶囊配色（浅/深两套，由 values 与 values-night 提供）----
    private val cShellTop = ContextCompat.getColor(context, R.color.nav_shell_top)
    private val cShellBottom = ContextCompat.getColor(context, R.color.nav_shell_bottom)
    private val cStrokeTop = ContextCompat.getColor(context, R.color.nav_stroke_top)
    private val cStrokeBottom = ContextCompat.getColor(context, R.color.nav_stroke_bottom)
    private val cHalo = ContextCompat.getColor(context, R.color.nav_halo)
    private val cCapsuleTop = ContextCompat.getColor(context, R.color.nav_capsule_top)
    private val cCapsuleBottom = ContextCompat.getColor(context, R.color.nav_capsule_bottom)
    private val cPress = ContextCompat.getColor(context, R.color.nav_press)

    // ---- 复用对象 ----
    private val shellRect = RectF()
    private val capsuleRect = RectF()
    private val pressRect = RectF()
    private val strokeRect = RectF()
    private val fontMetrics = Paint.FontMetrics()
    /** 标题的字重与字号都和图标不同，基线必须单独一份，否则两者会串。 */
    private val labelFontMetrics = Paint.FontMetrics()
    /** 胶囊形状，用来裁切文字。 */
    private val capsuleClipPath = Path()

    // ---- 着色器缓存 ----
    // 这几个渐变只跟「尺寸 + 颜色」有关，真正每帧变化的只有胶囊位置。
    // 旧实现每帧新建 7 个 Shader，60fps 下就是每秒 400 多次对象分配，
    // 低端机上直接表现为掉帧 —— 这也是「动画卡」的一部分原因。
    private var shaderW = -1f
    private var shaderH = -1f
    private var shellShader: Shader? = null
    private var capsuleShader: Shader? = null
    private var strokeShader: Shader? = null

    // ---- 真实背景模糊 ----
    // 关键认知：RenderEffect 只能挂在 View 或 RenderNode 上（Paint 上没有这个 API），
    // 挂在自己身上会把文字图标一起糊掉。所以用一张 RenderNode 录下「背后兄弟视图」的
    // 绘制指令，把模糊挂到这张节点上，再整体画进自己的画布 ——
    // View.setRenderEffect 内部做的就是这件事，只是这里把对象换成了背景，而不是自己。
    private var backdropNode: RenderNode? = null
    private var backdropEffect: RenderEffect? = null
    private var backdropEffectRadius = -1f

    /** 背景是否需要在下一帧重新采样（滚动、尺寸变化、回到前台时置位）。 */
    private var blurDirty = true
    private var scrollWatcher: ViewTreeObserver.OnScrollChangedListener? = null

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "底部导航"
        // View 默认 WILL_NOT_DRAW，必须显式允许 onDraw 才会被调用
        setWillNotDraw(false)

        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
            }
        }
        clipToOutline = true
        elevation = dp(14f)

        iconPaint.getFontMetrics(fontMetrics)
        iconBlock = fontMetrics.descent - fontMetrics.ascent
        labelPaint.getFontMetrics(fontMetrics)
        labelBlock = fontMetrics.descent - fontMetrics.ascent
    }

    // =====================================================================
    // 测量
    // =====================================================================

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        val desiredW = if (wMode == MeasureSpec.UNSPECIFIED) dp(320f).toInt() else wSize
        val desiredH =
            (pad * 2f + itemPadV * 2f + iconBlock + labelGap + labelBlock).roundToInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    // =====================================================================
    // 绘制
    // =====================================================================

    /**
     * 按当前尺寸重建缓存的渐变。
     *
     * 只在宽高变化时执行一次；动画期间尺寸不变，因此整段绘制是零分配。
     * 唯一需要每帧重建的是胶囊外发光（中心跟着胶囊走）。
     */
    private fun ensureShaders(w: Float, h: Float) {
        if (w == shaderW && h == shaderH) return
        shaderW = w
        shaderH = h

        shellShader = LinearGradient(
            0f, 0f, 0f, h,
            cShellTop, cShellBottom,
            Shader.TileMode.CLAMP
        )
        // 胶囊渐变是纯竖向的，与胶囊横向位置无关，所以可以缓存
        capsuleShader = LinearGradient(
            0f, pad, 0f, h - pad,
            cCapsuleTop, cCapsuleBottom,
            Shader.TileMode.CLAMP
        )
        strokeShader = LinearGradient(
            0f, 0f, 0f, h,
            cStrokeTop, cStrokeBottom,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 渐变按尺寸缓存：动画期间宽高不变，整段绘制不再分配对象
        ensureShaders(w, h)

        val radius = h / 2f
        val itemW = (w - pad * 2f) / tabs.size
        if (itemW <= 0f) return

        shellRect.set(0f, 0f, w, h)

        // ---------- 0. 真实背景模糊（玻璃的全部观感都来自这一步）----------
        // 把背后的兄弟视图录进 RenderNode、做真高斯模糊，铺满整个胶囊。
        // 这里刻意**不画**白雾、不画顶部高光：那两层白色会让胶囊看着像一块
        // 打了光的塑料板，而且会把下面刚糊好的内容盖成一团灰白。
        drawBackdropBlur(canvas, w, h)

        // ---------- 1. 极淡的底色 ----------
        // 只用来把模糊层统一到主题色温上，不透明度压到 26%/18%；
        // 再高就会把刚糊好的背景盖掉。
        shellPaint.shader = shellShader
        canvas.drawRoundRect(shellRect, radius, radius, shellPaint)

        // ---------- 2. 计算指示器位置 ----------
        val fromCx = pad + itemW * (fromIndex + 0.5f)
        val toCx = pad + itemW * (activeIndex + 0.5f)
        val activeCx = fromCx + (toCx - fromCx) * fraction

        val capsuleH = h - pad * 2f
        val capsuleW = itemW - capsuleInsetH
        capsuleRect.set(
            activeCx - capsuleW / 2f,
            pad,
            activeCx + capsuleW / 2f,
            h - pad
        )
        val capsuleRadius = capsuleH / 2f

        // ---------- 3. 指示器外发光 ----------
        haloPaint.shader = RadialGradient(
            activeCx, h * 0.5f, capsuleW * 0.78f,
            cHalo,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(
            capsuleRect.left - capsuleW * 0.20f,
            capsuleRect.top - capsuleH * 0.28f,
            capsuleRect.right + capsuleW * 0.20f,
            capsuleRect.bottom + capsuleH * 0.28f,
            capsuleRadius * 1.28f, capsuleRadius * 1.28f,
            haloPaint
        )

        // ---------- 4. 选中胶囊本体 ----------
        capsulePaint.shader = capsuleShader
        canvas.drawRoundRect(capsuleRect, capsuleRadius, capsuleRadius, capsulePaint)

        canvas.drawRoundRect(capsuleRect, capsuleRadius, capsuleRadius, capsuleStrokePaint)

        // ---------- 5. 按压反馈 ----------
        // 透明度由 pressProgress 驱动：按下 90ms 淡入、抬起 180ms 淡出，
        // 手指落下就有反馈、离开后柔和收掉，不会有「亮块突然出现又突然消失」的硬切。
        if (pressedIndex in tabs.indices && pressProgress > 0f) {
            val pcx = pad + itemW * (pressedIndex + 0.5f)
            pressRect.set(
                pcx - capsuleW / 2f,
                pad,
                pcx + capsuleW / 2f,
                h - pad
            )
            pressPaint.color = cPress
            pressPaint.alpha = (Color.alpha(cPress) * pressProgress).roundToInt()
            canvas.drawRoundRect(pressRect, capsuleRadius, capsuleRadius, pressPaint)
        }

        // ---------- 6. 文字（两遍绘制 + 几何裁切，颜色不随距离渐变）----------
        // 旧版按「到胶囊中心的距离」把字色从暗白渐变到纯白，于是胶囊还没碰到字，
        // 字就已经先变成白色 —— 白字压在暗玻璃上等于“消失了一下”，
        // 等胶囊真滑到脚下又变白，来回就是用户看到的闪烁。
        //
        // 现在改成：
        //   ① 裁掉胶囊区域，用未选中色把四格全画一遍；
        //   ② 只保留胶囊区域，再用白色画一遍。
        // 颜色切换点永远是胶囊的物理边缘（几何裁切），而不是时间上的透明度过渡；
        // 两遍的放大倍数也来自同一个 activeCx，所以裁切开的两半永远对得上，不会错位。
        val contentH = iconBlock + labelGap + labelBlock
        val contentTop = (h - contentH) / 2f
        val iconCy = contentTop + iconBlock / 2f
        val labelCy = contentTop + iconBlock + labelGap + labelBlock / 2f

        capsuleClipPath.reset()
        capsuleClipPath.addRoundRect(capsuleRect, capsuleRadius, capsuleRadius, Path.Direction.CW)

        canvas.save()
        canvas.clipOutPath(capsuleClipPath)
        drawTexts(canvas, itemW, colorDim, iconCy, labelCy, activeCx)
        canvas.restore()

        canvas.save()
        canvas.clipPath(capsuleClipPath)
        drawTexts(canvas, itemW, colorActive, iconCy, labelCy, activeCx)
        canvas.restore()

        // ---------- 7. 外圈描边（最后画，压在内容之上，避免被内容盖住）----------
        // 现在没有任何白色高光层了，胶囊边界完全靠这一圈极淡的描边交代，
        // 所以它是「看起来有没有边界」的唯一保险，不要顺手删。
        shellStrokePaint.shader = strokeShader
        // 复用 strokeRect，避免每帧新建 RectF
        strokeRect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f)
        canvas.drawRoundRect(strokeRect, radius, radius, shellStrokePaint)
    }

    /**
     * 把四格的图标 + 标题用同一个颜色画一遍。
     *
     * 颜色是整遍统一的，不再逐格算渐变 —— 逐格渐变正是胶囊边缘扫过时
     * 产生闪烁的根源。字形位置、字号、字宽都不变，只有两件事在动：
     * 「由哪一遍来画」和「这一格放大多少」。
     *
     * 放大倍数由 activeCx 推算，两遍绘制各自独立调用本方法，但算出的倍数完全一样，
     * 所以被裁切开的两半字形严丝合缝。
     */
    private fun drawTexts(
        canvas: Canvas,
        itemW: Float,
        color: Int,
        iconCy: Float,
        labelCy: Float,
        activeCx: Float
    ) {
        iconPaint.color = color
        labelPaint.color = color
        iconPaint.getFontMetrics(fontMetrics)
        labelPaint.getFontMetrics(labelFontMetrics)
        val iconBaseline = -(fontMetrics.ascent + fontMetrics.descent) / 2f
        val labelBaseline = -(labelFontMetrics.ascent + labelFontMetrics.descent) / 2f

        tabs.forEachIndexed { i, tab ->
            val icx = pad + itemW * (i + 0.5f)
            val scale = tabScale(icx, activeCx, itemW)

            // 图标
            canvas.save()
            canvas.translate(icx, iconCy)
            if (scale != 1f) canvas.scale(scale, scale)
            canvas.drawText(tab.glyph, 0f, iconBaseline, iconPaint)
            canvas.restore()

            // 标题
            canvas.save()
            canvas.translate(icx, labelCy)
            if (scale != 1f) canvas.scale(scale, scale)
            canvas.drawText(tab.title, 0f, labelBaseline, labelPaint)
            canvas.restore()
        }
    }

    /**
     * 这一格该放大多少。
     *
     * 归一化距离 0 = 胶囊中心正好压在本格，1 = 胶囊在隔壁格中心。
     * 用三次方而不是线性：放大只集中在「胶囊真的贴上字」的最后那一段，
     * 胶囊刚从旁边起步时本格几乎不动，不会出现四格一起变大变小。
     *
     * 缩放是围绕 (icx, 行中心) 做的，所以字形中心不动，只是视觉上胀大一圈；
     * textAlign 是 CENTER，横向上也不会因为字宽变化而左右漂。
     */
    private fun tabScale(icx: Float, activeCx: Float, itemW: Float): Float {
        val dist = (abs(icx - activeCx) / (itemW * 0.5f)).coerceIn(0f, 1f)
        val near = 1f - dist
        val late = near * near * near
        return 1f + (TAB_SCALE - 1f) * late
    }

    // =====================================================================
    // 真实背景模糊
    // =====================================================================

    /**
     * 把背后的兄弟视图录进 RenderNode、施加高斯模糊后铺满整个胶囊。
     *
     * 只录「排在自己下面」的兄弟（index 小于自己的 index），这样即使以后导航栏
     * 不再是最后一个 child，也不会把压在上层的内容糊进去。
     *
     * 性能：背景没变时（blurDirty = false）不重录显示列表，模糊由 GPU 每帧完成，
     * 胶囊滑动、按压动画期间没有额外的录制开销。
     */
    private fun drawBackdropBlur(canvas: Canvas, w: Float, h: Float) {
        // RenderEffect 只在硬件加速下生效；软件画布会画出未模糊的清晰内容，不如不画
        if (!canvas.isHardwareAccelerated) return
        val parentView = parent as? ViewGroup ?: return
        val myIndex = parentView.indexOfChild(this)
        // 自己是第一个 child：底下没有任何可录的内容
        if (myIndex <= 0) return

        val bw = w.roundToInt().coerceAtLeast(1)
        val bh = h.roundToInt().coerceAtLeast(1)
        val node = backdropNode ?: RenderNode("navBackdrop").also { backdropNode = it }
        node.setPosition(0, 0, bw, bh)

        if (blurDirty) {
            recordBackdrop(node, parentView, myIndex, bw, bh)
            blurDirty = false
        }

        val r = dp(BLUR_RADIUS_DP)
        if (backdropEffect == null || backdropEffectRadius != r) {
            backdropEffect = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP)
            backdropEffectRadius = r
        }
        node.setRenderEffect(backdropEffect)
        canvas.drawRenderNode(node)
    }

    /** 录制背景：把兄弟视图按 parent 坐标画进节点的显示列表。 */
    private fun recordBackdrop(
        node: RenderNode,
        parentView: ViewGroup,
        myIndex: Int,
        bw: Int,
        bh: Int
    ) {
        val c = node.beginRecording(bw, bh)
        // 画布原点挪到自己的左上角，兄弟视图就能直接按 parent 坐标落位
        c.translate(-left.toFloat(), -top.toFloat())
        for (i in 0 until myIndex) {
            val child = parentView.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE) continue
            val s = c.save()
            c.translate(child.left + child.translationX, child.top + child.translationY)
            child.draw(c)
            c.restoreToCount(s)
        }
        node.endRecording()
    }

    /** 标记背景需要重新采样，并请求一次重绘。 */
    private fun markBlurDirty() {
        blurDirty = true
        invalidate()
    }

    /**
     * 监听整棵视图树的滚动。
     *
     * 磨砂玻璃里显示的是「背景某一时刻的快照」，内容一滚动必须重采，
     * 否则胶囊里会凝固着一帧旧画面，看起来像贴纸。
     * 用 ViewTreeObserver 而不是自己去找 ScrollView：宿主布局换了我也不用改。
     */
    private fun attachScrollWatcher() {
        if (scrollWatcher != null) return
        val watcher = ViewTreeObserver.OnScrollChangedListener {
            // 滚动只标脏不立刻重绘：同一帧内多次滚动会合并成一次采样
            blurDirty = true
            invalidate()
        }
        scrollWatcher = watcher
        viewTreeObserver.addOnScrollChangedListener(watcher)
        blurDirty = true
    }

    private fun detachScrollWatcher() {
        val watcher = scrollWatcher ?: return
        scrollWatcher = null
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(watcher)
    }

    private fun releaseBlur() {
        backdropNode?.setRenderEffect(null)
        backdropNode?.discardDisplayList()
        backdropNode = null
        backdropEffect = null
        backdropEffectRadius = -1f
        blurDirty = true
    }

    // =====================================================================
    // 交互
    // =====================================================================

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val idx = indexAt(event.x)
                pressedIndex = idx
                animatePress(
                    if (idx >= 0) 1f else 0f,
                    if (idx >= 0) Motion.DURATION_PRESS_IN else Motion.DURATION_PRESS_OUT
                )
                return idx >= 0
            }

            MotionEvent.ACTION_MOVE -> {
                val idx = indexAt(event.x)
                if (idx != pressedIndex) {
                    pressedIndex = idx
                    animatePress(
                        if (idx >= 0) 1f else 0f,
                        if (idx >= 0) Motion.DURATION_PRESS_IN else Motion.DURATION_PRESS_OUT
                    )
                }
                return pressedIndex >= 0
            }

            MotionEvent.ACTION_UP -> {
                val idx = indexAt(event.x)
                // 抬手不要在这一帧把高亮掐掉，交给 180ms 淡出收尾
                animatePress(0f, Motion.DURATION_PRESS_OUT)
                if (idx >= 0) {
                    performClick()
                    onTabClicked(tabs[idx])
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                animatePress(0f, Motion.DURATION_PRESS_OUT)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * 把按压高亮的进度动画到 [target]。
     *
     * 从「当前进度」继续而不是归零重来：手指在格子之间滑动会反复触发，
     * 每次都重置的话，高亮会一闪一灭。
     */
    private fun animatePress(target: Float, duration: Long) {
        pressAnimator?.cancel()
        // 系统关闭动画时直接跳到终态
        if (!Motion.animationsEnabled) {
            pressAnimator = null
            pressProgress = target
            if (target <= 0f) pressedIndex = -1
            invalidate()
            return
        }
        val anim = ValueAnimator.ofFloat(pressProgress, target).apply {
            this.duration = duration
            interpolator = Motion.EASE_STANDARD
            addUpdateListener {
                pressProgress = it.animatedValue as Float
                invalidate()
            }
            if (target <= 0f) {
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        pressProgress = 0f
                        pressedIndex = -1
                        invalidate()
                    }
                })
            }
        }
        pressAnimator = anim
        anim.start()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun indexAt(x: Float): Int {
        val itemW = (width - pad * 2f) / tabs.size
        if (itemW <= 0f) return -1
        val i = ((x - pad) / itemW).toInt()
        return if (i in tabs.indices) i else -1
    }

    /**
     * 点击格子。
     *
     * 关键：这里**故意不调用 setCurrent**。高亮状态由各页自己在 onCreate /
     * onWindowFocusChanged 中声明；如果点击瞬间就改写本页高亮，而页面其实还没切走，
     * 用户就会看到「导航栏高亮跑到别的页上」——这正是之前那个显示错乱的根因。
     */
    private fun onTabClicked(tab: NavTab) {
        val activity = context as? Activity ?: return
        if (activity.javaClass == tab.target) return

        // 把「胶囊此刻所在格子」交给下一个页面，新页的胶囊从这里滑入，
        // 视觉上是一颗连续的胶囊跨过页面边界，而不是两页各自重新点亮。
        NavHandoff.arm(currentCapsuleIndex())

        val intent = Intent(context, tab.target)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        context.startActivity(intent)
        // 不使用 overridePendingTransition：targetSdk 34+ 已失效
    }

    /** 胶囊当前视觉上覆盖的格子（动画中途取更接近的一侧）。 */
    private fun currentCapsuleIndex(): Int =
        if (fraction >= 0.5f) activeIndex else fromIndex

    // =====================================================================
    // 对外 API
    // =====================================================================

    /** 在 Activity.onCreate 中标记当前页，用于高亮。 */
    fun setCurrent(tab: NavTab) {
        val idx = tabs.indexOf(tab)
        if (idx < 0) return
        landOn(idx)
    }

    /** 供外部在需要时强制刷新高亮（例如页面复用返回前台）。 */
    fun syncWithHost() {
        val idx = hostIndex() ?: return
        landOn(idx)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attachScrollWatcher()
        // 页面内容直接以终态显示：本应用不做切页动画。
        // 这里只处理导航栏自身的状态（胶囊落位 / 跨页接力滑动），不触碰内容区。
        hostIndex()?.let { landOn(it) }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        // REORDER_TO_FRONT 复用已有界面时不会重跑 onCreate，
        // 靠窗口重新获得焦点这个时机把高亮纠正过来。
        if (hasWindowFocus) {
            hostIndex()?.let { landOn(it) }
            // 回到前台时背后的内容可能已经变了（列表刷新、页面复用），采样要重做
            markBlurDirty()
        }
    }

    private fun hostIndex(): Int? {
        val host = (context as? Activity)?.javaClass ?: return null
        val idx = tabs.indexOfFirst { it.target == host }
        return if (idx >= 0) idx else null
    }

    /**
     * 落到本页对应的格子。
     *
     * 若上一页交接了胶囊位置，则先把胶囊摆到那个格子上，再滑到本格；
     * 布局尚未完成时挂起，等 [onSizeChanged] 拿到宽度后自动开跑。
     */
    private fun landOn(index: Int) {
        if (index !in tabs.indices) return
        // 已经在朝这个格子滑 / 已挂起同一次滑动，不要打断
        if (pendingSlide && pendingTarget == index) return
        if (slideAnimator?.isRunning == true && activeIndex == index) return

        val handoff = NavHandoff.take()
        if (handoff < 0 || handoff == index) {
            applyCurrent(index, animate = false)
            return
        }

        slideAnimator?.cancel()
        slideAnimator = null
        fromIndex = handoff
        activeIndex = handoff
        fraction = 1f
        invalidate()

        if (width > 0 && isLaidOut) {
            startSlide(index)
        } else {
            pendingSlide = true
            pendingTarget = index
            // 兜底：如果尺寸已经确定、onSizeChanged 不会再触发，也要把挂起的滑动放出去
            post { flushPendingSlide(width) }
        }
    }

    private fun flushPendingSlide(w: Int) {
        if (!pendingSlide || w <= 0) return
        pendingSlide = false
        val target = pendingTarget
        pendingTarget = -1
        if (target in tabs.indices) startSlide(target)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        flushPendingSlide(w)
        // 尺寸变了，背景采样必须重做
        markBlurDirty()
    }

    /**
     * 把可能残留的透明 / 位移状态复位。
     *
     * 早期实现会在 attach 时把内容 alpha 置 0 再淡入，若用户在那一小段时间内切走页面，
     * 内容可能永久停在半透明（页面看起来一片空白）。现在虽已完全取消切页动画，
     * 仍在窗口不可见时统一复位一次，作为异常时序下的兜底。
     */
    private fun restoreContentState() {
        val parentView = parent as? ViewGroup ?: return
        parentView.resetPageEnter()
    }

    private fun applyCurrent(index: Int, animate: Boolean) {
        if (index !in tabs.indices) return
        if (index == activeIndex && fraction >= 1f) return

        if (animate && isLaidOut && width > 0) {
            startSlide(index)
        } else {
            slideAnimator?.cancel()
            slideAnimator = null
            fromIndex = index
            activeIndex = index
            fraction = 1f
            invalidate()
        }
    }

    private fun startSlide(target: Int) {
        val start = if (fraction >= 1f) activeIndex else fromIndex
        if (start == target) {
            fromIndex = target
            activeIndex = target
            fraction = 1f
            invalidate()
            return
        }

        slideAnimator?.cancel()
        slideAnimator = null

        // 系统关闭动画时直接落位，不做位移过渡
        if (!Motion.animationsEnabled) {
            fromIndex = target
            activeIndex = target
            fraction = 1f
            invalidate()
            return
        }

        fromIndex = start
        activeIndex = target
        fraction = 0f
        invalidate()

        slideAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = Motion.DURATION_INDICATOR
            // 全应用统一的曲线：按压、胶囊滑动都走这一条，
            // 一个节奏才像同一只手做出来的动作。
            interpolator = Motion.EASE_STANDARD
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE) {
            // 窗口被隐藏（切页）。此刻 parent 仍然有效，是复位入场动画状态的安全时机。
            slideAnimator?.cancel()
            slideAnimator = null
            restoreContentState()
        }
    }

    override fun onDetachedFromWindow() {
        slideAnimator?.cancel()
        slideAnimator = null
        pressAnimator?.cancel()
        pressAnimator = null
        pendingSlide = false
        pendingTarget = -1
        pressedIndex = -1
        pressProgress = 0f
        detachScrollWatcher()
        releaseBlur()
        super.onDetachedFromWindow()
    }

    // =====================================================================
    // 工具
    // =====================================================================

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun sp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        value,
        resources.displayMetrics
    )
}