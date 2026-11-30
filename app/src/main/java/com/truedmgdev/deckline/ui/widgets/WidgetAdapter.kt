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
    var actions = com.truedmgdev.deckline.data.repository.ActionState()
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount, "actions")
        }
    private fun bindAction(holder: Holder, widget: Widget) {
        val config = widget.config as? WidgetConfig.Action ?: return
        val metadata = actions.catalog.firstOrNull { it.id == config.actionId }
        val feedback = actions.feedback[config.actionId]?.takeIf {
            System.currentTimeMillis() - it.at < 10000 || it.state == "unknown"
        }
        val available =
            actions.error == null && metadata?.enabled == true &&
                metadata.availability == "available"
        val label =
            if (actions.loading) {
                "loading"
            } else {
                actions.error ?: feedback?.state
                    ?: if (available) "available" else "action_unavailable"
            }
        holder.binding.status.setText(com.truedmgdev.deckline.ui.actionLabel(label))
        holder.binding.status.accessibilityLiveRegion =
            android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        holder.binding.action.isEnabled = !editing && available && !actions.busy && !actions.loading
        holder.binding.action.setOnClickListener { action(widget, RecordAction.SELECT) }
    }
    var telemetry = com.truedmgdev.deckline.data.remote.ConnectionState()
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount, "telemetry")
        }
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() &&
            payloads.all { it == "telemetry" || it == "actions" }
        ) {
            WidgetRenderer.telemetry(holder.binding, getItem(position), telemetry)
            bindAction(holder, getItem(position))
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
            bindAction(holder, widget)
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
