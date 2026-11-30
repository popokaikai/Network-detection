package pk.wanloucs

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * 所有页面的基类：统一关掉 Activity 之间的跳转动画。
 *
 * 为什么不能只靠主题：主题里的 `windowAnimationStyle` 在 Android 14+ 已经
 * 不足以覆盖系统转场 —— 系统会自己给 open / close 各套一段淡入淡出。
 * 必须在每个 Activity 上用 `overrideActivityTransition` 把两端动画显式设成 0。
 * minSdk 36，可以直接调 API 34 的方法，不需要版本判断。
 *
 * 本应用不做页面转场动画：页面内容瞬时切换。
 * 以后若要加动画，请在这里统一改，不要散落到各页。
 */
abstract class BaseActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disableTransition()
    }

    private fun disableTransition() {
        // 新页面进入：无动画
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        // 旧页面退出 / 返回：无动画
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)

        // 老接口兜底：个别 ROM 不认上面的 override，仍会读这里的设置
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}