package pk.wanloucs.net

import android.content.Context
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** 登录成功后拿到的最小账号信息，只用于界面上显示「已登录为谁」。 */
data class GitHubAccount(val login: String, val name: String, val publicRepos: Int) {

    /** 有昵称就带上昵称，没有就只显示用户名。 */
    val display: String
        get() = if (name.isBlank()) login else "$name (@$login)"
}

/**
 * 浏览器授权回调的解析结果。
 *
 * 三种情况必须分开：[Denied] 是用户自己按了「取消」，要原样告诉他；[Invalid] 是
 * 回调本身不可信（state 对不上、缺 code），属于异常路径，不该冒充成「你取消了」。
 */
sealed class AuthCallback {

    /** 拿到了授权码，可以拿去换令牌。 */
    data class Code(val code: String) : AuthCallback()

    /** 用户在授权页点了取消，或者拒绝了某个 scope。 */
    data class Denied(val reason: String) : AuthCallback()

    /** state 对不上或参数缺失：可能是伪造的回调，一律丢弃。 */
    data class Invalid(val reason: String) : AuthCallback()
}

/**
 * GitHub 登录（OAuth **授权码 + PKCE**，跳系统浏览器）。
 *
 * ## 流程
 *
 *  1. 应用生成 `code_verifier` 与它的 SHA-256（base64url）= `code_challenge`，
 *     连同随机 `state` 一起拼成 authorize 地址；
 *  2. 用系统浏览器打开 `github.com/login/oauth/authorize?...`，用户在网页上登录并授权；
 *  3. GitHub 重定向到 `wanloucs://oauth/github/callback?code=...&state=...`，
 *     由 [pk.wanloucs.OAuthCallbackActivity] 接住；
 *  4. 应用拿 `code` + `code_verifier`（+ 内置 client_secret）去
 *     `login/oauth/access_token` 换令牌。
 *
 * ## 关于 client_secret
 *
 * 这里要说清楚一件事：**GitHub 的 OAuth App 不接受纯 PKCE 的公共客户端**。
 * 官方文档里换令牌那一步 `client_secret` 明确标为 Required，`code_verifier`
 * 只是 “Strongly recommended”，也就是说 PKCE 在 GitHub 这边是**加固**手段，
 * 不是**替代**密钥的手段。所以本方案两样都发：
 *
 *  - `code_verifier` 保住 PKCE 的好处（授权码即使被别的应用截获，没有 verifier
 *    也换不出令牌，而 verifier 只活在本机 SharedPreferences 里，用过即删）；
 *  - `client_secret` 由 [DEFAULT_CLIENT_SECRET] 内置，满足 GitHub 的硬性要求。
 *
 * 密钥写在安装包里确实不算真正的秘密（能反编译拿到），但它能做的事被 scope
 * 限死在 `read:user`，最坏情况也只是别人冒名登录读取某个用户自己的昵称 ——
 * 对这类单机小工具是可以接受的取舍。想彻底避免，就得自建后端中转，那是另一套
 * 复杂度，本项目不做。
 *
 * `state` 用来防伪造回调 —— 别的应用也能拉起这个 scheme，但拿不出同一个 state。
 *
 * ## 边界
 *
 * 请求的 scope 只有 `read:user` —— 只为「知道你是谁」，不含任何写权限。
 * 令牌存在应用私有 SharedPreferences（`/data/data/<包名>/shared_prefs/github.xml`），
 * 不上传到任何地方，只在验证身份时发给 `api.github.com` 一次。退出登录会就地清空
 * 令牌与用户名，但保留用户填过的 `client_id`（那是公开值，重填一遍纯属折腾）。
 *
 * 仍然保留「手动贴令牌」作为备用路径：没注册 OAuth App、或者只想用细粒度令牌时，
 * 用户依旧能自己生成一个 PAT 贴进来，那条路一个请求都不用多发。
 */
object GitHubAuth {

    private const val PREFS = "github"
    private const val KEY_TOKEN = "token"
    private const val KEY_LOGIN = "login"
    private const val KEY_NAME = "name"
    private const val KEY_CLIENT_ID = "oauth_client_id"
    private const val KEY_VERIFIER = "pkce_verifier"
    private const val KEY_STATE = "pkce_state"

    private const val API_USER = "https://api.github.com/user"
    private const val AUTHORIZE_URL = "https://github.com/login/oauth/authorize"
    private const val TOKEN_URL = "https://github.com/login/oauth/access_token"

    /**
     * 回调地址。
     *
     * 必须与 OAuth App 里登记的 **Authorization callback URL** 一字不差，
     * 否则 GitHub 会在授权页直接报 redirect_uri 不匹配。
     */
    const val REDIRECT_URI = "wanloucs://oauth/github/callback"

