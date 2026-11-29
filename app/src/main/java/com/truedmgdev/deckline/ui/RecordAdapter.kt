package com.truedmgdev.deckline.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.ItemRecordBinding

data class RecordRow(
    val id: String,
    val name: String,
    val detail: String,
    val selected: Boolean,
    val up: Boolean = false,
    val down: Boolean = false
)
enum class RecordAction { SELECT, EDIT, DELETE, UP, DOWN, CONNECTION }
class RecordAdapter(
    private val reorder: Boolean,
    private val connections: Boolean = false,
    private val action: (RecordRow, RecordAction) -> Unit
) : ListAdapter<RecordRow, RecordAdapter.Holder>(object : DiffUtil.ItemCallback<RecordRow>() {
    override fun areItemsTheSame(oldItem: RecordRow, newItem: RecordRow) = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: RecordRow, newItem: RecordRow) = oldItem == newItem
}) {
    class Holder(val binding: ItemRecordBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemRecordBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        with(holder.binding) {
            connection.isVisible = connections
            connection.contentDescription =
                root.context.getString(R.string.connection_menu) + ": " + row.name
            connection.setOnClickListener { action(row, RecordAction.CONNECTION) }
            name.text = row.name
            name.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (connections) R.drawable.ic_devices else 0,
                0,
                0,
                0
            )
            TextViewCompat.setCompoundDrawableTintList(name, name.textColors)
            name.compoundDrawablePadding = (8 * root.resources.displayMetrics.density).toInt()
            detail.text = row.detail
            select.setText(if (row.selected) R.string.selected else R.string.select)
            select.isEnabled = !row.selected
            select.setOnClickListener { action(row, RecordAction.SELECT) }
            edit.setOnClickListener { action(row, RecordAction.EDIT) }
            delete.setOnClickListener { action(row, RecordAction.DELETE) }
            edit.contentDescription = root.context.getString(R.string.edit_named, row.name)
            delete.contentDescription = root.context.getString(R.string.delete_named, row.name)
            this.reorder.isVisible = this@RecordAdapter.reorder
            up.isEnabled = row.up
            down.isEnabled = row.down
            up.contentDescription = root.context.getString(R.string.move_named_up, row.name)
            down.contentDescription = root.context.getString(R.string.move_named_down, row.name)
            up.setOnClickListener { action(row, RecordAction.UP) }
            down.setOnClickListener { action(row, RecordAction.DOWN) }
        }
    }
}
