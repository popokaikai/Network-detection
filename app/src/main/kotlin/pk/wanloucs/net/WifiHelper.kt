package pk.wanloucs.net

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiNetworkSuggestion
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * 扫描到的热点信息。
 *
 * 注意这里保存的是**原始 RSSI（dBm）**，而不是系统量化后的等级。
 * 旧实现用 [WifiManager.calculateSignalLevel] 把 dBm 压成 0~100 的整数，
 * 这个换算会把「-61 与 -67 都算成 78%」这类细节抹平，看起来所有热点都差不多强。
 */
data class WifiAp(
    val ssid: String,
    val bssid: String,
    /** 原始信号强度，单位 dBm（负值，越接近 0 越强）。 */
    val rssi: Int,
    val secured: Boolean,
    val frequency: Int,
    val capabilities: String
) {
    /**
     * 信号百分比。
     *
     * 按 Android 自己的信号等级划分反推：-50 dBm 及以上视为满格，-100 dBm 及以下视为 0。
     * 中间线性映射，和系统状态栏的「格数」观感一致。
     */
    val signalPercent: Int
        get() = when {
            rssi >= -50 -> 100
            rssi <= -100 -> 0
            else -> ((rssi + 100) * 100 / 50).coerceIn(0, 100)
        }

    val band: String
        get() = when {
            frequency >= 5925 -> "6 GHz"
            frequency >= 4900 -> "5 GHz"
            frequency in 2400..2500 -> "2.4 GHz"
            frequency > 0 -> "${frequency}MHz"
            else -> "—"
        }

    /**
     * 加密方式。
     *
     * 这里必须包含 SAE / RSN / OWE：
     * WPA3 的热点 capabilities 通常是 `[RSN-SAE-CCMP][ESS]`，字符串里**不含** `WPA3`，
     * 只按 `WPA3` 匹配会把 WPA3 网络判成开放网络，进而让用户以为不用密码。
     */
    val securityLabel: String
        get() = when {
            capabilities.contains("WPA3") || capabilities.contains("SAE") -> "WPA3"
            capabilities.contains("OWE") -> "增强开放（OWE）"
            capabilities.contains("WPA2") || capabilities.contains("RSN") -> "WPA2"
            capabilities.contains("WPA") -> "WPA"
            capabilities.contains("WEP") -> "WEP"
            capabilities.contains("EAP") -> "802.1X"
            else -> if (secured) "加密" else "开放网络"
        }

    /** 信号的人话描述，比百分比更容易一眼判断。 */
    val qualityLabel: String
        get() = when {
            signalPercent >= 80 -> "极佳"
            signalPercent >= 60 -> "良好"
            signalPercent >= 40 -> "一般"
            signalPercent >= 20 -> "较弱"
            else -> "很弱"
        }

    val bars: String
        get() = when {
            signalPercent >= 80 -> "▂▄▆█"
            signalPercent >= 60 -> "▂▄▆▁"
            signalPercent >= 40 -> "▂▄▁▁"
            signalPercent >= 20 -> "▂▁▁▁"
            else -> "▁▁▁▁"
        }

    companion object {
        /**
         * 判断一组 capabilities 是否表示「需要凭据」。
         *
         * 旧实现写的是「不含 ESS 就算加密」，但基础设施网络几乎都带 [ESS]，
         * 这个条件实际从未生效；同时它漏掉了 SAE / RSN / OWE，导致 WPA3 被判成开放。
         */
        fun isSecured(caps: String): Boolean =
            caps.contains("WPA") || caps.contains("WEP") || caps.contains("EAP") ||
                caps.contains("SAE") || caps.contains("RSN") || caps.contains("OWE") ||
                caps.contains("PSK")
    }
}

object WifiHelper {

    const val REQ_SCAN_PERMISSIONS_CODE = 1001

