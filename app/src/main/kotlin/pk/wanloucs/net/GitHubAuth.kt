package pk.wanloucs.net

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** 登录成功后拿到的最小账号信息，只用于界面上显示「已登录为谁」。 */
data class GitHubAccount(val login: String, val name: String, val publicRepos: Int) {

    /** 有昵称就带上昵称，没有就只显示用户名。 */
    val display: String
        get() = if (name.isBlank()) login else "$name (@$login)"
}

/**
 * Device Flow 第一步拿到的东西。
 *
 * [userCode] 是给用户看的 8 位码（形如 `WDJB-MJHT`），[verifyUrl] 是让用户去输码的网页。
 * [intervalSec] 是 GitHub 要求的轮询间隔 —— 必须遵守，轮询太快会被 `slow_down` 惩罚。
 */
data class DeviceLogin(
    val deviceCode: String,
    val userCode: String,
    val verifyUrl: String,
    val expiresInSec: Int,
    val intervalSec: Int
)

/**
 * GitHub 登录（OAuth **Device Flow**）。
 *
 * ## 为什么是 Device Flow，而不是「网页授权」或「自己填令牌」
 *
 * 在纯客户端 App 里，OAuth 授权码流程那一步换令牌必须带 `client_secret`；
 * 一旦塞进 APK，等于把密钥公开贴在安装包里 —— 这条红线不能碰。
 *
 * Device Flow 是 GitHub 官方为「没有浏览器、没有服务端」的客户端准备的：
 *
 *  1. App 用**公开的** `client_id` 向 `github.com/login/device/code` 要一个设备码；
 *  2. 用户在任何设备的浏览器里打开 `github.com/login/device`，输入 8 位码并确认；
 *  3. App 带着设备码轮询 `github.com/login/oauth/access_token`，直到拿到令牌。
 *
 * **全程没有 client_secret，也没有 WebView、没有回调 scheme**，与本项目「零第三方库、
 * 不放任何密钥」的约定完全一致。`client_id` 是公开信息（GitHub 文档明说可以放进
 * 客户端源码），所以硬编码或让用户自己填都可以。
 *
 * 仍然保留「手动贴令牌」作为备用路径：没注册 OAuth App、或者只想用细粒度令牌时，
 * 用户依旧能自己生成一个 PAT 贴进来，那条路一个请求都不用多发。
 *
 * ## 边界
 *
 * 请求的 scope 只有 `read:user` —— 只为「知道你是谁」，不含任何写权限。
 * 令牌存在应用私有 SharedPreferences（`/data/data/<包名>/shared_prefs/github.xml`），
 * 不上传到任何地方，只在验证身份时发给 `api.github.com` 一次。退出登录会就地清空
 * 令牌与用户名，但保留用户填过的 `client_id`（那是公开值，重填一遍纯属折腾）。
 */
object GitHubAuth {

    private const val PREFS = "github"
    private const val KEY_TOKEN = "token"
    private const val KEY_LOGIN = "login"
    private const val KEY_NAME = "name"
    private const val KEY_CLIENT_ID = "oauth_client_id"

    private const val API_USER = "https://api.github.com/user"
    private const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    private const val TOKEN_URL = "https://github.com/login/oauth/access_token"

    /** 只要「知道你是谁」就够，绝不申请写权限。 */
    const val OAUTH_SCOPE = "read:user"

    private const val USER_AGENT = "wanloucs-app"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 轮询间隔的下限/上限，防止设备码里写个 0 把 GitHub 打爆。 */
    private const val MIN_INTERVAL_SEC = 1
    private const val MAX_INTERVAL_SEC = 60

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

    /** 用户填过的 OAuth App Client ID；没填过为空串。这是公开值，不是密钥。 */
    fun clientId(context: Context): String =
        prefs(context).getString(KEY_CLIENT_ID, "").orEmpty().trim()

