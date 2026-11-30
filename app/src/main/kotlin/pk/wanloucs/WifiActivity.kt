package pk.wanloucs

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.snackbar.Snackbar
import pk.wanloucs.databinding.ActivityWifiBinding
import pk.wanloucs.net.WifiAp
import pk.wanloucs.net.WifiConnector
import pk.wanloucs.net.WifiHelper

/**
 * WiFi 管理页：扫描附近热点 / 手动连接 / 提交网络建议 / 断开应用级连接。
 *
 * 连接采用 Android 10+ 的 WifiNetworkSpecifier（建应用级连接，系统弹授权框）；
 * 若目标热点需要长期自动连接，可用「网络建议」通道交给系统托管。
 */
class WifiActivity : BaseActivity() {

    private lateinit var b: ActivityWifiBinding
    private lateinit var adapter: WifiApAdapter

    private val connector by lazy { WifiConnector(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var scanReceiver: BroadcastReceiver? = null

    /** 最近一次主动发起扫描的时刻，用于规避系统的扫描频率限制（前台 4 次 / 2 分钟）。 */
    private var lastScanAt = 0L

    /** 这一轮扫描已经重试过几次。 */
    private var scanAttempt = 0

    /** 是否真的有一次扫描在飞。读缓存结果时不能把它的超时兜底取消掉。 */
    private var scanning = false

    /**
     * 被系统限流时的退避节奏。
     *
     * 安卓对过密的扫描请求不是报错，而是直接丢弃 —— 于是「什么都没发生」。
     * 旧实现在超时后直接收摊，用户看到的就是「扫不出来」。改成隔一会自己再试。
     */
    private val retryDelays = longArrayOf(1_500L, 3_000L, 6_000L)

    /** 扫描等待超时：到点还没广播回来就按「被打断」处理，重试而不是收摊。 */
    private val scanTimeout = Runnable { onScanTimeout() }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted = result.values.any { it }
            if (granted) {
                startScanNow()
            } else {
                setBusy(false)
                toast("未获得扫描权限，无法列出附近热点")
                updateState()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWifiBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.glassNav.setCurrent(NavTab.WIFI)

        setSupportActionBar(b.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        b.toolbar.setNavigationOnClickListener { finish() }

        adapter = WifiApAdapter { ap -> onApClicked(ap) }
        b.rvAp.layoutManager = LinearLayoutManager(this)
        b.rvAp.adapter = adapter

        b.btnScan.setOnClickListener { requestScan() }
        b.btnOpenPanel.setOnClickListener { WifiHelper.openInternetPanel(this) }
        b.btnConnect.setOnClickListener { doConnect() }
        b.btnSuggest.setOnClickListener { doSuggest() }
        b.btnDisconnect.setOnClickListener { doDisconnect() }

        b.tvEmpty.visibility = View.VISIBLE
        updateState()
        maybeAutoScan()
    }

    override fun onStart() {
        super.onStart()
        // 广播在 onCreate 注册、onDestroy 注销，这里只做幂等兼顾（防御式）
        registerScanReceiver()
    }

    override fun onResume() {
        super.onResume()
        updateState()
        if (WifiHelper.hasScanPermission(this)) {
            // 读取系统缓存的扫描结果，不主动触发扫描（避免被限流）
            loadResults(requested = false)
        }
    }

    // 旧实现在 onStop 里注销广播并取消超时任务，于是「扫描中切到后台/切页」
    // 就永远等不到结果，表现成「网络检测被系统打断」。现在监听跟着 Activity 走到 onDestroy。

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scanReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                // ignore
            }
        }
        scanReceiver = null
        connector.disconnect()
    }