    val scanPermissions = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.NEARBY_WIFI_DEVICES
    )

    fun hasLocationPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    fun hasNearbyWifiPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.NEARBY_WIFI_DEVICES
    ) == PackageManager.PERMISSION_GRANTED

    /** 能否发起扫描：两个权限任一即可（Android 13 起 NEARBY_WIFI_DEVICES 单独够用）。 */
    fun hasScanPermission(context: Context): Boolean =
        hasNearbyWifiPermission(context) || hasLocationPermission(context)

    /**
     * 扫描结果里的 SSID / BSSID 是否可读。
     *
     * 这一条和「能否扫描」是两件事：只有 NEARBY_WIFI_DEVICES 时可以扫到热点，
     * 但如果应用在清单里声明了「不用于定位」，系统会把 SSID / BSSID 抹成占位符，
     * 列表就会变成一堆「未知网络」——看起来像扫描坏了，其实是权限语义问题。
     */
    fun canReadSsid(context: Context): Boolean = hasLocationPermission(context)

    fun wifiEnabled(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        return wm.isWifiEnabled
    }

    /** 触发一次扫描；返回是否成功发起。 */
    fun startScan(context: Context): Boolean {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        return try {
            wm.startScan()
        } catch (e: SecurityException) {
            false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 读取扫描结果。
     *
     * 处理顺序：清洗 SSID → 过滤隐藏网络 → 同 SSID 只留最强 → 按信号强度降序。
     * 同 SSID 去重是必要的：办公或住宅环境里一个名字往往对应多个 AP（不同楼层 / 频段），
     * 不去重会刷出一长串同名条目，反而看不到真正有几个网络。
     */
    fun scanResults(context: Context): List<WifiAp> {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return emptyList()
        val results = try {
            wm.scanResults ?: emptyList()
        } catch (e: SecurityException) {
            return emptyList()
        } catch (e: Exception) {
            return emptyList()
        }
        return results
            .mapNotNull { r ->
                val caps = r.capabilities ?: ""
                val ssid = (r.SSID ?: "").replace("\"", "").trim()
                // 空 SSID 是隐藏网络，没有名字就没法选中连接，直接略过
                if (ssid.isBlank()) return@mapNotNull null
                WifiAp(
                    ssid = ssid,
                    bssid = r.BSSID ?: "",
                    rssi = r.level,
                    secured = WifiAp.isSecured(caps),
                    frequency = r.frequency,
                    capabilities = caps
                )
            }
            .groupBy { it.ssid }
            .map { (_, group) -> group.maxBy { it.rssi } }
            .sortedWith(
                compareByDescending<WifiAp> { it.signalPercent }
                    .thenByDescending { it.frequency }
            )
    }

    /** 打开系统的「互联网连接」面板。 */
    fun openInternetPanel(context: Context) {
        try {
            context.startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }

    /**
     * 提交网络建议：系统会在通知栏提示用户允许连接该热点（对开放网络尤其有效）。
     * @return 是否提交成功。
     */
    fun suggestNetwork(context: Context, ssid: String, password: String?): Boolean {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return false
        return try {
            val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
            if (!password.isNullOrEmpty()) {
                builder.setWpa2Passphrase(password)
            }
            builder.setIsAppInteractionRequired(true)
            val status = wm.addNetworkSuggestions(listOf(builder.build()))
            status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS
        } catch (e: Exception) {
            false
        }
    }

    fun removeSuggestions(context: Context) {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return
        try {
            wm.removeNetworkSuggestions(wm.networkSuggestions ?: emptyList())
        } catch (e: Exception) {
            // ignore
        }
    }
}

/**
 * 使用 WifiNetworkSpecifier 主动连接指定热点。
 * 系统会弹出授权对话框，用户确认后建立应用级连接。
 */
class WifiConnector(private val context: Context) {

    private val cm: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private var callback: ConnectivityManager.NetworkCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    val isActive: Boolean get() = callback != null

    fun connect(ssid: String, password: String?, onResult: (Boolean, String) -> Unit) {
        disconnect()
        val manager = cm ?: run {
            onResult(false, "ConnectivityManager 不可用")
            return
        }
        val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (!password.isNullOrEmpty()) {
            specBuilder.setWpa2Passphrase(password)
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // 允许连接没有互联网的热点（如局域网设备），连接后再单独验证上网能力
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specBuilder.build())
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                val caps = manager.getNetworkCapabilities(network)
                val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                mainHandler.post {
                    onResult(
                        true,
                        if (validated) "已连接 $ssid（可访问互联网）"
                        else "已连接 $ssid（暂无互联网访问，可能是需要认证的热点）"
                    )
                }
            }

            override fun onUnavailable() {
                mainHandler.post { onResult(false, "连接失败或已被取消") }
            }

            override fun onLost(network: android.net.Network) {
                mainHandler.post { onResult(false, "连接已断开") }
            }
        }
        callback = cb
        try {
            manager.requestNetwork(request, cb, 60_000)
        } catch (e: Exception) {
            callback = null
            onResult(false, "请求连接出错：${e.message}")
        }
    }

    fun disconnect() {
        val cb = callback ?: return
        callback = null
        try {
            cm?.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            // ignore
        }
    }
}