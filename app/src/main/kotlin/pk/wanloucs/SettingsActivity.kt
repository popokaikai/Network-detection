package pk.wanloucs

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import pk.wanloucs.databinding.ActivitySettingsBinding
import pk.wanloucs.net.ApkDownloader
import pk.wanloucs.net.DownloadProgress
import pk.wanloucs.net.UpdateChecker
import pk.wanloucs.net.UpdateResult
import java.io.File

/**
 * 设置页（二级子页）。
 *
 * 页面只做四件事：调整外观、展示开发者联系方式、进入法律条款、展示版本并手动检查更新。
 * 除「检查更新」与「下载更新包」被用户主动点击时，运行时不联网。
 */
class SettingsActivity : BaseActivity() {

    private lateinit var b: ActivitySettingsBinding

    /** 正在检查更新的标记，用于挡住连点。 */
    private var checking = false

    /** 正在下载更新包的标记。 */
    private var downloading = false

    /** 已在「发现新版本」状态下拿到的下载地址，非空时按钮变成「下载」。 */
    private var pendingDownloadUrl: String? = null

    /** 下载协程；页面销毁或用户切源时取消，避免往已经没了的界面上发进度。 */
    private var downloadJob: Job? = null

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

    override fun onDestroy() {
        // 下载走到一半就离开页面：协程取消后 ApkDownloader 会删掉 .part 文件
        downloadJob?.cancel()
        super.onDestroy()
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
     * 更新检查与下载。
     *
     * 更新源是**二选一**：单选按钮决定走 Gitee 还是 GitHub，选中的那条不通就
     * 直接报错，不会静默换另一条 —— 否则用户看到的版本号其实来自另一个仓库。
     *
     * 按钮承担两种角色：平时是「检查更新」，查到新版本且清单带下载地址后变成
     * 「下载 x.y.z」，点下去在应用内下完并直接拉起安装器。
     */
    private fun setupUpdate() {
        // 先回填、再挂监听，道理同 setupAppearance
        val savedRoute = UpdateChecker.selectedRoute(this)
        b.rbRouteGitee.isChecked = savedRoute == UpdateChecker.Route.GITEE
        b.rbRouteGithub.isChecked = savedRoute == UpdateChecker.Route.GITHUB

        b.rgUpdateRoute.setOnCheckedChangeListener { _, checkedId ->
            val route = when (checkedId) {
                R.id.rbRouteGitee -> UpdateChecker.Route.GITEE
                R.id.rbRouteGithub -> UpdateChecker.Route.GITHUB
                else -> return@setOnCheckedChangeListener
            }
            if (route == UpdateChecker.selectedRoute(this)) return@setOnCheckedChangeListener

            UpdateChecker.setSelectedRoute(this, route)

            // 换源后旧源查到的下载地址就作废了，必须重新查 —— 不给用户「从 A 查到的
            // 版本号、却从 B 下载」这种对不上账的中间状态
            downloadJob?.cancel()
            pendingDownloadUrl = null
            if (!downloading) {
                b.btnCheckUpdate.text = getString(R.string.update_button)
                b.tvUpdateStatus.visibility = View.GONE
            }
            Toast.makeText(
                this,
                getString(R.string.update_route_switched, route.label),
                Toast.LENGTH_SHORT
            ).show()
        }

        b.btnCheckUpdate.setOnClickListener {
            val url = pendingDownloadUrl
            if (!checking && !downloading && url != null) startDownload(url) else runUpdateCheck()
        }
    }

    private fun runUpdateCheck() {
        if (checking || downloading) return
        checking = true
        pendingDownloadUrl = null
        b.btnCheckUpdate.isEnabled = false
        b.btnCheckUpdate.text = getString(R.string.update_checking_button)
        b.downloadPanel.visibility = View.GONE
        b.tvUpdateStatus.visibility = View.VISIBLE
        b.tvUpdateStatus.text = getString(R.string.update_checking)

        lifecycleScope.launch {
            val result = UpdateChecker.check(this@SettingsActivity)
            // Activity 已经走了就别再碰 View
            if (isFinishing || isDestroyed) return@launch

            checking = false
            b.btnCheckUpdate.isEnabled = true

            when (result) {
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
                    // 既然是二选一，失败时把「另一条」直接指出来，用户不用自己猜
                    val other =
                        UpdateChecker.otherRoute(UpdateChecker.selectedRoute(this@SettingsActivity))
                    b.tvUpdateStatus.text =
                        getString(R.string.update_failed_switch, result.reason, other.label)
                }
            }
        }
    }

    /**
     * 应用内下载更新包。
     *
     * 先确认系统允许本应用装未知来源的包 —— 否则下完也是白下，
     * 提前把用户送到那个开关上，比下完再报错友好。
     */
    private fun startDownload(url: String) {
        if (!packageManager.canRequestPackageInstalls()) {
            b.tvUpdateStatus.visibility = View.VISIBLE
            b.tvUpdateStatus.text = getString(R.string.update_install_blocked)
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: ActivityNotFoundException) {
                // 个别 ROM 没有这个页面，那只能在提示里说清楚，不崩
            }
            return
        }

        downloading = true
        b.btnCheckUpdate.isEnabled = false
        b.tvUpdateStatus.visibility = View.VISIBLE
        b.tvUpdateStatus.text = getString(R.string.update_downloading)
        b.downloadPanel.visibility = View.VISIBLE
        b.tvDownloadInfo.text = ""
        // 还没拿到 Content-Length，先不假装知道进度
        b.waveProgress.setIndeterminate()

        downloadJob = lifecycleScope.launch {
            try {
                val file = ApkDownloader.download(this@SettingsActivity, url) { p ->
                    // 回调在 IO 线程，切回主线程再动 View
                    runOnUiThread { renderProgress(p) }
                }
                if (isFinishing || isDestroyed) return@launch

                b.waveProgress.setProgress(1f)
                b.tvUpdateStatus.text = getString(R.string.update_download_done)
                installApk(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                b.downloadPanel.visibility = View.GONE
                b.btnCheckUpdate.text = getString(R.string.update_retry)
                b.tvUpdateStatus.text =
                    getString(R.string.update_download_failed, e.message ?: "未知错误")
            } finally {
                downloading = false
                if (!isFinishing && !isDestroyed) b.btnCheckUpdate.isEnabled = true
            }
        }
    }

    /** 把一次进度快照画到界面上。只在主线程调用。 */
    private fun renderProgress(p: DownloadProgress) {
        if (isFinishing || isDestroyed) return

        if (p.total > 0) {
            b.waveProgress.setProgress(p.fraction)
            b.tvDownloadInfo.text = getString(
                R.string.update_download_info,
                ApkDownloader.formatBytes(p.done),
                ApkDownloader.formatBytes(p.total),
                ApkDownloader.formatSpeed(p.speed),
                ApkDownloader.formatEta(p.etaSeconds)
            )
        } else {
            // 服务器没给长度：只报已下载和速度，进度条保持不确定态
            b.waveProgress.setIndeterminate()
            b.tvDownloadInfo.text = getString(
                R.string.update_download_info_unknown,
                ApkDownloader.formatBytes(p.done),
                ApkDownloader.formatSpeed(p.speed)
            )
        }
    }

    /** 用 FileProvider 把私有目录里的 APK 交给系统安装器。 */
    private fun installApk(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // 没有安装器（极少见，例如某些定制 ROM 关掉了安装入口）
            Toast.makeText(this, getString(R.string.no_browser, file.absolutePath), Toast.LENGTH_LONG)
                .show()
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
