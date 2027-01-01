package com.screenlake.ui.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Dao
import androidx.room.Query
import com.screenlake.R
import com.screenlake.data.model.AppStat
import com.screenlake.databinding.ItemAppStatBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Adapter for the RecyclerView
class AppStatsAdapter : RecyclerView.Adapter<AppStatsAdapter.ViewHolder>() {

    private var appStats: List<AppStat> = emptyList()

    fun submitList(stats: List<AppStat>) {
        appStats = stats
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ItemAppStatBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val stat = appStats[position]
        holder.bind(stat)
    }

    override fun getItemCount(): Int = appStats.size

    class ViewHolder(private val binding: ItemAppStatBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(stat: AppStat) {
            binding.tvAppName.text = stat.appPackage
            binding.tvCount.text =
                itemView.resources.getQuantityString(R.plurals.stats_screenshot_count, stat.count.toInt(), stat.count)
        }
    }
}
