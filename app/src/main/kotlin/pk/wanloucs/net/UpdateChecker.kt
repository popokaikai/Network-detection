package pk.wanloucs.net

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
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

    /** 检查失败（选中的那条不通、清单格式错等）。 */
    data class Failed(val reason: String) : UpdateResult()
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
 * 同一份清单同时放在 GitHub 与 Gitee，设置页里**二选一**：走 Gitee 还是走 GitHub。
 *
 * 选中的那条不通时**不会偷偷换另一条**。理由：换了之后界面上显示的版本号来自
 * 另一个仓库，用户以为自己看的是 Gitee，其实查的是 GitHub，出问题时完全对不上账。
 * 所以宁可直白地说「Gitee 连不上，切到 GitHub 再试」，也不做静默回退。
 *
 * 默认 Gitee：国内访问 `raw.githubusercontent.com` 经常超时甚至完全不通，
 * 而 Gitee 基本秒回。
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
    }

    private const val PREFS = "update"

    /** 设置页选中的线路名，存枚举的 [Route.name]。 */
    private const val KEY_ROUTE = "route"

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 读设置页选中的线路；没选过（或存的值已经不认识了）就回到默认的 Gitee。 */
    fun selectedRoute(context: Context): Route {
        val saved = prefs(context).getString(KEY_ROUTE, null)
        return Route.entries.firstOrNull { it.name == saved } ?: Route.GITEE
    }

    /** 保存选中的线路。只写偏好，不触发任何网络请求。 */
    fun setSelectedRoute(context: Context, route: Route) {
        if (selectedRoute(context) == route) return
        prefs(context).edit().putString(KEY_ROUTE, route.name).apply()
    }

    /** 另一条线路，只用于「这条不通、建议切换」的提示文案。 */
    fun otherRoute(route: Route): Route =
        if (route == Route.GITEE) Route.GITHUB else Route.GITEE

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
        // 只走设置页选中的那条，不通就直说，不偷偷换源
        val route = selectedRoute(context)
        checkOne(context, route.url, route.label)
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