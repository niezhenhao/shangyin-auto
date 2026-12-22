package com.shangyin.auto.music

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.shangyin.auto.R
import com.shangyin.auto.databinding.ItemSongBinding

/**
 * v4.3.3 列表行数据：歌曲 / 专辑 / 歌单 / MV / B站 / 排行榜共用一种行模型。
 */
data class SongRow(
    val title: String,
    val subtitle: String,
    val tag: String,
    val coverUrl: String? = null,
    val onClick: () -> Unit,
    val onLongClick: (() -> Boolean)? = null,
    /** v4.3.3 第②段：是否已收藏，true 时行尾显示实心心形 */
    val favorited: Boolean = false
)

/**
 * v4.3.3 统一列表适配器：RecyclerView 视图复用，滚动只做数据绑定，
 * 封面走 [CoverLoader]（内存 LRU + 磁盘缓存 + 后台线程）。
 */
class SongRowAdapter : RecyclerView.Adapter<SongRowAdapter.Holder>() {

    private val rows = ArrayList<SongRow>()

    fun submit(list: List<SongRow>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    fun clear() {
        rows.clear()
        notifyDataSetChanged()
    }

    fun count(): Int = rows.size

    class Holder(val binding: ItemSongBinding) : RecyclerView.ViewHolder(binding.root) {
        var boundUrl: String? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val inflater = LayoutInflater.from(parent.context)
        return Holder(ItemSongBinding.inflate(inflater, parent, false))
    }

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        if (position !in rows.indices) return
        val row = rows[position]
        val b = holder.binding
        b.tvSongTitle.text = row.title
        b.tvSongArtist.text = row.subtitle
        b.tvSongTag.text = row.tag
        b.tvSongTag.visibility = if (row.tag.isBlank()) {
            android.view.View.GONE
        } else {
            android.view.View.VISIBLE
        }
        b.ivSongFav.visibility = if (row.favorited) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        CoverLoader.load(
            b.root.context,
            row.coverUrl,
            b.ivSongCover,
            R.drawable.bg_ui_circle
        )
        b.root.setOnClickListener { row.onClick() }
        val long = row.onLongClick
        if (long == null) {
            b.root.setOnLongClickListener(null)
            b.root.isLongClickable = false
        } else {
            b.root.setOnLongClickListener { long() }
        }
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        holder.binding.ivSongCover.tag = null
    }

    companion object {
        /** 同一 RecyclerView 复用同一个适配器实例，避免重复挂载导致列表状态丢失 */
        fun of(rv: RecyclerView): SongRowAdapter {
            (rv.adapter as? SongRowAdapter)?.let { return it }
            val adapter = SongRowAdapter()
            rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(rv.context)
            rv.adapter = adapter
            rv.setHasFixedSize(false)
            return adapter
        }
    }
}
