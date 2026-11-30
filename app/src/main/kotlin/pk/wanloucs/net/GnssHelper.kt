package pk.wanloucs.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/** 单颗可见卫星的瞬时状态。 */
data class GnssSatellite(
    val constellationType: Int,
    val constellation: String,
    val constellationShort: String,
    val svId: Int,
    val cn0: Float,
    val elevation: Float,
    val azimuth: Float,
    val usedInFix: Boolean
)

/**
 * 卫星采集不可用的原因。
 *
 * 把这几种情况分开是必要的：用户看到的「检测不到卫星」可能是完全不同的四件事，
 * 而它们的处理方式各不相同（开硬件 / 开总开关 / 给权限 / 改回精确位置）。
 * 旧实现把这四种情况统一写成一句「未收到卫星信号」，用户只能自己猜。
 */
enum class GnssIssue {
    /** 一切就绪，可以开始采集。 */
    READY,

    /** 设备没有声明 GPS 硬件（部分平板、模拟器）。 */
    NO_HARDWARE,

    /** 系统定位总开关被关闭，GNSS 引擎不会启动。 */
    LOCATION_OFF,

    /** 完全没有定位权限。 */
    PERMISSION_MISSING,

    /** 只有「大致位置」，没有精确位置 —— Android 12 起用户可以在弹窗里这样选。 */
    COARSE_ONLY
}

/**
 * GNSS（卫星定位）能力读取与状态回调封装。
 *
 * 全部使用系统原生 API，不引入 play-services-location：
 * - 卫星状态：LocationManager.registerGnssStatusCallback + GnssStatus
 * - 接收机型号：LocationManager.getGnssHardwareModelName() / getGnssYearOfHardware()
 *
 * 注册 GNSS 回调必须有 ACCESS_FINE_LOCATION 运行时授权，否则直接返回 null。
 */
object GnssHelper {

    /** 载噪比进度条上限（C/N0 常见区间 15~50 dB-Hz）。 */
    const val CNO_MAX = 50f

    /**
     * 一次采集会话。
     *
     * 除了卫星状态回调，还持有一个位置请求的监听器 —— 它是用来**唤醒 GNSS 引擎**的，
     * 见 [start] 的说明。两者必须在 [stop] 里成对注销，否则会漏掉定位请求。
     */
    class Session internal constructor(
        internal val statusCallback: GnssStatus.Callback,
        internal val locationListener: LocationListener?
    )

    fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS（美国）"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS（俄罗斯）"
        GnssStatus.CONSTELLATION_BEIDOU -> "北斗（中国）"
        GnssStatus.CONSTELLATION_GALILEO -> "Galileo（欧盟）"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS（日本）"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS（星基增强）"
        GnssStatus.CONSTELLATION_IRNSS -> "NavIC（印度）"
        else -> "未知星座"
    }

    /** 徽章用的短名。 */
    fun constellationShort(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLO"
        GnssStatus.CONSTELLATION_BEIDOU -> "BDS"
        GnssStatus.CONSTELLATION_GALILEO -> "GAL"
        GnssStatus.CONSTELLATION_QZSS -> "QZS"
        GnssStatus.CONSTELLATION_SBAS -> "SBA"
        GnssStatus.CONSTELLATION_IRNSS -> "IRN"
        else -> "UNK"
    }

    fun hasFineLocation(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    /**
     * 是否至少拿到了「大致位置」。
     *
     * Android 12 起用户在权限弹窗里可以只选「大致位置」，此时精确位置是**未授予**的。
     * 单看 [hasFineLocation] 会把这种情况误判成「完全没有权限」，
     * 让用户以为权限没给，实际上他给了，只是给得不够。
     */
    fun hasCoarseLocation(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_COARSE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return try {
            lm.isLocationEnabled
        } catch (e: Exception) {
            false
        }
    }

    /** 设备整机型号，例如 "Xiaomi 23127PN0CC (aurora)"。 */
    fun deviceModel(): String {
        val brand = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        return "$brand ${Build.MODEL}（${Build.DEVICE}）"
    }

    /**
     * GNSS 接收机（芯片）型号。Android 28+ 由厂商在 HAL 层上报，
     * 部分厂商（尤其联发科/紫光展锐部分机型）未实现，会返回 null。
     */
    fun gnssReceiverModel(context: Context): String {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return "系统未提供（无定位服务）"
        val model = try {
            lm.gnssHardwareModelName
        } catch (e: Exception) {
            null
        }
        return model?.takeIf { it.isNotBlank() } ?: "系统未提供（厂商未上报 GNSS HAL 型号）"
    }

    /** GNSS 硬件年份，返回 0 表示未上报。 */
    fun gnssHardwareYear(context: Context): Int {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return 0
        return try {
            lm.gnssYearOfHardware
        } catch (e: Exception) {
            0
        }
    }

    /** 系统是否声明 GPS 硬件。 */
    fun hasGpsHardware(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)

    /**
     * 判断当前为什么采不到卫星。
     *
     * 顺序是有意的：先看硬件有没有，再看权限，最后看总开关。
     * 硬件缺失是设备能力问题，说「请开启定位」会误导用户去反复折腾开关。
     */
    fun diagnose(context: Context): GnssIssue = when {
        !hasGpsHardware(context) -> GnssIssue.NO_HARDWARE
        !hasFineLocation(context) ->
            if (hasCoarseLocation(context)) GnssIssue.COARSE_ONLY else GnssIssue.PERMISSION_MISSING
        !isLocationEnabled(context) -> GnssIssue.LOCATION_OFF
        else -> GnssIssue.READY
    }

    /**
     * 开始采集卫星状态。返回的会话需在离开页面时交给 [stop]。
     *
     * **关键点：只注册 GnssStatus 回调是不够的。**
     * 系统只在 GNSS 引擎真正运行的时候才会派发 onSatelliteStatusChanged；
     * 如果进程里没有任何组件请求位置更新，很多机型的 GNSS 引擎根本不会启动，
     * 回调会一直静默 —— 页面就表现为「永远检测不到卫星」，连一颗都没有。
     * 因此这里在注册回调的同时请求一次持续定位（GPS_PROVIDER，1 秒一次），
     * 把引擎唤醒。这个请求的坐标结果我们并不使用，只为驱动引擎。
     */
    fun start(
        context: Context,
        onStatus: (List<GnssSatellite>) -> Unit
    ): Session? {
        if (!hasFineLocation(context)) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return null

        val callback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                val list = ArrayList<GnssSatellite>(status.satelliteCount)
                for (i in 0 until status.satelliteCount) {
                    val type = status.getConstellationType(i)
                    list += GnssSatellite(
                        constellationType = type,
                        constellation = constellationName(type),
                        constellationShort = constellationShort(type),
                        svId = status.getSvid(i),
                        cn0 = status.getCn0DbHz(i),
                        elevation = status.getElevationDegrees(i),
                        azimuth = status.getAzimuthDegrees(i),
                        usedInFix = status.usedInFix(i)
                    )
                }
                onStatus(list)
            }
        }

        return try {
            lm.registerGnssStatusCallback(callback, Handler(Looper.getMainLooper()))

            // 唤醒 GNSS 引擎：没有这个请求，部分机型不会派发卫星状态回调
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    // 只要引擎在跑就行，坐标本身不参与展示
                }
            }
            val woke = try {
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        1000L,
                        0f,
                        listener,
                        Looper.getMainLooper()
                    )
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                false
            }

            Session(callback, if (woke) listener else null)
        } catch (e: SecurityException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /** 结束采集：卫星回调与用于唤醒引擎的位置请求都要注销。 */
    fun stop(context: Context, session: Session?) {
        session ?: return
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        try {
            lm.unregisterGnssStatusCallback(session.statusCallback)
        } catch (e: Exception) {
            // ignore
        }
        val listener = session.locationListener ?: return
        try {
            lm.removeUpdates(listener)
        } catch (e: Exception) {
            // ignore
        }
    }

    /** 根据可见卫星数量与平均载噪比给出可读的质量结论。 */
    fun qualityVerdict(visible: Int, used: Int, avgCno: Float): String = when {
        visible <= 0 -> "尚未收到卫星信号。请确认已开启定位、已授予「精确位置」权限，并尽量靠窗或到室外。"
        used >= 6 && avgCno >= 32f -> "信号优良：$used 颗卫星参与定位，平均载噪比 ${"%.1f".format(avgCno)} dB-Hz，可稳定完成三维定位。"
        used in 4..5 && avgCno >= 26f -> "信号可用：$used 颗卫星参与定位，平均载噪比 ${"%.1f".format(avgCno)} dB-Hz，定位精度一般。"
        used >= 4 -> "信号偏弱：$used 颗卫星参与定位，平均载噪比仅 ${"%.1f".format(avgCno)} dB-Hz，建议移至开阔处。"
        else -> "定位未收敛：仅 $used 颗卫星参与定位（至少需要 4 颗），当前无法确定三维位置。"
    }
}