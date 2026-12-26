package com.goyda.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

/**
 * PCM ReplayGain + 20-band parametric EQ. Runs in the actual playback pipeline,
 * so the sliders and presets affect the sound rather than only changing the UI.
 */
internal class GainAudioProcessor : BaseAudioProcessor() {
    @Volatile var gain: Float = 1f
        set(value) { field = value.coerceIn(0f, MAX_BOOST) }

    private var isFloat = false
    private var canProcess = true
    private var sampleRate = 44100
    private var channels = 2
    private var filterCoefficients = Array(EQ_BAND_COUNT) { identity() }
    private var filterStates = Array(EQ_BAND_COUNT) { Array(2) { State() } }
    private var seenVersion = -1

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        canProcess = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        sampleRate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        rebuildFilters()
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val src = inputBuffer.order(ByteOrder.nativeOrder())
        val bytes = ByteArray(src.remaining())
        src.get(bytes)
        val out = replaceOutputBuffer(bytes.size).order(ByteOrder.nativeOrder())
        if (!canProcess) {
            out.put(bytes)
            out.flip()
            return
        }

        if (seenVersion != configVersion) rebuildFilters()
        val enabled = eqEnabled
        val gains = eqGainsDb
        val applyEq = enabled && gains.any { abs(it) > 0.001f }
        val preamp = if (enabled) 10.0.pow(eqPreampDb.toDouble() / 20.0).toFloat() else 1f
        val totalGain = gain * preamp
        if (!applyEq && totalGain == 1f) {
            out.put(bytes)
        } else {
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
            var sampleIndex = 0
            if (isFloat) {
                while (data.remaining() >= 4) {
                    val channel = sampleIndex++ % channels
                    var sample = data.getFloat()
                    if (applyEq) sample = processFilters(sample, channel)
                    out.putFloat(softClip(sample * totalGain))
                }
            } else {
                while (data.remaining() >= 2) {
                    val channel = sampleIndex++ % channels
                    var sample = data.getShort().toFloat() / 32768f
                    if (applyEq) sample = processFilters(sample, channel)
                    val value = (softClip(sample * totalGain) * 32768f).roundToInt().coerceIn(-32768, 32767)
                    out.putShort(value.toShort())
                }
            }
        }
        out.flip()
    }

    private fun rebuildFilters() {
        val current = eqGainsDb
        filterCoefficients = Array(EQ_BAND_COUNT) { i ->
            peaking(BAND_FREQUENCIES_HZ[i].toFloat(), current[i], sampleRate.toFloat())
        }
        filterStates = Array(EQ_BAND_COUNT) { Array(channels.coerceAtLeast(1)) { State() } }
        seenVersion = configVersion
    }

    private fun processFilters(input: Float, channel: Int): Float {
        if (!input.isFinite()) return 0f
        var x = input
        for (i in 0 until EQ_BAND_COUNT) {
            val c = filterCoefficients[i]
            val s = filterStates[i][channel.coerceIn(0, filterStates[i].lastIndex)]
            val y = c.b0 * x + c.b1 * s.x1 + c.b2 * s.x2 - c.a1 * s.y1 - c.a2 * s.y2
            s.x2 = s.x1; s.x1 = x; s.y2 = s.y1; s.y1 = y
            x = y
        }
        return x
    }

    private fun peaking(freq: Float, db: Float, rate: Float): Coeff {
        if (abs(db) < 0.001f || rate <= 0f) return identity()
        val f = freq.coerceIn(10f, rate * 0.45f)
        val a = 10.0.pow(db.toDouble() / 40.0).toFloat()
        val omega = (2.0 * Math.PI * f / rate).toFloat()
        val alpha = sin(omega) / (2f * FILTER_Q)
        val c = cos(omega)
        val a0 = 1f + alpha / a
        return Coeff(
            (1f + alpha * a) / a0,
            (-2f * c) / a0,
            (1f - alpha * a) / a0,
            (-2f * c) / a0,
            (1f - alpha / a) / a0
        )
    }

    private fun identity() = Coeff(1f, 0f, 0f, 0f, 0f)

    private fun softClip(x: Float): Float {
        if (!x.isFinite()) return 0f
        val a = abs(x)
        if (a <= CLIP_THRESHOLD) return x
        val knee = (a - CLIP_THRESHOLD) / (1f - CLIP_THRESHOLD)
        return sign(x) * (CLIP_THRESHOLD + (1f - CLIP_THRESHOLD) * tanh(knee)).coerceAtMost(1f)
    }

    private data class Coeff(val b0: Float, val b1: Float, val b2: Float, val a1: Float, val a2: Float)
    private class State { var x1 = 0f; var x2 = 0f; var y1 = 0f; var y2 = 0f }

    companion object {
        const val EQ_BAND_COUNT = 20
        const val MAX_BOOST = 2f
        val BAND_FREQUENCIES_HZ = intArrayOf(31, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400, 500, 630, 800, 1000, 1600, 2500, 4000, 10000)
        private const val FILTER_Q = 1.4f
        private const val CLIP_THRESHOLD = 0.8f
        @Volatile private var eqEnabled = false
        @Volatile private var eqGainsDb = FloatArray(EQ_BAND_COUNT)
        @Volatile private var eqPreampDb = 0f
        @Volatile private var configVersion = 0

        fun setEqualizer(enabled: Boolean, gainsDb: FloatArray, preampDb: Float) {
            eqGainsDb = FloatArray(EQ_BAND_COUNT) { gainsDb.getOrNull(it)?.coerceIn(-15f, 15f) ?: 0f }
            eqPreampDb = preampDb.coerceIn(-15f, 15f)
            eqEnabled = enabled
            configVersion++
        }
    }

}
