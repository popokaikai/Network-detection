package pk.wanloucs.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.telephony.TelephonyManager
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * WiFi 链路质量。
 *
 * 把 RSSI（原始 dBm）和协商速率一起带上，是因为只看百分比会丢失信息：
 * 同样是「80%」，-52 dBm / 866 Mbps 和 -55 dBm / 72 Mbps 的实际体验差很多。
 */
data class WifiLink(val rssi: Int, val linkMbps: Int) {

    /** 信号百分比：-50 dBm 及以上视为满格，-100 dBm 及以下视为 0。 */
    val percent: Int
        get() = when {
            rssi >= -50 -> 100
            rssi <= -100 -> 0
            else -> ((rssi + 100) * 100 / 50).coerceIn(0, 100)
        }

    val quality: String
        get() = when {
            percent >= 80 -> "极佳"
            percent >= 60 -> "良好"
            percent >= 40 -> "一般"
            percent >= 20 -> "较弱"
            else -> "很弱"
        }
}

/**
 * 一次网络状态快照。
 */
data class NetSnapshot(
    val connected: Boolean = false,
    val internetCapable: Boolean = false,
    val validated: Boolean = false,
    val typeLabel: String = "未连接",
    val transports: List<String> = emptyList(),
    val isMetered: Boolean = false,
    val vpnActive: Boolean = false,
    val wifiSsid: String? = null,
    val wifiSignal: Int? = null,
    /** WiFi 原始信号强度（dBm）。 */
    val wifiRssi: Int? = null,
    /** WiFi 协商链路速率（Mbps），0 表示未取到。 */
    val wifiLinkMbps: Int = 0,
    val operatorName: String? = null,
    val simState: String? = null,
    val ipv4: List<String> = emptyList(),
    val ipv6: List<String> = emptyList(),
    val gateway: String? = null,
    val dnsServers: List<String> = emptyList(),
    val proxy: String? = null,
    val mtu: Int = 0,
    val downKbps: Int = 0,
    val upKbps: Int = 0,
    val interfaceName: String? = null
) {
    val quality: String
        get() = when {
            !connected -> "不可用"
            !validated -> "未验证"
            isMetered -> "移动计费网络"
            else -> "可用"
        }

    /** WiFi 信号的人话描述，非 WiFi 网络时为 null。 */
    val wifiQuality: String?
        get() = wifiRssi?.let { r ->
            when {
                r >= -50 -> "极佳"
                r >= -60 -> "良好"
                r >= -70 -> "一般"
                r >= -80 -> "较弱"
                else -> "很弱"
            }
        }

    fun detailLines(): List<String> {
        val lines = mutableListOf<String>()
        lines += "状态      : ${if (connected) "已连接" else "未连接"} / ${quality}"
        lines += "网络类型  : ${transports.joinToString(" + ").ifBlank { "—" }}"
        lines += "计费网络  : ${if (isMetered) "是" else "否"}    VPN: ${if (vpnActive) "是" else "否"}"
        if (interfaceName != null) lines += "网卡      : $interfaceName"
        wifiSsid?.let { lines += "WiFi SSID : $it" }
        // 信号强度：优先给原始 dBm + 协商速率，这两个才是可比较的客观值
        wifiRssi?.let { r ->
            val speed = if (wifiLinkMbps > 0) "  链路 $wifiLinkMbps Mbps" else ""
            lines += "WiFi 信号 : $r dBm（${wifiQuality ?: "—"}）$speed"
        }
        operatorName?.takeIf { it.isNotBlank() }?.let { lines += "运营商    : $it" }
        gateway?.let { lines += "网关      : $it" }
        lines += "IPv4      : ${ipv4.joinToString(", ").ifBlank { "—" }}"
        if (ipv6.isNotEmpty()) lines += "IPv6      : ${ipv6.take(2).joinToString(", ")}"
        lines += "DNS       : ${dnsServers.joinToString(", ").ifBlank { "—" }}"
        if (mtu > 0) lines += "MTU       : $mtu    下行/上行: ${downKbps}/${upKbps} kbps"
        proxy?.let { lines += "代理      : $it" }
        return lines
    }
}

object NetworkStatusReader {

    fun read(context: Context): NetSnapshot {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return NetSnapshot()
        val network: Network? = cm.activeNetwork
        val caps: NetworkCapabilities? = network?.let { cm.getNetworkCapabilities(it) }
        val lp: LinkProperties? = network?.let { cm.getLinkProperties(it) }

        if (network == null || caps == null) {
            return NetSnapshot(connected = false, typeLabel = "未连接")
        }

        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("移动数据")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("以太网")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("蓝牙")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) add("USB")
        }

        val typeLabel = transports.firstOrNull() ?: "其他网络"
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val link = if (isWifi) readWifiLink(context) else null

        // 代理
        val proxyDesc = lp?.httpProxy?.let { p ->
            if (p.host.isNullOrBlank()) null else "${p.host}:${p.port}"
        }

        return NetSnapshot(
            connected = true,
            internetCapable = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            typeLabel = typeLabel,
            transports = transports,
            isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            vpnActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            wifiSsid = if (isWifi) readWifiSsid(context) else null,
            wifiSignal = link?.percent,
            wifiRssi = link?.rssi,
            wifiLinkMbps = link?.linkMbps ?: 0,
            operatorName = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) readOperator(context) else null,
            ipv4 = lp?.linkAddresses?.map { it.address }?.filterIsInstance<Inet4Address>()?.mapNotNull { it.hostAddress } ?: emptyList(),
            ipv6 = lp?.linkAddresses?.map { it.address }?.filterIsInstance<Inet6Address>()
                ?.filterNot { it.isLinkLocalAddress }?.mapNotNull { it.hostAddress } ?: emptyList(),
            gateway = lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress,
            dnsServers = lp?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList(),
            proxy = proxyDesc,
            mtu = lp?.mtu ?: 0,
            downKbps = caps.linkDownstreamBandwidthKbps,
            upKbps = caps.linkUpstreamBandwidthKbps,
            interfaceName = lp?.interfaceName
        )
    }

    private fun readWifiSsid(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return null
            @Suppress("DEPRECATION")
            val raw = info.ssid ?: return null
            val ssid = raw.trim().removeSurrounding("\"")
            if (ssid.isBlank() || ssid == "<unknown ssid>" || ssid == "0x") null else ssid
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 读取 WiFi 链路质量。
     *
     * 这里仍然使用 connectionInfo —— 它在 API 30 起被标记为废弃，但至今（API 36）
     * 仍是唯一能在应用内拿到「当前连接」RSSI 与协商速率的通道；
     * 替代品 WifiInfo 的获取路径（NetworkCallback + WifiInfo）反而更绕且不稳定。
     */
    private fun readWifiLink(context: Context): WifiLink? {
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return null
            @Suppress("DEPRECATION")
            val rssi = info.rssi
            // 未连接 / 刚断开时部分机型会给出 0 或正数，这不是有效 dBm
            if (rssi >= 0) return null
            @Suppress("DEPRECATION")
            val speed = try {
                info.linkSpeed
            } catch (e: Exception) {
                0
            }
            WifiLink(rssi = rssi, linkMbps = if (speed > 0) speed else 0)
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun readOperator(context: Context): String? {
        return try {
            val tm = context.getSystemService(TelephonyManager::class.java) ?: return null
            tm.networkOperatorName?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }
}