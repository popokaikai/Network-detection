package pk.wanloucs

import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.RecyclerView
import java.util.ArrayDeque

/**
 * 会随页面滚动「轻微漂移」的玻璃光斑层。
 *
 * 用法：作为页面根 `FrameLayout` 的**第一个**子 View，铺满全屏。
 *
 * 原理：自己在本层同级的视图树里做广度优先遍历，找到第一个滚动容器
 * （`NestedScrollView` / `ScrollView` / `RecyclerView`），把它的滚动量
 * 按 [DRIFT_Y] 的系数反向映射成本层的 translationY —— 背景只走 18%，
 * 内容走 100%，于是产生「背景比内容更远」的纵深感。
 *
 * 之所以能随便位移：本层背景 [R.drawable.bg_glass_glow] 只含四角辉光、
 * 底色透明，位移不会露出任何边缘接缝。
 *
 * 安全性：
 *  - 找不到滚动容器（如 Wi-Fi 页固定布局）就什么都不做，光斑保持静止；
 *  - 系统开启「移除动画」无障碍选项时直接跳过，避免干扰前庭敏感用户；
 *  - View 默认不消费触摸事件，不影响内容交互。
 */
class ParallaxBackdrop @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var host: View? = null
    private var recyclerListener: RecyclerView.OnScrollListener? = null

    init {
        setBackgroundResource(R.drawable.bg_glass_glow)
        isClickable = false
        isFocusable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        bindHost()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        releaseHost()
        translationX = 0f
        translationY = 0f
    }

    // ------------------------------------------------------------ 绑定滚动源

    private fun bindHost() {
        if (host != null) return
        // 深色模式已取消玻璃拟态：光斑层在夜间不参与视差，省掉无意义的每一帧计算
        if (isNightMode()) return
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return

        val root = parent as? ViewGroup ?: return
        val found = firstScrollable(root) ?: return
        host = found

        if (found is RecyclerView) {
            val listener = object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    applyOffset(rv.computeVerticalScrollOffset().toFloat())
                }
            }
            recyclerListener = listener
            found.addOnScrollListener(listener)
        } else {
            found.setOnScrollChangeListener { v, _, _, _, _ ->
                applyOffset(v.scrollY.toFloat())
            }
        }
    }

    private fun releaseHost() {
        val h = host ?: return
        host = null
        recyclerListener?.let { if (h is RecyclerView) h.removeOnScrollListener(it) }
        recyclerListener = null
        h.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
    }

    /**
     * 广度优先：优先命中层级最浅的滚动容器。
     * 这样主页 / 卫星页会命中页面外层 `NestedScrollView`，
     * 而不会误取卡片内部更深的日志 `ScrollView`。
     */
    private fun firstScrollable(group: ViewGroup): View? {
        val queue = ArrayDeque<View>()
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child !== this) queue.addLast(child)
        }
        while (queue.isNotEmpty()) {
            val v = queue.removeFirst()
            if (v is NestedScrollView || v is android.widget.ScrollView || v is RecyclerView) {
                return v
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.addLast(v.getChildAt(i))
            }
        }
        return null
    }

    // ------------------------------------------------------------ 位移映射

    private fun applyOffset(scroll: Float) {
        if (scroll.isNaN() || scroll.isInfinite()) return
        val limit = dp(DRIFT_MAX_DP)

        // 内容向下滚 → 背景向上走，走得更慢
        translationY = (-scroll * DRIFT_Y).coerceIn(-limit, 0f)
        // 横向只给一点点斜向分量，并单独收紧上限，避免左右边缘露出渐变底
        val limitX = dp(DRIFT_MAX_X_DP)
        translationX = (scroll * DRIFT_X).coerceIn(-limitX, limitX)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    /** 当前是否深色模式。夜间一律不启用光斑视差。 */
    private fun isNightMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    private companion object {
        /** 纵向系数：背景只走滚动量的 18%，越小越"远"。 */
        const val DRIFT_Y = 0.18f

        /** 横向系数：制造一点斜向漂移，避免看起来只是上下平移。 */
        const val DRIFT_X = 0.03f

        /** 位移上限（dp），防止长列表滚到底时辉光彻底离开可视区。 */
        const val DRIFT_MAX_DP = 96f

        /** 横向位移上限（dp）：比纵向收得更紧，避免露边。 */
        const val DRIFT_MAX_X_DP = 24f
    }
}
