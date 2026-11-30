package pk.wanloucs.net

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 模块类型。
 *
 * 只认这三种；清单里写了别的值，一律按 [UNKNOWN] 处理 ——
 * 仍然允许下载查看（纯文本），但不做任何结构化解析，更不会执行。
 */
enum class ModuleKind(val label: String) {
    DNS("DNS 清单"),
    PING("探测目标"),
    NOTE("说明文本"),
    UNKNOWN("未知类型")
}

/** 模块从哪来。列表里用这几个字区分，用户一眼能看出这条靠不靠得住。 */
enum class ModuleSource(val label: String) {
    BUILTIN("推荐"),
    CATALOG("目录"),
    REMOTE("清单"),
    LOCAL("本机")
}

/** 清单里的一个模块。字段在解析阶段就已全部校验过，见 [EnhanceParser]。 */
data class EnhanceModule(
    val id: String,
    val name: String,
    val version: String,
    val kind: ModuleKind,
    val summary: String,
    val url: String,
    val sha256: String,
    val declaredSize: Long,
    val source: ModuleSource = ModuleSource.REMOTE
)

/** 下载下来的模块内容，只保留白名单里的已知字段。 */
data class ModuleContent(
    val title: String,
    val lines: List<String>
)

/**
 * 解析清单与模块内容。
 *
 * 原则：**看不懂的一律丢弃，不做猜测、不做兼容**。宁可少显示一条模块，
 * 也不要让一个畸形条目进入后续的下载/展示流程。
 */
object EnhanceParser {

    /** 清单上限 256 KB —— 再大就说明它不是一份正常清单。 */
    const val MAX_MANIFEST_BYTES = 256 * 1024

    /** 单个模块上限 512 KB。 */
    const val MAX_MODULE_BYTES = 512 * 1024

    /** id 白名单：小写字母/数字开头，只含小写字母、数字、点、下划线、短横线，1~64 位。 */
    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

    /** 哈希必须是小写 64 位十六进制。 */
    private val SHA_PATTERN = Regex("^[0-9a-f]{64}$")

    fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)

    /**
     * 解析清单 JSON。
     *
     * 逐条校验，单条不合格只丢那一条，不会让整份清单失效：
     *  - id 不合法（挡 `../` 这类路径穿越）→ 丢
     *  - sha256 缺失或不合法 → 丢（没有哈希就无法校验，宁可不下载）
     *  - url 不是 https、或不是 GitHub 域名 → 丢（内置清单允许不写 url，见 [parseBuiltin]）
     */
    fun parseManifest(json: String): List<EnhanceModule> =
        parse(json, fromAsset = false, source = ModuleSource.REMOTE)

    /**
     * 解析**官方目录**索引（App 内置的那个地址）。
     *
     * 规则和远程清单完全一样，只是来源标签记成 [ModuleSource.CATALOG]，
     * 列表里一眼能看出这条是「官方目录」来的还是用户自己贴的清单。
     */
    fun parseCatalog(json: String): List<EnhanceModule> =
        parse(json, fromAsset = false, source = ModuleSource.CATALOG)

    /**
     * 解析**内置**清单（打包在 assets 里，不需要联网）。
     *
     * 规则和远程清单一模一样，只放宽一条：允许不写 `url` ——
     * 内置模块的字节直接从 assets 按 id 读，不需要下载。反过来也成立：
     * 内置清单同样必须带 sha256，没哈希照样丢弃，一样要过校验才能用。
     */
    fun parseBuiltin(json: String): List<EnhanceModule> =
        parse(json, fromAsset = true, source = ModuleSource.BUILTIN)

    private fun parse(json: String, fromAsset: Boolean, source: ModuleSource): List<EnhanceModule> {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            return emptyList()
        }
        val arr = root.optJSONArray("modules") ?: return emptyList()

        val out = ArrayList<EnhanceModule>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue

            val id = o.optString("id").trim().lowercase()
            if (!ID_PATTERN.matches(id)) continue

            val sha = o.optString("sha256").trim().lowercase()
            if (!SHA_PATTERN.matches(sha)) continue

            val url = o.optString("url").trim()
            if (url.isEmpty()) {
                // 内置模块不需要 url：字节直接从 assets 读。远程清单必须写，且必须过白名单
                if (!fromAsset) continue
            } else if (GithubSource.checkUrl(url) != null) {
                continue
            }

            val kind = when (o.optString("kind").trim().lowercase()) {
                "dns" -> ModuleKind.DNS
                "ping" -> ModuleKind.PING
                "note" -> ModuleKind.NOTE
                else -> ModuleKind.UNKNOWN
            }

            val name = o.optString("name").trim().ifEmpty { id }
            out.add(
                EnhanceModule(
                    id = id,
                    name = name.take(60),
                    version = o.optString("version").trim().take(24),
                    kind = kind,
                    summary = o.optString("summary").trim().take(200),
                    url = url,
                    sha256 = sha,
                    declaredSize = o.optLong("size", 0L),
                    source = source
                )
            )
        }
        return out
    }

    /**
     * 解析已下载的模块内容。
     *
     * 只读取白名单字段（`servers` / `targets` / `text`），其余字段全部忽略 ——
     * 这样即使有人在模块 JSON 里塞了别的结构，也进不到界面里。
     */
    fun parseContent(json: String, kind: ModuleKind): ModuleContent = when (kind) {
        ModuleKind.DNS -> ModuleContent("DNS 服务器", dnsLines(json))
        ModuleKind.PING -> ModuleContent("探测目标", pingLines(json))
        ModuleKind.NOTE -> ModuleContent("说明", noteLines(json))
        // 未知类型不猜结构，原样展示一段（截断），仅用作"看一眼里面是什么"
        ModuleKind.UNKNOWN -> ModuleContent(
            "原始内容（未知类型，仅查看）",
            json.take(4_000).lines().map { it.trimEnd() }.take(120)
        )
    }

    // ------------------------------------------------------------ 内部

    /**
     * 取出可以实测的地址（仅 dns / ping 类）。
     *
     * 只返回服务器或目标本身，不带备注：备注是给人看的，探测时要的是 host。
     */
    fun probeHosts(json: String, kind: ModuleKind): List<String> {
        val root = rootOf(json) ?: return emptyList()
        val out = ArrayList<String>()
        when (kind) {
            ModuleKind.DNS -> {
                val arr = root.optJSONArray("servers") ?: return emptyList()
                for (i in 0 until minOf(arr.length(), 50)) {
                    val ip = arr.optJSONObject(i)?.optString("ip")?.trim().orEmpty()
                    if (ip.isNotEmpty()) out.add(ip.take(64))
                }
            }

            ModuleKind.PING -> {
                val arr = root.optJSONArray("targets") ?: return emptyList()
                for (i in 0 until minOf(arr.length(), 50)) {
                    val host = arr.optJSONObject(i)?.optString("host")?.trim().orEmpty()
                    if (host.isNotEmpty()) out.add(host.take(120))
                }
            }

            else -> return emptyList()
        }
        return out
    }

    private fun rootOf(json: String): JSONObject? = try {
        JSONObject(json)
    } catch (e: Exception) {
        null
    }

    private fun dnsLines(json: String): List<String> {
        val root = rootOf(json) ?: return listOf("内容不是合法 JSON，已拒绝使用。")
        val arr = root.optJSONArray("servers") ?: return listOf("没有 servers 字段。")
        val out = ArrayList<String>()
        for (i in 0 until minOf(arr.length(), 50)) {
            val o = arr.optJSONObject(i) ?: continue
            val ip = o.optString("ip").trim().take(64)
            if (ip.isEmpty()) continue
            val name = o.optString("name").trim().take(40).ifEmpty { "—" }
            val doh = o.optString("doh").trim().take(120)
            out.add(
                if (doh.isEmpty()) {
                    "$name  $ip"
                } else {
                    "$name  $ip\n    DoH: $doh"
                }
            )
        }
        return if (out.isEmpty()) listOf("servers 里没有可用条目。") else out
    }

    private fun pingLines(json: String): List<String> {
        val root = rootOf(json) ?: return listOf("内容不是合法 JSON，已拒绝使用。")
        val arr = root.optJSONArray("targets") ?: return listOf("没有 targets 字段。")
        val out = ArrayList<String>()
        for (i in 0 until minOf(arr.length(), 50)) {
            val o = arr.optJSONObject(i) ?: continue
            val host = o.optString("host").trim().take(120)
            if (host.isEmpty()) continue
            val note = o.optString("note").trim().take(40)
            out.add(if (note.isEmpty()) host else "$host（$note）")
        }
        return if (out.isEmpty()) listOf("targets 里没有可用条目。") else out
    }

    private fun noteLines(json: String): List<String> {
        val root = rootOf(json) ?: return listOf("内容不是合法 JSON，已拒绝使用。")
        val text = root.optString("text")
        if (text.isBlank()) return listOf("正文是空的。")
        return text.take(4_000).lines().map { it.trimEnd() }.take(120)
    }
}

