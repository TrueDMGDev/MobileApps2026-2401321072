package com.truedmgdev.deckline.ui.widgets

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.google.android.material.color.MaterialColors
import com.truedmgdev.deckline.data.remote.MetricReading
import com.truedmgdev.deckline.data.remote.Observation
import com.truedmgdev.deckline.domain.model.MetricStyle

/** Draws observations only. Missing values and long intervals break graph paths. */
class MetricPlaceholderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    var style: MetricStyle = MetricStyle.BAR
    private var reading = MetricReading(null, "", null, false)
    private var history: List<Observation> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth =
            resources.displayMetrics.density * 2
    }
    fun update(value: MetricReading, observations: List<Observation>) {
        reading = value
        history =
            observations
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = resources.displayMetrics.density * 4
        val left = p
        val top = p
        val right = width - p
        val bottom = height - p
        val maximum =
            reading.maximum
                ?: maxOf(reading.value ?: 0.0, history.maxOfOrNull { it.value ?: 0.0 } ?: 0.0, 1.0)
        val fraction = reading.value?.div(maximum)?.coerceIn(0.0, 1.0)?.toFloat()
        paint.style = Paint.Style.STROKE
        paint.color =
            MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOutline,
                Color.GRAY
            )
        when (style) {
            MetricStyle.GAUGE -> canvas.drawArc(
                width / 2f - height / 2f + p,
                top,
                width / 2f + height / 2f - p,
                bottom,
                180f,
                180f,
                false,
                paint
            )

            MetricStyle.GRAPH -> for (line in 1..3) {
                canvas.drawLine(
                    left,
                    height * line / 4f,
                    right,
                    height * line / 4f,
                    paint
                )
            }

            else -> canvas.drawRoundRect(left, height / 2f - p, right, height / 2f + p, p, p, paint)
        }
        paint.color =
            MaterialColors.getColor(
                this,
                androidx.appcompat.R.attr.colorPrimary,
                Color.MAGENTA
            )
        when (style) {
            MetricStyle.BAR -> if (fraction != null && reading.maximum != null) {
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(
                    left,
                    height / 2f - p,
                    left + (right - left) * fraction,
                    height / 2f + p,
                    p,
                    p,
                    paint
                )
            }

            MetricStyle.GAUGE -> if (fraction !=
                null
            ) {
                canvas.drawArc(
                    width / 2f - height / 2f + p,
                    top,
                    width / 2f + height / 2f - p,
                    bottom,
                    180f,
                    180f * fraction,
                    false,
                    paint
                )
            }

            MetricStyle.GRAPH -> {
                val first = history.firstOrNull()?.at ?: return
                val duration = ((history.lastOrNull()?.at ?: first) - first).coerceAtLeast(1000)
                val path = Path()
                var previous: Observation? = null
                for (point in history) {
                    if (point.value == null) {
                        previous = null
                        continue
                    }
                    val x = left + (right - left) * (point.at - first).toFloat() / duration
                    val y =
                        bottom -
                            (bottom - top) * (point.value / maximum).coerceIn(0.0, 1.0).toFloat()
                    if (previous == null ||
                        point.at - previous.at > 2500
                    ) {
                        path.moveTo(x, y)
                    } else {
                        path.lineTo(x, y)
                    }
                    canvas.drawCircle(x, y, resources.displayMetrics.density, paint)
                    previous = point
                }
                canvas.drawPath(path, paint)
            }

            else -> Unit
        }
    }
}
