package pk.wanloucs.net

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * 下载过程中的一个瞬时快照。
 *
 * UI 只负责显示，速度、剩余时间都在这里算好 —— 免得界面层再各算一遍导致
 * 「速度显示 2 MB/s，进度条却半天不动」这种自相矛盾。
 */
data class DownloadProgress(
    /** 已下载字节数。 */
    val done: Long,
    /** 总字节数；小于等于 0 表示服务器没给 Content-Length。 */
    val total: Long,
    /** 平滑后的速度，字节/秒；0 表示还没测出来。 */
    val speed: Long
) {
    /** 0f~1f。总长未知时固定 0，界面用「…」而不是假装 50%。 */
    val fraction: Float
        get() = if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f

    /** 预计剩余秒数；未知（总长或速度没测出来）返回 -1。 */
    val etaSeconds: Long
        get() = when {
            total <= 0 -> -1L
            speed <= 0L -> -1L
            else -> ((total - done).coerceAtLeast(0L) / speed)
        }
}

/** 下载失败时抛这个，message 直接显示给用户，所以每条都写成人话。 */
class DownloadException(message: String) : IOException(message)

/**
 * 更新包下载器：只做「把 APK 拉到本地」这一件事。
 *
 * 用 HttpURLConnection 而不是引第三方库，因为整个工程零第三方网络依赖，
 * 为一次下载装个 OkHttp 不划算。
 *
 * 速度用「滑动窗口」估：每 [SAMPLE_MS] 毫秒统计这一段的字节数，再和历史值做指数平滑。
 * 直接用「总量 / 总时间」会让开头几秒的数字偏小、结尾偏大，看起来像在乱跳。
 */
object ApkDownloader {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val BUFFER_SIZE = 64 * 1024

    /** 采样间隔：太密会刷爆主线程，太疏波浪会一跳一跳。 */
    private const val SAMPLE_MS = 150L

    /** 小于这个体积就别分段了：握手与拼接的开销会吃掉并发带来的全部收益。 */
    private const val MIN_SEGMENT_TOTAL = 1_000_000L

