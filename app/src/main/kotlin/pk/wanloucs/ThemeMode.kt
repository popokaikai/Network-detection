package pk.wanloucs

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate

/**
 * 外观模式：只有三态（跟随系统 / 浅色 / 深色）。
 *
 * 持久化统一走 SharedPreferences，唯一写入口是 [set]，避免各页面各自写一份状态。
 *
 * 切换为什么不需要手动刷新界面：
 * 清单里所有 Activity 的 configChanges 都没有声明 uiMode，所以
 * AppCompatDelegate.setDefaultNightMode 生效后，系统会按新配置自动重建 Activity，
 * 颜色、Drawable、系统栏图标全部重新解析。这条路径最省事，也最不容易引入冲突。
 */
object ThemeMode {

    /** 跟随系统（默认值）。 */
    const val FOLLOW_SYSTEM = 0

    /** 固定浅色。 */
    const val LIGHT = 1

    /** 固定深色。 */
    const val DARK = 2

    private const val PREF = "appearance"
    private const val KEY_MODE = "theme_mode"
    private const val KEY_DARK_HINT = "dark_sync_hint_shown"

    /** 读取已保存的模式；取值异常时安全退回「跟随系统」。 */
    fun get(context: Context): Int {
        val v = prefs(context).getInt(KEY_MODE, FOLLOW_SYSTEM)
        return if (v == LIGHT || v == DARK) v else FOLLOW_SYSTEM
    }

    /** 保存并立即生效（界面会自动重建）。 */
    fun set(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_MODE, mode).apply()
        apply(mode)
    }

    /** 启动时把已保存的模式套用到 AppCompat。 */
    fun applySaved(context: Context) {
        apply(get(context))
    }

    private fun apply(mode: Int) {
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    /**
     * 系统当前是否为深色模式。
     *
     * 特意读系统设置而不是 resources.configuration：后者在应用已经固定为浅色时会
     * 跟随应用，无法反映「系统到底开没开深色」。
     */
    fun systemIsDark(context: Context): Boolean {
        val umm = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (umm != null) {
            when (umm.nightMode) {
                UiModeManager.MODE_NIGHT_YES -> return true
                UiModeManager.MODE_NIGHT_NO -> return false
            }
        }
        val mask = context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    /** 是否已经提示过「已同步系统深色模式」。 */
    fun isDarkHintShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DARK_HINT, false)

    fun markDarkHintShown(context: Context) {
        prefs(context).edit().putBoolean(KEY_DARK_HINT, true).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}