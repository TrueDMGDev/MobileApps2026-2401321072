package com.truedmgdev.deckline.ui.widgets

import android.content.res.ColorStateList
import android.graphics.Color
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.data.remote.ConnectionState
import com.truedmgdev.deckline.data.remote.Metrics
import com.truedmgdev.deckline.data.remote.Observation
import com.truedmgdev.deckline.databinding.ItemWidgetBinding
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.Widget
import com.truedmgdev.deckline.domain.model.WidgetConfig

object WidgetRenderer {
    fun render(b: ItemWidgetBinding, widget: Widget) {
        val context = b.root.context
        b.title.text = widget.title
        b.title.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(b.title, null)
        b.unavailable.isVisible = widget.config !is WidgetConfig.Action
        b.status.isVisible = widget.config !is WidgetConfig.Metric
        b.metricVisual.isVisible = false
        b.action.isVisible = false
        b.media.isVisible = false
        b.root.strokeColor =
            MaterialColors.getColor(b.root, com.google.android.material.R.attr.colorOutline)
        when (val config = widget.config) {
            is WidgetConfig.Metric -> {
                b.detail.text =
                    context.getString(
                        R.string.widget_detail,
                        context.resources.getStringArray(R.array.metrics)[config.key.ordinal],
                        context.resources.getStringArray(
                            R.array.presentations
                        )[config.style.ordinal]
                    )
                b.metricVisual.style = config.style
                b.metricVisual.isVisible = config.style != MetricStyle.NUMERIC
            }

            is WidgetConfig.Action -> {
                b.action.isVisible = true
                b.action.text = widget.title
                val icons =
                    intArrayOf(
                        R.drawable.ic_terminal,
                        R.drawable.ic_game,
                        R.drawable.ic_lock,
                        R.drawable.ic_folder,
                        R.drawable.ic_music,
                        R.drawable.ic_power
                    )
                val colors =
                    intArrayOf(
                        0xFFC4A7FF.toInt(),
                        0xFF90CAF9.toInt(),
                        0xFFA5D6A7.toInt(),
                        0xFFFFCC80.toInt(),
                        0xFFF48FB1.toInt(),
                        Color.GRAY
                    )
                b.action.setIconResource(icons[config.icon.ordinal])
                b.action.iconTint =
                    ColorStateList.valueOf(colors[config.accent.ordinal])
                b.root.strokeColor = colors[config.accent.ordinal]
                b.detail.text = config.actionId
            }

            is WidgetConfig.Media -> {
                b.media.isVisible = true
                b.volume.isVisible = config.showVolume
                b.detail.setText(R.string.position_unavailable)
            }

            WidgetConfig.Unsupported -> b.detail.setText(R.string.unsupported_widget)
        }
    }
    fun telemetry(b: ItemWidgetBinding, widget: Widget, state: ConnectionState) {
        val config = widget.config as? WidgetConfig.Metric ?: return
        val reading = Metrics.reading(config, state.sample.takeUnless { state.stale })
        val formatted = Metrics.formatted(reading) ?: b.root.context.getString(R.string.unavailable)
        b.unavailable.text = formatted
        b.unavailable.contentDescription = "${widget.title}: $formatted"
        val observations = state.history.map {
            Observation(it.timestamp, Metrics.reading(config, it).value)
        }
        b.metricVisual.update(reading, observations)
        if (config.style == MetricStyle.GAUGE || config.style == MetricStyle.GRAPH ||
            (config.style == MetricStyle.BAR && !reading.percentage && reading.maximum != null)
        ) {
            val maximum =
                reading.maximum ?: maxOf(observations.maxOfOrNull { it.value ?: 0.0 } ?: 0.0, 1.0)
            b.detail.text = b.root.context.getString(
                R.string.range_reference,
                b.root.resources.getStringArray(R.array.metrics)[config.key.ordinal],
                Metrics.formatted(reading.copy(value = maximum))
            )
        }
    }
}