/**
 * 本地模块仓库。
 *
 * 落盘位置固定在 `filesDir/enhance/`，扩展名固定 `.json`，文件名只能由
 * 通过 [EnhanceParser.isValidId] 的 id 组成 —— 于是不存在"写到别处去"的可能。
 *
 * 存的是**原始字节**而不是 String：下载时算的哈希是对字节算的，
 * 只有按字节原样落盘，下次读出来再算才能对得上。
 */
object ModuleStore {

    private const val DIR_NAME = "enhance"

    fun dir(context: Context): File {
        val d = File(context.filesDir, DIR_NAME)
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun fileOf(context: Context, id: String): File? {
        if (!EnhanceParser.isValidId(id)) return null
        return File(dir(context), "$id.json")
    }

    fun isInstalled(context: Context, id: String): Boolean = fileOf(context, id)?.isFile == true

    /** 读取本地模块原始字节；不存在或超过上限返回 null。 */
    fun readBytes(context: Context, id: String): ByteArray? {
        val f = fileOf(context, id) ?: return null
        if (!f.isFile || f.length() > EnhanceParser.MAX_MODULE_BYTES) return null
        return try {
            f.readBytes()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 原子写入：先写 `xxx.json.tmp`，再改名替换。
     * 中途断电 / 进程被杀也不会留下半个文件。
     */
    fun save(context: Context, id: String, bytes: ByteArray): Boolean {
        if (bytes.size > EnhanceParser.MAX_MODULE_BYTES) return false
        val target = fileOf(context, id) ?: return false
        val tmp = File(target.parentFile, "$id.json.tmp")
        return try {
            tmp.writeBytes(bytes)
            if (target.exists() && !target.delete()) {
                tmp.delete()
                return false
            }
            tmp.renameTo(target)
        } catch (e: Exception) {
            tmp.delete()
            false
        }
    }

    fun remove(context: Context, id: String): Boolean = fileOf(context, id)?.delete() == true

    /** 用磁盘上的字节重新算哈希，和清单声明的值比对。 */
    fun matchesHash(context: Context, id: String, sha256: String): Boolean {
        val bytes = readBytes(context, id) ?: return false
        return GithubSource.sha256(bytes).equals(sha256, ignoreCase = true)
    }

    /** 本机已有模块的概览。[bytes] 是文件大小。 */
    data class LocalModule(val id: String, val bytes: Long)

    /**
     * 扫一遍本地仓库。
     *
     * 为什么需要它：清单是会换的、会丢的、也可能填错删掉。扫磁盘能保证
     * "我明明下载过的东西"始终看得见，不会因为清单没了就凭空消失。
     *
     * 只认 `.json`、只认通过 [EnhanceParser.isValidId] 的文件名，
     * 所以 `_manifest.json`（缓存清单）之类不会被当成模块。
     */
    fun scan(context: Context): List<LocalModule> {
        val files = dir(context).listFiles() ?: return emptyList()
        val out = ArrayList<LocalModule>()
        for (f in files) {
            if (!f.isFile) continue
            val name = f.name
            if (!name.endsWith(".json")) continue
            val id = name.dropLast(5)
            if (!EnhanceParser.isValidId(id)) continue
            out.add(LocalModule(id, f.length()))
        }
        return out.sortedBy { it.id }
    }
}

/**
 * 内置模块目录（打包在 assets 里）。
 *
 * 为什么要有它：新装好的 App 打开这一页本来是空的，用户不知道该填什么地址。
 * 内置三个小样例后，页面一打开就有内容可看、可装、可对照，
 * 而且**完全离线** —— 不联网也能确认"下载 → 校验 → 显示"这条链路是通的。
 *
 * 内置不等于放松：assets 里的清单同样必须带 sha256，同样要过哈希校验才落盘。
 */
object BuiltinCatalog {

    private const val DIR = "enhance"
    private const val MANIFEST = "$DIR/manifest.json"

    /** 读内置清单文本；读不到返回 null。 */
    fun manifestText(context: Context): String? =
        readAsset(context, MANIFEST, EnhanceParser.MAX_MANIFEST_BYTES)?.let { String(it, Charsets.UTF_8) }

    /** 读一个内置模块的原始字节。id 必须先过白名单，避免拼出奇怪路径。 */
    fun readModule(context: Context, id: String): ByteArray? {
        if (!EnhanceParser.isValidId(id)) return null
        return readAsset(context, "$DIR/$id.json", EnhanceParser.MAX_MODULE_BYTES)
    }

    private fun readAsset(context: Context, path: String, maxBytes: Int): ByteArray? = try {
        context.assets.open(path).use { input ->
            val bytes = input.readBytes()
            // assets 是随包发布的，理论上不会超限；仍然判一次，规则不开口子
            if (bytes.size > maxBytes) null else bytes
        }
    } catch (e: Exception) {
        null
    }
}

/**
 * 官方模块目录（联网索引）。
 *
 * 解决的问题：以前要在这一页装点什么，得自己找到一份清单地址粘进来 —— 太难了。
 * 现在 App 会去拉一份**官方索引**，里面列出所有可装模块，进来就能搜、能装。
 *
 * 索引的格式和普通清单**完全一样**（就是 `manifest.json`），所以解析、校验、下载、
 * 哈希比对全都复用既有链路，一个口子都没新开：
 *
 *  - 索引地址只能是我们自己仓库里的 raw 链接，照样过 [GithubSource] 白名单；
 *  - 索引里每条都必须带 `sha256`，没有哈希的条目在解析阶段就被丢掉了；
 *  - 模块本体下载回来仍然是"算哈希 → 对上才落盘"。
 *
 * 为什么不在客户端直接调 GitHub Search API 搜仓库里的 `manifest.json`：
 * 那样搜出来的结果没有哈希保证，也没人为内容负责，与本项目「没有哈希宁可不下载」
 * 的原则直接冲突。索引文件是我们自己维护的，改一条就得连带更新哈希，责任清晰。
 */
object OfficialCatalog {

    /**
     * 官方索引地址。
     *
     * 指向本仓库 `docs/enhance/index.json`（raw）。这是唯一内置的联网来源，
     * 用户自己填的清单仍然可以覆盖/并存。
     */
    const val INDEX_URL =
        "https://raw.githubusercontent.com/popokaikai/Network-detection/main/docs/enhance/index.json"
}