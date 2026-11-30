package pk.wanloucs

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import pk.wanloucs.databinding.ActivitySatelliteBinding
import pk.wanloucs.net.GnssHelper
import pk.wanloucs.net.GnssIssue
import pk.wanloucs.net.GnssSatellite
import java.util.Locale

/**
 * 卫星信号页：实时 GNSS 可见卫星、载噪比、星座分布，以及设备 / 接收机型号。
 *
 * 这一页最容易出错的地方不是「画得对不对」，而是「采不到数据时用户不知道该做什么」。
 * 所以整页围绕三种状态组织：
 *
 * 1. **就绪**：启动采集，等第一批卫星；
 * 2. **未就绪**：按 [GnssIssue] 精确说明是哪一环缺了（硬件 / 权限 / 总开关），
 *    并给出一个能直接跳到对应系统页面的按钮；
 * 3. **已注册但无回调**：5 秒看门狗兜底，说明是系统没有回传数据而不是用户操作有误。
 *
 * 另外，注册了 GNSS 回调**不等于**能收到数据 ——
 * 系统只在 GNSS 引擎运行时才派发回调，引擎的启动依赖有组件请求位置更新，
 * 这部分由 [GnssHelper.start] 一并处理。
 */
class SatelliteActivity : BaseActivity() {

    private lateinit var b: ActivitySatelliteBinding
    private val adapter = SatelliteAdapter()
    private var session: GnssHelper.Session? = null

    /** 本轮是否已经收到过回调（哪怕是「0 颗卫星」的空列表，也算引擎在工作）。 */
    private var gotData = false

    /** 最近一次发起采集的时刻，用于避免回到前台时无意义地立刻重启。 */
    private var lastStartAt = 0L

    private var watchdog: Runnable? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // 同时申请精确与大致：Android 12+ 由系统弹窗让用户二选一，
        // 只申请 FINE 时部分 ROM 的弹窗行为不一致。
        if (GnssHelper.hasFineLocation(this)) {
            startGnss()
        } else {
            showIssue(GnssHelper.diagnose(this))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySatelliteBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.glassNav.setCurrent(NavTab.SATELLITE)

        b.rvSat.layoutManager = LinearLayoutManager(this)
        b.rvSat.adapter = adapter

        fillHardwareInfo()

        b.btnRefresh.setOnClickListener {
            restartGnss()
            toast("正在重新采集卫星数据…")
        }

        b.btnFix.setOnClickListener { fixAction() }

        // 首次进入只在「确实还没就绪」时弹权限框，避免每次进页面都打扰
        when (GnssHelper.diagnose(this)) {
            GnssIssue.PERMISSION_MISSING, GnssIssue.COARSE_ONLY -> requestLocationPermissions()
            else -> Unit
        }
    }

    override fun onStart() {
        super.onStart()
        ensureStarted()
    }

    override fun onStop() {
        cancelWatchdog()
        GnssHelper.stop(this, session)
        session = null
        gotData = false
        super.onStop()
    }

    // ---------------------------------------------------------------- 生命周期内的采集

    /**
     * 保证「该采的时候一定在采」。
     *
     * 两种情况需要重启：
     * - 从未开始采集（session 为空且环境就绪）；
     * - 上一轮注册成功但一直没有回调 —— 最常见的原因是注册时定位总开关是关着的，
     *   用户去打开了开关又切回来，此时必须重新注册才能拿到数据。
     *   用一个 2 秒的最小间隔避免和 onStart 里的首次启动重复。
     */
    private fun ensureStarted() {
        val issue = GnssHelper.diagnose(this)
        if (issue != GnssIssue.READY) {
            if (!gotData) showIssue(issue)
            return
        }
        val current = session
        if (current == null) {
            startGnss()
            return
        }
        if (!gotData && SystemClock.uptimeMillis() - lastStartAt > 2_000L) {
            restartGnss()
        }
    }

    private fun restartGnss() {
        cancelWatchdog()
        GnssHelper.stop(this, session)
        session = null
        gotData = false
        startGnss()
    }