    fun saveClientId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_CLIENT_ID, id.trim()).apply()
    }

    /** 保存登录结果。 */
    fun save(context: Context, token: String, account: GitHubAccount) {
        prefs(context).edit()
            .putString(KEY_TOKEN, token.trim())
            .putString(KEY_LOGIN, account.login)
            .putString(KEY_NAME, account.name)
            .apply()
    }

    /**
     * 退出登录：令牌与缓存的用户名一起删掉，不留残余。
     *
     * 这里用 `remove` 而不是 `clear`，是为了把 `client_id` 留下 —— 它是公开的、
     * 也是用户手动填过的，退出登录没理由逼人家再填一次。
     */
    fun logout(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LOGIN)
            .remove(KEY_NAME)
            .apply()
    }

    // ------------------------------------------------------------ Device Flow

    /**
     * 第一步：拿设备码与用户码。
     *
     * 失败抛 [IOException]，message 是给用户看的中文原因。
     */
    suspend fun startDeviceLogin(clientId: String): DeviceLogin = withContext(Dispatchers.IO) {
        val id = clientId.trim()
        if (id.length < 10) throw IOException("Client ID 看起来不对，应该是一串 20 位左右的字符")
        if (id.any { it.isWhitespace() }) throw IOException("Client ID 里不能有空格")

        val body = postForm(
            DEVICE_CODE_URL,
            mapOf("client_id" to id, "scope" to OAUTH_SCOPE)
        )
        val json = parse(body)

        if (json.has("error")) throw IOException(reasonOfError(json))

        val device = json.optString("device_code").trim()
        val userCode = json.optString("user_code").trim()
        val verify = json.optString("verification_uri").trim().ifEmpty {
            "https://github.com/login/device"
        }
        if (device.isEmpty() || userCode.isEmpty()) {
            throw IOException("GitHub 没有返回完整的授权信息")
        }

        DeviceLogin(
            deviceCode = device,
            userCode = userCode,
            verifyUrl = verify,
            expiresInSec = json.optInt("expires_in", 900).coerceIn(60, 3_600),
            intervalSec = json.optInt("interval", 5).coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC)
        )
    }

    /**
     * 第二步：轮询换令牌。用户确认后才会返回。
     *
     * 协程被取消（页面关掉、用户点了取消）时 [delay] 会抛 `CancellationException`，
     * 直接往上抛，让调用方的 `lifecycleScope` 正常收尾。
     */
    suspend fun awaitToken(clientId: String, start: DeviceLogin): String =
        withContext(Dispatchers.IO) {
            var interval = start.intervalSec.coerceIn(MIN_INTERVAL_SEC, MAX_INTERVAL_SEC)
            val deadline = System.currentTimeMillis() + start.expiresInSec * 1_000L

            while (true) {
                if (System.currentTimeMillis() > deadline) {
                    throw IOException("授权码已过期，请重新点一次登录")
                }
                delay(interval * 1_000L)

                val body = postForm(
                    TOKEN_URL,
                    mapOf(
                        "client_id" to clientId.trim(),
                        "device_code" to start.deviceCode,
                        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"
                    )
                )
                val json = parse(body)

                val token = json.optString("access_token").trim()
                if (token.isNotEmpty()) return@withContext token

                when (json.optString("error").trim()) {
                    // 用户还没在网页上确认，继续等
                    "authorization_pending" -> Unit

                    // 轮询太快了，GitHub 要求放慢；按规范每次加 5 秒
                    "slow_down" -> interval += 5

                    "expired_token" -> throw IOException("授权码已过期，请重新点一次登录")
                    "access_denied" -> throw IOException("你在授权页点了取消")
                    "device_flow_disabled" ->
                        throw IOException("这个 OAuth App 没开启 Device Flow，请到它的设置里勾选 Enable Device Flow")

                    "incorrect_client_credentials" -> throw IOException("Client ID 不对，GitHub 不认")
                    "unsupported_grant_type" -> throw IOException("GitHub 不认识这个授权类型")
                    else -> {
                        val err = json.optString("error").trim()
                        throw IOException(if (err.isEmpty()) "GitHub 没有返回令牌" else "授权失败：$err")
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            ""
        }

    // ------------------------------------------------------------ 验证身份

    /**
     * 用令牌换一次账号信息，成功即视为登录成功。
     *
     * Device Flow 拿到的令牌和用户手动贴的 PAT 走的是同一个验证入口。
     * 失败一律抛 [IOException]，message 是给人看的中文原因（HTTP 401 单独区分开，
     * 因为「令牌错了」和「网断了」对用户来说是完全不同的两件事）。
     */
    suspend fun verify(rawToken: String): GitHubAccount = withContext(Dispatchers.IO) {
        val token = rawToken.trim()
        if (token.isEmpty()) throw IOException("令牌是空的")
        if (!looksLikeToken(token)) {
            throw IOException("看起来不像 GitHub 令牌，通常以 ghp_ 或 github_oauth_ 开头")
        }

        var conn: HttpsURLConnection? = null
        try {
            val c = (URL(API_USER).openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/vnd.github+json")
                // GitHub API 强制要求 User-Agent，缺了直接 403
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Cache-Control", "no-cache")
            }
            conn = c

            val code = c.responseCode
            when {
                code == HttpURLConnection.HTTP_UNAUTHORIZED ->
                    throw IOException("令牌无效或已过期（HTTP 401）")

                code == HttpURLConnection.HTTP_FORBIDDEN ->
                    throw IOException("被 GitHub 拒绝（HTTP 403），可能是请求太频繁")

                code !in 200..299 -> throw IOException("GitHub 返回 HTTP $code")
            }

            val body = c.inputStream.bufferedReader().use { it.readText() }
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

    // ------------------------------------------------------------ 内部

    /** POST 一个表单，返回响应体文本（GitHub 在 `Accept: application/json` 下回 JSON）。 */
    private fun postForm(rawUrl: String, fields: Map<String, String>): String {
        val payload = fields.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }.toByteArray(Charsets.UTF_8)

        var conn: HttpsURLConnection? = null
        try {
            val c = (URL(rawUrl).openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Cache-Control", "no-cache")
            }
            conn = c

            c.setFixedLengthStreamingMode(payload.size)
            c.outputStream.use { it.write(payload) }

            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && text.isBlank()) throw IOException("GitHub 返回 HTTP $code")
            return text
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

    private fun parse(body: String): JSONObject = try {
        JSONObject(body)
    } catch (e: Exception) {
        throw IOException("GitHub 返回的内容看不懂：${body.take(80)}")
    }

    /** 把 GitHub 的 `error` / `error_description` 翻成人话。 */
    private fun reasonOfError(json: JSONObject): String {
        val code = json.optString("error").trim()
        val desc = json.optString("error_description").trim()
        val friendly = when (code) {
            "device_flow_disabled" -> "这个 OAuth App 没开启 Device Flow，请到它的设置里勾选 Enable Device Flow"
            "incorrect_client_credentials" -> "Client ID 不对，GitHub 不认"
            "unauthorized_client" -> "这个 OAuth App 不允许使用 Device Flow"
            "access_denied" -> "授权被拒绝了"
            "unsupported_grant_type" -> "GitHub 不认识这个授权类型"
            else -> ""
        }
        return when {
            friendly.isNotEmpty() -> friendly
            desc.isNotEmpty() -> "$desc（$code）"
            code.isNotEmpty() -> "GitHub 返回错误：$code"
            else -> "GitHub 返回了无法识别的结果"
        }
    }

    /**
     * 只做形态检查，不代替服务端验证。
     *
     * 认这几种前缀：`ghp_`（经典 PAT）、`github_pat_`（细粒度 PAT）、`gho_`（OAuth，
     * Device Flow 拿到的就是这种）、`ghu_`/`ghs_`（App 用户/服务令牌）。
     * 形态不对就不发请求，省得白跑一趟还把令牌发出去。
     */
    private fun looksLikeToken(token: String): Boolean {
        val lower = token.lowercase(Locale.US)
        val prefixes = listOf("ghp_", "github_pat_", "gho_", "ghu_", "ghs_")
        return prefixes.any { lower.startsWith(it) } && token.length >= 20
    }
}
