package pk.wanloucs.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

// ---------------------------------------------------------------- 结果模型

data class PingResult(
    val host: String,
    val reachable: Boolean,
    val sent: Int,
    val received: Int,
    val minMs: Double,
    val avgMs: Double,
    val maxMs: Double,
    val jitterMs: Double,
    val method: String,
    val note: String = ""
) {
    val lossPercent: Int get() = if (sent == 0) 100 else ((sent - received) * 100 / sent)
}

data class DnsResult(
    val host: String,
    val ok: Boolean,
    val elapsedMs: Long,
    val addresses: List<String>,
    val error: String? = null
)

data class HttpResult(
    val url: String,
    val ok: Boolean,
    val code: Int,
    val elapsedMs: Long,
    val bytes: Long,
    val server: String?,
    val redirectedTo: String?,
    val error: String? = null
)

data class TcpResult(
    val host: String,
    val port: Int,
    val ok: Boolean,
    val elapsedMs: Long,
    val remote: String?,
    val error: String? = null
)

data class SpeedResult(
    val ok: Boolean,
    val bytes: Long,
    val elapsedMs: Long,
    val mbps: Double,
    val error: String? = null
)

/**
 * 网络诊断引擎：所有耗时操作都在 IO 线程执行，可被取消。
 */
class Diagnostics(private val log: (String) -> Unit) {

    // ------------------------------------------------------------ Ping

    /**
     * 先尝试系统 ping 命令（ICMP），失败则回退为 TCP 探测。
     */
    suspend fun ping(host: String, count: Int = 4): PingResult = withContext(Dispatchers.IO) {
        log("· ICMP Ping $host (${count} 次)…")
        val fromShell = pingViaShell(host, count)
        if (fromShell != null) return@withContext fromShell

        log("  ◦ 系统 ping 不可用，改用 TCP 探测（443/80）")
        val tcp = pingViaTcp(host, count)
        tcp
    }

