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
    /** 有新版本可用。[via] 是这次从哪条线路查到的，直接显示给用户看。 */
    data class Available(
        val latestVersion: String,
        val notes: String,
        val downloadUrl: String?,
        val via: String
    ) : UpdateResult()

    /** 已是最新版本。 */
    data class UpToDate(val latestVersion: String, val via: String) : UpdateResult()

    /** 检查失败（两条线路都不通、清单格式错等）。 */
    data class Failed(val reason: String) : UpdateResult()

    /** 还没有配置更新源。 */
    data object NotConfigured : UpdateResult()
}

/**
 * 轻量更新检查，带**两条更新线路**。
 *
 * 只做一件事：从一份静态 JSON 清单读取「最新版本号」，与本机版本比较。
 * 不引入第三方库，也不在后台轮询 —— 只有用户在设置页点「检查更新」时才发请求。
 *
 * 清单格式（两条线路的仓库里路径都是 `docs/update.json`）：
 *
 *     {
 *       "versionName": "1.1.0",
 *       "versionCode": 2,
 *       "downloadUrl": "https://example.com/app-1.1.0.apk",
 *       "notes": "修复若干问题"
 *     }
 *
 * ## 为什么是两条线路
 *
 * 同一份清单同时放在 GitHub 与 Gitee。国内访问 `raw.githubusercontent.com` 经常
 * 超时甚至完全不通，而 Gitee 基本秒回，所以默认先走 Gitee、不通再走 GitHub。
 * 上次成功的线路会被记住，下次优先走它 —— 弱网下第二次开始就省掉一次等待。
 *
 * 两条都失败才返回 [UpdateResult.Failed]，并把两条线路各自的失败原因拼在一起，
 * 让人一眼看出是「网络不通」还是「清单写错了」。
 *
 * 用户也可以自己在设置页填一个地址，填了就**只走那一条**、不再回退：
 * 那是他自己在用的源，替他擅自换成别的源反而不对。
 */
object UpdateChecker {

    /**
     * 内置线路。
     *
     * [url] 里的分支名就是仓库的默认分支：Gitee 是 `master`、GitHub 是 `main`。
     * 将来改分支名要同步改这里，否则两条线路会一起 404。
     */
    enum class Route(val label: String, val url: String) {
        GITEE("Gitee", "https://gitee.com/popokaikai/network-detection/raw/master/docs/update.json"),
        GITHUB("GitHub", "https://raw.githubusercontent.com/popokaikai/network-detection/main/docs/update.json");

        companion object {
            /** 探测顺序：Gitee 在前，因为它更可能通。 */
            val order: List<Route> = listOf(GITEE, GITHUB)
        }
    }

    private const val PREFS = "update"
    private const val KEY_URL = "manifest_url"
    private const val KEY_LAST_OK = "last_ok_route"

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
     * 依次探测两条线路，第一条成功的就返回。
     *
     * 版本比较优先用 versionCode（单调递增，最可靠）；清单里没给时才退回字符串比较，
     * 此时只判断「是否相同」，不做语义化版本大小推断 —— 宁可漏报，也不要误报。
     */
    suspend fun check(context: Context): UpdateResult = withContext(Dispatchers.IO) {
        // 用户填了自定义源：只走那一条，不回退
        val custom = savedUrl(context)
        if (custom.isNotEmpty()) {
            return@withContext checkOne(context, custom, "自定义")
        }

        // 上次成功的线路排最前，其余保持默认顺序（Gitee → GitHub）
        val lastOk = prefs(context).getString(KEY_LAST_OK, null)
        val routes = Route.order.sortedByDescending { it.name == lastOk }

        val errors = ArrayList<String>(routes.size)
        for (route in routes) {
            when (val result = checkOne(context, route.url, route.label)) {
                is UpdateResult.Available -> {
                    rememberRoute(context, route)
                    return@withContext result
                }

                is UpdateResult.UpToDate -> {
                    rememberRoute(context, route)
                    return@withContext result
                }

                is UpdateResult.Failed -> errors.add("${route.label}：${result.reason}")

                // checkOne 拿到的是确定地址，不会出现「未配置」
                UpdateResult.NotConfigured -> Unit
            }
        }

        UpdateResult.Failed(errors.joinToString("；"))
    }

    private fun rememberRoute(context: Context, route: Route) {
        if (prefs(context).getString(KEY_LAST_OK, null) != route.name) {
            prefs(context).edit().putString(KEY_LAST_OK, route.name).apply()
        }
    }

    /** 从一条确定的地址查一次；[via] 只用于回显「这是哪条线路查到的」。 */
    private fun checkOne(context: Context, manifestUrl: String, via: String): UpdateResult {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                // Gitee 的 /raw/ 会 302 跳到带签名的 raw.giteeusercontent.com。
                // 默认就是跟随，这里显式写出来，免得以后有人改默认值让 Gitee 线路永远卡在 3xx。
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                // 走系统缓存会让「刚发版却查不到」成为一个难解释的问题
                setRequestProperty("Cache-Control", "no-cache")
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                return UpdateResult.Failed("HTTP $code")
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val latestName = json.optString("versionName").trim()
            val latestCode = json.optInt("versionCode", 0)
            val notes = json.optString("notes").trim()
            val downloadUrl = json.optString("downloadUrl").trim().takeIf { it.isNotBlank() }

            if (latestName.isBlank() && latestCode <= 0) {
                return UpdateResult.Failed("清单缺少 versionName / versionCode")
            }

            val localCode = currentVersionCode(context)
            val newer = if (latestCode > 0 && localCode > 0) {
                latestCode > localCode
            } else {
                latestName.isNotBlank() && latestName != currentVersionName(context)
            }

            return if (newer) {
                UpdateResult.Available(
                    latestVersion = latestName.ifBlank { latestCode.toString() },
                    notes = notes,
                    downloadUrl = downloadUrl,
                    via = via
                )
            } else {
                UpdateResult.UpToDate(latestName.ifBlank { currentVersionName(context) }, via)
            }
        } catch (e: Exception) {
            return UpdateResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}