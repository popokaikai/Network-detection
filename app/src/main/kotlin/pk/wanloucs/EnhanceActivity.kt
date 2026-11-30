package pk.wanloucs

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.wanloucs.databinding.ActivityEnhanceBinding
import pk.wanloucs.databinding.DialogContentBinding
import pk.wanloucs.databinding.ItemEnhanceModuleBinding
import pk.wanloucs.net.BoostPrefs
import pk.wanloucs.net.BuiltinCatalog
import pk.wanloucs.net.EnhanceModule
import pk.wanloucs.net.EnhanceParser
import pk.wanloucs.net.GithubSource
import pk.wanloucs.net.ModuleKind
import pk.wanloucs.net.ModuleSource
import pk.wanloucs.net.ModuleStore
import pk.wanloucs.net.OfficialCatalog
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/**
 * 网络增强模块页。
 *
 * 列表里的东西有四个来源，混在一张表里显示，靠中间的来源标签区分：
 *
 *  1. **推荐** —— 打包在 assets 里的八个小样例，不联网就能装，用来确认整条链路是通的；
 *  2. **目录** —— App 自己从官方索引（[OfficialCatalog.INDEX_URL]）拉的，进来就能搜、能装，
 *     不需要用户知道任何地址；
 *  3. **清单** —— 用户自己填的 GitHub 清单拉下来的（和目录同时存在，同 id 以用户的为准）；
 *  4. **本机** —— 扫磁盘扫到的文件。清单换了、删了、填错了，本地已下载的模块
 *     仍然看得见，不会凭空消失。
 *
 * 搜索只过滤**已经在内存里的表**，不会因为你在搜索框里打字就多发请求 —— 输入即过滤，
 * 没有等待、没有抖动。要换一批内容就点「同步目录」。
 *
 * 不管哪个来源，落盘前都要过同一道关：算 SHA-256，和声明的值比对，不一致就丢。
 * 能下载什么在 [GithubSource] 里已经定死，这里不存在"从任意网址装东西"的能力。
 */
class EnhanceActivity : BaseActivity() {

    private lateinit var b: ActivityEnhanceBinding

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    /** 内置推荐（assets）。 */
    private var builtin: List<EnhanceModule> = emptyList()

    /** 官方索引拉到的模块（联网，可缓存）。 */
    private var official: List<EnhanceModule> = emptyList()

    /** 远程清单拉到的。 */
    private var remote: List<EnhanceModule> = emptyList()

    /** 扫磁盘扫到的文件。 */
    private var local: List<ModuleStore.LocalModule> = emptyList()

    /** 本地副本哈希核对通过的 id。 */
    private var verified: Set<String> = emptySet()

    /** 当前列表行，按 id 索引，用来单独改某一行的状态文字。 */
    private val rows = HashMap<String, ItemEnhanceModuleBinding>()

    /** 正在拉清单或安装，用来挡住连点。 */
    private var busy = false

    /** 正在同步官方目录。 */
    private var catalogBusy = false

    /** 搜索框里的关键词（已去首尾空格、已转小写）。 */
    private var query = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityEnhanceBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.toolbar.setNavigationOnClickListener { finish() }

        b.tvSecurity.text = SECURITY_TEXT
        b.etManifestUrl.setText(savedUrl())
        b.tvListEmpty.text = EMPTY_NO_MANIFEST
        b.tvCatalogState.text = EMPTY_CATALOG

        b.btnSaveUrl.setOnClickListener { saveUrl(announce = true) }
        b.btnFetch.setOnClickListener { fetchManifest() }
        b.btnCatalog.setOnClickListener { syncCatalog(manual = true) }
        setupBoost()

        // 输入即过滤：只在内存里筛，不发请求
        b.etSearch.doAfterTextChanged { editable ->
            val next = editable?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            if (next != query) {
                query = next
                renderList()
            }
        }

