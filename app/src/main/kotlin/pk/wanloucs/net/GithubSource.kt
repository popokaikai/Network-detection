package pk.wanloucs.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * 唯一允许 App 访问的「外部模块来源」入口。
 *
 * 这个类存在的目的不是"能下载"，而是**把能下载的东西限制死**：
 *
 *  1. 只接受 `https`（连 http 都拒绝，避免被运营商/代理劫持注入）；
 *  2. 只接受 GitHub 自家的域名，重定向的每一跳都重新校验 —— 就算 GitHub 返回
 *     一个指向第三方 CDN 的 302，也会被拦下；
 *  3. 只允许 443 端口；
 *  4. 响应体有硬上限，超了就中断，避免一个超大响应把内存拉满；
 *  5. 下载回来的字节只有一个去处：算 SHA-256 比对清单里声明的哈希，
 *     通过了才交给调用方保存成 JSON 文本。**永远不会被当成代码执行**。
 *
 * 说明：本类不做任何缓存，也不落盘；落盘逻辑在 [ModuleStore]。
 */
object GithubSource {

    /**
     * 白名单域名。
     *
     * `raw.githubusercontent.com` 是实际下载 raw 文件的地方；
     * `objects.githubusercontent.com` / `codeload.github.com` 是 GitHub 自己
     * 在重定向里会用的域名，不放进来的话 release 附件那类地址会直接被拦。
     */
    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "raw.githubusercontent.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "codeload.github.com"
    )

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000

    /** 重定向最多跟 3 跳，再多就认为对方在绕圈。 */
    private const val MAX_REDIRECTS = 3

    /** 校验地址是否允许访问。返回 null 表示通过，否则返回给用户看的原因。 */
    fun checkUrl(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return "地址是空的"

        val url = try {
            URL(text)
        } catch (e: Exception) {
            return "地址格式不正确"
        }

        if (!url.protocol.equals("https", ignoreCase = true)) {
            return "只允许 https 地址（当前：${url.protocol}）"
        }
        val host = url.host?.lowercase(Locale.US)
        if (host.isNullOrEmpty()) return "地址里没有主机名"
        if (host !in ALLOWED_HOSTS) {
            return "只允许从 GitHub 域名下载（当前：$host）"
        }
        if (url.port != -1 && url.port != 443) {
            return "只允许 443 端口（当前：${url.port}）"
        }
        return null
    }

    /**
     * 读取一个响应体，超过 [maxBytes] 立刻放弃。
     *
     * 失败一律抛 [IOException]，调用方负责把 message 显示给用户。
     * 返回原始字节（不预先转成 String）：哈希必须对字节算，转码会改变结果。
     */
    fun fetchBytes(rawUrl: String, maxBytes: Int): ByteArray {
        val conn = openFollowingRedirects(rawUrl)
        try {
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IOException("响应超过上限（${maxBytes / 1024} KB），已中断")
                    }
                    out.write(buffer, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 读取文本响应（清单用）。内部仍然走 [fetchBytes]，只是多一步 UTF-8 解码。 */
    fun fetchText(rawUrl: String, maxBytes: Int): String =
        String(fetchBytes(rawUrl, maxBytes), Charsets.UTF_8)

    /** 计算 SHA-256，小写十六进制。用于和清单里声明的值比对。 */
    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    // ------------------------------------------------------------ 内部

    /**
     * 手动跟重定向：每一跳都重新跑 [checkUrl]。
     *
     * 之所以不用 `instanceFollowRedirects = true`，就是因为那样会跟着跳到
     * 任意域名，白名单形同虚设。
     */
    private fun openFollowingRedirects(rawUrl: String): HttpsURLConnection {
        var current = rawUrl.trim()
        var hops = 0

        while (true) {
            checkUrl(current)?.let { throw IOException(it) }

            val conn = URL(current).openConnection() as HttpsURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "wanloucs-enhance/1.0")
            conn.setRequestProperty("Accept", "application/json, text/plain;q=0.9, */*;q=0.1")
            conn.setRequestProperty("Cache-Control", "no-cache")

            val code = try {
                conn.connect()
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                throw IOException("连不上：${e.message ?: e.javaClass.simpleName}")
            }

            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("重定向缺少 Location")
                hops++
                if (hops > MAX_REDIRECTS) throw IOException("重定向次数过多，已中断")

                // Location 可能是相对路径，按当前地址解析成绝对地址
                current = try {
                    URL(URL(current), location).toString()
                } catch (e: Exception) {
                    throw IOException("重定向地址无法解析")
                }
                continue
            }

            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn
        }
    }
}
