package pk.wanloucs

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import pk.wanloucs.databinding.ItemWifiApBinding
import pk.wanloucs.net.WifiAp

/**
 * 附近热点列表适配器。
 * 只负责渲染，点击事件通过构造参数回调给 WifiActivity。
 */
class WifiApAdapter(
    private val onClick: (WifiAp) -> Unit
) : ListAdapter<WifiAp, WifiApAdapter.VH>(DIFF) {

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<WifiAp>() {
            override fun areItemsTheSame(oldItem: WifiAp, newItem: WifiAp): Boolean =
                oldItem.ssid == newItem.ssid && oldItem.bssid == newItem.bssid

            override fun areContentsTheSame(oldItem: WifiAp, newItem: WifiAp): Boolean =
                oldItem == newItem
        }
    }

    inner class VH(val b: ItemWifiApBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemWifiApBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ap = getItem(position)
        val b = holder.b
        b.tvBars.text = ap.bars
        b.tvSsid.text = ap.ssid
        b.tvMeta.text = buildString {
            append(ap.securityLabel)
            append(" · ")
            append(ap.band)
            if (ap.bssid.isNotBlank()) {
                append(" · ")
                append(ap.bssid)
            }
        }
        // 右侧同时给百分比与「极佳 / 良好 / …」：只看百分比很难判断 -68 dBm 到底算不算能用
        b.tvSignal.text = "${ap.signalPercent}%\n${ap.qualityLabel}"
        b.tvSignal.textAlignment = View.TEXT_ALIGNMENT_VIEW_END
        b.root.setOnClickListener { onClick(ap) }
    }
}
