package com.freedm.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

class DlAdapter(private val onCancel: (Int) -> Unit) :
    ListAdapter<DlItem, DlAdapter.VH>(object : DiffUtil.ItemCallback<DlItem>() {
        override fun areItemsTheSame(a: DlItem, b: DlItem) = a.id == b.id
        override fun areContentsTheSame(a: DlItem, b: DlItem) = a == b
    }) {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.tvName)
        val info: TextView = v.findViewById(R.id.tvInfo)
        val bar: ProgressBar = v.findViewById(R.id.progress)
        val btn: Button = v.findViewById(R.id.btnCancel)
    }

    override fun onCreateViewHolder(p: ViewGroup, t: Int) =
        VH(LayoutInflater.from(p.context).inflate(R.layout.item_download, p, false))

    override fun onBindViewHolder(h: VH, pos: Int) {
        val it = getItem(pos)
        h.name.text = it.name
        h.bar.isIndeterminate = it.total <= 0 && it.status == Status.DOWNLOADING
        if (it.total > 0) h.bar.progress = (it.downloaded * 1000 / it.total).toInt()
        val size = if (it.total > 0) "${fmtBytes(it.downloaded)} / ${fmtBytes(it.total)}" else fmtBytes(it.downloaded)
        h.info.text = when (it.status) {
            Status.DOWNLOADING -> "$size • ${fmtSpeed(it.speed)}"
            Status.RETRYING -> "$size • ${it.message}"
            Status.DONE -> "Done • $size"
            Status.FAILED -> "Failed: ${it.message}"
            Status.CANCELLED -> "Cancelled"
            Status.QUEUED -> "Starting…"
        }
        h.btn.text = if (it.active) "Cancel" else "Remove"
        h.btn.setOnClickListener { _ -> onCancel(it.id) }
    }
}
