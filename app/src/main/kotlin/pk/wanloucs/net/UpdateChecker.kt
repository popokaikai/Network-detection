package pk.wanloucs.net

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 更新检查的结果。 */
sealed class UpdateResult {

    /**
     * 有新版本可用。
     *
     * [via] 是这次**真正**查到数据的线路；[switched] 为 true 表示它不是用户选的那条
     * （选中线路失败后才换过来的），界面必须把这件事说出来。
     */
    data class Available(
        val latestVersion: String,
        val notes: String,
        val downloadUrl: String?,
        val via: String,
        val switched: Boolean = false,
        /** 清单里声明的整包 SHA-256，小写十六进制；没声明就是 null。 */
        val sha256: String? = null
    ) : UpdateResult()

    /** 已是最新版本。 */
    data class UpToDate(
        val latestVersion: String,
        val via: String,
        val switched: Boolean = false
    ) : UpdateResult()

    /** 检查失败（两条线路都不通、清单格式错等）。 */
    data class Failed(val reason: String) : UpdateResult()
}

/**
 * 轻量更新检查，**两条线路并发探测**。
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
 *       "sha256": "5a5ac545…",        // 可选，给了就校验下载到的包
 *       "notes": "修复若干问题"
 *     }
 *
 * ## 并发 + 优先，但仍然「不静默」
 *
 * 两条线路同时发请求，**选中的那条优先**：
 *
 *  - 选中的成功：直接用它的结果，另一条立刻取消 —— 用户等的是最短时间，不是最长；
 *  - 选中的失败：另一条要是已经回来了就直接用，并把 [UpdateResult.Available.switched]
 *    置为 true，界面写明「已自动改走 XX」。
 *
 * 这一点和旧实现的区别只在速度：旧实现是「选中的那条慢慢超时 8 秒之后才报错」，
 * 现在同样的失败 8 秒内已经知道答案了。而「结果到底来自哪条线路」这件事仍然对用户
 * 完全透明，不会出现「界面写着 Gitee、实际查的是 GitHub」那种对不上账的情况。
 *
 * 默认 Gitee：国内访问 `raw.githubusercontent.com` 经常超时甚至完全不通，
 * 而 Gitee 基本秒回。
 */
object UpdateChecker {

    /**
     * 内置线路。
     *
     * [url] 里的分支名必须与仓库默认分支一致，两个仓库现在都是 `main`。
     *
     * 历史教训：Gitee 这条曾经写的是 `raw/master`，而 Gitee 仓库的默认分支
     * 是 `main`，于是该线路永远 404，「检查更新」只剩 GitHub 一条路可走；
     * 而 `raw.githubusercontent.com` 在国内又经常不通，结果就是两条全挂、
     * 表现为「发版了但应用里检测不到更新」。改分支名时务必同步这里。
     */
    enum class Route(val label: String, val url: String) {
        GITEE("Gitee", "https://gitee.com/popokaikai/network-detection/raw/main/docs/update.json"),
        GITHUB("GitHub", "https://raw.githubusercontent.com/popokaikai/network-detection/main/docs/update.json");
    }

    private const val PREFS = "update"

    /** 设置页选中的线路名，存枚举的 [Route.name]。 */
    private const val KEY_ROUTE = "route"

    /**
     * 超时从 8s/8s 收到 5s/6s。
     *
     * 并发之后超时只影响「要多快才能确定这条路不通」，而清单只有一个几百米的小 JSON，
     * 5 秒连不上基本就是真连不上 —— 旧值 8 秒纯属让用户多干等 3 秒。
     */
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 6_000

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
     * 并发探测两条线路，优先返回选中那条的结果。
     *
     * 版本比较优先用 versionCode（单调递增，最可靠）；清单里没给时才退回语义化版本比较，
     * 再不行才只判断「是否相同」—— 层层退让，避免误报。
     */
    suspend fun check(context: Context): UpdateResult = withContext(Dispatchers.IO) {
        val preferred = selectedRoute(context)
        val backup = otherRoute(preferred)

        coroutineScope {
            val first = async { checkOne(context, preferred.url, preferred.label) }
            val second = async { checkOne(context, backup.url, backup.label) }

            val primary = first.await()
            if (primary !is UpdateResult.Failed) {
                // 已经有答案了，另一条不必再等
                second.cancelAndJoin()
                return@coroutineScope primary
            }

            // 选中的那条失败了：看另一条的结果（它在同一时刻就发出去了，通常已经回来）
            val fallback = second.await()
            if (fallback is UpdateResult.Failed) {
                UpdateResult.Failed(
                    "${preferred.label}：${primary.reason}；${backup.label}：${fallback.reason}"
                )
            } else {
                markSwitched(fallback)
            }
        }
    }

    /** 把「不是用户选的那条查到的」标出来，界面据此提示已自动切换。 */
    private fun markSwitched(result: UpdateResult): UpdateResult = when (result) {
        is UpdateResult.Available -> result.copy(switched = true)
        is UpdateResult.UpToDate -> result.copy(switched = true)
        is UpdateResult.Failed -> result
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
            val sha256 = json.optString("sha256").trim()
                .takeIf { it.length == 64 && it.all { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' } }
                ?.lowercase()

            if (latestName.isBlank() && latestCode <= 0) {
                return UpdateResult.Failed("清单缺少 versionName / versionCode")
            }

            val localCode = currentVersionCode(context)
            val localName = currentVersionName(context)
            val newer = when {
                // 有了 versionCode 就用它，最可靠
                latestCode > 0 && localCode > 0 -> latestCode > localCode
                // 只有名字：能解析成 x.y.z 就按语义化比较，否则退回「是否相同」
                latestName.isNotBlank() -> compareVersions(latestName, localName) > 0
                else -> false
            }

            return if (newer) {
                UpdateResult.Available(
                    latestVersion = latestName.ifBlank { latestCode.toString() },
                    notes = notes,
                    downloadUrl = downloadUrl,
                    via = via,
                    sha256 = sha256
                )
            } else {
                UpdateResult.UpToDate(latestName.ifBlank { localName }, via)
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

    /**
     * 语义化版本比较：把 `1.2.3-beta` 拆成数值段逐个比，返回正数表示 [a] 更新。
     *
     * 只在没有 versionCode 时兜底用。规则刻意简单：
     *
     *  - 忽略前缀 `v`；
     *  - 按 `.` `-` `+` 切开，非数字段（beta、rc 之类）当 0；
     *  - 段数不同时，缺的那段当 0（`1.2` == `1.2.0`）。
     *
     * 不做预发布版的优先级推断（`1.0.0-rc1` 不一定小于 `1.0.0`），那种场景本来就该用
     * versionCode 表达，猜错了会误报「有新版本」。
     */
    private fun compareVersions(a: String, b: String): Int {
        fun parts(raw: String): List<Int> =
            raw.trim().removePrefix("v").split('.', '-', '+').map { it.trim().toIntOrNull() ?: 0 }

        val left = parts(a)
        val right = parts(b)
        for (index in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(index) { 0 }
            val r = right.getOrElse(index) { 0 }
            if (l != r) return if (l > r) 1 else -1
        }
        return 0
    }
}