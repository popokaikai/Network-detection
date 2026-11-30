package pk.wanloucs.net

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** 登录成功后拿到的最小账号信息，只用于界面上显示「已登录为谁」。 */
data class GitHubAccount(val login: String, val name: String, val publicRepos: Int) {

    /** 有昵称就带上昵称，没有就只显示用户名。 */
    val display: String
        get() = if (name.isBlank()) login else "$name (@$login)"
}

/**
 * GitHub 登录（Personal Access Token 方式）。
 *
 * ## 为什么是令牌而不是「点一下用 GitHub 授权」
 *
 * OAuth 网页授权必须有一个注册过的 OAuth App，并且要带 `client_id`；授权码换令牌那一步
 * 如果放在客户端，`client_secret` 就跟着进了 APK —— 那等于把密钥公开贴在仓库里。
 * 只剩两条干净的路：**PKCE 的 Device Flow**（仍需要一个 client_id），或者让用户自己
 * 生成一个细粒度令牌贴进来。后者不需要任何后端、不需要密钥、权限可自选，本项目选它。
 *
 * 令牌存在应用私有 SharedPreferences 里（`/data/data/<包名>/shared_prefs/github.xml`），
 * 不上传到任何地方，只在验证身份时发给 `api.github.com` 一次。退出登录会就地清空。
 *
 * ## 边界
 *
 * 登录本身只用来「确认你是哪个 GitHub 账号」。这个 App 没有任何服务端，
 * 所以不存在「云端同步」之类会用到令牌的地方。
 */
object GitHubAuth {

    private const val PREFS = "github"
    private const val KEY_TOKEN = "token"
    private const val KEY_LOGIN = "login"
    private const val KEY_NAME = "name"

    private const val API_USER = "https://api.github.com/user"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 已保存的令牌；未登录为 null。 */
    fun token(context: Context): String? =
        prefs(context).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun isLoggedIn(context: Context): Boolean = token(context) != null

    /** 上次登录成功的用户名（离线也能显示）。 */
    fun savedLogin(context: Context): String? =
        prefs(context).getString(KEY_LOGIN, null)?.takeIf { it.isNotBlank() }

    fun savedName(context: Context): String? =
        prefs(context).getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }

    /** 保存登录结果。 */
    fun save(context: Context, token: String, account: GitHubAccount) {
        prefs(context).edit()
            .putString(KEY_TOKEN, token.trim())
            .putString(KEY_LOGIN, account.login)
            .putString(KEY_NAME, account.name)
            .apply()
    }

    /** 退出登录：令牌与缓存的用户名一起删掉，不留残余。 */
    fun logout(context: Context) {
        prefs(context).edit().clear().apply()
    }

    /**
     * 用令牌换一次账号信息，成功即视为登录成功。
     *
     * 失败一律抛 [IOException]，message 是给人看的中文原因（HTTP 401 单独区分开，
     * 因为「令牌错了」和「网断了」对用户来说是完全不同的两件事）。
     */
    suspend fun verify(rawToken: String): GitHubAccount = withContext(Dispatchers.IO) {
        val token = rawToken.trim()
        if (token.isEmpty()) throw IOException("令牌是空的")
        if (!looksLikeToken(token)) {
            throw IOException("看起来不像 GitHub 令牌，通常以 ghp_ 或 github_pat_ 开头")
        }

        var conn: HttpsURLConnection? = null
        try {
            conn = (URL(API_USER).openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
                // GitHub API 强制要求 User-Agent，缺了直接 403
                setRequestProperty("User-Agent", "wanloucs-app")
                setRequestProperty("Cache-Control", "no-cache")
            }

            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_UNAUTHORIZED ->
                    throw IOException("令牌无效或已过期（HTTP 401）")

                code == HttpURLConnection.HTTP_FORBIDDEN ->
                    throw IOException("被 GitHub 拒绝（HTTP 403），可能是请求太频繁")

                code !in 200..299 -> throw IOException("GitHub 返回 HTTP $code")
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val login = json.optString("login").trim()
            if (login.isBlank()) throw IOException("GitHub 返回的账号信息里没有用户名")
            GitHubAccount(
                login = login,
                name = json.optString("name").trim(),
                publicRepos = json.optInt("public_repos", 0)
            )
        } catch (e: SocketTimeoutException) {
            throw IOException("连接 GitHub 超时，检查一下网络")
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message ?: e.javaClass.simpleName)
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /**
     * 只做形态检查，不代替服务端验证。
     *
     * 认这几种前缀：`ghp_`（经典）、`github_pat_`（细粒度）、`gho_`（OAuth）、
     * `ghu_`/`ghs_`（App 用户/服务令牌）。形态不对就不发请求，省得白跑一趟还把令牌发出去。
     */
    private fun looksLikeToken(token: String): Boolean {
        val lower = token.lowercase(Locale.US)
        val prefixes = listOf("ghp_", "github_pat_", "gho_", "ghu_", "ghs_")
        return prefixes.any { lower.startsWith(it) } && token.length >= 20
    }
}