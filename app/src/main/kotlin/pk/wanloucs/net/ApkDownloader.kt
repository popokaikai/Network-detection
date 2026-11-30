package pk.wanloucs.net

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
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