    private suspend fun pingViaShell(host: String, count: Int): PingResult? {
        return try {
            val cmd = listOf("ping", "-c", count.toString(), "-W", "2", "-i", "0.4", host)
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output: String
            process.outputStream.close()
            output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            coroutineContext.ensureActive()

            val times = PING_TIME.findAll(output)
                .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                .toList()

            if (times.isEmpty()) {
                val reason = output.lineSequence()
                    .firstOrNull { it.contains("unknown host", true) || it.contains("not found", true) || it.contains("unreachable", true) }
                if (reason != null) log("  ◦ $reason")
                return null
            }

            PingResult(
                host = host,
                reachable = true,
                sent = count,
                received = times.size,
                minMs = times.min(),
                avgMs = times.average(),
                maxMs = times.max(),
                jitterMs = if (times.size > 1) times.max() - times.min() else 0.0,
                method = "ICMP"
            )
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun pingViaTcp(host: String, count: Int): PingResult = withContext(Dispatchers.IO) {
        val times = mutableListOf<Double>()
        var lastError: String? = null
        repeat(count) { i ->
            coroutineContext.ensureActive()
            val pair = tryTcpConnect(host, 443, timeoutMs = 3000)
                ?: tryTcpConnect(host, 80, timeoutMs = 3000)
            if (pair != null) {
                times += pair
            } else {
                lastError = "连接失败"
            }
            if (i < count - 1) Thread.sleep(350)
        }
        PingResult(
            host = host,
            reachable = times.isNotEmpty(),
            sent = count,
            received = times.size,
            minMs = times.minOrNull() ?: 0.0,
            avgMs = if (times.isEmpty()) 0.0 else times.average(),
            maxMs = times.maxOrNull() ?: 0.0,
            jitterMs = if (times.size > 1) times.max() - times.min() else 0.0,
            method = "TCP",
            note = lastError.orEmpty()
        )
    }

    private fun tryTcpConnect(host: String, port: Int, timeoutMs: Int): Double? {
        val start = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                (System.nanoTime() - start) / 1_000_000.0
            }
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------ DNS

    suspend fun dns(host: String): DnsResult = withContext(Dispatchers.IO) {
        log("· DNS 解析 $host …")
        val start = System.nanoTime()
        try {
            val all = InetAddress.getAllByName(host)
            val elapsed = (System.nanoTime() - start) / 1_000_000
            DnsResult(
                host = host,
                ok = all.isNotEmpty(),
                elapsedMs = elapsed,
                addresses = all.mapNotNull { it.hostAddress }
            )
        } catch (e: Exception) {
            val elapsed = (System.nanoTime() - start) / 1_000_000
            DnsResult(host, false, elapsed, emptyList(), e.message ?: "解析失败")
        }
    }

    // ------------------------------------------------------------ HTTP

    suspend fun http(rawUrl: String, method: String = "GET", timeoutMs: Int = 8000): HttpResult =
        withContext(Dispatchers.IO) {
            val url = normalizeUrl(rawUrl)
            log("· HTTP $method $url …")
            val start = System.nanoTime()
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "WanloucsNetDiag/1.0 (Android)")
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val code = conn.responseCode
                var bytes = 0L
                try {
                    val input = if (code in 200..299) conn.inputStream else conn.errorStream
                    input?.use { stream ->
                        val buf = ByteArray(8 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = stream.read(buf)
                            if (n <= 0) break
                            bytes += n
                            if (bytes > 2L * 1024 * 1024) break
                        }
                    }
                } catch (e: IOException) {
                    // 读取响应体失败不影响状态码结论
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                HttpResult(
                    url = url,
                    ok = code in 200..399,
                    code = code,
                    elapsedMs = elapsed,
                    bytes = bytes,
                    server = conn.getHeaderField("Server"),
                    redirectedTo = conn.url?.toString()?.takeIf { it != url }
                )
            } catch (e: Exception) {
                val elapsed = (System.nanoTime() - start) / 1_000_000
                HttpResult(url, false, -1, elapsed, 0, null, null, describeError(e))
            } finally {
                conn?.disconnect()
            }
        }

    // ------------------------------------------------------------ TCP

    suspend fun tcp(host: String, port: Int, timeoutMs: Int = 5000): TcpResult =
        withContext(Dispatchers.IO) {
            log("· TCP 连接 $host:$port …")
            val start = System.nanoTime()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    TcpResult(host, port, true, elapsed, socket.remoteSocketAddress?.toString())
                }
            } catch (e: Exception) {
                val elapsed = (System.nanoTime() - start) / 1_000_000
                TcpResult(host, port, false, elapsed, null, describeError(e))
            }
        }

    // ------------------------------------------------------------ 下载测速

    suspend fun downloadSpeed(
        url: String = DEFAULT_SPEED_URL,
        maxBytes: Long = 8L * 1024 * 1024,
        timeoutMs: Int = 15000
    ): SpeedResult = withContext(Dispatchers.IO) {
        log("· 下载测速 $url （上限 ${maxBytes / 1024 / 1024} MB）…")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "WanloucsNetDiag/1.0 (Android)")
            }
            conn.connect()
            val start = System.nanoTime()
            var bytes = 0L
            conn.inputStream.use { stream ->
                val buf = ByteArray(64 * 1024)
                while (bytes < maxBytes) {
                    coroutineContext.ensureActive()
                    val n = stream.read(buf)
                    if (n <= 0) break
                    bytes += n
                }
            }
            val elapsedNs = System.nanoTime() - start
            val elapsedMs = elapsedNs / 1_000_000
            val seconds = elapsedNs / 1_000_000_000.0
            val mbps = if (seconds > 0) (bytes * 8.0 / 1_000_000.0) / seconds else 0.0
            SpeedResult(true, bytes, elapsedMs, mbps)
        } catch (e: Exception) {
            SpeedResult(false, 0, 0, 0.0, describeError(e))
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------ 网关

    /**
     * 探测默认网关以及若干公共 DNS 的可达性。
     */
    suspend fun gatewayProbe(gateway: String?): List<Pair<String, Boolean?>> = withContext(Dispatchers.IO) {
        val targets = buildList {
            if (!gateway.isNullOrBlank()) add(gateway)
            add("223.5.5.5")
            add("8.8.8.8")
            add("1.1.1.1")
        }
        log("· 探测 ${targets.size} 个节点…")
        targets.map { ip ->
            coroutineContext.ensureActive()
            val rtt = tryTcpConnect(ip, 443, 1200) ?: tryTcpConnect(ip, 53, 1200)
            ip to (rtt != null)
        }
    }

    // ------------------------------------------------------------ 工具方法

    private fun normalizeUrl(raw: String): String {
        val t = raw.trim()
        return if (t.startsWith("http://") || t.startsWith("https://")) t else "https://$t"
    }

    private fun describeError(e: Exception): String = when (e) {
        is SocketTimeoutException -> "连接超时"
        is java.net.UnknownHostException -> "域名无法解析"
        is java.net.ConnectException -> "连接被拒绝（端口未开放或被拦截）"
        is java.net.NoRouteToHostException -> "无可达路由"
        is java.net.SocketException -> "网络异常：${e.message}"
        is javax.net.ssl.SSLException -> "TLS 握手失败：${e.message}"
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        const val DEFAULT_SPEED_URL = "https://speed.cloudflare.com/__down?bytes=10000000"
        private val PING_TIME = Regex("time[=<]\\s*([0-9.]+)\\s*ms")
    }
}