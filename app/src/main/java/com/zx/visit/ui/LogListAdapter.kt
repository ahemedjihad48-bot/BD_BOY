package com.zx.visit.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.zx.visit.R
import com.zx.visit.service.LogLine

class LogListAdapter : RecyclerView.Adapter<LogListAdapter.Holder>() {

    private var items: List<LogLine> = emptyList()

    fun submit(list: List<LogLine>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_log_line, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.tvTime.text = "[${item.time}]"
        holder.tvBody.text = item.text
        val colorRes = when (item.level) {
            "OK" -> R.color.accent_green
            "WARN" -> R.color.accent_amber
            "ERR" -> R.color.accent_red
            else -> R.color.accent_cyan
        }
        holder.tvBody.setTextColor(ContextCompat.getColor(holder.itemView.context, colorRes))
    }

    override fun getItemCount(): Int = items.size

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val tvTime: TextView = v.findViewById(R.id.tvLogTime)
        val tvBody: TextView = v.findViewById(R.id.tvLogBody)
    }
}
