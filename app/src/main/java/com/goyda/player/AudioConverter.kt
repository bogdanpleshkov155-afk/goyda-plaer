package com.goyda.player

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/** Форматы, которые умеет создавать конвертер средствами самой Android (без сторонних кодеков). */
enum class ConvertFormat(
    val key: String,
    val label: String,
    val extension: String,
    val mime: String,
    val lossy: Boolean,
    val minSdk: Int
) {
    WAV("wav", "WAV (PCM 16 бит)", "wav", "audio/x-wav", false, 26),
    FLAC("flac", "FLAC (без потерь)", "flac", "audio/flac", false, 27),
    M4A("m4a", "M4A (AAC-LC)", "m4a", "audio/mp4", true, 26),
    OPUS("opus", "OGG Opus", "ogg", "audio/ogg", true, 29);

    val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= minSdk

    companion object {
        fun fromKey(key: String?): ConvertFormat = values().firstOrNull { it.key == key && it.isAvailable } ?: M4A
    }
}

/**
 * @param bitrateKbps битрейт для lossy-форматов
 * @param sampleRate 0 — как в оригинале
 * @param channels 0 — как в оригинале (но не больше 2), 1 — моно, 2 — стерео
 */
data class ConvertOptions(
    val format: ConvertFormat,
    val bitrateKbps: Int,
    val sampleRate: Int,
    val channels: Int
)

class ConversionCancelled : Exception("Конвертация отменена")

/** Накопитель PCM между декодером и кодировщиком. */
private class PendingPcm {
    private val chunks = ArrayDeque<ByteArray>()
    private var offset = 0
    var size = 0
        private set

    fun add(data: ByteArray, length: Int) {
        if (length <= 0) return
        chunks.addLast(data.copyOf(length))
        size += length
    }

    fun read(target: ByteBuffer, max: Int): Int {
        var written = 0
        while (written < max && chunks.isNotEmpty()) {
            val chunk = chunks.first()
            val take = min(chunk.size - offset, max - written)
            target.put(chunk, offset, take)
            written += take
            offset += take
            if (offset >= chunk.size) {
                chunks.removeFirst()
                offset = 0
            }
        }
        size -= written
        return written
    }
}

/**
 * Потоковое преобразование каналов и частоты дискретизации (16-bit PCM, little-endian на выходе).
 * Ресемплер — линейная интерполяция без предварительного фильтра: для 44.1 ↔ 48 кГц достаточно,
 * но это не студийное качество.
 */
private class PcmProcessor(
    private val srcChannels: Int,
    srcRate: Int,
    private val dstChannels: Int,
    dstRate: Int
) {
    private val resample = srcRate != dstRate
    private val step = srcRate.toDouble() / dstRate.toDouble()
    private var position = 0.0
    private var base = 0L
    private val last = FloatArray(dstChannels)
    private var mapped = FloatArray(0)
    private var outBytes = ByteArray(0)

    fun process(src: ShortArray, frames: Int, sink: (ByteArray, Int) -> Unit) {
        if (frames <= 0) return
        if (mapped.size < frames * dstChannels) mapped = FloatArray(frames * dstChannels)
        for (f in 0 until frames) {
            val si = f * srcChannels
            val di = f * dstChannels
            when {
                dstChannels == srcChannels -> for (c in 0 until dstChannels) mapped[di + c] = src[si + c].toFloat()
                dstChannels == 1 -> {
                    var sum = 0f
                    for (c in 0 until srcChannels) sum += src[si + c]
                    mapped[di] = sum / srcChannels
                }
                srcChannels == 1 -> {
                    mapped[di] = src[si].toFloat()
                    mapped[di + 1] = src[si].toFloat()
                }
                else -> {
                    // Больше двух каналов -> стерео: L/R плюс центральный канал, если он есть.
                    val centre = if (srcChannels >= 3) src[si + 2] * 0.707f else 0f
                    mapped[di] = src[si] + centre
                    mapped[di + 1] = src[si + 1] + centre
                }
            }
        }
        if (!resample) {
            val count = frames * dstChannels
            ensureOut(count)
            for (i in 0 until count) putSample(i, mapped[i])
            sink(outBytes, count * 2)
            return
        }
        val estimated = ((frames / step).toInt() + 4) * dstChannels
        ensureOut(estimated)
        var written = 0
        val lastIndex = base + frames - 1
        while (true) {
            val i0 = floor(position).toLong()
            if (i0 + 1 > lastIndex) break
            val frac = (position - i0).toFloat()
            val bi = ((i0 + 1 - base).toInt()) * dstChannels
            for (c in 0 until dstChannels) {
                val a = if (i0 < base) last[c] else mapped[((i0 - base).toInt()) * dstChannels + c]
                val b = mapped[bi + c]
                putSample(written++, a + (b - a) * frac)
            }
            position += step
        }
        for (c in 0 until dstChannels) last[c] = mapped[(frames - 1) * dstChannels + c]
        base += frames
        sink(outBytes, written * 2)
    }

    private fun ensureOut(samples: Int) {
        if (outBytes.size < samples * 2) outBytes = ByteArray(samples * 2)
    }

    private fun putSample(index: Int, value: Float) {
        val v = value.roundToInt().coerceIn(-32768, 32767)
        outBytes[index * 2] = v.toByte()
        outBytes[index * 2 + 1] = (v shr 8).toByte()
    }
}

