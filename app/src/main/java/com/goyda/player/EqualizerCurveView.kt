package com.goyda.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.log10

/**
 * Частотная характеристика эквалайзера:
 * X — частота (логарифмическая шкала), Y — усиление/ослабление в dB.
 */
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
        if (levels.isEmpty() || width <= dp(36f) || height <= dp(42f)) return
        val plot = RectF(dp(12f), dp(12f), width - dp(12f), height - dp(28f))
        val dbSpan = (maximumDb - minimumDb).coerceAtLeast(1f)
        fun yFor(db: Float): Float = plot.bottom - ((db - minimumDb) / dbSpan).coerceIn(0f, 1f) * plot.height()
        fun xFor(index: Int): Float {
            if (levels.size <= 1) return plot.centerX()
            val minFrequency = frequencies.minOrNull()?.coerceAtLeast(1) ?: 1
            val maxFrequency = frequencies.maxOrNull()?.coerceAtLeast(minFrequency + 1) ?: (minFrequency + 1)
            val span = (log10(maxFrequency.toFloat()) - log10(minFrequency.toFloat())).coerceAtLeast(0.001f)
            return plot.left + (log10(frequencies[index].coerceAtLeast(1).toFloat()) - log10(minFrequency.toFloat())) / span * plot.width()
        }

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        for (tick in 0..4) {
            val db = maximumDb - dbSpan * tick / 4f
            val y = yFor(db)
            paint.color = if (abs(db) < 0.6f) accentColor else gridColor
            paint.strokeWidth = if (abs(db) < 0.6f) dp(1.3f) else dp(0.8f)
            canvas.drawLine(plot.left, y, plot.right, y, paint)
        }

        paint.style = Paint.Style.FILL
        paint.color = textColor
        paint.textSize = dp(9f)
        canvas.drawText(String.format(java.util.Locale.US, "%+.0f dB", maximumDb), plot.left, dp(9f), paint)
        canvas.drawText("0 dB", plot.left, yFor(0f) - dp(3f), paint)
        canvas.drawText(String.format(java.util.Locale.US, "%+.0f dB", minimumDb), plot.left, height - dp(3f), paint)

        val path = Path()
        levels.indices.forEach { index ->
            val x = xFor(index)
            val y = yFor(levels[index])
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        paint.color = accentColor
        paint.strokeWidth = dp(2.4f)
        paint.style = Paint.Style.STROKE
        canvas.drawPath(path, paint)

        levels.indices.forEach { index ->
            val x = xFor(index)
            val y = yFor(levels[index])
            paint.style = Paint.Style.FILL
            paint.color = accentColor
            canvas.drawCircle(x, y, dp(5f), paint)
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(x, y, dp(2f), paint)
            paint.color = textColor
            paint.textSize = dp(8f)
            val frequency = frequencies[index]
            val label = if (frequency >= 1000) (frequency / 1000.0).toString().removeSuffix(".0") + "k" else frequency.toString()
            canvas.drawText(label, (x - dp(8f)).coerceAtLeast(plot.left), height - dp(3f), paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (levels.isEmpty()) return false
        val left = dp(12f)
        val right = width - dp(12f)
        val top = dp(12f)
        val bottom = height - dp(28f)
        if (right <= left || bottom <= top) return false
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val index = if (levels.size == 1) 0 else {
                    val minFrequency = frequencies.minOrNull()?.coerceAtLeast(1) ?: 1
                    val maxFrequency = frequencies.maxOrNull()?.coerceAtLeast(minFrequency + 1) ?: (minFrequency + 1)
                    val span = (log10(maxFrequency.toFloat()) - log10(minFrequency.toFloat())).coerceAtLeast(0.001f)
                    val fraction = ((event.x - left) / (right - left)).coerceIn(0f, 1f)
                    val targetLog = log10(minFrequency.toFloat()) + span * fraction
                    frequencies.indices.minByOrNull { abs(log10(frequencies[it].coerceAtLeast(1).toFloat()) - targetLog) } ?: 0
                }
                val fraction = (1f - ((event.y - top) / (bottom - top)).coerceIn(0f, 1f))
                val value = minimumDb + fraction * (maximumDb - minimumDb)
                levels[index] = value
                onBandChanged?.invoke(index, value)
                invalidate()
                return true
            }
        }
        return true
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
