package com.lagradost.cloudstream3.ui.setup

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.plugins.PluginWrapper

/** One selectable site shown during first-time setup. */
data class SetupPluginItem(
    val wrapper: PluginWrapper,
    val key: String,
    val name: String,
    val isNsfw: Boolean,
    var isSelected: Boolean,
)

class SetupPluginAdapter(
    private val onSelectionChanged: (SetupPluginItem, Boolean) -> Unit
) : RecyclerView.Adapter<SetupPluginAdapter.ViewHolder>() {

    private val items = mutableListOf<SetupPluginItem>()

    fun submitList(newItems: List<SetupPluginItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun currentItems(): List<SetupPluginItem> = items.toList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.setup_extension_item, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], onSelectionChanged)
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val checkBox: CheckBox = itemView.findViewById(R.id.select_checkbox)
        private val nameText: TextView = itemView.findViewById(R.id.site_name)
        private val adultMarker: TextView = itemView.findViewById(R.id.adult_marker)

        fun bind(
            item: SetupPluginItem,
            onSelectionChanged: (SetupPluginItem, Boolean) -> Unit
        ) {
            checkBox.setOnCheckedChangeListener(null)
            checkBox.isChecked = item.isSelected
            nameText.text = item.name
            adultMarker.visibility = if (item.isNsfw) View.VISIBLE else View.GONE

            itemView.setOnClickListener { checkBox.performClick() }
            checkBox.setOnCheckedChangeListener { _, isChecked ->
                item.isSelected = isChecked
                onSelectionChanged(item, isChecked)
            }
        }
    }
}