class AudioConverter(private val context: Context) {

    /**
     * Декодирует [source] и пишет результат в [dest] (обычный файл). Вызывать только из фонового потока.
     * @param onProgress доля 0..1; не вызывается, если длительность источника неизвестна
     */
    fun convert(
        source: Uri,
        dest: File,
        options: ConvertOptions,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean
    ) {
        if (!options.format.isAvailable) {
            throw IllegalStateException("Формат ${options.format.label} требует Android ${options.format.minSdk - 18}+ (API ${options.format.minSdk})")
        }
        val extractor = MediaExtractor()
        var decoderRef: MediaCodec? = null
        var encoderRef: MediaCodec? = null
        var muxerRef: MediaMuxer? = null
        var wavStream: BufferedOutputStream? = null
        var flacStream: BufferedOutputStream? = null
        var flacHeaderWritten = false
        var flacBytes = 0L
        var muxerStarted = false
        var success = false
        try {
            extractor.setDataSource(context, source, null)
            var trackIndex = -1
            var inFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    inFormat = f
                    break
                }
            }
            if (trackIndex < 0 || inFormat == null) throw IllegalStateException("В файле нет аудиодорожки")
            extractor.selectTrack(trackIndex)
            val inMime = inFormat.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Неизвестный тип аудио")
            val durationUs = if (inFormat.containsKey(MediaFormat.KEY_DURATION)) inFormat.getLong(MediaFormat.KEY_DURATION) else 0L

