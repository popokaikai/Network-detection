package pk.wanloucs

import android.animation.ValueAnimator
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator

/**
 * 全局动效参数。
 *
 * 这里只放「符合人类视觉习惯」的那部分，不涉及任何颜色或布局。
 *
 * 1. **只保留一条曲线**：`cubic-bezier(0.2, 0, 0, 1)`（Material Design 3 的 standard easing）。
 *    旧实现用的是 `(0.22, 0, 0.08, 1)`：起步极快、尾巴极长，位移会先「猛冲」再「磨蹭」，
 *    眼睛收到的是「卡了一下才停」，而不是自然减速。统一成一条标准曲线，
 *    所有动效的加减速手感就一致了 —— 一致性本身就是「顺滑感」的主要来源。
 *
 * 2. **时长都在 90~260ms 区间**：手部动作的反馈期望在 100~200ms 之间，
 *    位移类动画超过约 300ms 就会被感知为「慢半拍」。
 *
 * 3. **不做切页动画**。页面之间瞬时切换；这里只剩「导航胶囊内部」的两种过渡：
 *    指示器滑动与按压高亮。它们是控件自身的状态变化，不是页面转场。
 */
object Motion {

    /** 标准曲线：起步柔和、收尾干净。所有动效共用这一条。 */
    val EASE_STANDARD: Interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    /**
     * 系统是否允许播放动画。
     *
     * 开发者选项或无障碍里的「移除动画」打开时为 false。这时必须直接给终态、
     * 不做任何过渡 —— 对前庭敏感的用户来说，位移比「没有动画」更难忍。
     */
    val animationsEnabled: Boolean
        get() = ValueAnimator.areAnimatorsEnabled()

    /** 胶囊指示器滑动：起点到终点的一次位移。 */
    const val DURATION_INDICATOR = 260L

    /** 按压高亮淡入：必须够快，慢了手指会觉得「没反应」。 */
    const val DURATION_PRESS_IN = 90L

    /** 按压高亮淡出：比淡入稍长，收得柔和，不抢注意力。 */
    const val DURATION_PRESS_OUT = 180L
}