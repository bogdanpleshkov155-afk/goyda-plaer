package com.goyda.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.tanh

/**
 * Умножает PCM на коэффициент усиления. Нужен для ReplayGain с усилением тихих треков:
 * Player.volume ограничен единицей, поэтому усиление делается здесь.
 * Защита от клиппинга: мягкое ограничение (soft clip). Сигнал ниже порога проходит без изменений,
 * выше порога плавно сжимается к границе формата, поэтому громкие места не превращаются в жёсткие щелчки.
 * Усиление ограничено диапазоном [0, MAX_BOOST].
 */
internal class GainAudioProcessor : BaseAudioProcessor() {
    @Volatile var gain: Float = 1f
        set(value) { field = value.coerceIn(0f, MAX_BOOST) }

    private var isFloat = false
    private var canProcess = true

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // Не каждый декодер/телефон отдаёт PCM 16-bit или float.
        // Неизвестный PCM-формат пропускаем без изменения, а не валим весь playback.
        canProcess = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val g = gain
        val order = ByteOrder.nativeOrder()
        val src = inputBuffer.order(order)
        val out = replaceOutputBuffer(src.remaining()).order(order)
        if (!canProcess || g == 1f) {
            // BaseAudioProcessor may hand us the same ByteBuffer instance as both
            // input and output. ByteBuffer.put(self) throws
            // IllegalArgumentException("The source buffer is this buffer").
            // Stage the bytes first so pass-through is safe even for that case.
            val passthrough = ByteArray(src.remaining())
            src.get(passthrough)
            out.put(passthrough)
        } else if (isFloat) {
            while (src.remaining() >= 4) {
                out.putFloat(softClip(src.getFloat() * g))
            }
        } else {
            while (src.remaining() >= 2) {
                val x = src.getShort().toFloat() / 32768f * g
                val v = (softClip(x) * 32768f).roundToInt().coerceIn(-32768, 32767)
                out.putShort(v.toShort())
            }
        }
        out.flip()
    }

    /** Линейно до порога, затем плавное сжатие к ±1. Не даёт выхода за границы формата. */
    private fun softClip(x: Float): Float {
        val a = abs(x)
        if (a <= THRESHOLD) return x
        val knee = (a - THRESHOLD) / (1f - THRESHOLD)
        val y = THRESHOLD + (1f - THRESHOLD) * tanh(knee)
        return sign(x) * y.coerceAtMost(1f)
    }

    companion object {
        const val MAX_BOOST = 2f
        private const val THRESHOLD = 0.8f
    }
}