    /**
     * 下载 [url] 到应用私有目录（`Android/data/<包名>/files/update/`）。
     *
     * 先写 `.part` 临时文件，全部收完才改名成目标文件名 —— 中途断网或用户取消时，
     * 目录里不会留下一个「看起来是 APK、其实是半个文件」的东西被误拿去安装。
     *
     * [onProgress] 在 IO 线程回调，界面自己负责切回主线程。
     */
    suspend fun download(
        context: Context,
        url: String,
        fileName: String = "update.apk",
        onProgress: (DownloadProgress) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "update").apply { mkdirs() }
        val target = File(dir, fileName)
        val part = File(dir, "$fileName.part")

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                // Gitee 的下载地址会 302 跳到带签名的域名，必须跟随
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/octet-stream")
                // 拿到的必须是这次真正的包，不能是缓存里的旧文件
                setRequestProperty("Cache-Control", "no-cache")
            }

            val code = conn.responseCode
            if (code !in 200..299) throw DownloadException("HTTP $code")

            // contentLengthLong 拿不到时是 -1，原样传给上层表示「总长未知」
            val total = conn.contentLengthLong

            part.delete()
            var done = 0L
            var speed = 0L

            var windowStart = SystemClock.elapsedRealtime()
            var windowBytes = 0L
            var lastPush = windowStart

            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        windowBytes += n

                        val now = SystemClock.elapsedRealtime()
                        val elapsed = now - windowStart
                        if (elapsed >= SAMPLE_MS) {
                            val instant = windowBytes * 1000L / elapsed.coerceAtLeast(1L)
                            // 指数平滑：新值的权重 1/3，避免数字疯狂跳动
                            speed = if (speed <= 0L) instant else (speed * 2L + instant) / 3L
                            windowStart = now
                            windowBytes = 0L
                        }
                        if (now - lastPush >= SAMPLE_MS) {
                            lastPush = now
                            onProgress(DownloadProgress(done, total, speed))
                        }
                    }
                    output.flush()
                }
            }

            if (total > 0 && done != total) {
                throw DownloadException("下载不完整：$done / $total 字节")
            }
            if (done <= 0L) throw DownloadException("下载到的文件是空的")

            onProgress(DownloadProgress(done, total, speed))

            target.delete()
            if (!part.renameTo(target)) {
                throw DownloadException("无法把下载文件保存到 ${target.absolutePath}")
            }
            target
        } catch (e: Exception) {
            // 取消、失败都别留半个文件
            part.delete()
            throw e
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /**
     * 优先走「多连接分段下载」，条件不满足时自动退回单连接 [download]。
     *
     * 什么时候不并发：
     *
     *  - 用户在数据加速页关了开关，或者路数设成 1；
     *  - 服务端不认 `Range`（没有 206 / 没有 Content-Range）—— 硬并发只会把整个文件重复下 N 遍；
     *  - 文件太小（< 1 MB）：分段收益不如握手开销。
     *
     * 分段不往同一个文件里 seek 写，而是**每段各写自己的临时文件**，最后顺序拼成一个整包。
     * 这样并发之间没有共享写指针，不需要锁；坏处是多一次本地拷贝，11 MB 的包可以忽略。
     */
    suspend fun downloadFast(
        context: Context,
        url: String,
        fileName: String = "update.apk",
        onProgress: (DownloadProgress) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        val lanes = BoostPrefs.conns(context)
        if (!BoostPrefs.enabled(context) || lanes <= 1) {
            return@withContext download(context, url, fileName, onProgress)
        }

        val total = probeRange(url)
        if (total == null || total < MIN_SEGMENT_TOTAL) {
            return@withContext download(context, url, fileName, onProgress)
        }

        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "update").apply { mkdirs() }
        val target = File(dir, fileName)
        val parts = (0 until lanes).map { File(dir, "$fileName.part$it") }

        var done = 0L
        var speed = 0L
        var windowStart = SystemClock.elapsedRealtime()
        var windowBytes = 0L
        var lastPush = windowStart
        // 进度汇总的锁：N 条连接同时往 done 上累加，必须串行化，否则统计会丢数
        val lock = Any()

        try {
            val per = total / lanes
            coroutineScope {
                parts.forEachIndexed { index, file ->
                    launch(Dispatchers.IO) {
                        val start = per * index
                        val end = if (index == lanes - 1) total - 1 else per * (index + 1) - 1
                        fetchRange(url, start, end, file) { n ->
                            synchronized(lock) {
                                done += n
                                windowBytes += n
                                val now = SystemClock.elapsedRealtime()
                                val elapsed = now - windowStart
                                if (elapsed >= SAMPLE_MS) {
                                    val instant = windowBytes * 1000L / elapsed.coerceAtLeast(1L)
                                    speed = if (speed <= 0L) instant else (speed * 2L + instant) / 3L
                                    windowStart = now
                                    windowBytes = 0L
                                }
                                if (now - lastPush >= SAMPLE_MS) {
                                    lastPush = now
                                    onProgress(DownloadProgress(done, total, speed))
                                }
                            }
                        }
                    }
                }
            }

            // 顺序拼接：段是按 0..n-1 排的，直接首尾相接就是原文件
            target.delete()
            target.outputStream().use { out ->
                parts.forEach { part ->
                    part.inputStream().use { input -> input.copyTo(out, BUFFER_SIZE) }
                }
                out.flush()
            }

            val size = target.length()
            if (size != total) throw DownloadException("下载不完整：$size / $total 字节")
            onProgress(DownloadProgress(size, total, speed))
            target
        } catch (e: Exception) {
            target.delete()
            throw e
        } finally {
            parts.forEach { it.delete() }
        }
    }

    /**
     * 试探服务端是否支持分段：只请求 `bytes=0-0`，看是否回 206 以及 Content-Range 里的总长。
     * 返回 null 表示「不支持 / 说不清」，调用方退回单连接。
     */
    private fun probeRange(url: String): Long? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Range", "bytes=0-0")
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL) return null
            // Content-Range: bytes 0-0/11886217
            conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
        } catch (e: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /** 取一段并写进独立文件；每读到一块就回调一次字节数，供调用方汇总进度。 */
    private fun fetchRange(
        url: String,
        start: Long,
        end: Long,
        out: File,
        onBytes: (Int) -> Unit
    ) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Range", "bytes=$start-$end")
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            // 206 才是我们要的那一段；个别服务端对 Range 请求回 200（整包），
            // 那种情况如果硬写会把同一份数据写进每一段，所以直接判失败，交给上层退回单连接
            if (code != HttpURLConnection.HTTP_PARTIAL) {
                throw DownloadException("服务端不支持分段（HTTP $code）")
            }
            out.delete()
            conn.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        onBytes(n)
                    }
                    output.flush()
                }
            }
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /** 计算文件的 SHA-256，小写十六进制。清单里声明了 sha256 时用它校验下载到的包。 */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val bytes = digest.digest()
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** 1024 进制，保留一位小数；1 MB 以下换成 KB，免得出现「0.0 MB/s」。 */
    fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0L) return "— B/s"
        return when {
            bytesPerSecond < 1024L -> "$bytesPerSecond B/s"
            bytesPerSecond < 1024L * 1024L ->
                String.format(Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
            else -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
        }
    }

    /** 剩余时间；未知返回「—」，不猜。 */
    fun formatEta(seconds: Long): String = when {
        seconds < 0 -> "—"
        seconds < 60 -> "${seconds} 秒"
        seconds < 3600 -> "${seconds / 60} 分 ${seconds % 60} 秒"
        else -> "${seconds / 3600} 时 ${(seconds % 3600) / 60} 分"
    }

    /** 字节数转成人看的体积。 */
    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}