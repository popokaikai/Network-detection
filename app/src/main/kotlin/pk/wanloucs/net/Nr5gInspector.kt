package pk.wanloucs.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/** 一次性读取的蜂窝网络 / 5G 能力快照。 */
data class Nr5gSnapshot(
    val hasTelephony: Boolean,
    val nrHardware: Boolean,
    val dataNetworkType: Int,
    val networkTypeLabel: String,
    val overrideType: Int,
    val overrideLabel: String,
    val nrConnected: Boolean,
    val nrAdvancedNow: Boolean,
    val device: String,
    val socModel: String,
    val simOperator: String,
    val androidRelease: String,
    /** 是否已授予 READ_PHONE_STATE —— 没有它就读不到数据网络类型，必须与「无网络」区分开。 */
    val phoneStateGranted: Boolean
)

/**
 * 5G / 5G-A（5G-Advanced）能力检测。
 *
 * 判定依据：
 * 1. 是否具备蜂窝模块（PackageManager.FEATURE_TELEPHONY；公开 SDK 里没有 NR 专用特性名，
 *    故另以系统版本推断 NR 射频能力）
 * 2. 当前数据网络类型（TelephonyManager.getDataNetworkType，需 READ_PHONE_STATE）
 * 3. 运营商上报的覆盖类型（TelephonyDisplayInfo.overrideNetworkType）——
 *    Android 只能通过这个通道得知「运营商把当前小区标称为 5G-A」，
 *    没有公开 API 可以查询「设备是否具备 5G-A 能力」，因此结论以能力推断 + 实际网络状态分开呈现。
 *
 * 关于覆盖类型：它本质上是**实时值**，只能由 TelephonyCallback 持续推送。
 * 公开 SDK 里没有可同步读取它的方法 —— TelephonyManager 并没有 getDisplayInfo()，
 * 该调用目标不在 android.jar 中（编译期直接不可见），所以快照里的覆盖类型只能由调用方传入。
 * 旧实现把覆盖类型写死成 NONE，导致快照里的 nrConnected / nrAdvancedNow 永远是 false。
 */
object Nr5gInspector {

    /**
     * TelephonyManager.NETWORK_TYPE_LTE_CA 在公开 SDK 中是 @hide 常量（值为 19），
     * 直接引用会编译失败，所以这里按官方数值复刻一份自用常量。
     */
    private const val NETWORK_TYPE_LTE_CA = 19

    fun telephony(context: Context): TelephonyManager? =
        context.getSystemService(TelephonyManager::class.java)

    fun hasPhoneState(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.READ_PHONE_STATE
    ) == PackageManager.PERMISSION_GRANTED

    fun networkTypeLabel(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
        NETWORK_TYPE_LTE_CA -> "4G LTE-A（载波聚合）"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "3G HSPA+"
        TelephonyManager.NETWORK_TYPE_UMTS -> "3G UMTS"
        TelephonyManager.NETWORK_TYPE_CDMA -> "2G CDMA"
        TelephonyManager.NETWORK_TYPE_EDGE -> "2G EDGE"
        TelephonyManager.NETWORK_TYPE_GPRS -> "2G GPRS"
        TelephonyManager.NETWORK_TYPE_GSM -> "2G GSM"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "Wi-Fi 通话（IWLAN）"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "未知 / 无数据连接"
        else -> "其他（type=$type）"
    }

    fun overrideLabel(type: Int): String = when (type) {
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE -> "无覆盖上报"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO -> "LTE-A Pro"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> "LTE 载波聚合"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA -> "5G NSA（非独立组网）"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE -> "5G NSA 毫米波"
        TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "5G-A（5G-Advanced）"
        else -> "其他（type=$type）"
    }

    fun isNrAdvanced(overrideType: Int): Boolean =
        overrideType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED

    /** 当前是否接入 5G（含 NSA / SA / 毫米波，以覆盖类型或数据网络类型任一命中为准）。 */
    fun isOnNr(networkType: Int, overrideType: Int): Boolean =
        networkType == TelephonyManager.NETWORK_TYPE_NR || overrideType in intArrayOf(
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA,
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE,
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
        )

