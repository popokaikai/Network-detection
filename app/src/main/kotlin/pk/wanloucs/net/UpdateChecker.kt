package pk.wanloucs.net

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** 更新检查的结果。 */
sealed class UpdateResult {
    /** 有新版本可用。 */
    data class Available(
        val latestVersion: String,
        val notes: String,
        val downloadUrl: String?
    ) : UpdateResult()

    /** 已是最新版本。 */
    data class UpToDate(val latestVersion: String) : UpdateResult()

    /** 检查失败（网络、HTTP 状态、清单格式等）。 */
    data class Failed(val reason: String) : UpdateResult()

    /** 还没有配置更新源。 */
    data object NotConfigured : UpdateResult()
}

/**
 * 轻量更新检查。
 *
 * 只做一件事：从一份静态 JSON 清单读取「最新版本号」，与本机版本比较。
 * 不引入任何第三方库，也不在后台轮询 —— 只有用户在设置页点「检查更新」时才发一次请求。
 *
 * 清单格式（放在任意可直接 GET 的地址上，例如 GitHub raw）：
 *
 *     {
 *       "versionName": "1.1.0",
 *       "versionCode": 2,
 *       "downloadUrl": "https://example.com/app-1.1.0.apk",
 *       "notes": "修复若干问题"
 *     }
 *
 * 地址由用户在设置页自己填，存在 SharedPreferences 里 —— 代码里不预置任何源，
 * 因为没人能提前知道你将来把清单放到哪个仓库。没填时 [check] 返回
 * [UpdateResult.NotConfigured]，设置页显示「未配置更新源」而不是静默失败。
 *
 * 这里只要求 https，不限域名（比模块下载宽）：清单可能放在 GitHub Pages、Gitee
 * 或自己的服务器上。这样放宽是安全的 —— 这一路只读一个 JSON 里的版本号，
 * 不回传任何数据，也不落盘任何可执行内容。
 */
object UpdateChecker {

    private const val PREFS = "update"
    private const val KEY_URL = "manifest_url"

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读用户保存的清单地址；没填过返回空串。 */
    fun savedUrl(context: Context): String =
        prefs(context).getString(KEY_URL, "").orEmpty().trim()

    /**
     * 保存清单地址，传空串表示清除。
     *
     * 返回 null 表示保存成功，否则返回「为什么不能保存」——直接显示给用户看，
     * 不做静默丢弃。只校验格式，不发任何请求。
     */
    fun saveUrl(context: Context, raw: String): String? {
        val url = raw.trim()
        if (url.isEmpty()) {
            prefs(context).edit().remove(KEY_URL).apply()
            return null
        }
        val parsed = try {
            URI(url)
        } catch (e: Exception) {
            return "地址格式不对"
        }
        if (parsed.scheme?.lowercase() != "https") return "只接受 https 地址"
        if (parsed.host.isNullOrBlank()) return "地址里没有主机名"
        prefs(context).edit().putString(KEY_URL, url).apply()
        return null
    }

    fun currentVersionName(context: Context): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "—"
    } catch (e: Exception) {
        "—"
    }

    fun currentVersionCode(context: Context): Int = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionCode
    } catch (e: Exception) {
        -1
    }

    /**
     * 比较版本。
     *
     * 优先用 versionCode（单调递增，最可靠）；清单里没给时才退回字符串比较，
     * 此时只判断「是否相同」，不做语义化版本大小推断 —— 宁可漏报，也不要误报。
     */
    suspend fun check(context: Context): UpdateResult = withContext(Dispatchers.IO) {
        val manifestUrl = savedUrl(context)
        if (manifestUrl.isEmpty()) return@withContext UpdateResult.NotConfigured

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                // 走系统缓存会让「刚发版却查不到」成为一个难解释的问题
                setRequestProperty("Cache-Control", "no-cache")
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext UpdateResult.Failed("HTTP $code")
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val latestName = json.optString("versionName").trim()
            val latestCode = json.optInt("versionCode", 0)
            val notes = json.optString("notes").trim()
            val downloadUrl = json.optString("downloadUrl").trim().takeIf { it.isNotBlank() }

            if (latestName.isBlank() && latestCode <= 0) {
                return@withContext UpdateResult.Failed("清单缺少 versionName / versionCode")
            }

            val localCode = currentVersionCode(context)
            val newer = if (latestCode > 0 && localCode > 0) {
                latestCode > localCode
            } else {
                latestName.isNotBlank() && latestName != currentVersionName(context)
            }

            if (newer) {
                UpdateResult.Available(
                    latestVersion = latestName.ifBlank { latestCode.toString() },
                    notes = notes,
                    downloadUrl = downloadUrl
                )
            } else {
                UpdateResult.UpToDate(latestName.ifBlank { currentVersionName(context) })
            }
        } catch (e: Exception) {
            UpdateResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}