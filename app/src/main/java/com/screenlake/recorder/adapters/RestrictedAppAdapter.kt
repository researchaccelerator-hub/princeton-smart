package com.screenlake.recorder.adapters

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.screenlake.data.model.RestrictedApp
import com.screenlake.databinding.AppItemRowBinding
import com.screenlake.databinding.AppItemRowHeaderBinding

class RestrictedAppAdapter(private val onItemClicked: (RestrictedApp) -> Unit) :
    ListAdapter<RestrictedApp, RecyclerView.ViewHolder>(WordsComparator()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = if (viewType == 1) {
        WordViewHolder.create(parent)
    } else {
        HeaderViewHolder.createHeader(parent)
    }

    override fun getItemViewType(position: Int): Int = if (getItem(position).isHeader != true) {
        1
    } else {
        2
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val current = getItem(position)
        if (holder is HeaderViewHolder) {
            holder.bindHeaderName(current.packageName)
        } else if (holder is WordViewHolder) {
            holder.bind(current)
            holder.binding.checkBox.setOnClickListener {
                // The switch has already flipped itself. Put it back to the bound value, so what
                // it shows only ever comes from the submitted list (a rejected change reverts).
                holder.binding.checkBox.isChecked = !current.isUserRestricted
                onItemClicked(current)
            }
        }
    }

    class WordViewHolder(val binding: AppItemRowBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(app: RestrictedApp) {
            binding.appIcon.setImageDrawable(app.iconDrawable)
            binding.appName.text = app.name
            // On means captured; off means the participant restricted the app.
            binding.checkBox.isChecked = !app.isUserRestricted
            // Off while a change to this app is being saved.
            binding.checkBox.isEnabled = !app.isSaving
        }

        companion object {
            fun create(parent: ViewGroup): WordViewHolder {
                val binding = AppItemRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                return WordViewHolder(binding)
            }
        }
    }

    class HeaderViewHolder(val binding: AppItemRowHeaderBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bindHeaderName(packageName: String?) {
            binding.headerName.text = packageName?.split(".")?.last() // Sets header text
        }

        companion object {
            fun createHeader(parent: ViewGroup): HeaderViewHolder {
                val binding = AppItemRowHeaderBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                return HeaderViewHolder(binding)
            }
        }
    }

    class WordsComparator : DiffUtil.ItemCallback<RestrictedApp>() {
        override fun areItemsTheSame(oldItem: RestrictedApp, newItem: RestrictedApp): Boolean =
            oldItem.packageName == newItem.packageName

        // Rows are immutable copies, so a toggled app is a new, unequal row and is bound again.
        override fun areContentsTheSame(oldItem: RestrictedApp, newItem: RestrictedApp): Boolean = oldItem == newItem
    }
}
