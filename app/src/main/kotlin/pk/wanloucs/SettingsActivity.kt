package pk.wanloucs

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import pk.wanloucs.databinding.ActivitySettingsBinding
import pk.wanloucs.net.ApkDownloader
import pk.wanloucs.net.BoostPrefs
import pk.wanloucs.net.DeviceLogin
import pk.wanloucs.net.DownloadProgress
import pk.wanloucs.net.GitHubAuth
import pk.wanloucs.net.MockLocation
import pk.wanloucs.net.UpdateChecker
import pk.wanloucs.net.UpdateResult
import java.io.File
import java.util.Locale

/**
 * 设置页（胶囊导航正中一格）。
 *
 * 内容分三类：外观、二级页快捷入口、三块「带状态的小功能」（数据加速、虚拟定位、GitHub 登录），
 * 以及开发者联系方式、法律条款、版本与更新。
 *
 * 三块小功能都只在这里放「现状一行 + 入口/开关」，具体操作各自收在
 * [BoostActivity] / 系统开发者选项里 —— 设置页不做成第二个功能页。
 *
 * 除用户主动点击「检查更新」「下载」「验证令牌」「测速」时，运行时不联网。
 */
class SettingsActivity : BaseActivity() {

    private lateinit var b: ActivitySettingsBinding

    /** 正在检查更新的标记，用于挡住连点。 */
    private var checking = false

    /** 正在下载更新包的标记。 */
    private var downloading = false

    /** 已在「发现新版本」状态下拿到的下载地址，非空时按钮变成「下载」。 */
    private var pendingDownloadUrl: String? = null

    /**
     * 清单里声明的整包 SHA-256（小写十六进制）。
     *
     * 为 null 表示这一版清单没声明 —— 那就跳过校验，而不是「校验失败」：
     * 校验是加分项，没有它只是少一道保险，不该让用户下载不了新版本。
     */
    private var pendingSha256: String? = null

    /** 下载协程；页面销毁或用户切源时取消，避免往已经没了的界面上发进度。 */
    private var downloadJob: Job? = null

    /** 正在验证 GitHub 令牌的标记，挡住连点。 */
    private var githubBusy = false

    /** 正在进行的登录协程（含 Device Flow 的轮询）；换号或退登时取消。 */
    private var loginJob: Job? = null

    /** 授权码对话框；登录成功或失败时一并关掉，不让它孤零零留在屏幕上。 */
    private var deviceDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 二级页不做入场动画（全应用取消切页动画），直接显示完整内容。

        // 设置现在是胶囊里的正中一格：声明自己是哪一格，胶囊才会停在中间。
        // 返回箭头保留 —— 从其他页面绕进来（例如从加速页返回）时仍然需要一条退路。
        b.glassNav.setCurrent(NavTab.SETTINGS)
        b.toolbar.setNavigationOnClickListener { finish() }

        setupAppearance()
        setupShortcuts()
        setupBoost()
        setupMockLocation()
        setupGithub()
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
     * 数据加速入口。
     *
     * 设置页只放「入口 + 一行现状」，开关和测速都在 [BoostActivity] 里 ——
     * 不把整页控件搬进设置，避免这里变成第二个功能页。
     */
    private fun setupBoost() {
        b.btnBoost.setOnClickListener {
            startActivity(Intent(this, BoostActivity::class.java))
        }
        renderBoostSummary()
    }

    /** 把并发下载的当前状态画成一行字。开关只在加速页改，这里只读。 */
    private fun renderBoostSummary() {
        val enabled = BoostPrefs.enabled(this)
        val conns = BoostPrefs.conns(this)
        b.tvBoostSummary.text = when {
            enabled && conns > 1 ->
                "并发分段下载：已开启（$conns 路）。下载更新包时会拆段并行取，再按顺序拼回整包。"

            enabled -> "并发分段下载：已开启，但并发数是 1，实际仍是单连接下载。"
            else -> "并发分段下载：已关闭。更新包走单连接下载。"
        }
    }

