package pk.wanloucs

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.wanloucs.databinding.ActivityNetDetailBinding
import pk.wanloucs.net.NetDetail
import pk.wanloucs.net.NetDetailReader
import pk.wanloucs.net.RateSample
import java.util.Locale

/**
 * 网络详情页。
 *
 * 这页只做「把系统里已经有的东西摊开」：地址、网关、DNS、MTU、WiFi 频点/信道/协议，
 * 以及开机以来的流量与实时上下行速率。不主动发任何探测包，所以进页面不会有额外流量。
 */
class NetDetailActivity : BaseActivity() {

    private lateinit var b: ActivityNetDetailBinding

    private val handler = Handler(Looper.getMainLooper())

    /** 上一次采样的累计字节与时间点，用于算实时速率。 */
    private var lastRx = -1L
    private var lastTx = -1L
    private var lastAt = 0L

    private var tickCount = 0
    private var running = false
    private var lastDetail: NetDetail? = null

    /** 正在读链路信息，防止自动刷新叠加。 */
    private var refreshing = false

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tickRate()
            tickCount++
            // 链路信息变化没那么快，4 秒重读一次就够，避免频繁打系统接口
            if (tickCount % 4 == 0) refreshDetail()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityNetDetailBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 二级页不做入场动画（全应用取消切页动画）
        b.toolbar.setNavigationOnClickListener { finish() }

        b.btnRefresh.setOnClickListener { refreshDetail(force = true) }
        b.btnCopy.setOnClickListener { copyReport() }
    }

    override fun onStart() {
        super.onStart()
        running = true
        tickCount = 0
        // 重新进页面时清掉旧基准，否则速率会拿很久以前的值来算
        lastRx = -1L
        lastTx = -1L
        lastAt = 0L
        refreshDetail(force = true)
        handler.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        running = false
        handler.removeCallbacks(ticker)
    }

    /** 每秒采样一次累计字节，差值即实时速率。 */
    private fun tickRate() {
        val rx = NetDetailReader.totalRx()
        val tx = NetDetailReader.totalTx()
        val now = SystemClock.elapsedRealtime()

        if (lastRx >= 0 && rx >= 0 && lastAt > 0) {
            val s = RateSample.between(lastRx, lastTx, rx, tx, now - lastAt)
            b.tvRate.text = getString(
                R.string.net_rate_format,
                NetDetailReader.rateToHuman(s.rxBps),
                NetDetailReader.rateToHuman(s.txBps)
            )
        }

        lastRx = rx
        lastTx = tx
        lastAt = now
    }

    private fun refreshDetail(force: Boolean = false) {
        // 自动刷新（每 4 秒）不与上一轮重叠，慢机型上不会堆任务
        if (!force && refreshing) return
        refreshing = true
        lifecycleScope.launch {
            val d = try {
                withContext(Dispatchers.IO) { NetDetailReader.read(applicationContext) }
            } catch (e: Exception) {
                null
            }
            refreshing = false
            if (isFinishing || isDestroyed) return@launch
            if (d == null) {
                b.tvLink.text = "读取网络信息失败，请点「刷新」重试。"
                return@launch
            }
            lastDetail = d
            b.tvLink.text = buildReport(d)
            b.tvTraffic.text = getString(
                R.string.net_traffic_format,
                NetDetailReader.bytesToHuman(d.rxSinceBoot),
                NetDetailReader.bytesToHuman(d.txSinceBoot)
            )
        }
    }

    private fun buildReport(d: NetDetail): String {
        val s = d.snapshot
        val lines = mutableListOf<String>()

        lines += "网络类型  : ${s.typeLabel}（${s.quality}）"
        s.interfaceName?.let { lines += "网卡      : $it" }
        lines += "IPv4      : ${s.ipv4.joinToString(", ").ifBlank { "—" }}"
        if (s.ipv6.isNotEmpty()) {
            lines += "IPv6      : ${s.ipv6.take(2).joinToString(", ")}"
        }
        lines += "网关      : ${s.gateway ?: "—"}"
        lines += "DNS       : ${s.dnsServers.joinToString(", ").ifBlank { "—" }}"
        if (s.mtu > 0) lines += "MTU       : ${s.mtu}"
        if (s.downKbps > 0) {
            lines += "带宽估算  : ↓ ${mbps(s.downKbps)}  ↑ ${mbps(s.upKbps)}"
        }
        s.proxy?.let { lines += "代理      : $it" }

        // WiFi 链路细节：只有真的连了 WiFi 才显示
        if (s.transports.contains("Wi-Fi")) {
            s.wifiSsid?.let { lines += "Wi-Fi 名称: $it" }
            val w = d.wifi
            val ch = if (w.channel > 0) " / 信道 ${w.channel}" else ""
            if (w.frequencyMhz > 0) {
                lines += "频段      : ${w.bandLabel}$ch（${w.frequencyMhz} MHz）"
            }
            if (w.standardLabel != "—" && w.standardLabel != "未知") {
                lines += "协议      : ${w.standardLabel}"
            }
            if (w.maxTxMbps > 0 || w.maxRxMbps > 0) {
                lines += "协商上限  : ↓ ${w.maxRxMbps} Mbps  ↑ ${w.maxTxMbps} Mbps"
            }
            s.wifiRssi?.let { r ->
                val speed = if (s.wifiLinkMbps > 0) "  链路 ${s.wifiLinkMbps} Mbps" else ""
                lines += "信号强度  : $r dBm（${s.wifiQuality ?: "—"}）$speed"
            }
        }

        if (s.transports.contains("移动数据")) {
            NetDetailReader.cellularLabel(this)?.let { lines += "蜂窝数据  : $it" }
            s.operatorName?.takeIf { it.isNotBlank() }?.let { lines += "运营商    : $it" }
        }

        if (s.vpnActive) lines += "VPN       : 已启用"
        return lines.joinToString("\n")
    }

    /** 系统给的带宽估算单位是 kbps，换成 Mbps 更直观。 */
    private fun mbps(kbps: Int): String = when {
        kbps <= 0 -> "—"
        else -> String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
    }

    private fun copyReport() {
        val d = lastDetail
        if (d == null) {
            Toast.makeText(this, R.string.net_copy_not_ready, Toast.LENGTH_SHORT).show()
            refreshDetail(force = true)
            return
        }
        val text = buildString {
            append("— 网络详情 —\n")
            append(buildReport(d))
            append("\n实时速率  : ")
            append(b.tvRate.text)
            append("\n")
        }
        val cm = getSystemService(ClipboardManager::class.java)
        if (cm == null) {
            Toast.makeText(this, R.string.net_copy_failed, Toast.LENGTH_SHORT).show()
            return
        }
        cm.setPrimaryClip(ClipData.newPlainText("网络详情", text))
        Toast.makeText(this, R.string.net_copy_done, Toast.LENGTH_SHORT).show()
    }
}