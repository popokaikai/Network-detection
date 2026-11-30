package pk.wanloucs

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telephony.CellSignalStrengthNr
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import pk.wanloucs.databinding.ActivityNr5gBinding
import pk.wanloucs.net.Nr5gInspector
import pk.wanloucs.net.Nr5gSnapshot
import java.util.concurrent.Executor

/**
 * 5G-A（5G-Advanced）检测页。
 *
 * 结论分两件事说清楚：
 *  - 「支持」= 机型具备 5G NR 能力（有蜂窝模块且系统支持 NR；公开 SDK 无 NR 专用特性名）。
 *  - 「拥有」= 当前小区的运营商覆盖类型上报为 OVERRIDE_NETWORK_TYPE_NR_ADVANCED。
 *
 * 覆盖类型与信号强度都只能靠 TelephonyCallback 实时推送，
 * 因此页面在 onStart 注册回调、onStop 注销，尽量减少对系统资源的占用。
 * 注意：公开 SDK 里没有可同步读取覆盖类型的接口（getDisplayInfo 不在 android.jar 中），
 * 所以「首帧」只能靠注册回调时系统主动推送的那一次；点「重新检测」则走注销重注册来触发重推。
 */
class Nr5gActivity : BaseActivity() {

    private lateinit var b: ActivityNr5gBinding

    /** 实时覆盖类型，默认 NONE（未接入蜂窝数据时运营商不会上报）。 */
    private var liveOverride = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE

    /** 最近一次收到的信号强度快照，供 render 复用。 */
    private var liveSignal: SignalStrength? = null

    private var displayCallback: TelephonyCallback? = null
    private var askedPermission = false

    /**
     * 是否已收到过系统的覆盖类型推送。
     *
     * 公开 SDK 读不到同步值，注册后到第一次推送之间有一个短暂空窗（通常几十毫秒，
     * 差机型可能更久）。这段时间里如果直接按「NONE」下结论，用户会先看到一句
     * 「不在 5G-A」再跳变，观感很差，所以空窗期先显示「正在读取」。
     */
    private var hasLiveOverride = false

    /** 空窗兜底：超过 [overrideWaitMs] 仍无推送，就按静态结论照实显示。 */
    private var overrideTimedOut = false

    /** 等系统推送覆盖类型的耐心时长。太短会误伤慢机型，太长会让用户干等。 */
    private val overrideWaitMs = 1_200L

    private val fallbackHandler = Handler(Looper.getMainLooper())
    private val fallbackRunnable = Runnable {
        overrideTimedOut = true
        render()
    }

    /**
     * 主线程 Executor，供 registerTelephonyCallback 使用。
     * 注意：不能命名为 mainExecutor —— Context 自 API 28 起自带 getMainExecutor()，
     * Kotlin 属性生成的 getter 会与之 JVM 签名冲突（Accidental override）。
     */
    private val cbExecutor: Executor by lazy { ContextCompat.getMainExecutor(this) }

    private val phoneStateLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            // 无论是否授权都渲染一次：未授权时网络类型显示「未知」，但设备能力仍可读
            render()
            if (!granted) {
                toastHint("未授权读取电话状态，数据网络类型与信号强度可能显示为「未知」")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityNr5gBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.glassNav.setCurrent(NavTab.NR5G)
        b.btnRefresh.setOnClickListener { refresh() }

        render()
        ensurePermissionThenRender()
    }

    override fun onStart() {
        super.onStart()
        registerDisplayInfo()
    }

    override fun onStop() {
        super.onStop()
        fallbackHandler.removeCallbacks(fallbackRunnable)
        unregisterDisplayInfo()
    }

    // ------------------------------------------------------------ 覆盖类型与信号监听