    /**
     * 内置的 OAuth App Client ID。
     *
     * Client ID 是 OAuth App 里唯一**可以公开**的东西（没有它配对的 client_secret
     * 什么也做不了），VS Code、GitHub CLI 这类客户端都把自己的 client_id 直接写进
     * 安装包。内置下来，终端用户点「登录 GitHub」就直接进授权页，既看不到、也不需要
     * 填任何 ID。
     *
     * 留空表示「这个构建没有内置」：此时会退回「让用户填一次」的行为，
     * 只有从源码自行编译、又不改代码的人才会走到那条路。
     */
    const val DEFAULT_CLIENT_ID = "Ov23lipIsRcSvpu1Uiqj"

    /**
     * 内置的 OAuth App Client Secret。
     *
     * GitHub 换令牌那一步把 `client_secret` 标成 Required，纯 PKCE 换不出令牌，
     * 所以只能一起内置。它不是「能公开的值」，但在这个应用里能做的事只有
     * `read:user`，泄露的代价可控 —— 详细论证见类头注释。
     *
     * 与 [DEFAULT_CLIENT_ID] 一样，留空表示这个构建没内置。
     */
    const val DEFAULT_CLIENT_SECRET = "6e91d9fe4d56b00e73e28df390c871aee69739a3"

    /** 只要「知道你是谁」就够，绝不申请写权限。 */
    const val OAUTH_SCOPE = "read:user"

    private const val USER_AGENT = "wanloucs-app"

    /**
     * 超时给得比较宽：github.com 在国内是间歇性连不通的，20 秒通常能等到它通。
     *
     * 10 秒/15 秒那套在国内实测会出现「浏览器里能开、应用里超时」的随机失败。
     */
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 25_000

    /**
     * 连接阶段失败的重试次数。
     *
     * 只重试「还没连上」的情况 —— 那时请求根本没发出去，重试是安全的；
     * 一旦已经发出去、卡在读响应上，就不重试了（授权码可能已经被服务端消费，
     * 再发一次只会拿到 `bad_verification_code`，反而更难解释）。
     */
    private const val RETRY_ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 800L

    /** PKCE 规定 verifier 长度 43–128；state 32 位足够抗猜。 */
    private const val VERIFIER_LEN = 64
    private const val STATE_LEN = 32

    /** base64url 无换行、无填充 —— PKCE 与 query 参数都要求这种形态。 */
    private const val BASE64_FLAGS = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING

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

