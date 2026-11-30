package pk.wanloucs

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import pk.wanloucs.databinding.ActivitySettingsBinding
import pk.wanloucs.net.UpdateChecker
import pk.wanloucs.net.UpdateResult

/**
 * 设置页（二级子页）。
 *
 * 页面只做四件事：调整外观、展示开发者联系方式、进入法律条款、展示版本并手动检查更新。
 * 除「检查更新」被用户主动点击时的一次请求外，运行时不联网。
 */
class SettingsActivity : BaseActivity() {

    private lateinit var b: ActivitySettingsBinding

    /** 正在检查更新的标记，用于挡住连点。 */
    private var checking = false

    /** 已在「发现新版本」状态下拿到的下载地址，非空时按钮变成「下载」。 */
    private var pendingDownloadUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 二级页不做入场动画（全应用取消切页动画），直接显示完整内容。

        // 二级页：左上角返回箭头直接结束当前页，交还给上一个页面
        b.toolbar.setNavigationOnClickListener { finish() }

        setupAppearance()
        setupShortcuts()
        setupUpdate()

        b.tvDevName.text = getString(R.string.dev_name)
        b.tvDevEmail.text = DEV_EMAIL

        b.btnMail.setOnClickListener { sendFeedbackMail() }

        b.btnPrivacy.setOnClickListener { openLegal(LegalActivity.TYPE_PRIVACY) }
        b.btnTerms.setOnClickListener { openLegal(LegalActivity.TYPE_TERMS) }