    private fun startGnss() {
        if (session != null) return

        val issue = GnssHelper.diagnose(this)
        if (issue != GnssIssue.READY) {
            showIssue(issue)
            return
        }

        gotData = false
        lastStartAt = SystemClock.uptimeMillis()
        b.btnFix.visibility = View.GONE
        b.tvQuality.text = "正在启动 GNSS 引擎，等待第一批卫星…"
        b.tvTip.text = "提示：冷启动通常需要 3~15 秒；室内靠窗也常常收不到，室外空地最快。"

        val started = GnssHelper.start(this) { list -> onGnssData(list) }
        session = started

        if (started == null) {
            b.tvQuality.text = "系统拒绝了 GNSS 状态回调。"
            b.tvTip.text = "提示：部分机型对后台定位有额外限制，请确认已授予「精确位置」权限后点刷新重试。"
            return
        }

        armWatchdog()
    }

    private fun onGnssData(list: List<GnssSatellite>) {
        gotData = true
        cancelWatchdog()
        render(list)
    }

    /**
     * 看门狗：注册成功但 5 秒内一条回调都没有。
     *
     * 这时问题已经不在权限上（否则注册会直接失败），而是系统没有把卫星状态送过来。
     * 明确说出来，比让页面一直停在「等待卫星数据…」要好 —— 用户至少知道是设备/系统侧的问题，
     * 并且有一个前往定位设置的出口可以试。
     */
    private fun armWatchdog() {
        cancelWatchdog()
        val task = Runnable {
            if (!gotData) {
                b.tvQuality.text = "已注册卫星监听，但系统没有回传任何数据。"
                b.tvTip.text = "提示：这通常意味着 GNSS 引擎没有启动或被系统限制（省电模式、后台限制、飞行模式）。请检查定位总开关后点刷新重试。"
                b.btnFix.visibility = View.VISIBLE
                b.tvQuality.tag = "watchdog"
            }
        }
        watchdog = task
        b.root.postDelayed(task, 5_000L)
    }

    private fun cancelWatchdog() {
        watchdog?.let { b.root.removeCallbacks(it) }
        watchdog = null
    }

    // ---------------------------------------------------------------- 失败原因与修复入口

    private fun showIssue(issue: GnssIssue) {
        b.btnFix.visibility = View.GONE
        b.tvQuality.tag = null

        when (issue) {
            GnssIssue.READY -> Unit

            GnssIssue.NO_HARDWARE -> {
                b.tvQuality.text = "本机没有声明 GPS 硬件，无法采集卫星信号。"
                b.tvTip.text = "提示：部分平板仅提供网络定位（Wi-Fi / 基站），没有卫星接收机，这是硬件能力限制，不是权限问题。"
            }

            GnssIssue.LOCATION_OFF -> {
                b.tvQuality.text = "定位总开关已关闭，GNSS 引擎不会启动。"
                b.tvTip.text = "提示：打开「位置信息」后返回本页会自动重新采集，不需要手动刷新。"
                b.btnFix.visibility = View.VISIBLE
                b.btnFix.text = "去开启定位"
            }

            GnssIssue.COARSE_ONLY -> {
                b.tvQuality.text = "当前只有「大致位置」权限，读取卫星状态需要「精确位置」。"
                b.tvTip.text = "提示：Android 12 起权限弹窗可以只选大致位置。请在系统设置 → 应用 → 本应用 → 权限 → 位置 中改为「精确」。"
                b.btnFix.visibility = View.VISIBLE
                b.btnFix.text = "打开权限设置"
            }

            GnssIssue.PERMISSION_MISSING -> {
                b.tvQuality.text = "尚未授予定位权限，无法读取卫星状态。"
                b.tvTip.text = "提示：Android 要求 ACCESS_FINE_LOCATION 才能注册 GNSS 状态回调。"
                b.btnFix.visibility = View.VISIBLE
                b.btnFix.text = "授予权限"
            }
        }
    }

    private fun fixAction() {
        when {
            // 看门狗超时：最可能是总开关或系统限制，直接把用户送到定位设置
            b.tvQuality.tag == "watchdog" -> openLocationSettings()

            !GnssHelper.hasFineLocation(this) && GnssHelper.hasCoarseLocation(this) ->
                openAppPermissionSettings()

            !GnssHelper.hasFineLocation(this) -> requestLocationPermissions()

            !GnssHelper.isLocationEnabled(this) -> openLocationSettings()

            else -> openLocationSettings()
        }
    }