    /**
     * 实际使用的 Client ID。
     *
     * 内置值优先：发行版里 [DEFAULT_CLIENT_ID] 一定非空，所以本机以前存过的旧值
     * （比如换过 OAuth App）不会再干扰登录，用户也永远看不到「填 Client ID」这一步。
     * 只有内置为空（源码自编译）时才读本地保存的值。
     */
    fun clientId(context: Context): String =
        if (DEFAULT_CLIENT_ID.isNotBlank()) {
            DEFAULT_CLIENT_ID
        } else {
            prefs(context).getString(KEY_CLIENT_ID, "").orEmpty().trim()
        }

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
     * 退出登录：令牌、缓存的用户名、以及这次没走完的 PKCE 参数一起删掉。
     *
     * 这里用 `remove` 而不是 `clear`，是为了把 `client_id` 留下 —— 它是公开的、
     * 也是用户手动填过的，退出登录没理由逼人家再填一次。
     */
    fun logout(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LOGIN)
            .remove(KEY_NAME)
            .remove(KEY_VERIFIER)
            .remove(KEY_STATE)
            .apply()
    }

    // ------------------------------------------------------------ 授权码 + PKCE

    /**
     * 第一步：生成 PKCE 参数与 state，返回可以直接丢给浏览器的 authorize 地址。
     *
     * verifier / state 存进 SharedPreferences 而不是内存：授权在浏览器里完成，
     * 中途应用可能被杀掉再重建，回到回调时仍要能校验。
     *
     * @throws IOException Client ID 明显不对时。
     */
    fun beginAuthorize(context: Context, clientId: String): String {
        val id = clientId.trim()
        if (id.length < 10) throw IOException("Client ID 看起来不对，应该是一串 20 位左右的字符")
        if (id.any { it.isWhitespace() }) throw IOException("Client ID 里不能有空格")

        val verifier = randomToken(VERIFIER_LEN)
        val challenge = sha256Base64Url(verifier)
        val state = randomToken(STATE_LEN)

        prefs(context).edit()
            .putString(KEY_VERIFIER, verifier)
            .putString(KEY_STATE, state)
            .apply()

        return AUTHORIZE_URL +
            "?client_id=" + enc(id) +
            "&redirect_uri=" + enc(REDIRECT_URI) +
            "&scope=" + enc(OAUTH_SCOPE) +
            "&state=" + enc(state) +
            "&code_challenge=" + enc(challenge) +
            "&code_challenge_method=S256"
    }

    /**
     * 第二步：解析浏览器送回来的回调。
     *
     * state 对不上就整条作废 —— 别的应用也能拉起 `wanloucs://` 这个 scheme，
     * 但拿不到本机这次生成的 state。
     */
    fun takeCallback(context: Context, uri: Uri?): AuthCallback {
        if (uri == null) return AuthCallback.Invalid("没有收到 GitHub 的回调参数")

        val savedState = prefs(context).getString(KEY_STATE, "").orEmpty()
        val state = uri.getQueryParameter("state").orEmpty()
        if (savedState.isEmpty() || state != savedState) {
            clearPending(context)
            return AuthCallback.Invalid("这次登录不是本机发起的（state 不匹配）")
        }

        val error = uri.getQueryParameter("error").orEmpty()
        if (error.isNotEmpty()) {
            clearPending(context)
            val desc = uri.getQueryParameter("error_description").orEmpty()
            return AuthCallback.Denied(
                when {
                    error == "access_denied" -> "你在授权页取消了授权"
                    desc.isNotEmpty() -> desc
                    else -> "授权失败：$error"
                }
            )
        }

        val code = uri.getQueryParameter("code").orEmpty()
        if (code.isEmpty()) {
            clearPending(context)
            return AuthCallback.Invalid("GitHub 没有返回授权码")
        }
        return AuthCallback.Code(code)
    }

    /**
     * 第三步：用授权码换令牌。
     *
     * 按 GitHub 文档的硬性要求，除了 `code` / `code_verifier` 之外还必须带
     * `client_secret` —— 纯 PKCE 会被回 `incorrect_client_credentials`。
     * 密钥来自 [DEFAULT_CLIENT_SECRET]（内置），用户不需要知道它的存在。
     *
     * @throws IOException message 是给用户看的中文原因。
     */
    suspend fun exchangeToken(context: Context, clientId: String, code: String): String =
        withContext(Dispatchers.IO) {
            val id = clientId.trim()
            if (id.isEmpty()) throw IOException("还没有填 OAuth App 的 Client ID")
            val verifier = prefs(context).getString(KEY_VERIFIER, "").orEmpty()
            if (verifier.isEmpty()) throw IOException("这次授权已经失效，请重新点一次登录")

            val fields = linkedMapOf(
                "client_id" to id,
                "code" to code,
                "redirect_uri" to REDIRECT_URI,
                "code_verifier" to verifier
            )
            // 内置 secret 为空（源码自编译且没填）时不发这个字段，让 GitHub 自己报错，
            // 比在本地猜一个「缺密钥」的提示更容易查到真实原因。
            if (DEFAULT_CLIENT_SECRET.isNotBlank()) {
                fields["client_secret"] = DEFAULT_CLIENT_SECRET
            }

            val body = postForm(TOKEN_URL, fields)
            val json = parse(body)

            if (json.optString("error").trim().isNotEmpty()) throw IOException(reasonOfError(json))

            val token = json.optString("access_token").trim()
            if (token.isEmpty()) throw IOException("GitHub 没有返回令牌")


            // 换完就把 verifier 清掉：它是一次性的，留着只是多一份可被读走的东西
            clearPending(context)
            token
        }

    /** 这次授权是否还没走完（即还在等浏览器把授权码交回来）。 */
    fun hasPending(context: Context): Boolean {
        val state = prefs(context).getString(KEY_STATE, "").orEmpty()
        val verifier = prefs(context).getString(KEY_VERIFIER, "").orEmpty()
        return state.isNotEmpty() && verifier.isNotEmpty()
    }

    /** 丢掉这次没走完的 PKCE 参数。 */
    fun clearPending(context: Context) {
        prefs(context).edit()
            .remove(KEY_VERIFIER)
            .remove(KEY_STATE)
            .apply()
    }

    // ------------------------------------------------------------ 验证身份

    /**
     * 用令牌换一次账号信息，成功即视为登录成功。
     *
     * 浏览器授权拿到的令牌和用户手动贴的 PAT 走的是同一个验证入口。
     * 失败一律抛 [IOException]，message 是给人看的中文原因（HTTP 401 单独区分开，
     * 因为「令牌错了」和「网断了」对用户来说是完全不同的两件事）。
     */
    suspend fun verify(rawToken: String): GitHubAccount = withContext(Dispatchers.IO) {
        val token = rawToken.trim()
        if (token.isEmpty()) throw IOException("令牌是空的")
        if (!looksLikeToken(token)) {
            throw IOException("看起来不像 GitHub 令牌，通常以 ghp_ 或 gho_ 开头")
        }

        // withContext 的 lambda 不是 inline 的，这里不能用裸 return；
        // 这个 try 是整个 lambda 的最后一个表达式，值自然就是返回值。
        try {
            withRetry { fetchAccount(token) }
        } catch (e: SocketTimeoutException) {
            throw IOException(timeoutHint(e))
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message ?: e.javaClass.simpleName)
        }
    }

    /** [verify] 的单次尝试；重试由 [withRetry] 负责。 */
    private fun fetchAccount(token: String): GitHubAccount {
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
            return GitHubAccount(
                login = login,
                name = json.optString("name").trim(),
                publicRepos = json.optInt("public_repos", 0)
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    // ------------------------------------------------------------ 内部

    /** 随机 base64url 串，用作 code_verifier / state。 */
    private fun randomToken(length: Int): String {
        val raw = ByteArray(length)
        SecureRandom().nextBytes(raw)
        return Base64.encodeToString(raw, BASE64_FLAGS).take(length)
    }

    /** PKCE 的 S256：base64url(sha256(verifier))，无填充。 */
    private fun sha256Base64Url(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(digest, BASE64_FLAGS)
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * 把一次网络请求包上重试。
     *
     * 只对**连接阶段**的失败重试：那时请求还没发出去，重发不会产生副作用。
     * 已经发出去、卡在读响应上的，不重试 —— 授权码可能已被服务端消费，
     * 再发一次只会收到 `bad_verification_code`，把真实原因盖掉。
     */
    private fun <T> withRetry(block: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                if (attempt >= RETRY_ATTEMPTS || !isConnectFailure(e)) throw e
                try {
                    Thread.sleep(RETRY_DELAY_MS * attempt)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
                attempt++
            }
        }
    }

    /**
     * 这次失败是不是「压根没连上」。
     *
     * `HttpsURLConnection` 两种情况都抛 [SocketTimeoutException]，只能靠 message 区分：
     * 连接阶段是 `failed to connect to github.com/… after 20000ms`，
     * 读响应阶段是 `Read timed out`。
     */
    private fun isConnectFailure(e: IOException): Boolean {
        if (e is ConnectException || e is UnknownHostException) return true
        if (e !is SocketTimeoutException) return false
        val message = e.message.orEmpty().lowercase(Locale.ROOT)
        return message.contains("connect")
    }

    /** 超时的时候要能说出到底是哪一段超时，否则用户只会看到「检查网络」然后没办法。 */
    private fun timeoutHint(e: SocketTimeoutException): String =
        if (isConnectFailure(e)) {
            "连不上 GitHub（试了 $RETRY_ATTEMPTS 次都没建立连接），请确认网络能访问 github.com"
        } else {
            "GitHub 响应超时，稍后再试一次"
        }

    /** POST 一个表单，返回响应体文本（GitHub 在 `Accept: application/json` 下回 JSON）。 */
    private fun postForm(rawUrl: String, fields: Map<String, String>): String {
        return try {
            withRetry { postOnce(rawUrl, fields) }
        } catch (e: SocketTimeoutException) {
            throw IOException(timeoutHint(e))
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message ?: e.javaClass.simpleName)
        }
    }

    /** [postForm] 的单次尝试；重试由 [withRetry] 负责。 */
    private fun postOnce(rawUrl: String, fields: Map<String, String>): String {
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
            "bad_verification_code" -> "授权码已失效或已被使用，请重新登录"
            "incorrect_client_credentials" -> "OAuth App 的 Client ID / Client Secret 对不上"
            "redirect_uri_mismatch" ->
                "回调地址不匹配：请把 $REDIRECT_URI 填进 OAuth App 的 callback URL"
            "invalid_grant" -> "授权已过期，请重新登录"
            "unsupported_grant_type" -> "GitHub 不认识这个授权类型"
            "access_denied" -> "授权被拒绝了"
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
     * 浏览器授权拿到的就是这种）、`ghu_`/`ghs_`（App 用户/服务令牌）。
     * 形态不对就不发请求，省得白跑一趟还把令牌发出去。
     */
    private fun looksLikeToken(token: String): Boolean {
        val lower = token.lowercase(Locale.US)
        val prefixes = listOf("ghp_", "github_pat_", "gho_", "ghu_", "ghs_")
        return prefixes.any { lower.startsWith(it) } && token.length >= 20
    }
}
