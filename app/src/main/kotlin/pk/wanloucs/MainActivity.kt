package pk.wanloucs

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.wanloucs.databinding.ActivityMainBinding
import pk.wanloucs.net.Diagnostics
import pk.wanloucs.net.MockLocation
import pk.wanloucs.net.NetSnapshot
import pk.wanloucs.net.NetworkStatusReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主界面：网络状态总览 + 连通性检测。
 */
class MainActivity : BaseActivity() {

    private lateinit var b: ActivityMainBinding

    private var job: Job? = null
    private val logBuffer = StringBuilder()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastAutoRefresh = 0L

    private val diagnostics: Diagnostics by lazy { Diagnostics(::log) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.glassNav.setCurrent(NavTab.DETECT)

        setupDefaults()
        setupActions()
        setupToolbar()
        setupMockLocation()
        registerNetworkMonitor()
        refreshStatus(silent = true)
        maybeShowDarkSyncHint()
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

    /** 从开发者选项返回时，资格可能刚被勾上 / 撤销，重新问系统一次。 */
    override fun onResume() {
        super.onResume()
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
     * 系统已开启深色模式、且用户的外观仍是「跟随系统」时，进入应用提示一次。
     *
     * 三个前置条件缺一不可：
     * 1. 当前是「跟随系统」——用户已经手动固定成浅色/深色时不该再教育他；
     * 2. 系统确实是深色——这是提示本身要传达的事实；
     * 3. 之前没提示过——只提示一次，否则每次启动都弹窗会变成骚扰。
     *
     * 两个按钮都算「用户已经知道」，所以都落标记；点「前往设置」额外跳到设置页。
     */
    private fun maybeShowDarkSyncHint() {
        if (isFinishing || isDestroyed) return
        if (ThemeMode.get(this) != ThemeMode.FOLLOW_SYSTEM) return
        if (!ThemeMode.systemIsDark(this)) return
        if (ThemeMode.isDarkHintShown(this)) return

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dark_sync_title)
            .setMessage(R.string.dark_sync_message)
            .setPositiveButton(R.string.dark_sync_go_settings) { _, _ ->
                ThemeMode.markDarkHintShown(this)
                startActivity(Intent(this, SettingsActivity::class.java))
            }
            .setNegativeButton(R.string.dark_sync_ok) { _, _ ->
                ThemeMode.markDarkHintShown(this)
            }
            .show()
    }

    /**
     * 工具栏右侧的齿轮入口 → 设置页。
     * 这里没有走 setSupportActionBar，因此直接对 MaterialToolbar 挂菜单。
     */
    private fun setupToolbar() {
        b.toolbar.inflateMenu(R.menu.menu_main)
        b.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_settings) {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            } else {
                false
            }
        }
    }

    override fun onDestroy() {
        job?.cancel()
        unregisterNetworkMonitor()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 初始化

    private fun setupDefaults() {
        b.etHost.setText(DEFAULT_HOST)
        b.etPort.setText(DEFAULT_PORT.toString())
        b.etUrl.setText(DEFAULT_URL)
        b.btnStop.isVisible = false
        b.progress.isVisible = false
    }

    private fun setupActions() {
        b.btnRefresh.setOnClickListener { refreshStatus(silent = false) }

        b.btnWifiManager.setOnClickListener {
            startActivity(Intent(this, WifiActivity::class.java))
        }

        b.btnNetDetail.setOnClickListener {
            startActivity(Intent(this, NetDetailActivity::class.java))
        }

        b.btnEnhance.setOnClickListener {
            startActivity(Intent(this, EnhanceActivity::class.java))
        }

        b.btnFull.setOnClickListener { runFullCheck() }

        b.btnPing.setOnClickListener {
            launchStep("Ping 延迟检测") {
                val host = requireHost() ?: return@launchStep
                val r = ping(host, 4)
                if (r.reachable) {
                    log(
                        String.format(
                            Locale.US,
                            "  ✔ 平均 %.1f ms | 最小 %.1f / 最大 %.1f ms | 抖动 %.1f ms | 丢包 %d%%（%s）",
                            r.avgMs, r.minMs, r.maxMs, r.jitterMs, r.lossPercent, r.method
                        )
                    )
                } else {
                    log("  ✖ $host 不可达（${
                        r.note.ifBlank { "无响应" }
                    }）")
                }
            }
        }

        b.btnDns.setOnClickListener {
            launchStep("DNS 解析") {
                val host = requireHost() ?: return@launchStep
                val r = dns(host)
                if (r.ok) {
                    log("  ✔ 用时 ${r.elapsedMs} ms，解析到 ${r.addresses.size} 个地址：")
                    r.addresses.take(5).forEach { log("      · $it") }
                } else {
                    log("  ✖ 解析失败（${r.elapsedMs} ms）：${r.error}")
                }
            }
        }

        b.btnTcp.setOnClickListener {
            launchStep("TCP 端口连接") {
                val host = requireHost() ?: return@launchStep
                val port = requirePort() ?: return@launchStep
                val r = tcp(host, port)
                if (r.ok) {
                    log("  ✔ $host:$port 端口可达，建连耗时 ${r.elapsedMs} ms")
                } else {
                    log("  ✖ $host:$port 连接失败（${r.elapsedMs} ms）：${r.error}")
                }
            }
        }

        b.btnHttp.setOnClickListener {
            launchStep("HTTP 响应") {
                val url = b.etUrl.text?.toString()?.trim().orEmpty().ifBlank { DEFAULT_URL }
                val r = http(url)
                if (r.ok) {
                    log("  ✔ HTTP ${r.code} | 耗时 ${r.elapsedMs} ms | 收到 ${formatBytes(r.bytes)}")
                    r.server?.let { log("      Server: $it") }
                    r.redirectedTo?.let { log("      重定向到: $it") }
                } else {
                    if (r.code > 0) log("  ✖ HTTP ${r.code} | 耗时 ${r.elapsedMs} ms")
                    else log("  ✖ 请求失败：${r.error}")
                }
            }
        }

        b.btnSpeed.setOnClickListener {
            launchStep("下载测速") {
                val r = downloadSpeed()
                if (r.ok) {
                    log(
                        String.format(
                            Locale.US,
                            "  ✔ 平均 %.2f Mbps | 下载 %s | 用时 %.2f s",
                            r.mbps, formatBytes(r.bytes), r.elapsedMs / 1000.0
                        )
                    )
                } else {
                    log("  ✖ 测速失败：${r.error}")
                }
            }
        }

        b.btnGateway.setOnClickListener {
            launchStep("网关探测") {
                val gateway = withContext(Dispatchers.IO) {
                    NetworkStatusReader.read(applicationContext).gateway
                }
                log("  本地网关：${gateway ?: "未获取到"}")
                val results = gatewayProbe(gateway)
                results.forEach { (ip, ok) ->
                    val tag = if (ip == gateway) "网关" else "公共节点"
                    log("      ${if (ok == true) "✔" else "✖"} $ip（$tag）")
                }
                val reachable = results.count { it.second == true }
                log("  → 共 ${results.size} 个目标，可达 $reachable 个")
            }
        }

        b.btnStop.setOnClickListener {
            if (job?.isActive == true) {
                job?.cancel()
                log("⏹ 已请求停止当前检测")
            }
        }

        b.btnCopy.setOnClickListener {
            val text = if (logBuffer.isEmpty()) "（暂无日志）" else logBuffer.toString()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("网络诊断日志", text))
            toast("日志已复制到剪贴板")
        }

        b.btnClear.setOnClickListener {
            logBuffer.setLength(0)
            b.tvLog.text = ""
            toast("日志已清空")
        }
    }

    // ------------------------------------------------------------------ 一键全面检测

    private fun runFullCheck() {
        if (job?.isActive == true) {
            toast("正在检测中，请先停止")
            return
        }
        job = lifecycleScope.launch {
            setBusy(true)
            try {
                log("================ 开始全面检测 ================")
                val snap = withContext(Dispatchers.IO) { NetworkStatusReader.read(applicationContext) }
                applySnapshot(snap)

                if (!snap.connected) {
                    log("✖ 当前没有可用网络，请先连接 Wi-Fi 或移动数据")
                    return@launch
                }

                val host = currentHost()

                // 1. Ping
                log("— 1/5 Ping 延迟 —")
                val ping = diagnostics.ping(host, 4)
                if (ping.reachable) {
                    log(
                        String.format(
                            Locale.US,
                            "  ✔ 平均 %.1f ms | 抖动 %.1f ms | 丢包 %d%%（%s）",
                            ping.avgMs, ping.jitterMs, ping.lossPercent, ping.method
                        )
                    )
                } else {
                    log("  ✖ $host 不可达")
                }

                // 2. DNS
                log("— 2/5 DNS 解析 —")
                val dns = diagnostics.dns(host)
                if (dns.ok) {
                    log("  ✔ ${dns.elapsedMs} ms，共 ${dns.addresses.size} 条记录")
                    dns.addresses.take(3).forEach { log("      · $it") }
                } else {
                    log("  ✖ 解析失败：${dns.error}")
                }

                // 3. TCP
                log("— 3/5 TCP 端口 —")
                val tcp = diagnostics.tcp(host, currentPort())
                if (tcp.ok) log("  ✔ ${host}:${tcp.port} 可达，${tcp.elapsedMs} ms")
                else log("  ✖ ${host}:${tcp.port} 不可达：${tcp.error}")

                // 4. HTTP
                log("— 4/5 HTTP 响应 —")
                val url = b.etUrl.text?.toString()?.trim().orEmpty().ifBlank { DEFAULT_URL }
                val http = diagnostics.http(url)
                if (http.ok) log("  ✔ HTTP ${http.code}，${http.elapsedMs} ms")
                else log("  ✖ ${http.error ?: "HTTP ${http.code}"}")

                // 5. 下载测速
                log("— 5/5 下载测速 —")
                val speed = diagnostics.downloadSpeed()
                if (speed.ok) {
                    log(
                        String.format(
                            Locale.US,
                            "  ✔ %.2f Mbps（%s / %.2f s）",
                            speed.mbps, formatBytes(speed.bytes), speed.elapsedMs / 1000.0
                        )
                    )
                } else {
                    log("  ✖ 测速失败：${speed.error}")
                }

                // 结论
                log("---------------- 检测结论 ----------------")
                val score = listOf(ping.reachable, dns.ok, tcp.ok, http.ok, speed.ok).count { it }
                val verdict = when (score) {
                    5 -> "网络链路完全正常"
                    4 -> "网络基本可用，个别项目异常"
                    3 -> "网络受限，存在明显问题"
                    else -> "网络严重异常，建议检查连接"
                }
                log("✔ $score/5 项通过 → $verdict")
                log("==========================================")
                refreshStatus(silent = true)
            } catch (e: CancellationException) {
                log("⏹ 全面检测已取消")
                throw e
            } catch (e: Exception) {
                log("✖ 检测过程出错：${e.message ?: e.javaClass.simpleName}")
            } finally {
                setBusy(false)
            }
        }
    }

    // ------------------------------------------------------------------ 单项检测

    private fun launchStep(title: String, block: suspend Diagnostics.() -> Unit) {
        if (job?.isActive == true) {
            toast("正在检测中，请先停止")
            return
        }
        job = lifecycleScope.launch {
            setBusy(true)
            log("— $title —")
            try {
                diagnostics.block()
            } catch (e: CancellationException) {
                log("⏹ 已取消")
                throw e
            } catch (e: Exception) {
                log("✖ 出错：${e.message ?: e.javaClass.simpleName}")
            } finally {
                setBusy(false)
                refreshStatus(silent = true)
            }
        }
    }

    private fun requireHost(): String? {
        val host = currentHost()
        if (host.isBlank()) {
            toast("请输入目标主机")
            return null
        }
        return host
    }

    private fun requirePort(): Int? {
        val port = currentPortOrNull()
        if (port == null || port !in 1..65535) {
            toast("请输入有效端口（1-65535）")
            return null
        }
        return port
    }

    private fun currentHost(): String =
        b.etHost.text?.toString()?.trim().orEmpty().ifBlank { DEFAULT_HOST }

    private fun currentPort(): Int = currentPortOrNull() ?: DEFAULT_PORT

    private fun currentPortOrNull(): Int? =
        b.etPort.text?.toString()?.trim()?.toIntOrNull()

    // ------------------------------------------------------------------ 状态刷新

    private fun refreshStatus(silent: Boolean) {
        lifecycleScope.launch {
            val snap = try {
                withContext(Dispatchers.IO) { NetworkStatusReader.read(applicationContext) }
            } catch (e: Exception) {
                log("读取网络状态失败：${e.message}")
                return@launch
            }
            applySnapshot(snap)
            if (!silent) log("· 网络状态已刷新")
        }
    }

    private fun applySnapshot(snap: NetSnapshot) {
        b.tvType.text = if (snap.connected) snap.typeLabel else "未连接"

        val badgeColor = when {
            !snap.connected -> R.color.state_bad
            !snap.validated -> R.color.state_warn
            snap.isMetered -> R.color.state_idle
            else -> R.color.state_ok
        }
        b.tvBadge.text = snap.quality
        b.tvBadge.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, badgeColor))

        b.tvSubtitle.text = buildSubtitle(snap)
        b.tvDetails.text = snap.detailLines().joinToString("\n")
    }

    private fun buildSubtitle(snap: NetSnapshot): String {
        if (!snap.connected) return "没有检测到活动网络，请检查 Wi-Fi 或移动数据开关"
        val parts = mutableListOf<String>()
        snap.wifiSsid?.let { parts += it }
        // 优先展示原始 dBm：百分比会被压成整数，看不出 -58 与 -64 的差别
        if (snap.wifiRssi != null) {
            val q = snap.wifiQuality
            parts += if (q != null) "信号 ${snap.wifiRssi} dBm（$q）" else "信号 ${snap.wifiRssi} dBm"
            if (snap.wifiLinkMbps > 0) parts += "链路 ${snap.wifiLinkMbps} Mbps"
        } else if (snap.wifiSignal != null) {
            parts += "信号 ${snap.wifiSignal}%"
        }
        snap.operatorName?.takeIf { it.isNotBlank() }?.let { parts += it }
        parts += if (snap.validated) "已通过联网验证" else "尚未通过联网验证"
        if (snap.vpnActive) parts += "VPN 已启用"
        return parts.joinToString(" · ")
    }

    // ------------------------------------------------------------------ 网络变化监听

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleAutoRefresh()

            override fun onLost(network: Network) = scheduleAutoRefresh()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: android.net.NetworkCapabilities
            ) = scheduleAutoRefresh()
        }
        networkCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
            networkCallback = null
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun scheduleAutoRefresh() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoRefresh < 1200) return
        lastAutoRefresh = now
        runOnUiThread { refreshStatus(silent = true) }
    }

    // ------------------------------------------------------------------ UI 工具

    private fun setBusy(busy: Boolean) {
        b.progress.isVisible = busy
        b.btnStop.isVisible = busy
        b.btnFull.isEnabled = !busy
        listOf(
            b.btnRefresh, b.btnPing, b.btnDns, b.btnHttp,
            b.btnTcp, b.btnSpeed, b.btnGateway, b.btnWifiManager, b.btnNetDetail
        ).forEach { it.isEnabled = !busy }
    }

    private fun log(text: String) {
        runOnUiThread { appendLog(text) }
    }

    private fun appendLog(text: String) {
        val stamp = timeFormat.format(Date())
        logBuffer.append("[$stamp] ").append(text).append('\n')
        if (logBuffer.length > MAX_LOG_CHARS) {
            logBuffer.delete(0, logBuffer.length - MAX_LOG_CHARS)
        }
        b.tvLog.text = logBuffer
        b.logScroll.post { b.logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    companion object {
        private const val DEFAULT_HOST = "www.baidu.com"
        private const val DEFAULT_PORT = 443
        private const val DEFAULT_URL = "https://www.baidu.com"
        private const val MAX_LOG_CHARS = 120_000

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