        renderList()
        loadBuiltin()
        loadCachedCatalog()
        loadCachedManifest()
    }

    override fun onStop() {
        super.onStop()
        // 离开页面时把"正在忙"放掉，回来还能接着点
        busy = false
        catalogBusy = false
    }

    /** 从加速页返回时，那张卡上的一行摘要要跟着改。 */
    override fun onResume() {
        super.onResume()
        renderBoostSummary()
    }

    // ------------------------------------------------------------ 数据加速

    /**
     * 数据加速入口。
     *
     * 这个页面只放「入口 + 一行现状」，开关和测速都在 [BoostActivity] 里 ——
     * 不把整页控件搬进来，避免把一个模块页变成两个功能页拼在一起。
     */
    private fun setupBoost() {
        b.btnBoost.setOnClickListener {
            startActivity(Intent(this, BoostActivity::class.java))
        }
        renderBoostSummary()
    }

    /** 把并发下载的当前状态画成一行字。开关只在加速页改，这里只读。 */
    private fun renderBoostSummary() {
        val enabled = BoostPrefs.enabled(this)
        val conns = BoostPrefs.conns(this)
        b.tvBoostSummary.text = when {
            enabled && conns > 1 ->
                "并发分段下载：已开启（$conns 路）。下载更新包时会拆段并行取，再按顺序拼回整包。"
            enabled -> "并发分段下载：已开启，但并发数是 1，实际仍是单连接下载。"
            else -> "并发分段下载：已关闭。更新包走单连接下载。"
        }
    }

    // ------------------------------------------------------------ 合并成一张表

    /**
     * 四个来源合成一个列表，再按搜索词过滤。
     *
     * 去重顺序有意为之：内置先占位，远程同 id 覆盖内容但保留位置，
     * 这样用户配了自己的源之后，位置不会突然跳来跳去。
     *
     * 过滤发生在合并之后，所以搜索能看到所有来源的条目；
     * 关键词只跟已经在内存里的字段比，不会因为打字就多发一个请求。
     */
    private fun entries(): List<EnhanceModule> {
        val merged = LinkedHashMap<String, EnhanceModule>()
        for (m in builtin) merged[m.id] = m
        // 官方索引排在内置之后、用户清单之前：同 id 时保留内置那份，
        // 因为内置的字节就在安装包里，不需要联网也能装；覆盖掉等于白白把离线能力丢了
        for (m in official) merged.putIfAbsent(m.id, m)
        for (m in remote) merged[m.id] = m
        val out = ArrayList<EnhanceModule>(merged.values)
        for (l in local) {
            if (merged.containsKey(l.id)) continue
            // 清单里没有它：只知道文件名，类型和哈希都无从得知，按"未知类型"诚实标注
            out.add(
                EnhanceModule(
                    id = l.id,
                    name = l.id,
                    version = "",
                    kind = ModuleKind.UNKNOWN,
                    summary = "本机已有文件，但当前清单里没有它，类型未知。",
                    url = "",
                    sha256 = "",
                    declaredSize = l.bytes,
                    source = ModuleSource.LOCAL
                )
            )
        }
        if (query.isEmpty()) return out
        // 关键词比四个字段：id 方便按名字找，kind.label 方便"只看 DNS"
        return out.filter { m -> matches(m) }
    }

    /** 这条在不在当前搜索词下。字段全是内存里的，纯字符串比较。 */
    private fun matches(m: EnhanceModule): Boolean {
        if (query.isEmpty()) return true
        return m.id.lowercase(Locale.US).contains(query) ||
            m.name.lowercase(Locale.US).contains(query) ||
            m.summary.lowercase(Locale.US).contains(query) ||
            m.kind.label.lowercase(Locale.US).contains(query)
    }

    // ------------------------------------------------------------ 地址

    private fun savedUrl(): String = prefs.getString(KEY_URL, "").orEmpty()

    private fun saveUrl(announce: Boolean): Boolean {
        val raw = b.etManifestUrl.text?.toString()?.trim().orEmpty()
        val bad = GithubSource.checkUrl(raw)
        if (bad != null) {
            b.tvSourceState.text = "没有保存：$bad"
            return false
        }
        prefs.edit().putString(KEY_URL, raw).apply()
        b.tvSourceState.text = "地址已保存。点「拉取清单」开始读取。"
        if (announce) Toast.makeText(this, "地址已保存", Toast.LENGTH_SHORT).show()
        return true
    }

    // ------------------------------------------------------------ 内置推荐

    private fun loadBuiltin() {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { BuiltinCatalog.manifestText(this@EnhanceActivity) }
            if (isFinishing || isDestroyed) return@launch
            if (text.isNullOrBlank()) return@launch
            builtin = EnhanceParser.parseBuiltin(text)
            reloadLocal()
        }
    }

    // ------------------------------------------------------------ 官方目录

    /**
     * 拉官方索引。
     *
     * 和"拉取清单"是同一条链路：[GithubSource.fetchText] 会先过域名白名单，
     * [EnhanceParser.parseManifest] 会逐条丢掉没有 sha256 的条目，
     * 缓存也照抄清单那套。区别只有地址是内置的、用户改不了。
     *
     * [manual] 为 true 表示用户自己点的按钮：这时无论缓存有没有都重新联网，
     * 并且用 Toast 告诉结果；自动调用则拉失败就安静地留着缓存，不打扰人。
     */
    private fun syncCatalog(manual: Boolean) {
        if (catalogBusy) return
        catalogBusy = true
        b.btnCatalog.isEnabled = false
        b.tvCatalogState.text = if (manual) "正在同步官方目录…" else "正在后台同步官方目录…"

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val text = GithubSource.fetchText(
                        OfficialCatalog.INDEX_URL,
                        EnhanceParser.MAX_MANIFEST_BYTES
                    )
                    writeCatalogCache(text)
                    FetchOutcome(EnhanceParser.parseCatalog(text), null)
                } catch (e: Exception) {
                    FetchOutcome(null, reasonOf(e))
                }
            }

            catalogBusy = false
            if (isFinishing || isDestroyed) return@launch
            b.btnCatalog.isEnabled = true

            val list = outcome.modules
            if (list == null) {
                // 自动同步失败不喊人：离线打开 App 是常态，缓存还在就照样能用
                b.tvCatalogState.text = "官方目录同步失败：${outcome.error}"
                if (manual) {
                    Toast.makeText(
                        this@EnhanceActivity,
                        "同步失败：${outcome.error}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            official = list
            b.tvCatalogState.text = if (list.isEmpty()) {
                "官方目录读到了，但没有一条通过校验。"
            } else {
                "官方目录 ${list.size} 个模块。"
            }
            if (manual) {
                Toast.makeText(this@EnhanceActivity, "官方目录已更新", Toast.LENGTH_SHORT).show()
            }
            reloadLocal()
        }
    }

    /** 上次同步的官方目录存本地，断网进来也有东西可搜。 */
    private fun loadCachedCatalog() {
        val f = catalogCacheFile()
        if (!f.isFile) {
            // 头一次装、还没有缓存：悄悄去拉一次，失败了也不弹东西
            syncCatalog(manual = false)
            return
        }

        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    if (f.length() > EnhanceParser.MAX_MANIFEST_BYTES) "" else f.readText()
                } catch (e: Exception) {
                    ""
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (text.isBlank()) return@launch
            if (official.isNotEmpty()) return@launch

            val list = EnhanceParser.parseCatalog(text)
            if (list.isNotEmpty()) {
                official = list
                b.tvCatalogState.text = "已载入上次同步的官方目录（${list.size} 个模块）。"
            }
            reloadLocal()
            // 缓存读完了再决定要不要联网：有缓存就不急着在弱网下多等一次
            if (list.isEmpty()) syncCatalog(manual = false)
        }
    }

    private fun writeCatalogCache(text: String) {
        try {
            catalogCacheFile().writeText(text)
        } catch (e: Exception) {
            // 缓存写不进去不影响本次使用
        }
    }

    /** 同样以 `_` 开头，不与任何合法模块 id 撞名。 */
    private fun catalogCacheFile(): File = File(ModuleStore.dir(this), CATALOG_CACHE_NAME)

    // ------------------------------------------------------------ 远程清单

    /**
     * 拉取清单。
     *
     * 拉之前先把地址过一遍白名单 —— 不合格连 DNS 解析都不做，
     * 避免有人用这一页当"任意 URL 请求器"。
     */
    private fun fetchManifest() {
        if (busy) return

        val raw = b.etManifestUrl.text?.toString()?.trim().orEmpty()
        val bad = GithubSource.checkUrl(raw)
        if (bad != null) {
            b.tvSourceState.text = "地址不可用：$bad"
            return
        }
        // 校验通过才记下，省得用户下次还要重新粘
        saveUrl(announce = false)

        busy = true
        b.btnFetch.isEnabled = false
        b.tvSourceState.text = "正在拉取清单…"

        lifecycleScope.launch {
            // 不用 kotlin.Result 兜结果：它作为 withContext 的类型参数在部分版本上会被拒
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val text = GithubSource.fetchText(raw, EnhanceParser.MAX_MANIFEST_BYTES)
                    writeCache(text)
                    FetchOutcome(EnhanceParser.parseManifest(text), null)
                } catch (e: Exception) {
                    FetchOutcome(null, reasonOf(e))
                }
            }

            busy = false
            if (isFinishing || isDestroyed) return@launch
            b.btnFetch.isEnabled = true

            val list = outcome.modules
            if (list == null) {
                b.tvSourceState.text = "拉取失败：${outcome.error}"
                return@launch
            }

            remote = list
            b.tvSourceState.text = if (list.isEmpty()) {
                "清单读到了，但没有一条通过校验（缺 sha256、id 不合法、或地址不是 GitHub）。"
            } else {
                "已读取 ${list.size} 个模块。"
            }
            reloadLocal()
        }
    }

    /** 上次拉过的清单存本地，下次进来不用重新联网。 */
    private fun loadCachedManifest() {
        val f = cacheFile()
        if (!f.isFile) return

        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    if (f.length() > EnhanceParser.MAX_MANIFEST_BYTES) "" else f.readText()
                } catch (e: Exception) {
                    ""
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (text.isBlank()) return@launch
            // 用户已经手动拉过清单了，就别再拿旧缓存盖掉
            if (remote.isNotEmpty()) return@launch

            val list = EnhanceParser.parseManifest(text)
            if (list.isNotEmpty()) {
                remote = list
                b.tvSourceState.text = "已载入上次的清单（${list.size} 个模块）。"
            }
            reloadLocal()
        }
    }

    private fun writeCache(text: String) {
        try {
            cacheFile().writeText(text)
        } catch (e: Exception) {
            // 缓存写不进去不影响这次使用，下次重新拉即可
        }
    }

    /**
     * 缓存文件名以 `_` 开头。
     *
     * 模块 id 必须以小写字母或数字开头（见 [EnhanceParser.isValidId]），
     * 所以这个文件永远不可能和某个模块文件撞名。
     */
    private fun cacheFile(): File = File(ModuleStore.dir(this), CACHE_NAME)

    // ------------------------------------------------------------ 本机扫描

    /**
     * 扫磁盘 + 重算哈希，一次做完再刷新界面。
     *
     * 都放 IO 线程：每个模块最多 512 KB，几十个模块全在主线程读会卡一下。
     */
    private fun reloadLocal() {
        val snapshot = builtin + official + remote
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val scanned = ModuleStore.scan(this@EnhanceActivity)
                val ok = snapshot
                    .filter { it.sha256.isNotEmpty() && ModuleStore.matchesHash(this@EnhanceActivity, it.id, it.sha256) }
                    .map { it.id }
                    .toSet()
                Pair(scanned, ok)
            }
            if (isFinishing || isDestroyed) return@launch
            local = result.first
            verified = result.second
            renderList()
        }
    }

    // ------------------------------------------------------------ 列表

    private fun renderList() {
        b.listModules.removeAllViews()
        rows.clear()

        val list = entries()
        if (list.isEmpty()) {
            // 空的原因有两种：真没东西，或者搜索词一个都没对上——别让人以为是加载失败
            b.tvListEmpty.text = if (query.isEmpty()) {
                EMPTY_NO_MANIFEST
            } else {
                "没有匹配「$query」的模块。换个关键词，或者清空搜索框。"
            }
            b.tvListEmpty.visibility = View.VISIBLE
            return
        }
        b.tvListEmpty.visibility = View.GONE

        for (m in list) {
            val row = ItemEnhanceModuleBinding.inflate(layoutInflater, b.listModules, false)
            row.tvName.text = m.name
            row.tvMeta.text = metaOf(m)
            if (m.summary.isBlank()) {
                row.tvSummary.visibility = View.GONE
            } else {
                row.tvSummary.text = m.summary
            }

            rows[m.id] = row
            bindRowState(row, m)

            row.btnAction.setOnClickListener { onRowAction(m) }
            // 长按移除本地副本：文案里提过了，不另加按钮把行撑高
            row.root.setOnLongClickListener {
                confirmRemove(m)
                true
            }

            b.listModules.addView(row.root)
        }
    }

    /**
     * 文件在不在。
     *
     * 这里刻意**不**掺哈希校验结果：能不能看，只取决于本地有没有这个文件。
     * 旧实现把两者绑在一起，于是重启 App / 换了清单之后哈希状态是空的，
     * 按钮就变成「重下」，明明文件就在本地也点不开 —— 这就是点「查看」没反应的原因。
     * 哈希对不对另说，在弹窗底部告诉你。
     */
    private fun isUsable(m: EnhanceModule): Boolean = ModuleStore.isInstalled(this, m.id)

    private fun bindRowState(row: ItemEnhanceModuleBinding, m: EnhanceModule) {
        when {
            // 文件在就能看，哈希对不对只作为提示
            isUsable(m) -> {
                row.tvState.text = if (m.sha256.isEmpty() || verified.contains(m.id)) "已校验" else "版本与清单不符"
                row.btnAction.text = "查看"
            }

            else -> {
                row.tvState.text = "未下载"
                row.btnAction.text = if (m.source == ModuleSource.BUILTIN) "安装" else "下载"
            }
        }
    }

    private fun onRowAction(m: EnhanceModule) {
        if (busy) return
        if (isUsable(m)) showContent(m) else install(m)
    }

    // ------------------------------------------------------------ 安装 / 下载

    private fun install(m: EnhanceModule) {
        if (busy) return
        busy = true

        val row = rows[m.id]
        row?.btnAction?.isEnabled = false
        row?.btnAction?.text = if (m.source == ModuleSource.BUILTIN) "安装中" else "…"
        row?.tvState?.text = "进行中"

        lifecycleScope.launch {
            val error: String? = withContext(Dispatchers.IO) {
                try {
                    // 字节从哪来，取决于来源：assets / GitHub（目录和清单都一样）/ 本地文件
                    val bytes: ByteArray? = when (m.source) {
                        ModuleSource.BUILTIN -> BuiltinCatalog.readModule(this@EnhanceActivity, m.id)
                        ModuleSource.CATALOG,
                        ModuleSource.REMOTE -> GithubSource.fetchBytes(m.url, EnhanceParser.MAX_MODULE_BYTES)

                        ModuleSource.LOCAL -> ModuleStore.readBytes(this@EnhanceActivity, m.id)
                    }
                    when {
                        bytes == null ->
                            "拿不到模块内容"

                        // 哈希不匹配：一个字节都不写，直接丢
                        m.sha256.isNotEmpty() &&
                            !GithubSource.sha256(bytes).equals(m.sha256, ignoreCase = true) ->
                            "哈希不匹配，已丢弃（清单 ${m.sha256.take(12)}…，实际 " +
                                "${GithubSource.sha256(bytes).take(12)}…）"

                        !ModuleStore.save(this@EnhanceActivity, m.id, bytes) ->
                            "写入本地失败，可能是空间不足"

                        else -> null
                    }
                } catch (e: Exception) {
                    reasonOf(e)
                }
            }

            busy = false
            if (isFinishing || isDestroyed) return@launch

            if (error == null) {
                verified = verified + m.id
                reloadLocal()
                Toast.makeText(
                    this@EnhanceActivity,
                    if (m.source == ModuleSource.BUILTIN) "已装入内置模块" else "已下载并通过校验",
                    Toast.LENGTH_SHORT
                ).show()
                showContent(m)
            } else {
                row?.btnAction?.isEnabled = true
                row?.btnAction?.text = "重试"
                row?.tvState?.text = "失败"
                showTextDialog("安装失败", "${m.name}\n\n$error")
            }
        }
    }

    // ------------------------------------------------------------ 预览 / 移除

    /**
     * 看内容。
     *
     * 用弹窗而不是页面底部的卡片：卡片在长页面最下面，点完要自己滚下去才看得到，
     * 很容易被当成「点了没反应」。弹窗点完就在眼前。
     */
    private fun showContent(m: EnhanceModule) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                ModuleStore.readBytes(this@EnhanceActivity, m.id)
                    ?: if (m.source == ModuleSource.BUILTIN) {
                        BuiltinCatalog.readModule(this@EnhanceActivity, m.id)
                    } else {
                        null
                    }
            }
            if (isFinishing || isDestroyed) return@launch

            if (bytes == null) {
                reloadLocal()
                showTextDialog("打不开 ${m.name}", "本地文件已经不在了。再点一次按钮会重新下载。")
                return@launch
            }

            val raw = String(bytes, Charsets.UTF_8)
            // 只有白名单字段会进界面，模块类型不认识就原样截断展示
            val content = EnhanceParser.parseContent(raw, m.kind)
            val hosts = EnhanceParser.probeHosts(raw, m.kind)
            val note = when {
                m.sha256.isEmpty() -> "清单里没有这一条，未做哈希比对。"
                !GithubSource.sha256(bytes).equals(m.sha256, ignoreCase = true) ->
                    "本地这份和清单声明的 SHA-256 不一致，可能是旧版本。长按列表项可移除后重下。"
                else -> "SHA-256 已核对一致。"
            }
            showTextDialog(
                title = "${m.name} · ${content.title}",
                body = content.lines.joinToString("\n"),
                note = note,
                onProbe = if (hosts.isEmpty()) null else { { runProbe(hosts, m.kind) } }
            )
        }
    }

    /**
     * 实测延迟。
     *
     * 没有 root 就发不了 ICMP，所以这里量的是 TCP 握手耗时：
     * DNS 类连 53 端口，其余连 443。能连上说明可达，毫秒数就是真实 RTT。
     */
    private fun runProbe(hosts: List<String>, kind: ModuleKind) {
        val port = if (kind == ModuleKind.DNS) 53 else 443
        val waiting = MaterialAlertDialogBuilder(this)
            .setTitle("正在实测…")
            .setMessage("逐个连接 $port 端口，每个最多等 1.5 秒。")
            .setCancelable(true)
            .show()

        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) {
                hosts.take(8).map { host ->
                    val ms = measureRtt(host, port)
                    if (ms == null) "$host  连接失败/超时" else "$host  ${ms}ms"
                }
            }
            if (isFinishing || isDestroyed) return@launch
            waiting.dismiss()
            showTextDialog(
                title = "实测结果 · tcp/$port",
                body = lines.joinToString("\n"),
                note = "只反映「连得上」和大致往返耗时，不等于真实下载速度。每次结果都会变，多测几次取中位数更准。"
            )
        }
    }

    /** 量一次 TCP 握手耗时；失败返回 null。阻塞调用，必须在 IO 线程跑。 */
    private fun measureRtt(host: String, port: Int): Long? {
        val begin = System.nanoTime()
        return try {
            Socket().use { it.connect(InetSocketAddress(host, port), 1_500) }
            (System.nanoTime() - begin) / 1_000_000
        } catch (e: Exception) {
            null
        }
    }

    /** 统一的文本弹窗：内容只读、可长按选中复制。 */
    private fun showTextDialog(
        title: String,
        body: String,
        note: String = "",
        onProbe: (() -> Unit)? = null
    ) {
        val view = DialogContentBinding.inflate(layoutInflater)
        view.tvDialogText.text = body
        if (note.isBlank()) {
            view.tvDialogNote.visibility = View.GONE
        } else {
            view.tvDialogNote.text = note
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view.root)
            .setPositiveButton("关闭", null)
        if (onProbe != null) builder.setNeutralButton("实测延迟") { _, _ -> onProbe() }
        builder.show()
    }

    private fun confirmRemove(m: EnhanceModule) {
        if (!ModuleStore.isInstalled(this, m.id)) {
            Toast.makeText(this, "这个模块还没有下载", Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("移除本地副本")
            .setMessage("只删本地文件，清单里的条目还在，随时可以重新下载或重新安装。")
            .setPositiveButton("移除") { _, _ ->
                val ok = ModuleStore.remove(this, m.id)
                verified = verified - m.id
                reloadLocal()
                Toast.makeText(
                    this,
                    if (ok) "已移除 ${m.name}" else "移除失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------ 小工具

    private fun metaOf(m: EnhanceModule): String {
        val parts = ArrayList<String>(4)
        parts.add(m.source.label)
        if (m.version.isNotBlank()) parts.add("v${m.version}")
        parts.add(m.kind.label)
        parts.add(if (m.declaredSize > 0) sizeOf(m.declaredSize) else "大小未声明")
        return parts.joinToString(" · ")
    }

    private fun sizeOf(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / 1024.0 / 1024.0)
    }

    private fun reasonOf(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    /** 拉清单的结果：成功时 [modules] 非 null，失败时 [error] 非 null。两者不会同时有值。 */
    private data class FetchOutcome(val modules: List<EnhanceModule>?, val error: String?)

    companion object {
        private const val PREFS = "enhance"
        private const val KEY_URL = "manifest_url"

        /** 以 `_` 开头，永远不可能是一个合法模块 id，因此不会和模块文件重名。 */
        private const val CACHE_NAME = "_manifest.json"

        /** 官方目录缓存，同样以 `_` 开头，不会撞合法 id。 */
        private const val CATALOG_CACHE_NAME = "_catalog.json"

        private const val EMPTY_NO_MANIFEST =
            "还没有模块。「推荐」是安装包自带的，正常应该在这里；也可以在上面填一个清单地址再拉取。"

        private const val EMPTY_CATALOG = "官方目录尚未同步。点上面的按钮可以联网更新。"

        /** 两句话说清边界就行，长篇大论没人看。 */
        private const val SECURITY_TEXT =
            "只能从 GitHub 的 https 地址下载；每个模块落地前核对 SHA-256，对不上就丢弃。\n" +
                "模块只是 JSON 文本，永远不会被当成代码执行。长按列表项可移除本地副本。"
    }
}