            val decoder = MediaCodec.createDecoderByType(inMime)
            decoderRef = decoder
            decoder.configure(inFormat, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val pending = PendingPcm()
            val format = options.format

            var ready = false
            var srcRate = 0
            var srcChannels = 0
            var pcmFloat = false
            var outRate = 0
            var outChannels = 0
            var processor: PcmProcessor? = null
            var inShorts = ShortArray(0)
            var wavDataBytes = 0L

            var extractorDone = false
            var decoderDone = false
            var encoderInputEos = false
            var encoderDone = false
            var framesFed = 0L
            var lastReported = -1f

            fun setupOutput(fmt: MediaFormat) {
                val rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (ready) {
                    if (rate != srcRate || channels != srcChannels) {
                        throw IllegalStateException("Параметры звука изменились посреди файла — такой файл не поддерживается")
                    }
                    return
                }
                val encoding = if (Build.VERSION.SDK_INT >= 24 && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else AudioFormat.ENCODING_PCM_16BIT
                pcmFloat = when (encoding) {
                    AudioFormat.ENCODING_PCM_16BIT -> false
                    AudioFormat.ENCODING_PCM_FLOAT -> true
                    else -> throw IllegalStateException("Декодер выдал неподдерживаемую разрядность PCM ($encoding)")
                }
                srcRate = rate
                srcChannels = channels
                outChannels = when (options.channels) {
                    1 -> 1
                    2 -> 2
                    else -> min(channels, 2)
                }
                outRate = chooseSampleRate(format, if (options.sampleRate > 0) options.sampleRate else rate)
                processor = PcmProcessor(srcChannels, srcRate, outChannels, outRate)

                if (format == ConvertFormat.WAV) {
                    val stream = BufferedOutputStream(FileOutputStream(dest), 64 * 1024)
                    wavStream = stream
                    stream.write(ByteArray(44)) // заголовок будет дописан в конце
                } else {
                    val encMime = when (format) {
                        ConvertFormat.M4A -> MediaFormat.MIMETYPE_AUDIO_AAC
                        ConvertFormat.FLAC -> MediaFormat.MIMETYPE_AUDIO_FLAC
                        else -> MediaFormat.MIMETYPE_AUDIO_OPUS
                    }
                    val ef = MediaFormat.createAudioFormat(encMime, outRate, outChannels)
                    if (format != ConvertFormat.FLAC) ef.setInteger(MediaFormat.KEY_BIT_RATE, options.bitrateKbps * 1000)
                    if (format == ConvertFormat.M4A) {
                        ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    }
                    val encoder = MediaCodec.createEncoderByType(encMime)
                    encoderRef = encoder
                    encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    encoder.start()
                    if (format == ConvertFormat.FLAC) {
                        // FLAC пишем без контейнера: заголовок fLaC + STREAMINFO, затем кадры кодировщика.
                        flacStream = BufferedOutputStream(FileOutputStream(dest), 64 * 1024)
                    } else {
                        val muxFormat = when {
                            format == ConvertFormat.M4A -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                            Build.VERSION.SDK_INT >= 29 -> MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                            else -> throw IllegalStateException("OGG Opus требует Android 10+")
                        }
                        muxerRef = MediaMuxer(dest.absolutePath, muxFormat)
                    }
                }
                ready = true
            }

            val sink: (ByteArray, Int) -> Unit = { data, length ->
                if (format == ConvertFormat.WAV) {
                    wavDataBytes += length
                    if (wavDataBytes > 0xFFFFFFFFL - 64L) throw IllegalStateException("Результат WAV превышает 4 ГБ")
                    wavStream?.write(data, 0, length)
                } else {
                    pending.add(data, length)
                }
            }

            while (true) {
                if (isCancelled()) throw ConversionCancelled()
                var progressed = false

                // 1. Источник -> декодер
                if (!extractorDone) {
                    val ii = decoder.dequeueInputBuffer(0)
                    if (ii >= 0) {
                        val ib = decoder.getInputBuffer(ii)!!
                        val size = extractor.readSampleData(ib, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(ii, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        progressed = true
                    }
                }

                // 2. Декодер -> обработка PCM (с ограничением по памяти для кодировщика)
                if (!decoderDone && pending.size < 1024 * 1024) {
                    val oi = decoder.dequeueOutputBuffer(info, 0)
                    when {
                        oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            setupOutput(decoder.outputFormat)
                            progressed = true
                        }
                        oi >= 0 -> {
                            if (!ready) setupOutput(decoder.outputFormat)
                            if (info.size > 0) {
                                val buf = decoder.getOutputBuffer(oi)!!
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                buf.order(ByteOrder.LITTLE_ENDIAN)
                                val bytesPerSample = if (pcmFloat) 4 else 2
                                val samples = info.size / bytesPerSample
                                if (inShorts.size < samples) inShorts = ShortArray(samples)
                                if (pcmFloat) {
                                    val fb = buf.asFloatBuffer()
                                    for (k in 0 until samples) {
                                        inShorts[k] = (fb.get(k) * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                                    }
                                } else {
                                    buf.asShortBuffer().get(inShorts, 0, samples)
                                }
                                processor!!.process(inShorts, samples / srcChannels, sink)
                            }
                            if (durationUs > 0 && info.presentationTimeUs >= 0) {
                                val fraction = (info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f)
                                if (fraction - lastReported >= 0.005f) {
                                    lastReported = fraction
                                    onProgress(fraction)
                                }
                            }
                            decoder.releaseOutputBuffer(oi, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoderDone = true
                            progressed = true
                        }
                    }
                }

                if (format == ConvertFormat.WAV) {
                    if (decoderDone) break
                } else {
                    val encoder = encoderRef
                    val muxer = muxerRef
                    if (encoder != null && (muxer != null || flacStream != null)) {
                        // 3. PCM -> кодировщик
                        if (!encoderInputEos) {
                            val frameBytes = 2 * outChannels
                            val canFeed = pending.size >= frameBytes || (decoderDone && pending.size == 0)
                            if (canFeed) {
                                val ei = encoder.dequeueInputBuffer(0)
                                if (ei >= 0) {
                                    val eb = encoder.getInputBuffer(ei)!!
                                    eb.clear()
                                    val maxBytes = (eb.capacity() / frameBytes) * frameBytes
                                    val n = pending.read(eb, maxBytes)
                                    val ptsUs = framesFed * 1_000_000L / outRate
                                    if (n > 0) {
                                        encoder.queueInputBuffer(ei, 0, n, ptsUs, 0)
                                        framesFed += n / frameBytes
                                    } else {
                                        encoder.queueInputBuffer(ei, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        encoderInputEos = true
                                    }
                                    progressed = true
                                }
                            }
                        }
                        // 4. Кодировщик -> контейнер
                        val fs = flacStream
                        val eo = encoder.dequeueOutputBuffer(encInfo, if (progressed) 0 else 5_000)
                        when {
                            eo == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (muxer != null && !muxerStarted) {
                                    muxer.addTrack(encoder.outputFormat)
                                    muxer.start()
                                    muxerStarted = true
                                }
                                if (fs != null && !flacHeaderWritten) {
                                    val csd = encoder.outputFormat.getByteBuffer("csd-0")
                                    if (csd != null && csd.remaining() > 0) {
                                        val raw = ByteArray(csd.remaining())
                                        csd.duplicate().get(raw)
                                        val header = normalizeFlacHeader(raw)
                                        fs.write(header)
                                        flacBytes += header.size
                                        flacHeaderWritten = true
                                    }
                                }
                                progressed = true
                            }
                            eo >= 0 -> {
                                val ob = encoder.getOutputBuffer(eo)!!
                                val isConfig = encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                if (fs != null) {
                                    if (encInfo.size > 0 && !(isConfig && flacHeaderWritten)) {
                                        ob.position(encInfo.offset)
                                        ob.limit(encInfo.offset + encInfo.size)
                                        val chunk = ByteArray(encInfo.size)
                                        ob.get(chunk)
                                        val bytes = if (isConfig) normalizeFlacHeader(chunk) else chunk
                                        fs.write(bytes)
                                        flacBytes += bytes.size
                                        if (isConfig) flacHeaderWritten = true
                                    }
                                } else {
                                    if (isConfig) encInfo.size = 0
                                    if (encInfo.size > 0) {
                                        if (!muxerStarted || muxer == null) throw IllegalStateException("Кодировщик выдал данные до инициализации контейнера")
                                        ob.position(encInfo.offset)
                                        ob.limit(encInfo.offset + encInfo.size)
                                        muxer.writeSampleData(0, ob, encInfo)
                                    }
                                }
                                encoder.releaseOutputBuffer(eo, false)
                                if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                                progressed = true
                            }
                        }
                        if (encoderDone) break
                    }
                }
                if (!progressed) Thread.sleep(3)
            }

            if (!ready) throw IllegalStateException("Не удалось получить звук из файла")

            if (format == ConvertFormat.WAV) {
                wavStream?.flush()
                wavStream?.close()
                wavStream = null
                writeWavHeader(dest, wavDataBytes, outRate, outChannels)
            } else if (format == ConvertFormat.FLAC) {
                flacStream?.flush()
                flacStream?.close()
                flacStream = null
                if (flacBytes == 0L || !flacHeaderWritten) throw IllegalStateException("Кодировщик FLAC не выдал заголовок файла")
            } else {
                if (!muxerStarted) throw IllegalStateException("Кодировщик не выдал ни одного кадра")
                muxerRef?.stop()
                muxerStarted = false
            }
            onProgress(1f)
            success = true
        } finally {
            try { decoderRef?.stop() } catch (_: Exception) {}
            try { decoderRef?.release() } catch (_: Exception) {}
            try { encoderRef?.stop() } catch (_: Exception) {}
            try { encoderRef?.release() } catch (_: Exception) {}
            try { if (muxerStarted) muxerRef?.stop() } catch (_: Exception) {}
            try { muxerRef?.release() } catch (_: Exception) {}
            try { wavStream?.close() } catch (_: Exception) {}
            try { flacStream?.close() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            if (!success) dest.delete()
        }
    }

    /** Приводит заголовок FLAC от кодировщика Android к виду «fLaC + STREAMINFO с флагом последнего блока». */
    private fun normalizeFlacHeader(raw: ByteArray): ByteArray {
        val magic = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())
        var bytes = raw
        val hasMagic = bytes.size >= 4 && bytes[0] == magic[0] && bytes[1] == magic[1] && bytes[2] == magic[2] && bytes[3] == magic[3]
        if (!hasMagic && bytes.size == 34) bytes = magic + byteArrayOf(0, 0, 0, 34) + bytes
        if (bytes.size == 42 && (bytes[4].toInt() and 0x80) == 0) bytes[4] = (bytes[4].toInt() or 0x80).toByte()
        return bytes
    }

    private fun chooseSampleRate(format: ConvertFormat, desired: Int): Int = when (format) {
        ConvertFormat.WAV -> desired
        ConvertFormat.FLAC -> desired
        ConvertFormat.OPUS -> 48000 // Android-кодировщик Opus работает надёжно с 48 кГц
        ConvertFormat.M4A -> AAC_RATES.minByOrNull { abs(it - desired) } ?: 44100
    }

    private fun writeWavHeader(file: File, dataBytes: Long, rate: Int, channels: Int) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((36 + dataBytes).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(channels.toShort())
        header.putInt(rate)
        header.putInt(rate * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes.toInt())
        RandomAccessFile(file, "rw").use { it.write(header.array()) }
    }

    /** Переносит готовый файл в общедоступную музыку устройства. Возвращает понятный путь для пользователя. */
    fun publish(temp: File, baseName: String, format: ConvertFormat, title: String, artist: String, album: String): String {
        val safeBase = baseName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimEnd('.').ifBlank { "converted" }.take(150)
        val fileName = "$safeBase.${format.extension}"
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, format.mime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$OUTPUT_FOLDER")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
                if (title.isNotBlank()) put(MediaStore.Audio.Media.TITLE, title)
                if (artist.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, artist)
                if (album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, album)
            }
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: throw IllegalStateException("MediaStore не создал запись для файла")
            try {
                resolver.openOutputStream(uri)?.use { out -> temp.inputStream().use { it.copyTo(out) } }
                    ?: throw IllegalStateException("Не удалось открыть выходной файл")
                resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
            var finalName = fileName
            try {
                resolver.query(uri, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) finalName = it.getString(0) ?: fileName
                }
            } catch (_: Exception) {}
            return "${Environment.DIRECTORY_MUSIC}/$OUTPUT_FOLDER/$finalName"
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir, OUTPUT_FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Не удалось создать папку ${dir.absolutePath}")
        var target = File(dir, fileName)
        var n = 1
        while (target.exists()) target = File(dir, "$safeBase ($n).${format.extension}").also { n++ }
        temp.copyTo(target)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(format.mime), null)
        return target.absolutePath
    }

    companion object {
        const val OUTPUT_FOLDER = "Goyda Converted"
        private val AAC_RATES = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
    }
}

/**
 * Очередь конвертации. Состояние живёт на уровне процесса, поэтому поворот экрана и переход
 * между разделами не прерывают работу и не теряют прогресс.
 */
object ConversionManager {
    data class Job(
        val uri: Uri,
        val displayName: String,
        val title: String = "",
        val artist: String = "",
        val album: String = ""
    )