        b.tvVersion.text = getString(R.string.version_label, appVersion())
    }

    /**
     * 外观三态选择。
     *
     * 关键细节：先把当前值回填到单选按钮，**再**挂监听 —— 反过来会让回填动作
     * 触发一次 onCheckedChanged，等于开局就写一次偏好。
     *
     * 另外 [ThemeMode.set] 会让 Activity 重建（configChanges 里没有 uiMode），
     * 所以这里不依赖 set 之后的任何代码，重建后 onCreate 会重新把状态回填一遍。
     */
    private fun setupAppearance() {
        when (ThemeMode.get(this)) {
            ThemeMode.LIGHT -> b.rbLight.isChecked = true
            ThemeMode.DARK -> b.rbDark.isChecked = true
            else -> b.rbFollowSystem.isChecked = true
        }

        b.rgThemeMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbLight -> ThemeMode.LIGHT
                R.id.rbDark -> ThemeMode.DARK
                R.id.rbFollowSystem -> ThemeMode.FOLLOW_SYSTEM
                else -> return@setOnCheckedChangeListener
            }
            if (mode != ThemeMode.get(this)) ThemeMode.set(this, mode)
        }
    }

    /**
     * 快捷入口：把几个诊断二级页的直达按钮收进设置页。
     *
     * 这几个页面在设置页里都有对应信息（WiFi 信号、5G-A 覆盖、卫星数量），
     * 用户看完想深入时不必先退回主页再从导航栏点进去。
     */
    private fun setupShortcuts() {
        b.btnQuickNetDetail.setOnClickListener {
            startActivity(Intent(this, NetDetailActivity::class.java))
        }
        b.btnQuickWifi.setOnClickListener {
            startActivity(Intent(this, WifiActivity::class.java))
        }
        b.btnQuickNr5g.setOnClickListener {
            startActivity(Intent(this, Nr5gActivity::class.java))
        }
        b.btnQuickSatellite.setOnClickListener {
            startActivity(Intent(this, SatelliteActivity::class.java))
        }
        b.btnQuickEnhance.setOnClickListener {
            startActivity(Intent(this, EnhanceActivity::class.java))
        }
    }

    /**
     * 更新检查。
     *
     * 同一个按钮承担两种角色：平时是「检查更新」，一旦查到新版本且清单里带下载地址，
     * 就变成「下载 x.y.z」，避免再塞一个按钮把卡片撑长。
     */
    private fun setupUpdate() {
        // 回填上次填过的地址：同一个输入框，改了就重新保存，不改就一直用
        b.etUpdateUrl.setText(UpdateChecker.savedUrl(this))

        b.btnSaveUpdateUrl.setOnClickListener {
            val bad = UpdateChecker.saveUrl(this, b.etUpdateUrl.text?.toString().orEmpty())
            b.tvUpdateStatus.visibility = View.VISIBLE
            if (bad != null) {
                // 校验不过就说清楚为什么，不做静默失败
                b.tvUpdateStatus.text = "没有保存：$bad"
            } else {
                b.tvUpdateStatus.visibility = View.GONE
                Toast.makeText(this, "地址已保存", Toast.LENGTH_SHORT).show()
            }
        }

        b.btnCheckUpdate.setOnClickListener {
            val url = pendingDownloadUrl
            if (!checking && url != null) openUrl(url) else runUpdateCheck()
        }
    }

    private fun runUpdateCheck() {
        if (checking) return
        checking = true
        pendingDownloadUrl = null
        b.btnCheckUpdate.isEnabled = false
        b.btnCheckUpdate.text = getString(R.string.update_checking_button)
        b.tvUpdateStatus.visibility = View.VISIBLE
        b.tvUpdateStatus.text = getString(R.string.update_checking)

        lifecycleScope.launch {
            val result = UpdateChecker.check(this@SettingsActivity)
            // Activity 已经走了就别再碰 View
            if (isFinishing || isDestroyed) return@launch

            checking = false
            b.btnCheckUpdate.isEnabled = true

            when (result) {
                UpdateResult.NotConfigured -> {
                    b.btnCheckUpdate.text = getString(R.string.update_button)
                    b.tvUpdateStatus.text = getString(R.string.update_not_configured)
                }

                is UpdateResult.UpToDate -> {
                    b.btnCheckUpdate.text = getString(R.string.update_button)
                    // 带上「这条结果是从哪条线路查到的」，出问题时不用猜网络
                    b.tvUpdateStatus.text =
                        getString(R.string.update_latest, result.latestVersion) +
                            getString(R.string.update_via, result.via)
                }

                is UpdateResult.Available -> {
                    pendingDownloadUrl = result.downloadUrl
                    b.btnCheckUpdate.text = if (result.downloadUrl != null) {
                        getString(R.string.update_download, result.latestVersion)
                    } else {
                        getString(R.string.update_button)
                    }
                    b.tvUpdateStatus.text = buildString {
                        append(getString(R.string.update_available, result.latestVersion))
                        if (result.notes.isNotBlank()) append("：").append(result.notes)
                        append(getString(R.string.update_via, result.via))
                        if (result.downloadUrl == null) {
                            append(getString(R.string.update_no_url))
                        }
                    }
                }

                is UpdateResult.Failed -> {
                    b.btnCheckUpdate.text = getString(R.string.update_retry)
                    b.tvUpdateStatus.text = getString(R.string.update_failed, result.reason)
                }
            }
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_browser, url), Toast.LENGTH_LONG).show()
        }
    }

    /** 调起系统邮件客户端。设备上没有邮件客户端时给出提示，避免直接崩溃。 */
    private fun sendFeedbackMail() {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$DEV_EMAIL"))
            .putExtra(Intent.EXTRA_SUBJECT, "网络诊断 App 反馈")
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_mail_client, DEV_EMAIL), Toast.LENGTH_LONG)
                .show()
        }
    }

    private fun openLegal(type: String) {
        startActivity(
            Intent(this, LegalActivity::class.java)
                .putExtra(LegalActivity.EXTRA_TYPE, type)
        )
    }

    /** 版本号直接从 PackageManager 读取，避免 strings.xml 与 build.gradle 双份维护。 */
    private fun appVersion(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: "—"
    } catch (e: Exception) {
        "—"
    }

    companion object {
        const val DEV_EMAIL = "gexinggzs@163.com"
    }
}
