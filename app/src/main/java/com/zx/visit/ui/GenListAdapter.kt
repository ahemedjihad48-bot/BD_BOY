package com.zx.visit.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.zx.visit.R

class GenListAdapter : RecyclerView.Adapter<GenListAdapter.Holder>() {

    private var items: List<String> = emptyList()

    fun submit(list: List<String>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_gen_account, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val line = items[position]
        holder.tv.text = line
        val col = when {
            line.startsWith("✓") -> R.color.accent_green
            line.startsWith("×") -> R.color.accent_red
            else -> R.color.text_secondary
        }
        holder.tv.setTextColor(ContextCompat.getColor(holder.itemView.context, col))
    }

    override fun getItemCount(): Int = items.size

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val tv: TextView = v.findViewById(R.id.tvGenRow)
    }
}