    data class Result(val name: String, val success: Boolean, val message: String)

    fun interface Listener {
        /** Вызывается в главном потоке. [structural] — изменился список/статус, а не только процент. */
        fun onUpdate(structural: Boolean)
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var running = false
        private set
    @Volatile var total = 0
        private set
    @Volatile var index = 0
        private set
    @Volatile var currentName = ""
        private set
    @Volatile var fraction = -1f
        private set
    @Volatile var finished = false
        private set
    @Volatile var cancelRequested = false
        private set
    @Volatile var listener: Listener? = null

    private val resultList = mutableListOf<Result>()
    val results: List<Result> get() = synchronized(resultList) { resultList.toList() }

    fun cancel() { cancelRequested = true }

    fun clearFinished() {
        if (running) return
        finished = false
        synchronized(resultList) { resultList.clear() }
    }

    fun start(context: Context, jobs: List<Job>, options: ConvertOptions): Boolean {
        if (running || jobs.isEmpty()) return false
        val app = context.applicationContext
        running = true
        finished = false
        cancelRequested = false
        total = jobs.size
        index = 0
        fraction = -1f
        currentName = jobs.first().displayName
        synchronized(resultList) { resultList.clear() }
        try {
            ContextCompat.startForegroundService(app, android.content.Intent(app, ConvertKeepAliveService::class.java))
        } catch (_: Exception) {
            // Без foreground-сервиса конвертация всё равно идёт, пока приложение на экране.
        }
        notifyUi(true)
        val converter = AudioConverter(app)
        val snapshot = jobs.toList()
        executor.execute {
            var lastUi = 0L
            var lastNotification = 0L
            snapshot.forEachIndexed { i, job ->
                if (cancelRequested) {
                    synchronized(resultList) { resultList.add(Result(job.displayName, false, "Пропущено: конвертация отменена")) }
                    return@forEachIndexed
                }
                index = i
                currentName = job.displayName
                fraction = -1f
                notifyUi(true)
                val temp = File(app.cacheDir, "convert_${System.nanoTime()}.tmp")
                try {
                    converter.convert(job.uri, temp, options, { value ->
                        fraction = value
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUi > 200) { lastUi = now; notifyUi(false) }
                        if (now - lastNotification > 1000) {
                            lastNotification = now
                            ConvertKeepAliveService.updateProgress(app, "${i + 1}/${snapshot.size}: ${job.displayName}", (value * 100).toInt())
                        }
                    }, { cancelRequested })
                    var title = job.title
                    var artist = job.artist
                    var album = job.album
                    if (title.isBlank() && artist.isBlank() && album.isBlank()) {
                        try {
                            val mmr = MediaMetadataRetriever()
                            try {
                                mmr.setDataSource(app, job.uri)
                                title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty()
                                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                                album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
                            } finally {
                                mmr.release()
                            }
                        } catch (_: Exception) {}
                    }
                    val baseName = job.displayName.substringBeforeLast('.', job.displayName)
                    val place = converter.publish(temp, baseName, options.format, title, artist, album)
                    synchronized(resultList) { resultList.add(Result(job.displayName, true, place)) }
                } catch (e: ConversionCancelled) {
                    synchronized(resultList) { resultList.add(Result(job.displayName, false, "Отменено")) }
                } catch (e: Throwable) {
                    synchronized(resultList) {
                        resultList.add(Result(job.displayName, false, e.localizedMessage ?: e.javaClass.simpleName))
                    }
                } finally {
                    temp.delete()
                }
            }
            val done = results.count { it.success }
            running = false
            finished = true
            fraction = -1f
            try { app.stopService(android.content.Intent(app, ConvertKeepAliveService::class.java)) } catch (_: Exception) {}
            ConvertKeepAliveService.notifyDone(app, "Готово: $done из ${snapshot.size}")
            notifyUi(true)
        }
        return true
    }

    private fun notifyUi(structural: Boolean) {
        mainHandler.post { listener?.onUpdate(structural) }
    }
}