    private fun registerDisplayInfo() {
        if (displayCallback != null) return
        val tm = Nr5gInspector.telephony(this)
        if (tm == null) {
            // 这台设备没有电话模块，没什么可等：直接按静态结论显示
            overrideTimedOut = true
            return
        }
        // 注意：公开 SDK 里**没有**能同步读取覆盖类型的接口。
        // TelephonyManager.getDisplayInfo() 不在 android.jar 中（编译期直接不可见），
        // 所以这里没法"先取一次初值"。所幸注册 DisplayInfoListener 的瞬间，
        // 系统会把当前 TelephonyDisplayInfo 主动推送一次，首帧很快会被纠正。


        val cb = object :
            TelephonyCallback(),
            TelephonyCallback.DisplayInfoListener,
            TelephonyCallback.SignalStrengthsListener {

            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                liveOverride = telephonyDisplayInfo.overrideNetworkType
                hasLiveOverride = true
                fallbackHandler.removeCallbacks(fallbackRunnable)
                render()
            }

            override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                liveSignal = signalStrength
                renderSignal()
            }
        }
        try {
            tm.registerTelephonyCallback(cbExecutor, cb)
            displayCallback = cb

            // 开始计时：注册后系统会主动推送一次当前覆盖类型；
            // 若这段时间内仍没等到，就认为这台设备不推送，按静态结论照实显示。
            overrideTimedOut = false
            fallbackHandler.removeCallbacks(fallbackRunnable)
            fallbackHandler.postDelayed(fallbackRunnable, overrideWaitMs)

            render()
        } catch (e: Exception) {
            // 部分机型 / 未授权电话状态时注册会抛异常，忽略即可，页面仍有静态结论
            displayCallback = null
            // 注册失败就没有「等推送」这回事了，别让页面卡在「正在读取」
            overrideTimedOut = true
            render()
        }
    }

    private fun unregisterDisplayInfo() {
        val cb = displayCallback ?: return
        displayCallback = null
        try {
            Nr5gInspector.telephony(this)?.unregisterTelephonyCallback(cb)
        } catch (e: Exception) {
            // ignore
        }
    }

    // ------------------------------------------------------------ 渲染

    /**
     * 用户点「重新检测」。
     *
     * 既然读不到同步值，就换条路：先把监听注销、再注册一次。
     * 注册的瞬间系统会重新推送当前 TelephonyDisplayInfo，效果等同「重新读一次」。
     */
    private fun refresh() {
        unregisterDisplayInfo()
        registerDisplayInfo()
        render()
        if (!Nr5gInspector.hasPhoneState(this)) {
            ensurePermissionThenRender()
        }
    }

    private fun ensurePermissionThenRender() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

        render()
        if (granted || askedPermission) return
        askedPermission = true
        phoneStateLauncher.launch(Manifest.permission.READ_PHONE_STATE)
    }

    private fun render() {
        val s = Nr5gInspector.snapshot(this, liveOverride)

        b.tvVerdict.text = if (!hasLiveOverride && !overrideTimedOut) {
            // 空窗期先不下结论，避免「先说不支持、再跳成支持」
            "正在读取覆盖类型…"
        } else {
            Nr5gInspector.verdict(s, liveOverride)
        }
        b.tvVerdictSub.text = explain(s)

        b.tvNetType.text = s.networkTypeLabel
        b.tvOverride.text = s.overrideLabel
        renderSignal()

        b.tvDevice.text = "设备型号：${s.device}"
        b.tvSoc.text = "SoC 型号：${s.socModel}"
        b.tvNrFeature.text = if (s.nrHardware) {
            "5G NR 能力：推断支持（有蜂窝模块 + 系统支持 NR；公开 API 无法精确查询）"
        } else {
            "5G NR 能力：不支持（无蜂窝模块或系统版本过低）"
        }
        b.tvSim.text = "运营商：${s.simOperator}"
        b.tvSystem.text = "系统版本：${s.androidRelease}"
    }

    /**
     * 信号强度：等级 + NR 的 SS-RSRP。
     *
     * 只显示等级是不够的 —— 等级被系统量化成 5 档，看不到「同一格里到底差多少」。
     * 接入 NR 时额外给出 SS-RSRP（dBm），它才是判断信号真实强弱的原始值。
     */
    private fun renderSignal() {
        val ss = liveSignal
        if (ss == null) {
            b.tvSignal.text = if (Nr5gInspector.hasPhoneState(this)) "等待上报" else "需电话权限"
            return
        }
        val level = try {
            ss.level
        } catch (e: Exception) {
            0
        }
        val label = signalLabel(level)
        val rsrp = try {
            ss.cellSignalStrengths
                .filterIsInstance<CellSignalStrengthNr>()
                .maxByOrNull { it.ssRsrp }
                ?.ssRsrp
        } catch (e: Exception) {
            null
        }
        b.tvSignal.text = if (rsrp != null && rsrp < 0) "$label · ${rsrp}dBm" else label
    }

    private fun signalLabel(level: Int): String = when (level) {
        0 -> "无信号"
        1 -> "很弱"
        2 -> "较弱"
        3 -> "良好"
        else -> "很强"
    }

    /** 结论下方的一句补充解释，随状态切换。 */
    private fun explain(s: Nr5gSnapshot): String = when {
        Nr5gInspector.isNrAdvanced(liveOverride) ->
            "当前小区已按 NR R18（5G-Advanced）上报覆盖类型，判定为「已拥有 5G-A」。"

        !s.hasTelephony ->
            "系统未检测到蜂窝通信模块（平板 / Wi-Fi 版设备通常如此）。"

        !s.nrHardware ->
            "机型未声明 5G NR 硬件能力，因此只能到 4G；5G-A 完全建立在 5G NR 之上。"

        s.nrConnected ->
            "已接入 5G，但小区尚未上报 5G-A 覆盖类型；「支持」不等于「正在使用」。"

        !s.phoneStateGranted ->
            "未授予「电话状态」权限，读不到数据网络类型，无法判断是否接入 5G。"

        else ->
            "当前不在 5G 上。请确认已打开移动数据、处于 5G 覆盖范围内，并等待 10 秒左右再刷新。"
    }

    private fun toastHint(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
    }
}