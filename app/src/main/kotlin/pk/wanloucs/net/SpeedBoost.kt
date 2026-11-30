package pk.wanloucs.net

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 一次并发测速的采样结果。
 *
 * [conns] 是同时开了几条连接，[bytes] 是实际收到的字节数，[millis] 是整批的墙钟耗时。
 * 速度用「字节 / 毫秒」直接算：这个比值就是 KB/s，不用再乘除折腾。
 */
data class BoostSample(val conns: Int, val bytes: Long, val millis: Long) {

    /** KB/s（1 KB = 1024 B）。 */
    val kbps: Long
        get() = if (millis <= 0L) 0L else bytes * 1000L / millis

    val failed: Boolean
        get() = bytes <= 0L
}

/**
 * 数据加速模块的内核：**并发测速** + **下载策略偏好**。
 *
 * ## 为什么只能做成这样
 *
 * 普通应用没有权限去改系统的 TCP 参数、拥塞控制算法、DNS 配置或者基带策略 ——
 * 那些东西在 `/proc/sys/net`、`netd`、运营商配置里，全都要 root 或系统签名。
 * 所以「数据变快」在这个 App 里只有两条真能落地的路：
 *
 *  1. **多连接并发**：单个 TCP 连接在长途链路 / 单边上行受限的链路上跑不满带宽，
 *     开 3 条并行连接往往能明显抬高总吞吐。这是 [ApkDownloader.downloadFast] 干的事。
 *  2. **先测再决定**：并发到底有没有收益，跟网络有关（Wi-Fi 上有，弱信号 4G 上可能
 *     反而更慢）。所以这里提供 [measure]，让用户在本机实测「1 路 vs N 路」再决定开不开。
 *
 * 测速目标是 Cloudflare 的公开下载端点，每次只取固定字节数，不进系统缓存。
 * 只有用户点「开始测速」时才发请求。
 */
object SpeedBoost {

    /** 公开测速端点，`%d` 是要取的字节数。 */
    private const val PROBE_URL = "https://speed.cloudflare.com/__down?bytes=%d"

    /** 单条连接一次取多少。太小则握手开销占主导，太大则弱网下要等很久。 */
    const val PER_CONN_BYTES = 1_500_000

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 测速端点只认 Cloudflare 这一个域名，别的一律不发请求。 */
    private val ALLOWED_HOST = "speed.cloudflare.com"

    /**
     * 用 [conns] 条连接并行各取 [bytesPerConn] 字节，返回整批的耗时与字节数。
     *
     * 并行用协程：每条连接一个 [async]，`awaitAll` 等齐。任何一条抛异常都会让整批失败，
     * 由调用方按「测速失败」处理 —— 半路断一条连接得到的数字没有意义，不如不给。
     */
    suspend fun measure(conns: Int, bytesPerConn: Int = PER_CONN_BYTES): BoostSample =
        withContext(Dispatchers.IO) {
            val lanes = conns.coerceIn(1, 6)
            val started = System.currentTimeMillis()
            val got = coroutineScope {
                (1..lanes).map { async { fetchOne(bytesPerConn) } }.awaitAll()
            }
            val millis = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            BoostSample(lanes, got.sum(), millis)
        }

    /** 一条连接的取数过程。返回真正读到的字节数。 */
    private fun fetchOne(bytes: Int): Long {
        val url = String.format(Locale.US, PROBE_URL, bytes)
        // 白名单校验：地址是常量拼出来的，这里仍然守一道，防止以后有人从外部传参进来
        val host = try {
            URL(url).host?.lowercase(Locale.US)
        } catch (e: Exception) {
            null
        }
        if (host != ALLOWED_HOST) throw IOException("测速目标不在白名单内")

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")

            var total = 0L
            conn.inputStream.use { input ->
                val buf = ByteArray(32 * 1024)
                while (total < bytes) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                }
            }
            return total
        } finally {
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /** 并发带来的增益倍数；单路失败时返回 0。 */
    fun gain(single: BoostSample, multi: BoostSample): Double =
        if (single.kbps <= 0L) 0.0 else multi.kbps.toDouble() / single.kbps
}

/**
 * 「数据加速」相关的偏好。
 *
 * 单独一个 SharedPreferences 文件，和更新线路、外观互不影响。
 * 这里只存一个开关和一个并发数，不存任何网络内容。
 */
object BoostPrefs {

    private const val PREFS = "boost"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_CONNS = "conns"

    /** 默认并发数。3 是经验值：再多对手机端收益递减，反而更容易被服务端限速。 */
    const val DEFAULT_CONNS = 3

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 并发下载加速是否开启。默认关闭：行为变化要用户自己点头。 */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    /** 并发路数，永远落在 1..6。 */
    fun conns(context: Context): Int =
        prefs(context).getInt(KEY_CONNS, DEFAULT_CONNS).coerceIn(1, 6)

    fun setConns(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_CONNS, value.coerceIn(1, 6)).apply()
    }
}
