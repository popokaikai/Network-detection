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
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import pk.wanloucs.databinding.ActivitySettingsBinding
import pk.wanloucs.databinding.DialogGithubWebBinding
import pk.wanloucs.databinding.DialogLoginMethodBinding
import pk.wanloucs.databinding.DialogTextInputBinding
import pk.wanloucs.net.ApkDownloader
import pk.wanloucs.net.DeviceLogin
import pk.wanloucs.net.DownloadProgress
import pk.wanloucs.net.GitHubAuth
import pk.wanloucs.net.UpdateChecker
import pk.wanloucs.net.UpdateResult
import java.io.File

/**
 * 设置页（胶囊导航正中一格）。
 *
 * 内容分四块：账号（GitHub 登录）、外观、二级页快捷入口，
 * 以及开发者联系方式、法律条款、版本与更新。
 *
 * 账号那块刻意做成「列表项 + 二级对话框」：主界面只有两行，Client ID、
 * 登录方式、备用令牌全收进对话框 —— 它们都是「配一次就不再碰」的东西。
 * 数据加速搬去了网络增强模块页，虚拟定位搬去了首页，设置页不再兼管它们。
 *
 * 除用户主动点击「检查更新」「下载」「登录 GitHub」时，运行时不联网。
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
     * 回到设置页时刷新账号那一行。
     *
     * 登录可能是在别的页面 / 外部浏览器里完成的，回来时状态必须重新问一遍
     * [GitHubAuth]，而不是相信内存里记的那份。
     */
    override fun onResume() {
        super.onResume()
        renderGithubState()
    }

    // ----------------------------------------------------------------
    // GitHub 登录
    // ----------------------------------------------------------------

    /**
     * GitHub 登录。
     *
     * 界面上只有两行：现在是哪个账号、点一下会发生什么。Client ID 和备用令牌
     * 都收进二级对话框 —— 它们是「配一次就不再碰」的东西，摊在首页只会让人
     * 以为必须先填才能用。
     *
     * 授权本身仍然是 Device Flow（理由见 [GitHubAuth] 的类注释）。
     * 「内嵌页面」和「外部浏览器」的差别**只是那一页 GitHub 授权页在哪儿打开**，
     * 取码、轮询、校验全在应用内完成，安装包里没有任何 client_secret。
     */
    private fun setupGithub() {
        b.rowGithubAccount.setOnClickListener { showAccountDialog() }
        b.rowGithubLogin.setOnClickListener { onLoginRowClick() }
    }

    /** 点「登录 GitHub」那一行：已登录就提示一下，没登录就选登录方式。 */
    private fun onLoginRowClick() {
        if (GitHubAuth.isLoggedIn(this)) {
            toast(getString(R.string.github_already_logged))
            return
        }
        withClientId { clientId -> showLoginMethodDialog(clientId) }
    }

    /**
     * 取 OAuth Client ID：存过就直接用，没存过先让用户填一次。
     *
     * Client ID 不是密钥（Device Flow 只有它，没有 client_secret），但还是让用户
     * 自己填 —— 换一个 OAuth App 就不该重装。
     */
    private fun withClientId(block: (String) -> Unit) {
        val saved = GitHubAuth.clientId(this)
        if (saved.isNotBlank()) {
            block(saved)
            return
        }
        val v = DialogTextInputBinding.inflate(layoutInflater)
        v.etDialogInput.hint = getString(R.string.github_client_id_hint)
        v.etDialogInput.setText("")
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.github_client_id_title)
            .setView(v.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val id = v.etDialogInput.text?.toString()?.trim().orEmpty()
                if (id.length < 10) {
                    toast(getString(R.string.github_client_id_invalid))
                    return@setPositiveButton
                }
                GitHubAuth.saveClientId(this, id)
                block(id)
            }
            .create()
        dlg.show()
    }

    /** 登录方式：内嵌页面 / 外部浏览器。两条路共用同一段授权代码，只差 `embedded`。 */
    private fun showLoginMethodDialog(clientId: String) {
        val v = DialogLoginMethodBinding.inflate(layoutInflater)
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.github_login_title)
            .setView(v.root)
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        v.btnLoginEmbedded.setOnClickListener {
            dlg.dismiss()
            startDeviceLogin(clientId, embedded = true)
        }
        v.btnLoginExternal.setOnClickListener {
            dlg.dismiss()
            startDeviceLogin(clientId, embedded = false)
        }
        dlg.show()
    }

    /**
     * 账号行点开后的小面板：显示当前账号，提供「退出登录」和「改用访问令牌」。
     *
     * 备用令牌不放在主界面，是因为它是高级出口 —— 当用户自己的 OAuth App 配不通、
     * 或者只想用一枚临时令牌时才会走到这里。
     */
    private fun showAccountDialog() {
        val login = GitHubAuth.savedLogin(this)
        val name = GitHubAuth.savedName(this)
        val loggedIn = !login.isNullOrBlank()
        val summary = if (loggedIn) {
            getString(R.string.github_account_summary, name?.takeIf { it.isNotBlank() } ?: login!!, login)
        } else {
            getString(R.string.github_not_logged_in)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.github_account_title)
            .setMessage(summary)
            .setNeutralButton(R.string.github_use_token) { _, _ -> showTokenDialog() }
            .setNegativeButton(R.string.action_close, null)
            .apply {
                if (loggedIn) {
                    setPositiveButton(R.string.github_logout) { _, _ -> confirmLogout() }
                } else {
                    setPositiveButton(R.string.github_login_title) { _, _ -> onLoginRowClick() }
                }
            }
            .show()
    }

    /** 退出登录前问一次：令牌一删，模块下载 / 发布都得重新授权。 */
    private fun confirmLogout() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.github_logout_title)
            .setMessage(R.string.github_logout_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.github_logout) { _, _ ->
                loginJob?.cancel()
                deviceDialog?.dismiss()
                GitHubAuth.logout(this)
                toast(getString(R.string.github_logout_done))
                renderGithubState(null)
            }
            .show()
    }

    /** 直接用一枚访问令牌登录（不走向导）。 */
    private fun showTokenDialog() {
        val v = DialogTextInputBinding.inflate(layoutInflater)
        v.etDialogInput.hint = getString(R.string.github_token_hint)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.github_use_token)
            .setView(v.root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val token = v.etDialogInput.text?.toString()?.trim().orEmpty()
                if (token.length < 20) {
                    toast(getString(R.string.github_token_invalid))
                    return@setPositiveButton
                }
                loginWithToken(token)
            }
            .show()
    }

    /**
     * 令牌登录：先 [GitHubAuth.verify] 拿到账号信息，通过了才落盘。
     *
     * 宁可多一次网络往返，也不存一枚没验过的令牌 —— 否则用户会看到「已登录」
     * 却在下载模块时被 401 打回来，那种状态最难排查。
     */
    private fun loginWithToken(token: String) {
        if (githubBusy) return
        githubBusy = true
        renderGithubBusy(getString(R.string.github_token_checking))
        loginJob = lifecycleScope.launch {
            try {
                val account = GitHubAuth.verify(token)
                GitHubAuth.save(this@SettingsActivity, token, account)
                toast(getString(R.string.github_login_done, account.login))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(getString(R.string.github_login_failed, e.message ?: "未知错误"))
            } finally {
                githubBusy = false
                renderGithubState(null)
            }
        }
    }

    /**
     * 发起 Device Flow 登录。
     *
     * @param embedded 授权页是画在应用里的 WebView 里，还是丢给系统浏览器。
     *   两条路走的都是同一段代码：这里只负责「把那一页摆到哪儿」。
     */
    private fun startDeviceLogin(clientId: String, embedded: Boolean) {
        if (githubBusy) return
        githubBusy = true
        renderGithubBusy(getString(R.string.github_login_starting))
        loginJob = lifecycleScope.launch {
            try {
                val start = GitHubAuth.startDeviceLogin(clientId)
                renderGithubState(start.userCode)
                copyToClipboard(start.userCode, quiet = true)
                if (embedded) showEmbeddedLogin(start) else openDevicePage(start)

                val token = GitHubAuth.awaitToken(clientId, start)
                val account = GitHubAuth.verify(token)
                GitHubAuth.save(this@SettingsActivity, token, account)
                deviceDialog?.dismiss()
                toast(getString(R.string.github_login_done, account.login))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(getString(R.string.github_login_failed, e.message ?: "未知错误"))
            } finally {
                githubBusy = false
                deviceDialog?.dismiss()
                deviceDialog = null
                renderGithubState(null)
            }
        }
    }

    /**
     * 内嵌授权页。
     *
     * WebView 里只跑 github.com 自己的设备授权页，**不做任何换令牌动作** ——
     * 令牌是应用自己拿 device_code 去换的，所以这里不涉及密钥。
     *
     * 对话框一关就 `stopLoading()` + `destroy()`：WebView 留着不放等于白占
     * 几十兆内存，而这个页面一辈子只看一次。
     */
    private fun showEmbeddedLogin(start: DeviceLogin) {
        val v = DialogGithubWebBinding.inflate(layoutInflater)
        v.tvWebHint.text = getString(R.string.github_login_code_hint)
        v.tvWebCode.text = start.userCode

        @Suppress("SetJavaScriptEnabled")
        v.wvLogin.settings.javaScriptEnabled = true
        v.wvLogin.settings.domStorageEnabled = true
        v.wvLogin.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                v.webProgress.isVisible = false
            }
        }
        v.wvLogin.loadUrl(devicePageUrl(start))

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.github_login_title)
            .setView(v.root)
            .setNegativeButton(R.string.action_cancel) { _, _ ->
                // 只是不轮询了，WebView 由 dismiss 统一回收
                loginJob?.cancel()
            }
            .create()
        dlg.setOnDismissListener {
            v.wvLogin.stopLoading()
            v.wvLogin.destroy()
            if (deviceDialog === dlg) deviceDialog = null
        }
        deviceDialog = dlg
        dlg.show()
    }

    /**
     * 授权页地址：把 `user_code` 拼进查询串，GitHub 会自动预填授权码。
     *
     * 不认这个参数也不报错 —— 码已经先放进剪贴板了，用户手动粘一下即可。
     */
    private fun devicePageUrl(start: DeviceLogin): String {
        val base = start.verifyUrl.ifBlank { "https://github.com/login/device" }
        val sep = if (base.contains('?')) "&" else "?"
        return "$base$sep" + "user_code=" + Uri.encode(start.userCode)
    }

    /** 外部浏览器登录：把授权页丢给系统，应用这边只等轮询结果。 */
    private fun openDevicePage(start: DeviceLogin) {
        val url = devicePageUrl(start)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(getString(R.string.no_browser, url))
        }
    }

    /** 复制到剪贴板；`quiet` 为真时不弹提示（授权码已经画在界面上了）。 */
    private fun copyToClipboard(text: String, quiet: Boolean = false) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("github", text))
        if (!quiet) toast(getString(R.string.net_copy_done))
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    /** 登录过程中的中间态：文案画在行上，而不是再弹一个框。 */
    private fun renderGithubBusy(text: String) {
        b.tvGithubLoginTitle.text = text
        b.tvGithubLoginSub.text = getString(R.string.github_login_busy_sub)
    }

    /**
     * 把账号状态画到那两行上。
     *
     * @param pendingCode 非空表示正在等用户确认这个授权码；默认 `null` 表示
     *                    按 [GitHubAuth] 里已保存的登录状态渲染。
     */
    private fun renderGithubState(pendingCode: String? = null) {
        val login = GitHubAuth.savedLogin(this)
        val name = GitHubAuth.savedName(this)

        if (pendingCode != null) {
            b.tvGithubAccount.text = getString(R.string.github_state_logged_out)
            b.tvGithubLoginTitle.text = getString(R.string.github_login_pending_title)
            b.tvGithubLoginSub.text = getString(R.string.github_login_pending_sub, pendingCode)
            return
        }
        if (login.isNullOrBlank()) {
            b.tvGithubAccount.text = getString(R.string.github_state_logged_out)
            b.tvGithubLoginTitle.text = getString(R.string.github_login_title)
            b.tvGithubLoginSub.text = getString(R.string.github_login_sub)
            return
        }
        b.tvGithubAccount.text = "@$login"
        b.tvGithubLoginTitle.text =
            name?.takeIf { it.isNotBlank() } ?: getString(R.string.github_logged_in_title)
        b.tvGithubLoginSub.text = getString(R.string.github_logged_in_sub, login)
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
    }
}