    /**
     * 虚拟定位：写入 / 停止模拟，以及「有没有资格写」的状态提示。
     *
     * 资格（开发者选项里把本应用选为模拟位置信息应用）不由应用自己争取 ——
     * 它是系统设置，用户不给就真的写不进去。所以按钮点下去先查一次，缺资格就直接说到底缺什么。
     */
    private fun setupMockLocation() {
        val prefs = getSharedPreferences(MOCK_PREFS, MODE_PRIVATE)
        prefs.getString(KEY_MOCK_LAT, null)?.let { b.etMockLat.setText(it) }
        prefs.getString(KEY_MOCK_LON, null)?.let { b.etMockLon.setText(it) }

        b.btnMockApply.setOnClickListener {
            val latText = b.etMockLat.text.toString().trim()
            val lonText = b.etMockLon.text.toString().trim()
            val lat = latText.toDoubleOrNull()
            val lon = lonText.toDoubleOrNull()
            if (lat == null || lon == null) {
                b.tvMockState.text = "纬度和经度都要填数字，例如 39.9087 / 116.3974"
                return@setOnClickListener
            }
            if (!MockLocation.isSelected(this)) {
                b.tvMockState.text = "系统还没把本应用设为「模拟位置信息应用」。\n" +
                    "开发者选项 → 选择模拟位置信息应用 → 选上本应用，再回来点一次。"
                return@setOnClickListener
            }
            val error = MockLocation.push(this, lat, lon)
            if (error == null) {
                prefs.edit()
                    .putString(KEY_MOCK_LAT, latText)
                    .putString(KEY_MOCK_LON, lonText)
                    .apply()
                b.tvMockState.text = String.format(
                    Locale.US,
                    "已写入 %.4f, %.4f（GPS 与网络定位两个通道都写了）",
                    lat,
                    lon
                )
            } else {
                b.tvMockState.text = "写入失败：$error"
            }
        }

        b.btnMockClear.setOnClickListener {
            MockLocation.clear(this)
            b.tvMockState.text = "已停止模拟，位置回到系统真实值。"
        }

        b.btnMockDevOptions.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                b.tvMockState.text = "这台设备没有开发者选项页面入口，请手动到系统设置里找。"
            }
        }

        renderMockState()
    }

    private fun renderMockState() {
        b.tvMockState.text = if (MockLocation.isSelected(this)) {
            "已获得模拟位置资格，可以写入坐标。"
        } else {
            "尚未获得模拟位置资格：需要到开发者选项里把本应用选为「模拟位置信息应用」。"
        }
    }

    /**
     * GitHub 登录（OAuth Device Flow）。
     *
     * 主路径四步：填 Client ID → 要设备码 → 把 8 位授权码摊在界面上（可复制、可直接跳浏览器）
     * → 轮询等用户确认。全程没有 WebView、没有回调 scheme、没有 client_secret，
     * 用到的只是一个**公开**的 Client ID，所以硬编码或让用户填都不违反「不放密钥」。
     *
     * 备用路径是手动贴令牌：没注册 OAuth App 的人照样能用，逻辑没变，验一次就存。
     * 两条路最后都落到 [GitHubAuth.save]，界面上看不出区别。
     */
    private fun setupGithub() {
        b.etGithubClientId.setText(GitHubAuth.clientId(this))

        b.btnGithubLogin.setOnClickListener { startDeviceLogin() }
        b.btnGithubTokenLogin.setOnClickListener { loginWithToken() }

        b.btnGithubLogout.setOnClickListener {
            loginJob?.cancel()
            loginJob = null
            dismissDeviceDialog()
            GitHubAuth.logout(this)
            b.etGithubToken.setText("")
            renderGithubState()
        }

        renderGithubState()
    }

    /**
     * Device Flow 主路径。
     *
     * 授权码不靠用户「记住这串码再切出去」：拿到就先写进状态行，再弹一个带
     * 「复制」和「打开浏览器」的对话框。轮询在后台协程里走，用户确认后自动完成。
     */
    private fun startDeviceLogin() {
        if (githubBusy) return

        val clientId = b.etGithubClientId.text.toString().trim()
        if (clientId.isEmpty()) {
            b.tvGithubState.text = "先填 OAuth App 的 Client ID（公开值，不是密钥）。"
            return
        }

        githubBusy = true
        b.btnGithubLogin.isEnabled = false
        b.btnGithubTokenLogin.isEnabled = false
        b.tvGithubState.text = "正在向 GitHub 申请授权码…"

        loginJob = lifecycleScope.launch {
            var ok = false
            try {
                val start = GitHubAuth.startDeviceLogin(clientId)
                if (isFinishing || isDestroyed) return@launch

                // 拿到码才记 Client ID：填错的不该被记住
                GitHubAuth.saveClientId(this@SettingsActivity, clientId)

                b.tvGithubState.text =
                    "在浏览器打开 ${start.verifyUrl} ，输入授权码 ${start.userCode}（等待确认…）"
                showDeviceCodeDialog(start)

                val token = GitHubAuth.awaitToken(clientId, start)
                if (isFinishing || isDestroyed) return@launch

                b.tvGithubState.text = "授权完成，正在确认身份…"
                val account = GitHubAuth.verify(token)
                if (isFinishing || isDestroyed) return@launch

                GitHubAuth.save(this@SettingsActivity, token, account)
                dismissDeviceDialog()
                ok = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                dismissDeviceDialog()
                b.tvGithubState.text = "登录失败：${e.message ?: "未知错误"}"
            } finally {
                loginJob = null
                githubBusy = false
                if (!isFinishing && !isDestroyed) {
                    b.btnGithubLogin.isEnabled = true
                    b.btnGithubTokenLogin.isEnabled = true
                    if (ok) renderGithubState()
                }
            }
        }
    }

    /** 备用路径：手动贴令牌。验证通过才保存，失败不留痕。 */
    private fun loginWithToken() {
        if (githubBusy) return

        val token = b.etGithubToken.text.toString().trim()
        if (token.isEmpty()) {
            b.tvGithubState.text = "先把令牌贴进来再点登录。"
            return
        }

        githubBusy = true
        b.btnGithubLogin.isEnabled = false
        b.btnGithubTokenLogin.isEnabled = false
        b.tvGithubState.text = "正在向 GitHub 验证令牌…"

        loginJob = lifecycleScope.launch {
            var ok = false
            try {
                val account = GitHubAuth.verify(token)
                if (isFinishing || isDestroyed) return@launch
                GitHubAuth.save(this@SettingsActivity, token, account)
                // 存好就清掉输入框，屏幕上不留明文令牌
                b.etGithubToken.setText("")
                ok = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                b.tvGithubState.text = "登录失败：${e.message ?: "未知错误"}"
            } finally {
                loginJob = null
                githubBusy = false
                if (!isFinishing && !isDestroyed) {
                    b.btnGithubLogin.isEnabled = true
                    b.btnGithubTokenLogin.isEnabled = true
                    if (ok) renderGithubState()
                }
            }
        }
    }

    /** 把授权码摆到眼前：能复制、能一键跳输码页，不用来回切应用手抄。 */
    private fun showDeviceCodeDialog(start: DeviceLogin) {
        dismissDeviceDialog()
        val minutes = (start.expiresInSec / 60).coerceAtLeast(1)
        deviceDialog = MaterialAlertDialogBuilder(this)
            .setTitle("输入授权码 ${start.userCode}")
            .setMessage(
                "1. 打开 ${start.verifyUrl}\n" +
                    "2. 输入授权码：${start.userCode}\n" +
                    "3. 点 Continue 并确认授权\n\n" +
                    "码 $minutes 分钟内有效。确认后这里会自动完成登录，不用再切回来点任何按钮。"
            )
            .setPositiveButton("复制授权码") { _, _ -> copyToClipboard(start.userCode) }
            .setNeutralButton("打开浏览器") { _, _ -> openUrl(start.verifyUrl) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun dismissDeviceDialog() {
        try {
            deviceDialog?.dismiss()
        } catch (e: Exception) {
            // 已经关掉了，忽略
        }
        deviceDialog = null
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            b.tvGithubState.text = "取不到剪贴板，手动抄一下：$text"
            return
        }
        cm.setPrimaryClip(ClipData.newPlainText("GitHub 授权码", text))
        Toast.makeText(this, "授权码已复制", Toast.LENGTH_SHORT).show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            b.tvGithubState.text = "这台设备没有可用浏览器，请手动打开 $url 并输入授权码。"
        }
    }

    private fun renderGithubState() {
        // 授权进行中时，状态那一行是「授权码 / 等待确认」，onResume 回来不能把它盖掉
        val keepStatusLine = githubBusy

        if (GitHubAuth.isLoggedIn(this)) {
            val login = GitHubAuth.savedLogin(this) ?: "未知账号"
            val name = GitHubAuth.savedName(this)
            if (!keepStatusLine) {
                b.tvGithubState.text =
                    if (name.isNullOrBlank()) "已登录：@$login" else "已登录：$name (@$login)"
            }
            b.btnGithubLogin.text = "重新登录"
            b.btnGithubLogout.visibility = View.VISIBLE
            b.etGithubToken.hint = "已保存令牌，粘贴新令牌可覆盖"
        } else {
            if (!keepStatusLine) {
                b.tvGithubState.text = "未登录"
            }
            b.btnGithubLogin.text = "用 GitHub 授权登录"
            b.btnGithubLogout.visibility = View.GONE
            b.etGithubToken.hint = "备用：粘贴 ghp_… 令牌"
        }
    }

    /**
     * 从加速页 / 系统设置返回时刷新三块状态。
     *
     * 加速页里改了开关或并发数，这里的一行摘要必须跟着变；
     * 模拟位置资格可能刚在开发者选项里开过，也要重新问系统一次。
     */
    override fun onResume() {
        super.onResume()
        renderBoostSummary()
        renderMockState()
        renderGithubState()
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
            pendingSha256 = null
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
        pendingSha256 = null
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
                            getString(R.string.update_via, result.via) +
                            switchedNote(result.switched, result.via)
                }

                is UpdateResult.Available -> {
                    pendingDownloadUrl = result.downloadUrl
                    // 清单声明了就按它校验，没声明就是 null（跳过校验）
                    pendingSha256 = result.sha256
                    b.btnCheckUpdate.text = if (result.downloadUrl != null) {
                        getString(R.string.update_download, result.latestVersion)
                    } else {
                        getString(R.string.update_button)
                    }
                    b.tvUpdateStatus.text = buildString {
                        append(getString(R.string.update_available, result.latestVersion))
                        if (result.notes.isNotBlank()) append("：").append(result.notes)
                        append(getString(R.string.update_via, result.via))
                        append(switchedNote(result.switched, result.via))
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
     * 「自动改走了另一条线路」的补充说明。
     *
     * 只在 [switched] 为 true 时返回非空串。之所以不单独开一行提示，是因为它必须
     * 紧跟在「经 XX」后面读起来才完整：「发现新版本 0.0.2（经 GitHub）（选中的源
     * 没连上，已自动改用 GitHub）」—— 全在一个句子里，用户不会漏看。
     */
    private fun switchedNote(switched: Boolean, via: String): String =
        if (switched) getString(R.string.update_switched_note, via) else ""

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
                // downloadFast 内部自己看开关：没开加速（或路数 1、服务端不认 Range、
                // 文件太小）时它会自动退回单连接下载，这里不需要再判断一次。
                val file = ApkDownloader.downloadFast(this@SettingsActivity, url) { p ->
                    // 回调在 IO 线程，切回主线程再动 View
                    runOnUiThread { renderProgress(p) }
                }
                if (isFinishing || isDestroyed) return@launch

                // 清单声明了 SHA-256 就比一次：对不上说明拿到的不是清单里那个包，
                // 宁可删掉，也不能把一个来路不明的 APK 推给安装器。
                val expected = pendingSha256
                if (expected != null) {
                    b.tvUpdateStatus.text = getString(R.string.update_download_verifying)
                    val actual = ApkDownloader.sha256(file)
                    if (!actual.equals(expected, ignoreCase = true)) {
                        file.delete()
                        b.downloadPanel.visibility = View.GONE
                        b.btnCheckUpdate.text = getString(R.string.update_retry)
                        b.tvUpdateStatus.text = getString(R.string.update_hash_mismatch)
                        return@launch
                    }
                }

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

        /**
         * 记「上次填的坐标」用的小仓库。
         *
         * 只用来回填输入框，不参与真正的位置注入 —— 真正的注入是
         * [MockLocation.push] 直接问系统要的，坐标存不存都不影响它是否生效。
         */
        private const val MOCK_PREFS = "mock_location"
        private const val KEY_MOCK_LAT = "last_lat"
        private const val KEY_MOCK_LON = "last_lon"
    }
}
