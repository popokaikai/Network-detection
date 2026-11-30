package pk.wanloucs.net

import android.content.Context
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.telephony.TelephonyManager
import java.util.Locale

/**
 * WiFi 链路层细节。
 *
 * [frequencyMhz] 与 [channel] 是排查「明明连着 5G 却很慢」最有用的一组数据：
 * 2.4 GHz 拥塞、80 MHz 频宽退化、6 GHz 未启用，都只能从这里看出来。
 */
data class WifiExtra(
    val frequencyMhz: Int = 0,
    val channel: Int = 0,
    val bandLabel: String = "—",
    val standardLabel: String = "—",
    val maxTxMbps: Int = 0,
    val maxRxMbps: Int = 0
)

/** 详情页需要的一整包数据。 */
data class NetDetail(
    val snapshot: NetSnapshot = NetSnapshot(),
    val wifi: WifiExtra = WifiExtra(),
    /** 开机以来累计接收字节，-1 表示系统不提供。 */
    val rxSinceBoot: Long = -1,
    /** 开机以来累计发送字节，-1 表示系统不提供。 */
    val txSinceBoot: Long = -1
)

/** 两次读取之间的流量差值，换算成每秒字节数。 */
data class RateSample(val rxBps: Long, val txBps: Long) {
    companion object {
        fun between(prevRx: Long, prevTx: Long, nowRx: Long, nowTx: Long, elapsedMs: Long): RateSample {
            if (prevRx < 0 || nowRx < 0 || elapsedMs <= 0) return RateSample(0, 0)
            val rf = (nowRx - prevRx).coerceAtLeast(0)
            val tf = (nowTx - prevTx).coerceAtLeast(0)
            val secs = elapsedMs / 1000.0
            return RateSample((rf / secs).toLong(), (tf / secs).toLong())
        }
    }
}

object NetDetailReader {

    fun read(context: Context): NetDetail {
        val snapshot = NetworkStatusReader.read(context)
        val wifi = if (snapshot.transports.contains("Wi-Fi")) readWifiExtra(context) else WifiExtra()
        return NetDetail(
            snapshot = snapshot,
            wifi = wifi,
            rxSinceBoot = totalRx(),
            txSinceBoot = totalTx()
        )
    }

    /** 累计接收字节。部分设备/场景下系统返回 UNSUPPORTED（-1），此处原样透出。 */
    fun totalRx(): Long = try {
        TrafficStats.getTotalRxBytes()
    } catch (e: Exception) {
        -1
    }

    fun totalTx(): Long = try {
        TrafficStats.getTotalTxBytes()
    } catch (e: Exception) {
        -1
    }

    /**
     * 读取 WiFi 频点、信道、协议与协商速率。
     *
     * 速率这里刻意同时给 getMaxSupportedTxLinkSpeedMbps() 与
     * getMaxSupportedRxLinkSpeedMbps()：老接口 linkSpeed 只反映当前
     * 单流协商值，遇到 MLO / 多流场景会明显偏低。
     */
    private fun readWifiExtra(context: Context): WifiExtra {
        return try {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
                ?: return WifiExtra()
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return WifiExtra()
            val freq = try {
                info.frequency
            } catch (e: Exception) {
                0
            }
            val std = try {
                info.wifiStandard
            } catch (e: Exception) {
                0
            }
            val tx = try {
                info.maxSupportedTxLinkSpeedMbps
            } catch (e: Exception) {
                0
            }
            val rx = try {
                info.maxSupportedRxLinkSpeedMbps
            } catch (e: Exception) {
                0
            }
            WifiExtra(
                frequencyMhz = freq,
                channel = channelOf(freq),
                bandLabel = bandOf(freq),
                standardLabel = standardLabel(std),
                maxTxMbps = if (tx > 0) tx else 0,
                maxRxMbps = if (rx > 0) rx else 0
            )
        } catch (e: SecurityException) {
            WifiExtra()
        } catch (e: Exception) {
            WifiExtra()
        }
    }

    /** 频率换算信道。返回 0 表示无法识别。 */
    fun channelOf(freqMhz: Int): Int = when {
        freqMhz in 2412..2484 -> (freqMhz - 2407) / 5
        freqMhz in 5000..5895 -> (freqMhz - 5000) / 5
        freqMhz in 5955..7115 -> (freqMhz - 5950) / 5
        else -> 0
    }

    fun bandOf(freqMhz: Int): String = when {
        freqMhz == 0 -> "—"
        freqMhz in 2400..2500 -> "2.4 GHz"
        freqMhz in 4900..5925 -> "5 GHz"
        freqMhz in 5925..7125 -> "6 GHz"
        else -> "$freqMhz MHz"
    }

    /**
     * Wi-Fi 协议名。
     *
     * 这里刻意用「数字」而不是 ScanResult.WIFI_STANDARD_xxx 常量：
     * 那组常量定义在 ScanResult 里（不在 WifiInfo），且 WIFI_STANDARD_11BE
     * 到 API 33 才加入。直接写数值可以避免不同 compileSdk 下编译期解析不到的问题，
     * 数值与 ScanResult.WIFI_STANDARD_* 完全一致：0 未知 / 1 旧标准 / 4 11n / 5 11ac / 6 11ax / 7 11ad / 8 11be。
     */
    fun standardLabel(standard: Int): String = when (standard) {
        1 -> "802.11 旧标准"
        4 -> "Wi-Fi 4 (11n)"
        5 -> "Wi-Fi 5 (11ac)"
        6 -> "Wi-Fi 6/6E (11ax)"
        7 -> "WiGig (11ad)"
        8 -> "Wi-Fi 7 (11be)"
        0 -> "未知"
        else -> "未知（std=$standard）"
    }

    /** 蜂窝数据网络类型的可读名称。无权限或无卡时返回 null。 */
    fun cellularLabel(context: Context): String? = try {
        val tm = context.getSystemService(TelephonyManager::class.java)
        tm?.dataNetworkType?.let { type ->
            when (type) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
                TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA+"
                TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
                TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
                TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
                TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
                0 -> null
                else -> "其它（type=$type）"
            }
        }?.takeIf { it.isNotBlank() }
    } catch (e: SecurityException) {
        null
    } catch (e: Exception) {
        null
    }

    fun bytesToHuman(bytes: Long): String {
        if (bytes < 0) return "系统未提供"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun rateToHuman(bps: Long): String {
        if (bps <= 0) return "0 KB/s"
        val kbps = bps / 1024.0
        if (kbps < 1024) return String.format(Locale.US, "%.0f KB/s", kbps)
        return String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
    }
}