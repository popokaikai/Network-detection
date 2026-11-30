package pk.wanloucs

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import pk.wanloucs.databinding.ActivityBoostBinding
import pk.wanloucs.net.BoostPrefs
import pk.wanloucs.net.SpeedBoost
import java.util.Locale

/**
 * 数据加速页（二级子页）。
 *
 * 页面上只有两件真事：
 *
 *  1. **实测**：用 1 条连接和 N 条连接各拉一次固定字节数，把两个吞吐数字摆出来，
 *     让用户自己判断并发到底有没有用。不做「一键翻倍」这种假承诺。
 *  2. **下载策略**：一个开关 + 一个并发数，存进 [BoostPrefs]，
 *     由 [pk.wanloucs.net.ApkDownloader.downloadFast] 在真正下载更新包时读取。
 *
 * 测速会真的走流量（默认 1 路 + 3 路 ≈ 6 MB），所以按钮文案与卡片说明里都写清了代价。
 */
class BoostActivity : BaseActivity() {

    private lateinit var b: ActivityBoostBinding

    /** 正在测速的标记，用来挡住连点。 */
    private var measuring = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityBoostBinding.inflate(layoutInflater)
        setContentView(b.root)

        // 二级页：左上角返回箭头结束本页
        b.toolbar.setNavigationOnClickListener { finish() }

        setupSwitch()
        setupConns()

        b.btnBoostStart.setOnClickListener { runMeasure() }

        renderState()
    }

    // ------------------------------------------------------------------ 下载策略

    /**
     * 并发分段下载开关。
     *
     * 先回填、再挂监听：反过来会让回填触发一次监听，等于开局就写一次偏好。
     */
    private fun setupSwitch() {
        b.swBoost.isChecked = BoostPrefs.enabled(this)
        b.swBoost.setOnCheckedChangeListener { _, checked ->
            BoostPrefs.setEnabled(this, checked)
            renderState()
        }
    }

    /** 并发路数：弹出 1..6 让用户选，选完立刻生效。 */
    private fun setupConns() {
        b.btnBoostConns.setOnClickListener {
            val labels = (1..6).map { n ->
                val tail = when (n) {
                    1 -> "（等于关掉并发）"
                    BoostPrefs.DEFAULT_CONNS -> "（推荐）"
                    else -> ""
                }
                "$n 路$tail"
            }.toTypedArray()

            MaterialAlertDialogBuilder(this)
                .setTitle("并发路数")
                .setSingleChoiceItems(labels, BoostPrefs.conns(this) - 1) { dialog, which ->
                    BoostPrefs.setConns(this, which + 1)
                    dialog.dismiss()
                    renderState()
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    /** 把当前策略画到界面上。只在主线程调用。 */
    private fun renderState() {
        val enabled = BoostPrefs.enabled(this)
        val conns = BoostPrefs.conns(this)

        // 开关开着但只有 1 路，等于没并发，如实说明而不是让用户以为开了就有用
        b.btnBoostConns.text = "并发数：$conns"
        b.tvBoostConns.text = if (enabled) {
            if (conns <= 1) {
                "当前 1 路：等同于单连接下载，没有并发收益。"
            } else {
                "当前 $conns 路：下载更新包时会拆成 $conns 段并行取，再按顺序拼成整包。"
            }
        } else {
            "并发下载已关闭，更新包走单连接下载。"
        }

        b.tvBoostState.text = when {
            !enabled -> "状态：未启用。开启后只影响本应用自己的下载，不改系统网络参数。"
            conns <= 1 -> "状态：已开启但只有 1 路，实际未并发。"
            else -> "状态：已启用（$conns 路）。服务端不支持 Range 时会自动退回单连接。"
        }
    }

    // ------------------------------------------------------------------ 测速

    /**
     * 实测并发收益：先 1 路，再 [BoostPrefs.conns] 路，比较两次的总吞吐。
     *
     * 两次测量串行执行，避免互相抢带宽把结果做小。
     * 任一次失败就整体判失败 —— 半路断掉的数据算出来的倍率没有意义。
     */
    private fun runMeasure() {
        if (measuring) return
        val conns = BoostPrefs.conns(this).coerceIn(1, 6)
        if (conns <= 1) {
            b.tvBoostSpeed.text =
                "并发数是 1，没有可比对象。\n先在上面的「并发数」里选 3 路以上再测。"
            return
        }

        measuring = true
        b.btnBoostStart.isEnabled = false
        b.btnBoostStart.text = "测速中…"
        b.tvBoostSpeed.text = "正在用 1 条连接测…\n（约 ${SpeedBoost.PER_CONN_BYTES / 1_000_000} MB）"

        lifecycleScope.launch {
            try {
                val single = SpeedBoost.measure(1)
                if (isFinishing || isDestroyed) return@launch
                b.tvBoostSpeed.text =
                    "1 路：${kb(single.kbps)}\n正在用 $conns 条连接测…"

                val multi = SpeedBoost.measure(conns)
                if (isFinishing || isDestroyed) return@launch

                val gain = SpeedBoost.gain(single, multi)
                b.tvBoostSpeed.text = buildString {
                    append("1 路：").append(kb(single.kbps)).append('\n')
                    append("$conns 路：").append(kb(multi.kbps)).append('\n')
                    append("倍率：").append(String.format(Locale.US, "%.2f×", gain)).append('\n')
                    append(advice(gain))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                b.tvBoostSpeed.text = "测速失败：${e.message ?: "未知错误"}\n" +
                    "可能是网络不支持、被限速，或者 Cloudflare 端点暂时不可达。"
            } finally {
                measuring = false
                if (!isFinishing && !isDestroyed) {
                    b.btnBoostStart.isEnabled = true
                    b.btnBoostStart.text = "重新测速"
                }
            }
        }
    }

    /** 按倍率给一句人话建议。阈值刻意保守：±5% 在手机网络里就是噪声。 */
    private fun advice(gain: Double): String = when {
        gain <= 0.0 -> "本次数据不完整，建议重测。"
        gain >= 1.15 -> "并发有明显收益，建议开启「并发分段下载」。"
        gain >= 1.05 -> "并发略有提升，可以开；不明显的话关了也行。"
        else -> "并发没有收益（甚至更慢），建议保持关闭。"
    }

    private fun kb(kbps: Long): String =
        String.format(Locale.US, "%.2f MB/s", kbps / 1024.0)

    /**
     * 页面销毁时把标记复位。
     *
     * 测速协程挂在 lifecycleScope 上，页面销毁会自动取消，这里只需要把本地标记清掉，
     * 免得同一实例被复用（配置变更）时按钮永久停在「测速中」。
     */
    override fun onDestroy() {
        measuring = false
        super.onDestroy()
    }
}
