package pk.wanloucs

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import pk.wanloucs.databinding.ItemSatelliteBinding
import pk.wanloucs.net.GnssHelper
import pk.wanloucs.net.GnssSatellite
import java.util.Locale

/**
 * 卫星明细列表适配器。
 * 排序：参与定位的优先，其次按载噪比从强到弱。
 */
class SatelliteAdapter : RecyclerView.Adapter<SatelliteAdapter.VH>() {

    private val items = mutableListOf<GnssSatellite>()

    fun submit(list: List<GnssSatellite>) {
        items.clear()
        items.addAll(
            list.sortedWith(
                compareByDescending<GnssSatellite> { it.usedInFix }
                    .thenByDescending { it.cn0 }
            )
        )
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemSatelliteBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    class VH(private val b: ItemSatelliteBinding) : RecyclerView.ViewHolder(b.root) {

        fun bind(s: GnssSatellite) {
            b.tvConst.text = s.constellationShort
            b.tvName.text = "PRN ${s.svId}"
            b.tvCno.text = String.format(Locale.US, "%.1f dB-Hz", s.cn0)
            b.bar.progress = s.cn0.coerceIn(0f, GnssHelper.CNO_MAX).toInt()

            val used = if (s.usedInFix) "参与定位" else "未参与定位"
            b.tvMeta.text = String.format(
                Locale.US,
                "仰角 %.0f° · 方位 %.0f° · %s",
                s.elevation, s.azimuth, used
            )
        }
    }
}