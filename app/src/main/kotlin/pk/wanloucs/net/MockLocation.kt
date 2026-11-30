package pk.wanloucs.net

import android.app.AppOpsManager
import android.content.Context
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.Process
import android.os.SystemClock

/**
 * 虚拟定位：往系统的「模拟位置」通道写坐标。
 *
 * ## 技术边界（必须讲清楚，不能假装能改 GPS）
 *
 * 应用**不能**伪造真实的 GNSS 信号，也改不了别的 App 读到的原始卫星数据。
 * Android 给普通应用留的唯一正经口子是「测试位置提供器」：
 *
 *  1. 用户在 **开发者选项 → 选择模拟位置信息应用** 里把本应用选上；
 *  2. 应用才有资格 `addTestProvider` / `setTestProviderLocation`；
 *  3. 之后系统会用这份坐标**替换**掉位置提供器的输出，其它 App 通过
 *     `LocationManager` / FusedLocation 读到的就是这里的值。
 *
 * 没在第 1 步被选上时，第 2 步会抛 [SecurityException] —— 这里如实转成一句人话提示，
 * 而不是悄悄失败让用户以为「功能坏了」。
 *
 * 顺带说明：不做 hook、不做无障碍注入、不改系统文件，也不用 root。所以设置没开就真的用不了，
 * 这既是限制，也是这个功能不越界的原因。
 */
object MockLocation {

    /** 两个 provider 名。用 val 而不是 const：Java 里的静态字符串在 Kotlin 不算编译期常量。 */
    private val GPS = LocationManager.GPS_PROVIDER
    private val NETWORK = LocationManager.NETWORK_PROVIDER

    private fun manager(context: Context): LocationManager? =
        context.getSystemService(LocationManager::class.java)

    /**
     * 本应用是否已经被选为「模拟位置信息应用」。
     *
     * 走 AppOps 的 `MOCK_LOCATION` 操作而不是查 `Settings.Secure` 里的
     * `mock_location` 列表：后者在 Android 12 之后改成按包名记录，直接解析字符串很容易误判。
     */
    fun isSelected(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        return try {
            val mode = ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_MOCK_LOCATION,
                Process.myUid(),
                context.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 写入一次坐标。成功返回 null，失败返回给用户看的原因。
     *
     * 同时写 GNSS 与 NETWORK 两个 provider：只写 GPS 的话，那些优先用融合定位
     * （很多 App 走 FusedLocation）的实现可能还是读到基站/ WiFi 的位置。
     */
    fun push(context: Context, lat: Double, lon: Double, altMeters: Double = 0.0): String? {
        val lm = manager(context) ?: return "本机没有定位服务"
        if (lat !in -90.0..90.0) return "纬度要在 -90 到 90 之间"
        if (lon !in -180.0..180.0) return "经度要在 -180 到 180 之间"

        return try {
            ensureProvider(lm, GPS)
            ensureProvider(lm, NETWORK)
            lm.setTestProviderLocation(GPS, build(GPS, lat, lon, altMeters))
            lm.setTestProviderLocation(NETWORK, build(NETWORK, lat, lon, altMeters))
            null
        } catch (e: SecurityException) {
            "系统没有把本应用设为「模拟位置信息应用」，请到开发者选项里选上"
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    /** 停止模拟：关掉并移除测试 provider，让系统回到真实定位。 */
    fun clear(context: Context) {
        val lm = manager(context) ?: return
        for (name in listOf(GPS, NETWORK)) {
            try {
                lm.setTestProviderEnabled(name, false)
            } catch (e: Exception) {
                // 没加过就没什么可关的
            }
            try {
                lm.removeTestProvider(name)
            } catch (e: Exception) {
                // 同上，忽略
            }
        }
    }

    // ------------------------------------------------------------ 内部

    /**
     * 注册测试 provider。
     *
     * `addTestProvider` 在两种情况下会抛 [IllegalArgumentException]：已经注册过，
     * 或者系统里本来就有同名真实 provider（GPS 就属于后者）。这两种都不影响后面写坐标，
     * 所以吞掉；真正没权限时抛的是 [SecurityException]，那个必须往上交给用户看。
     */
    private fun ensureProvider(lm: LocationManager, name: String) {
        try {
            lm.addTestProvider(
                name,
                false, // requiresNetwork
                false, // requiresSatellite
                false, // requiresCell
                false, // hasMonetaryCost
                true, // supportsAltitude
                true, // supportsSpeed
                true, // supportsBearing
                Criteria.POWER_LOW,
                Criteria.ACCURACY_FINE
            )
        } catch (e: SecurityException) {
            throw e
        } catch (e: IllegalArgumentException) {
            // 已注册过 / 系统已有同名 provider：继续往下写坐标即可
        }
        try {
            lm.setTestProviderEnabled(name, true)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            // ignore
        }
    }

    /** 造一条带完整新鲜度信息的位置：时间戳不更新的话，系统会当成过期数据丢掉。 */
    private fun build(provider: String, lat: Double, lon: Double, altMeters: Double): Location =
        Location(provider).apply {
            latitude = lat
            longitude = lon
            altitude = altMeters
            accuracy = 3f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            verticalAccuracyMeters = 3f
            speedAccuracyMetersPerSecond = 0.5f
            bearingAccuracyDegrees = 1f
        }
}