    // ---------------- 扫描 ----------------

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        return list.toTypedArray()
    }

    private fun requestScan() {
        if (!WifiHelper.wifiEnabled(this)) {
            toast("WiFi 未开启，请先在系统设置中开启 WiFi")
            updateState()
            return
        }
        if (!WifiHelper.hasScanPermission(this)) {
            permissionLauncher.launch(requiredPermissions())
            return
        }
        startScanNow()
    }

    private fun maybeAutoScan() {
        // 只有列表为空时才自动扫一次。每次进页面都主动扫，很容易撞上
        // 系统的扫描频率限制（前台 4 次 / 2 分钟），结果反而是什么都扫不到。
        if (adapter.itemCount > 0) return
        if (!WifiHelper.wifiEnabled(this) || !WifiHelper.hasScanPermission(this)) return
        startScanNow()
    }

    private fun startScanNow(fromRetry: Boolean = false) {
        if (!WifiHelper.wifiEnabled(this)) {
            updateState()
            return
        }

        val now = SystemClock.uptimeMillis()
        if (!fromRetry && now - lastScanAt < 3_000L) {
            // 冷却期内再发起会被系统直接丢弃，这里改为读缓存：
            // 至少用户能看到上一轮的结果，而不是转两圈什么都没有。
            loadResults(requested = false)
            return
        }
        if (!fromRetry) {
            scanAttempt = 0
            lastScanAt = now
        }

        setBusy(true)
        b.tvEmpty.visibility = View.GONE

        val started = try {
            WifiHelper.startScan(this)
        } catch (e: Exception) {
            false
        }
        handler.removeCallbacks(scanTimeout)

        if (!started) {
            // 系统直接拒绝：最常见是扫描太密被限流
            scanning = false
            scheduleRetry("系统拒绝了这次扫描")
            return
        }
        scanning = true
        // 双频机型 2.4G + 5G 各扫一轮，2.6 秒偏紧；给 6 秒，超时也还有退避重试
        handler.postDelayed(scanTimeout, 6_000L)
    }

    /**
     * 安排一次退避重试。
     *
     * 提示行会写清楚是「系统限流」而不是 App 卡死，用户不会以为是坏了。
     */
    private fun scheduleRetry(reason: String) {
        if (scanAttempt >= retryDelays.size) {
            scanning = false
            setBusy(false)
            loadResults(requested = true)
            if (adapter.itemCount == 0) b.tvEmpty.visibility = View.VISIBLE
            b.tvEmpty.text =
                "$reason，重试 ${retryDelays.size} 次仍没拿到新结果。系统可能正在限流，等半分钟再点「扫描热点」。"
            return
        }
        val delay = retryDelays[scanAttempt]
        scanAttempt++
        setBusy(true)
        b.tvHint.text = "$reason，${delay / 1000.0} 秒后自动重试（第 $scanAttempt 次）"
        handler.removeCallbacks(scanTimeout)
        handler.postDelayed({ startScanNow(fromRetry = true) }, delay)
    }

    private fun onScanTimeout() {
        if (!scanning) return
        scanning = false
        // 到点没收到「扫描完成」广播：结果大概率根本没刷新。
        // 旧实现这里直接 loadResults 收摊，于是用户看到的是旧列表 + 「没有扫到热点」。
        scheduleRetry("系统迟迟没返回扫描结果")
    }

    private fun registerScanReceiver() {
        if (scanReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                handler.removeCallbacks(scanTimeout)
                val updated =
                    intent?.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, true) ?: true
                if (!updated) {
                    // 系统也会把「这次没扫到」播出来，旧实现不看这个标志，
                    // 一律当成成功去读结果，读到的其实是旧列表。
                    handler.postDelayed({ scheduleRetry("系统没有完成这次扫描") }, 600L)
                    return
                }
                scanAttempt = 0
                scanning = false
                handler.postDelayed({ loadResults(requested = true) }, 200)
            }
        }
        scanReceiver = receiver
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        try {
            ContextCompat.registerReceiver(
                this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            try {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            } catch (e2: Exception) {
                scanReceiver = null
            }
        }
    }

    private fun loadResults(requested: Boolean) {
        // 只有「没在扫」的时候才清超时任务：否则会把正在进行的扫描的兜底一起干掉
        if (!scanning) handler.removeCallbacks(scanTimeout)
        val list = WifiHelper.scanResults(this)
        adapter.submitList(list)
        b.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        if (list.isEmpty() && requested) {
            b.tvEmpty.text = "没有扫描到热点，请确认 WiFi 已开启后重试"
        } else if (list.isEmpty()) {
            b.tvEmpty.text = "暂无热点，点击「扫描热点」开始"
        }
        setBusy(false)
        updateState()
    }

    // ---------------- 连接 ----------------

    private fun onApClicked(ap: WifiAp) {
        b.etSsid.setText(ap.ssid)
        b.tilSsid.error = null
        if (!ap.secured) {
            b.etPwd.setText("")
        }
        b.tvHint.text = buildString {
            append("已选择「").append(ap.ssid).append("」")
            append("（").append(ap.securityLabel).append("，").append(ap.band).append("，信号 ")
            append(ap.signalPercent).append("% · ").append(ap.qualityLabel)
            append(" · ").append(ap.rssi).append("dBm）")
            if (ap.secured) append("，请填写密码后点击「连接」。")
            else append("，开放网络可直接点击「连接」。")
        }
    }

    private fun currentInput(): Pair<String, String?>? {
        val ssid = b.etSsid.text?.toString()?.trim().orEmpty()
        if (ssid.isEmpty()) {
            b.tilSsid.error = "请填写热点名称（SSID）"
            b.etSsid.requestFocus()
            return null
        }
        b.tilSsid.error = null
        val pwd = b.etPwd.text?.toString().orEmpty().ifBlank { null }
        return ssid to pwd
    }

    private fun doConnect() {
        val input = currentInput() ?: return
        val (ssid, pwd) = input
        setConnecting(true)
        b.tvHint.text = "正在请求连接「$ssid」…请在系统弹框中点击「允许」"
        connector.connect(ssid, pwd) { ok, message ->
            setConnecting(false)
            b.tvHint.text = message
            Snackbar.make(b.rootLayout, message, Snackbar.LENGTH_LONG).show()
            updateState()
            if (ok) {
                // 连上后顺手取一次最新列表，便于确认状态
                loadResults(requested = false)
            }
        }
    }

    private fun doSuggest() {
        val input = currentInput() ?: return
        val (ssid, pwd) = input
        val ok = WifiHelper.suggestNetwork(this, ssid, pwd)
        val message = if (ok) {
            "已提交网络建议，请在系统通知中允许连接「$ssid」"
        } else {
            "提交网络建议失败：可能系统不支持、已存在相同建议或密码格式不正确（WPA2 需 ≥8 位）"
        }
        b.tvHint.text = message
        Snackbar.make(b.rootLayout, message, Snackbar.LENGTH_LONG).show()
    }

    private fun doDisconnect() {
        connector.disconnect()
        setConnecting(false)
        b.tvHint.text = "已断开应用级 WiFi 连接（系统网络设置不受影响）"
        updateState()
    }

    // ---------------- UI 状态 ----------------

    private fun setBusy(busy: Boolean) {
        b.btnScan.isEnabled = !busy
        b.scanProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun setConnecting(connecting: Boolean) {
        b.btnConnect.isEnabled = !connecting
        b.btnConnect.text = if (connecting) "连接中…" else "连接"
        b.btnSuggest.isEnabled = !connecting
        b.btnDisconnect.isEnabled = true
    }

    private fun updateState() {
        val enabled = WifiHelper.wifiEnabled(this)
        val hasPerm = WifiHelper.hasScanPermission(this)
        val ssid = currentSsid()
        val count = adapter.itemCount

        val sb = StringBuilder()
        sb.append(if (enabled) "WiFi：已开启" else "WiFi：已关闭（请到系统设置开启）")
        sb.append("\n扫描权限：").append(if (hasPerm) "已授予" else "未授予（点击「扫描热点」授权）")
        // 能扫描 ≠ 能读到名称：没有位置权限时系统会把 SSID 抹成占位符，
        // 这里提前说明，避免用户以为「扫描坏了」
        if (hasPerm && !WifiHelper.canReadSsid(this)) {
            sb.append("\n热点名称：需授予「位置信息」权限才能显示")
        }
        if (ssid.isNotBlank()) {
            sb.append("\n当前连接：").append(ssid)
        } else if (enabled) {
            sb.append("\n当前连接：未连接")
        }
        if (count > 0) {
            sb.append("\n附近热点：").append(count).append(" 个")
        }
        b.tvWifiState.text = sb.toString()
    }

    private fun currentSsid(): String {
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return ""
        return try {
            @Suppress("DEPRECATION")
            val raw = wm.connectionInfo?.ssid ?: return ""
            val clean = raw.replace("\"", "").trim()
            if (clean == "<unknown ssid>" || clean == "0x") "" else clean
        } catch (e: Exception) {
            ""
        }
    }

    private fun toast(text: String) {
        Snackbar.make(b.rootLayout, text, Snackbar.LENGTH_SHORT).show()
    }
}
