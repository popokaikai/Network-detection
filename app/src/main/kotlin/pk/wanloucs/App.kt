package pk.wanloucs

import android.app.Application

/**
 * 只做一件事：在任何界面创建之前，把用户选过的外观模式套用到 AppCompat。
 *
 * 为什么放在 Application 而不是各 Activity 的 onCreate：
 * 模式必须在 Activity 创建前就生效，否则会先按旧模式建好界面、再触发一次重建，
 * 表现为启动时明显白闪一下。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        ThemeMode.applySaved(this)
    }
}