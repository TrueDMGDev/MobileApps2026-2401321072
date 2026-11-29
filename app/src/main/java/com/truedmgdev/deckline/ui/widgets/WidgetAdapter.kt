package com.truedmgdev.deckline.ui.widgets

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.ItemWidgetBinding
import com.truedmgdev.deckline.domain.model.Widget
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.ui.RecordAction

class WidgetAdapter(private val action: (Widget, RecordAction) -> Unit) :
    ListAdapter<Widget, WidgetAdapter.Holder>(object : DiffUtil.ItemCallback<Widget>() {
        override fun areItemsTheSame(oldItem: Widget, newItem: Widget) = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: Widget, newItem: Widget) = oldItem == newItem
    }) {
    var telemetry = com.truedmgdev.deckline.data.remote.ConnectionState()
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount, "telemetry")
        }
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() &&
            payloads.all { it == "telemetry" }
        ) {
            WidgetRenderer.telemetry(holder.binding, getItem(position), telemetry)
        } else {
            onBindViewHolder(holder, position)
        }
    }
    var editing = false
        set(value) {
            if (field !=
                value
            ) {
                field = value
                notifyItemRangeChanged(0, itemCount, "editing")
            }
        }
    class Holder(val binding: ItemWidgetBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemWidgetBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val widget = getItem(position)
        with(holder.binding) {
            WidgetRenderer.render(this, widget)
            WidgetRenderer.telemetry(this, widget, telemetry)
            editor.isVisible = editing
            edit.isEnabled = widget.config != WidgetConfig.Unsupported
            up.isEnabled = position > 0
            down.isEnabled = position < currentList.lastIndex
            edit.contentDescription = root.context.getString(R.string.edit_named, widget.title)
            delete.contentDescription = root.context.getString(R.string.delete_named, widget.title)
            up.contentDescription = root.context.getString(R.string.move_named_up, widget.title)
            down.contentDescription = root.context.getString(R.string.move_named_down, widget.title)
            edit.setOnClickListener { action(widget, RecordAction.EDIT) }
            delete.setOnClickListener { action(widget, RecordAction.DELETE) }
            up.setOnClickListener { action(widget, RecordAction.UP) }
            down.setOnClickListener { action(widget, RecordAction.DOWN) }
        }
    }
}
