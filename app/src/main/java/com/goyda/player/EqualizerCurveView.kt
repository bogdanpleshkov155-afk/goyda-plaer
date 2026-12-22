package com.goyda.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.log10

internal class EqualizerCurveView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var levels = FloatArray(5)
    private var frequencies = intArrayOf(60, 230, 910, 4000, 14000)
    private var minimumDb = -15f
    private var maximumDb = 15f
    var accentColor: Int = 0xFF6750A4.toInt()
    var textColor: Int = 0xFF49454F.toInt()
    var gridColor: Int = 0xFFE7E0EC.toInt()
    var onBandChanged: ((Int, Float) -> Unit)? = null

    fun setBands(freqs: IntArray, values: FloatArray, minDb: Float, maxDb: Float) {
        frequencies = freqs.copyOf()
        levels = values.copyOf()
        minimumDb = minDb
        maximumDb = maxDb
        invalidate()
    }

    fun updateBand(index: Int, value: Float) {
        if (index in levels.indices) {
            levels[index] = value.coerceIn(minimumDb, maximumDb)
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = dp(48f)
        val right = width - dp(42f)
        val top = dp(18f)
        val bottom = height - dp(34f)
        if (right <= left || bottom <= top || levels.isEmpty()) return
        val plot = RectF(left, top, right, bottom)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        paint.color = gridColor
        for (step in 0..6) {
            val y = plot.top + plot.height() * step / 6f
            canvas.drawLine(plot.left, y, plot.right, y, paint)
        }
        val dbTicks = listOf("+15", "+10", "+5", "0", "-5", "-10", "-15")
        paint.style = Paint.Style.FILL
        paint.textSize = dp(10f)
        paint.color = textColor
        dbTicks.forEachIndexed { index, text ->
            val y = plot.top + plot.height() * index / 6f + dp(3f)
            canvas.drawText(text, dp(5f), y, paint)
        }
        val path = Path()
        levels.indices.forEach { index ->
            val x = plot.left + ((levels[index] - minimumDb) / (maximumDb - minimumDb)) * plot.width()
            val y = frequencyY(index, plot)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        paint.color = accentColor
        paint.strokeWidth = dp(2f)
        paint.style = Paint.Style.STROKE
        canvas.drawPath(path, paint)
        levels.indices.forEach { index ->
            val x = plot.left + ((levels[index] - minimumDb) / (maximumDb - minimumDb)) * plot.width()
            val y = frequencyY(index, plot)
            paint.style = Paint.Style.FILL
            paint.color = accentColor
            canvas.drawCircle(x, y, dp(5f), paint)
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(x, y, dp(2f), paint)
            paint.color = textColor
            paint.textSize = dp(9f)
            val label = when {
                frequencies[index] >= 1000 -> "${frequencies[index] / 1000}k"
                else -> frequencies[index].toString()
            }
            canvas.drawText(label, plot.right + dp(5f), y + dp(3f), paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val plotTop = dp(18f)
        val plotBottom = height - dp(34f)
        if (levels.isEmpty() || plotBottom <= plotTop) return false
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val index = ((event.y - plotTop) / (plotBottom - plotTop) * levels.size)
                    .toInt().coerceIn(0, levels.lastIndex)
                val plotLeft = dp(48f)
                val plotRight = width - dp(42f)
                val fraction = ((event.x - plotLeft) / (plotRight - plotLeft)).coerceIn(0f, 1f)
                val value = minimumDb + fraction * (maximumDb - minimumDb)
                levels[index] = value
                onBandChanged?.invoke(index, value)
                invalidate()
                return true
            }
        }
        return true
    }

    private fun frequencyY(index: Int, plot: RectF): Float {
        if (levels.size <= 1) return plot.centerY()
        return plot.top + plot.height() * index / (levels.size - 1).toFloat()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