    private fun requestLocationPermissions() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    private fun openLocationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        } catch (e: Exception) {
            toast("无法打开系统定位设置")
        }
    }

    private fun openAppPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            toast("无法打开应用设置")
        }
    }

    // ---------------------------------------------------------------- 渲染

    private fun render(list: List<GnssSatellite>) {
        val visible = list.size
        val used = list.count { it.usedInFix }
        val avg = if (visible > 0) {
            (list.sumOf { it.cn0.toDouble() } / visible).toFloat()
        } else {
            0f
        }
        val best = list.maxOfOrNull { it.cn0 } ?: 0f

        b.tvVisible.text = visible.toString()
        b.tvUsed.text = used.toString()
        b.tvAvgCno.text = if (visible > 0) String.format(Locale.US, "%.1f", avg) else "—"
        b.tvBest.text = if (visible > 0) String.format(Locale.US, "%.0f", best) else "—"
        b.tvQuality.text = GnssHelper.qualityVerdict(visible, used, avg)
        b.btnFix.visibility = View.GONE

        adapter.submit(list)
        renderConstellations(list)

        b.tvTip.text = if (visible == 0) {
            "提示：引擎已在运行，但当前一颗卫星都看不到。请靠窗或到室外后点刷新；确认定位模式不是「仅设备传感器」。"
        } else {
            "提示：载噪比（C/N0）越高信号越干净，通常 30 dB-Hz 以上可用；至少 4 颗卫星参与定位才能确定三维位置。"
        }
    }

    private fun renderConstellations(list: List<GnssSatellite>) {
        b.llConstStats.removeAllViews()

        if (list.isEmpty()) {
            b.llConstStats.addView(buildStatRow("—", "暂无可见卫星"))
            return
        }

        list.groupBy { it.constellationShort to it.constellation }
            .entries
            .sortedByDescending { it.value.size }
            .forEach { entry ->
                val (short, full) = entry.key
                val sats = entry.value
                val used = sats.count { it.usedInFix }
                val avg = (sats.sumOf { it.cn0.toDouble() } / sats.size).toFloat()
                b.llConstStats.addView(
                    buildStatRow(
                        short,
                        String.format(
                            Locale.US,
                            "%s：可见 %d · 定位 %d · 平均 %.1f dB-Hz",
                            full, sats.size, used, avg
                        )
                    )
                )
            }
    }

    private fun buildStatRow(short: String, desc: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
        }

        val chip = TextView(this).apply {
            text = short
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = ContextCompat.getDrawable(this@SatelliteActivity, R.drawable.bg_const_chip)
        }
        row.addView(chip, LinearLayout.LayoutParams(dp(48f), dp(28f)))

        val label = TextView(this).apply {
            text = desc
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(themeColor(android.R.attr.textColorSecondary))
            setPadding(dp(10f), 0, 0, 0)
        }
        row.addView(
            label,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        return row
    }

    // ---------------------------------------------------------------- 硬件信息

    private fun fillHardwareInfo() {
        b.tvDevice.text = "设备型号：${GnssHelper.deviceModel()}"
        b.tvGnssModel.text = "GNSS 接收机：${GnssHelper.gnssReceiverModel(this)}"

        val year = GnssHelper.gnssHardwareYear(this)
        b.tvGnssYear.text = "硬件年份：${if (year > 0) year.toString() else "系统未上报"}"

        val gps = if (GnssHelper.hasGpsHardware(this)) "已声明 GPS 硬件" else "未声明 GPS 硬件"
        val switch = if (GnssHelper.isLocationEnabled(this)) "定位已开启" else "定位已关闭"
        b.tvGnssSupported.text = "定位能力：$gps · $switch"
    }

    // ---------------------------------------------------------------- 工具

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    ).toInt()

    /** 解析主题属性为实际颜色，避免硬编码。 */
    private fun themeColor(attr: Int): Int {
        val value = TypedValue()
        return if (theme.resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) ContextCompat.getColor(this, value.resourceId) else value.data
        } else {
            Color.LTGRAY
        }
    }
}