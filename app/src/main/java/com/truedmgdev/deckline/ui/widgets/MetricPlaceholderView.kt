package com.truedmgdev.deckline.ui.widgets

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import com.truedmgdev.deckline.domain.model.MetricStyle

/** Empty presentation tracks only: no data line, needle, filled bar or invented sample. */
class MetricPlaceholderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    var style: MetricStyle = MetricStyle.BAR
        set(value) {
            field = value
            invalidate()
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth =
            resources.displayMetrics.density * 2
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color =
            MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOutline,
                Color.GRAY
            )
        val p = resources.displayMetrics.density * 6
        when (style) {
            MetricStyle.GAUGE -> canvas.drawArc(
                width / 2f - height / 2f + p,
                p,
                width / 2f + height / 2f - p,
                height.toFloat() - p,
                180f,
                180f,
                false,
                paint
            )

            MetricStyle.GRAPH -> for (line in 1..3) {
                canvas.drawLine(
                    p,
                    height * line / 4f,
                    width - p,
                    height * line / 4f,
                    paint
                )
            }

            else -> canvas.drawRoundRect(
                p,
                height / 2f - p,
                width - p,
                height / 2f + p,
                p,
                p,
                paint
            )
        }
    }
}
