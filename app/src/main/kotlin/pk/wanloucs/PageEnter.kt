package pk.wanloucs

import android.view.ViewGroup

/**
 * 页面内容状态复位。
 *
 * 本应用**不做切页动画**：页面之间是瞬时切换，内容不会淡入、不会位移。
 * 理由很直接 —— 「点一下底部标签，立刻看到新内容」是全应用最高频的一条路径，
 * 在这条路径上插入任何过渡都只是在增加等待，而不提供任何信息。
 * 胶囊指示器自身的滑动仍然保留（它表示的是「你从哪一格来」，属于导航状态，不是切页演出）。
 *
 * 这个函数留下来是兜底用的：早期实现会在 attach 时把内容 alpha 置 0 再淡入，
 * 若用户在那一小段时间内切走页面，内容可能永久停在半透明状态（页面看起来一片空白）。
 * 现在虽然不再有入场动画，仍然在窗口不可见时统一复位一次，
 * 保证任何历史状态、任何异常时序下，页面都是完整可见的。
 */
fun ViewGroup.resetPageEnter() {
    for (i in 0 until childCount) {
        val child = getChildAt(i)
        // 常驻框架不参与内容复位：背景视差与导航栏有自己的绘制状态
        if (child is ParallaxBackdrop || child is GlassNavBar) continue
        child.animate().cancel()
        child.alpha = 1f
        child.translationX = 0f
    }
}
