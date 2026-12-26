package com.goyda.player

import android.app.PendingIntent
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioAttributes as PlatformAudioAttributes
import android.content.Context
import android.content.ContentUris
import android.net.Uri
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.pow
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class PlaybackService : MediaLibraryService() {
    companion object {
        @Volatile var audioSessionId: Int = 0
            private set
        const val ROOT_ID = "goyda_root"
        const val SONGS_ID = "goyda_all_songs"
        const val FAVORITES_ID = "goyda_favorites"
        private const val HANDOFF_LOOKAHEAD_MS = 200L
        private const val HANDOFF_FADE_MS = 150f
        private const val HANDOFF_TIMEOUT_MS = 2500L
    }

    private var librarySession: MediaLibrarySession? = null
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile private var hasAudioFocus = false
    @Volatile private var resumeAfterFocusGain = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                val shouldResume = resumeAfterFocusGain
                resumeAfterFocusGain = false
                if (shouldResume) transitionPlayer?.play()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val wasPlaying = transitionPlayer?.playWhenReady == true
                resumeAfterFocusGain = wasPlaying
                transitionPlayer?.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeAfterFocusGain = false
                transitionPlayer?.pause()
                abandonAudioFocus()
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val request = audioFocusRequest ?: return false
        val result = audioManager.requestAudioFocus(request)
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        hasAudioFocus = false
    }

    private var lastDecoderRecoveryUri: String? = null

    private fun recordPlaybackDiagnostic(event: String, player: Player, error: Throwable? = null) {
        val state = when (player.playbackState) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> player.playbackState.toString()
        }
        val cause = error?.let {
            generateSequence<Throwable>(it) { current -> current.cause }
                .take(8)
                .joinToString(" <- ") { current ->
                    current.javaClass.simpleName + ": " + (current.localizedMessage ?: current.message.orEmpty())
                }
        }
        val item = player.currentMediaItem
        val formats = runCatching {
            player.currentTracks.groups.mapNotNull { group ->
                if (group.length <= 0) null else {
                    val format = group.mediaTrackGroup.getFormat(0)
                    "${format.sampleMimeType ?: "?"}/${format.codecs ?: "?"}/${format.sampleRate}Hz/${format.channelCount}ch"
                }
            }.joinToString(",")
        }.getOrDefault("unavailable")
        val snapshot = "event=$event; state=$state; playWhenReady=${player.playWhenReady}; " +
            "suppression=${player.playbackSuppressionReason}; items=${player.mediaItemCount}; " +
            "index=${player.currentMediaItemIndex}; title=${item?.mediaMetadata?.title}; " +
            "artist=${item?.mediaMetadata?.artist}; uri=${item?.localConfiguration?.uri}; formats=$formats" +
            (cause?.let { "; cause=$it" } ?: "")
        val prefs = getSharedPreferences("playback_debug", MODE_PRIVATE)
        val edit = prefs.edit()
            .putString("last_event", snapshot)
            .putLong("last_event_at", System.currentTimeMillis())
        if (error != null) {
            edit.putString("last_error", cause ?: error.toString())
                .putLong("last_error_at", System.currentTimeMillis())
        }
        edit.apply()
        if (error != null) {
            android.util.Log.e("GoydaPlaybackService", snapshot, error)
        } else {
            android.util.Log.i("GoydaPlaybackService", snapshot)
        }
    }

    /**
     * A single bounded retry can recreate a failed MediaCodec instance after a runtime decode error.
     * It deliberately does not skip the track or loop forever if the same decoder fails again.
     */
    private fun recoverFromDecoderFailure(player: ExoPlayer, error: androidx.media3.common.PlaybackException) {
        if (error.errorCode != androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED) return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri?.toString() ?: return
        if (lastDecoderRecoveryUri == uri) {
            recordPlaybackDiagnostic("decoderRecoveryAlreadyAttempted", player, error)
            return
        }
        lastDecoderRecoveryUri = uri
        val index = player.currentMediaItemIndex
        val position = player.currentPosition.coerceAtLeast(0L)
        val shouldResume = player.playWhenReady
        recordPlaybackDiagnostic("decoderRecoveryScheduled(position=$position)", player, error)
        crossfadePlayer?.pause()
        crossfadePlayer?.clearMediaItems()
        crossfadePlayer?.volume = 0f
        crossfadeStarted = false
        crossfadePlaybackStarted = false
        crossfadeTargetIndex = C.INDEX_UNSET
        handoffPending = false
        handler.postDelayed({
            if (transitionPlayer !== player ||
                player.currentMediaItem?.localConfiguration?.uri?.toString() != uri
            ) return@postDelayed
            runCatching {
                player.prepare()
                player.seekTo(index, position)
                if (shouldResume) player.play() else player.pause()
                recordPlaybackDiagnostic("decoderRecoveryRetried(position=$position)", player)
            }.onFailure { retryError ->
                recordPlaybackDiagnostic("decoderRecoveryFailed", player, retryError)
            }
        }, 350L)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var transitionPlayer: ExoPlayer? = null
    private var crossfadePlayer: ExoPlayer? = null
    private var transitionMs = 0L
    private var crossfadeStarted = false
    private var crossfadePlaybackStarted = false
    private var crossfadeTargetIndex = C.INDEX_UNSET
    private var replayGainMultiplier = 1f
    // Усиление ReplayGain сверх единицы идёт через аудиопроцессор основного плеера (Player.volume не умеет > 1).
    private val primaryGain = GainAudioProcessor()
    private val secondaryGain = GainAudioProcessor()
    private var primaryBaseVolume = 1f
    private var secondaryReplayGainMultiplier = 1f
    // Передача звука от второго плеера к основному в конце кроссфейда.
    private var handoffPending = false
    private var handoffStartedAt = 0L
    private var handoffReadyAt = 0L

    private fun readReplayGain(metadata: Metadata): Float? {
        var trackGain: Float? = null
        var albumGain: Float? = null
        var trackPeak: Float? = null
        var albumPeak: Float? = null

        fun readField(instance: Any, name: String): Any? {
            val fieldValue = runCatching { instance.javaClass.getField(name).get(instance) }.getOrNull()
                ?: runCatching { instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance) }.getOrNull()
            if (fieldValue != null) return fieldValue
            val getter = "get" + name.replaceFirstChar { it.uppercase() }
            return runCatching { instance.javaClass.methods.firstOrNull { it.name == getter && it.parameterCount == 0 }?.invoke(instance) }.getOrNull()
        }
        fun strings(value: Any?): List<String> = when (value) {
            null -> emptyList()
            is String -> listOf(value)
            is ByteArray -> listOf(String(value, Charsets.UTF_8).trim('\u0000', ' ', '\n', '\r'))
            is Number -> listOf(value.toString())
            is Collection<*> -> value.flatMap { strings(it) }
            is Array<*> -> value.flatMap { strings(it) }
            else -> emptyList()
        }
        fun number(raw: String?): Float? = Regex("[-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)")
            .find(raw.orEmpty())?.value?.toFloatOrNull()
        fun parseGain(raw: String?): Float? = number(raw)?.let {
            10.0.pow(it.toDouble() / 20.0).toFloat().coerceIn(0f, 4f)
        }
        fun parsePeak(raw: String?): Float? = number(raw)?.takeIf { it > 0f }

        for (i in 0 until metadata.length()) {
            val entry = metadata[i]
            val key = listOf("id", "description", "key", "domain", "name", "mean")
                .flatMap { strings(readField(entry, it)) }.joinToString(" ").uppercase()
            val value = listOf("value", "text", "values", "data")
                .flatMap { strings(readField(entry, it)) }.firstOrNull() ?: continue
            when {
                "REPLAYGAIN_TRACK_GAIN" in key -> trackGain = parseGain(value) ?: trackGain
                "REPLAYGAIN_ALBUM_GAIN" in key -> albumGain = parseGain(value) ?: albumGain
                "REPLAYGAIN_TRACK_PEAK" in key -> trackPeak = parsePeak(value) ?: trackPeak
                "REPLAYGAIN_ALBUM_PEAK" in key -> albumPeak = parsePeak(value) ?: albumPeak
                "R128_TRACK_GAIN" in key -> number(value)?.let { r128 ->
                    // R128 gain is a signed Q7.8 value expressed in dB.
                    trackGain = 10.0.pow((r128 / 256.0) / 20.0).toFloat().coerceIn(0f, 4f)
                }
                "R128_ALBUM_GAIN" in key -> number(value)?.let { r128 ->
                    albumGain = 10.0.pow((r128 / 256.0) / 20.0).toFloat().coerceIn(0f, 4f)
                }
            }
        }
        // Track-level values take precedence. Album values are used only when
        // the track does not provide its own gain/peak pair.
        val gain = trackGain ?: albumGain ?: return null
        val peak = if (trackGain != null) trackPeak else albumPeak
        // Preserve the requested ReplayGain attenuation. If the peak metadata
        // predicts clipping, cap the multiplier at the largest safe value;
        // never replace a negative/attenuating gain with a louder value.
        val peakSafeMaximum = peak?.takeIf { it > 0f }?.let { 1f / it }
        // A very large peak can require attenuation below -26 dB. Do not
        // clamp that safe multiplier back up to 0.05, otherwise the limiter
        // would re-introduce the clipping it is meant to prevent.
        return if (peakSafeMaximum != null) minOf(gain, peakSafeMaximum).coerceIn(0f, 4f) else gain
    }

    private fun applyReplayGain(player: ExoPlayer) {
        val prefs = getSharedPreferences("playback_audio", MODE_PRIVATE)
        replayGainMultiplier = if (prefs.getBoolean("replaygain_enabled", false)) replayGainMultiplier else 1f
        val m = replayGainMultiplier
        // Ослабление — через громкость, усиление — через процессор (с ограничением и защитой от клиппинга).
        primaryGain.gain = m.coerceAtLeast(1f)
        player.volume = (primaryBaseVolume * m.coerceAtMost(1f)).coerceIn(0f, 1f)
    }

    private fun gainRenderersFactory(processor: GainAudioProcessor): DefaultRenderersFactory =
        object : DefaultRenderersFactory(this) {
            init {
                // Use another available decoder if the preferred decoder cannot be initialized.
                setEnableDecoderFallback(true)
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf<AudioProcessor>(processor))
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
        }

    /**
     * Конец кроссфейда: звук уже идёт из второго плеера, а основной перепрыгивает на следующий трек.
     * Второй плеер остаётся слышимым, пока основной не станет готов, затем идёт короткое перекрытие.
     * Раньше второй плеер останавливался сразу после перехода, и начало следующей песни звучало дважды.
     */
    private fun beginHandoff(active: ExoPlayer, secondary: ExoPlayer) {
        handoffPending = true
        handoffStartedAt = SystemClock.elapsedRealtime()
        handoffReadyAt = 0L
        replayGainMultiplier = secondaryReplayGainMultiplier
        secondary.volume = secondaryReplayGainMultiplier.coerceIn(0f, 1f)
        active.volume = 0f
        // Небольшое упреждение компенсирует время, нужное основному плееру на перемотку.
        active.seekTo(crossfadeTargetIndex, secondary.currentPosition + HANDOFF_LOOKAHEAD_MS)
        active.play()
    }

    private fun finishHandoff(active: ExoPlayer, secondary: ExoPlayer?) {
        secondary?.pause()
        secondary?.clearMediaItems()
        secondary?.volume = 0f
        handoffPending = false
        crossfadeStarted = false
        crossfadePlaybackStarted = false
        crossfadeTargetIndex = C.INDEX_UNSET
        primaryBaseVolume = 1f
        replayGainMultiplier = secondaryReplayGainMultiplier
        applyReplayGain(active)
    }

    private val libraryCallback = object : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ) = Futures.immediateFuture(
            LibraryResult.ofItem(
                MediaItem.Builder()
                    .setMediaId(ROOT_ID)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("Goyda Player")
                            .setIsBrowsable(true)
                            .setIsPlayable(false)
                            .build()
                    ).build(), params
            )
        )

        /**
         * Android Auto и другие внешние контроллеры присылают элементы только с mediaId (адрес песни без URI).
         * Здесь восстанавливаем URI, иначе выбранная в машине песня не запустится.
         */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { item ->
                if (item.localConfiguration == null && item.mediaId.startsWith("content://")) {
                    item.buildUpon().setUri(android.net.Uri.parse(item.mediaId)).build()
                } else item
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ) = Futures.immediateFuture(
            LibraryResult.ofItemList(
                when (parentId) {
                    ROOT_ID -> listOf(
                        browsableFolder(SONGS_ID, "Все песни"),
                        browsableFolder(FAVORITES_ID, "Избранное")
                    )
                    SONGS_ID -> queryAudioItems(page, pageSize)
                    FAVORITES_ID -> queryFavoriteItems(page, pageSize)
                    else -> emptyList()
                }, params
            )
        )
    }

    private fun browsableFolder(id: String, title: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
            ).build()

    /** Избранные песни из настроек приложения (те же, что в разделе «Избранное»). */
    private fun queryFavoriteItems(page: Int, pageSize: Int): List<MediaItem> {
        val favorites = getSharedPreferences("goyda_library", MODE_PRIVATE)
            .getStringSet("favorite_track_uris_v1", emptySet()).orEmpty().toList().sorted()
        val size = pageSize.coerceAtLeast(1)
        val from = (page.coerceAtLeast(0) * size).coerceAtMost(favorites.size)
        val to = (from + size).coerceAtMost(favorites.size)
        val result = mutableListOf<MediaItem>()
        for (raw in favorites.subList(from, to)) {
            val uri = android.net.Uri.parse(raw)
            var title = ""
            var artist = ""
            var album = ""
            var found = false
            try {
                contentResolver.query(
                    uri,
                    arrayOf(MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM),
                    null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        title = cursor.getString(0).orEmpty()
                        artist = cursor.getString(1).orEmpty()
                        album = cursor.getString(2).orEmpty()
                        found = true
                    }
                }
            } catch (_: Exception) {
                found = false
            }
            if (!found) continue
            val metadata = MediaMetadata.Builder()
                .setTitle(title.ifBlank { "Без названия" })
                .setArtist(artist.ifBlank { "Неизвестный исполнитель" })
                .setAlbumTitle(album)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .build()
            result.add(MediaItem.Builder().setMediaId(raw).setUri(uri).setMediaMetadata(metadata).build())
        }
        return result
    }

    private fun queryAudioItems(page: Int, pageSize: Int): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM
        )
        val sort = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0",
            null,
            sort
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val start = (page.coerceAtLeast(0) * pageSize.coerceAtLeast(1))
            if (start > 0) cursor.moveToPosition(start - 1)
            var count = 0
            while (cursor.moveToNext() && count < pageSize.coerceAtLeast(1)) {
                val id = cursor.getLong(idColumn)
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                val title = cursor.getString(titleColumn).orEmpty().ifBlank { "Без названия" }
                val artist = cursor.getString(artistColumn).orEmpty().ifBlank { "Неизвестный исполнитель" }
                val album = cursor.getString(albumColumn).orEmpty()
                val metadata = MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .setAlbumTitle(album)
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build()
                result.add(MediaItem.Builder().setMediaId(uri.toString()).setUri(uri).setMediaMetadata(metadata).build())
                count++
            }
        }
        return result
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val platformAudioAttributes = PlatformAudioAttributes.Builder()
            .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
            .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(platformAudioAttributes)
            .setOnAudioFocusChangeListener(audioFocusListener, handler)
            .setWillPauseWhenDucked(true)
            .build()
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val player = ExoPlayer.Builder(this, gainRenderersFactory(primaryGain))
            .setAudioAttributes(audioAttributes, false)
            .build()
        audioSessionId = player.audioSessionId
        transitionPlayer = player
        crossfadePlayer = ExoPlayer.Builder(this, gainRenderersFactory(secondaryGain))
            .setAudioAttributes(audioAttributes, false)
            .build().apply {
                volume = 0f
                playWhenReady = false
                addListener(object : Player.Listener {
                    override fun onMetadata(metadata: Metadata) {
                        val enabled = getSharedPreferences("playback_audio", MODE_PRIVATE)
                            .getBoolean("replaygain_enabled", false)
                        secondaryReplayGainMultiplier = if (enabled) readReplayGain(metadata) ?: 1f else 1f
                        secondaryGain.gain = secondaryReplayGainMultiplier.coerceAtLeast(1f)
                    }
                })
            }
        val prefs = getSharedPreferences("playback_audio", MODE_PRIVATE)
        transitionMs = if (prefs.getBoolean("crossfade_enabled", false)) prefs.getInt("crossfade_seconds", 4).coerceIn(1, 12) * 1000L else 0L
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val newUri = mediaItem?.localConfiguration?.uri?.toString()
                if (newUri != lastDecoderRecoveryUri) lastDecoderRecoveryUri = null
                sendWidgetUpdate(player)
                val secondary = crossfadePlayer
                if (handoffPending) {
                    // Переход вызван самим кроссфейдом: звук пока идёт из второго плеера, его не трогаем.
                    replayGainMultiplier = secondaryReplayGainMultiplier
                    player.volume = 0f
                    return
                }
                if (crossfadeStarted && crossfadePlaybackStarted && secondary != null &&
                    (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) &&
                    crossfadeTargetIndex == player.currentMediaItemIndex
                ) {
                    // Основной плеер дошёл до конца раньше нашего перехода: продолжаем с позиции второго плеера.
                    beginHandoff(player, secondary)
                    return
                }
                if (crossfadeStarted) {
                    crossfadePlayer?.pause()
                    crossfadePlayer?.clearMediaItems()
                    crossfadePlayer?.volume = 0f
                }
                crossfadeStarted = false
                crossfadePlaybackStarted = false
                crossfadeTargetIndex = C.INDEX_UNSET
                primaryBaseVolume = 1f
                replayGainMultiplier = 1f
                applyReplayGain(player)
            }
            override fun onMetadata(metadata: Metadata) {
                val prefsNow = getSharedPreferences("playback_audio", MODE_PRIVATE)
                if (prefsNow.getBoolean("replaygain_enabled", false)) {
                    replayGainMultiplier = readReplayGain(metadata) ?: 1f
                    // Во время передачи громкостью управляет переход, а не метаданные.
                    if (!handoffPending) applyReplayGain(player)
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                recordPlaybackDiagnostic("playWhenReadyChanged(reason=$reason)", player)
                if (playWhenReady) {
                    if (!requestAudioFocus()) {
                        recordPlaybackDiagnostic("audioFocusDenied", player)
                        player.pause()
                    }
                } else if (!resumeAfterFocusGain) {
                    abandonAudioFocus()
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                recordPlaybackDiagnostic("isPlayingChanged($isPlaying)", player)
                sendWidgetUpdate(player)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                recordPlaybackDiagnostic("playbackStateChanged($playbackState)", player)
                sendWidgetUpdate(player)
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                recordPlaybackDiagnostic("onPlayerError(code=${error.errorCode}, name=${error.errorCodeName})", player, error)
                recoverFromDecoderFailure(player, error)
            }
        })
        val transitionTick = object : Runnable {
            override fun run() {
                val active = transitionPlayer ?: return
                val secondary = crossfadePlayer
                // Не опрашиваем плеер 25 раз в секунду весь день: частый тик нужен
                // только рядом с кроссфейдом. В остальное время достаточно 1 раза/с.
                var nextDelayMs = 1000L
                val currentPrefs = getSharedPreferences("playback_audio", MODE_PRIVATE)
                transitionMs = if (currentPrefs.getBoolean("crossfade_enabled", false)) currentPrefs.getInt("crossfade_seconds", 4).coerceIn(1, 12) * 1000L else 0L
                if (handoffPending && secondary != null) {
                    val now = SystemClock.elapsedRealtime()
                    if (!active.playWhenReady) {
                        // Пользователь поставил паузу во время передачи: завершаем переход без звука из второго плеера.
                        finishHandoff(active, secondary)
                    } else {
                        if (handoffReadyAt == 0L && active.playbackState == Player.STATE_READY) handoffReadyAt = now
                        if (handoffReadyAt != 0L) {
                            val p = ((now - handoffReadyAt) / HANDOFF_FADE_MS).coerceIn(0f, 1f)
                            active.volume = (p * replayGainMultiplier).coerceIn(0f, 1f)
                            secondary.volume = ((1f - p) * secondaryReplayGainMultiplier).coerceIn(0f, 1f)
                            if (p >= 1f) finishHandoff(active, secondary)
                        } else if (now - handoffStartedAt > HANDOFF_TIMEOUT_MS) {
                            finishHandoff(active, secondary)
                        }
                    }
                    handler.postDelayed(this, 40L)
                    return
                }
                if (!currentPrefs.getBoolean("replaygain_enabled", false) && replayGainMultiplier != 1f && !crossfadeStarted) {
                    replayGainMultiplier = 1f
                    active.volume = 1f
                }
                if (transitionMs > 0L && active.isPlaying && active.duration > 0L && active.playbackState == Player.STATE_READY) {
                    val nextIndex = active.nextMediaItemIndex
                    val remaining = active.duration - active.currentPosition
                    if (crossfadeStarted || remaining <= transitionMs + 3000L) nextDelayMs = 40L
                    else nextDelayMs = 500L
                    // Prepare the next item a little early, but keep it paused so the
                    // opening seconds are not consumed before the audible fade begins.
                    if (!crossfadeStarted && nextIndex != C.INDEX_UNSET && remaining in 1..(transitionMs + 3000L) && secondary != null) {
                        val nextItem = active.getMediaItemAt(nextIndex)
                        crossfadeTargetIndex = nextIndex
                        crossfadeStarted = true
                        crossfadePlaybackStarted = false
                        secondaryReplayGainMultiplier = 1f
                        secondaryGain.gain = 1f
                        secondary.setMediaItem(nextItem)
                        // Скорость и высота тона должны совпадать, иначе во время перехода следующая песня звучит иначе.
                        secondary.playbackParameters = active.playbackParameters
                        secondary.prepare()
                        secondary.volume = 0f
                        secondary.pause()
                    }
                    if (crossfadeStarted && secondary != null && secondary.playbackState == Player.STATE_READY && remaining <= transitionMs) {
                        if (!crossfadePlaybackStarted) {
                            secondary.seekTo(0L)
                            secondary.volume = 0f
                            secondary.play()
                            crossfadePlaybackStarted = true
                        }
                        val fraction = (1f - (remaining.toFloat() / transitionMs).coerceIn(0f, 1f))
                        active.volume = ((1f - fraction) * replayGainMultiplier).coerceIn(0f, 1f)
                        secondary.volume = (fraction * secondaryReplayGainMultiplier).coerceIn(0f, 1f)
                        if (remaining <= (transitionMs / 8L).coerceIn(120L, 300L)) {
                            // Хвост текущей песни уже почти не слышен: передаём звук основному плееру.
                            beginHandoff(active, secondary)
                        }
                    }
                } else if (secondary != null && crossfadeStarted) {
                    secondary.pause(); secondary.clearMediaItems(); secondary.volume = 0f
                    active.volume = replayGainMultiplier.coerceIn(0f, 1f)
                    crossfadeStarted = false
                    crossfadePlaybackStarted = false
                    crossfadeTargetIndex = C.INDEX_UNSET
                }
                handler.postDelayed(this, nextDelayMs)
            }
        }
        handler.post(transitionTick)
        val openPlayerIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivity = PendingIntent.getActivity(
            this, 1001, openPlayerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        librarySession = MediaLibrarySession.Builder(this, player, libraryCallback)
            .setSessionActivity(sessionActivity)
            .build()
        sendWidgetUpdate(player)
    }

    private var lastCoverUri: Uri? = null
    private var widgetCoverPath = ""
    private var widgetPlaying = false
    private val coverExecutor = Executors.newSingleThreadExecutor()

    private fun sendWidgetUpdate(player: Player) {
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri
        widgetPlaying = player.isPlaying
        if (uri != lastCoverUri) {
            lastCoverUri = uri
            widgetCoverPath = ""
            if (uri != null) {
                coverExecutor.execute {
                    val path = try { extractWidgetCover(uri) } catch (_: Exception) { "" }
                    if (lastCoverUri == uri) {
                        widgetCoverPath = path
                        broadcastWidget(item, widgetPlaying)
                    }
                }
            }
        }
        broadcastWidget(item, widgetPlaying)
    }

    private fun broadcastWidget(item: MediaItem?, playing: Boolean) {
        val intent = Intent(this, PlayerWidgetProvider::class.java).apply {
            action = PlayerWidgetProvider.ACTION_REFRESH
            putExtra(PlayerWidgetProvider.EXTRA_TITLE, item?.mediaMetadata?.title?.toString().orEmpty())
            putExtra(PlayerWidgetProvider.EXTRA_ARTIST, item?.mediaMetadata?.artist?.toString().orEmpty())
            putExtra(PlayerWidgetProvider.EXTRA_PLAYING, playing)
            putExtra(PlayerWidgetProvider.EXTRA_COVER, widgetCoverPath)
        }
        sendBroadcast(intent)
    }

    /** Встроенная обложка (ID3/MP4/FLAC/Ogg), уменьшенная до ~256 px и сохранённая в кэш. Пустая строка, если обложки нет. */
    private fun extractWidgetCover(uri: Uri): String {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, uri)
            val bytes = retriever.embeddedPicture ?: return ""
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val sample = max(1, min(bounds.outWidth, bounds.outHeight) / 256)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return ""
            val file = File(cacheDir, "widget_cover.png")
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            return file.absolutePath
        } finally {
            retriever.release()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = librarySession

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        coverExecutor.shutdownNow()
        abandonAudioFocus()
        librarySession?.run {
            player.release()
            release()
        }
        transitionPlayer = null
        crossfadePlayer?.release()
        crossfadePlayer = null
        librarySession = null
        audioSessionId = 0
        super.onDestroy()
    }
}