    /**
     * 读取当前快照。
     *
     * [overrideType] 由调用方传入最新的实时覆盖类型（来自 TelephonyCallback）。
     * 所有可能抛权限异常的调用都已包裹。
     */
    fun snapshot(
        context: Context,
        overrideType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE
    ): Nr5gSnapshot {
        val pm = context.packageManager
        val hasTelephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        // PackageManager 里没有公开的 FEATURE_TELEPHONY_NR 特性名（只有 FEATURE_TELEPHONY
        // 及 _GSM / _CDMA / _EUICC 等子项），其它公开 API 也无法直接询问「是否具备 NR 射频」。
        // 因此这里退一步推断：有蜂窝模块 + 系统本身支持 NR（NR 自 Android 10 / API 29 引入）。
        // 该判断偏乐观，但后面 verdict() 会用实际网络类型把「有硬件没接入」的情况兜住。
        val nrHardware = hasTelephony && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val tm = telephony(context)
        val granted = hasPhoneState(context)

        val type = try {
            tm?.dataNetworkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
        } catch (e: SecurityException) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        } catch (e: Exception) {
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        }

        val nrConnected = isOnNr(type, overrideType)

        val operator = try {
            tm?.simOperatorName?.takeIf { it.isNotBlank() } ?: "未识别（无 SIM 或未注册）"
        } catch (e: Exception) {
            "未识别（无 SIM 或未注册）"
        }

        return Nr5gSnapshot(
            hasTelephony = hasTelephony,
            nrHardware = nrHardware,
            dataNetworkType = type,
            networkTypeLabel = networkTypeLabel(type),
            overrideType = overrideType,
            overrideLabel = overrideLabel(overrideType),
            nrConnected = nrConnected,
            nrAdvancedNow = isNrAdvanced(overrideType),
            device = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
            socModel = if (Build.SOC_MODEL.isNullOrBlank()) "系统未提供" else Build.SOC_MODEL,
            simOperator = operator,
            androidRelease = "Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）",
            phoneStateGranted = granted
        )
    }

    /**
     * 一句话结论：是否具备 5G-A 能力 / 当前是否真的在 5G-A 上。
     *
     * 分支顺序按「信息量从强到弱」排列：先给出确定的好消息（真的在 5G-A 上），
     * 再按 NSA / SA / 4G 逐级退让，最后才是「读不到」。这样用户看到的结论始终是
     * 当前最确定的那一条，而不是笼统的「不支持」。
     */
    fun verdict(s: Nr5gSnapshot, liveOverride: Int): String = when {
        !s.hasTelephony -> "本机没有蜂窝通信模块，无法使用 5G / 5G-A。"

        !s.nrHardware -> "系统未声明 5G NR 硬件能力，只能使用 4G 及以下网络。"

        liveOverride == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED ->
            "已拥有 5G-A：运营商当前小区上报为 5G-Advanced（NR R18）。"

        liveOverride == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE ->
            "当前接入 5G 毫米波（NSA），小区未上报 5G-A 覆盖。"

        liveOverride == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ->
            "当前接入 5G NSA（非独立组网），小区未上报 5G-A 覆盖。"

        s.dataNetworkType == TelephonyManager.NETWORK_TYPE_NR ->
            "当前接入 5G SA（独立组网），小区未上报 5G-A 覆盖。"

        s.dataNetworkType == NETWORK_TYPE_LTE_CA ->
            "当前接入 4G LTE-A（载波聚合），尚未进入 5G。"

        s.dataNetworkType == TelephonyManager.NETWORK_TYPE_LTE ->
            "当前接入 4G LTE，尚未进入 5G。"

        s.dataNetworkType == TelephonyManager.NETWORK_TYPE_UNKNOWN && !s.phoneStateGranted ->
            "读不到数据网络类型：尚未授予「电话状态」权限。"

        s.dataNetworkType == TelephonyManager.NETWORK_TYPE_UNKNOWN ->
            "读不到数据网络类型：可能未开移动数据，或当前没有蜂窝注册。"

        else -> "当前接入 ${s.networkTypeLabel}，尚未进入 5G。"
    }
}