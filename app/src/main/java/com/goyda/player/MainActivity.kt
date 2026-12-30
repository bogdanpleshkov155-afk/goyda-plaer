package com.goyda.player

import android.Manifest
import android.content.ComponentName
import android.app.RecoverableSecurityException
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.media.audiofx.Visualizer
import android.content.Intent
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.PopupMenu
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.drawerlayout.widget.DrawerLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata as CastMediaMetadata
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.common.util.concurrent.ListenableFuture
import java.security.MessageDigest
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private class WaveformView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var levels = floatArrayOf(
        .22f, .34f, .51f, .38f, .66f, .82f, .48f, .31f, .57f, .91f, .72f, .42f,
        .28f, .61f, .77f, .54f, .36f, .69f, .88f, .47f, .25f, .58f, .73f, .94f,
        .62f, .39f, .71f, .83f, .49f, .31f, .64f, .90f, .55f, .37f, .76f, .68f,
        .43f, .82f, .59f, .29f, .71f, .95f, .52f, .34f, .63f, .78f, .45f, .25f
    )

    /** Обновляет высоту полос по реальному FFT-сигналу, сохраняя плавность движения. */
    fun updateAudioLevels(raw: FloatArray) {
        if (raw.isEmpty()) return
        val next = FloatArray(levels.size) { index ->
            val sourceIndex = (index.toFloat() / levels.size * raw.size).toInt().coerceIn(0, raw.lastIndex)
            val target = raw[sourceIndex].coerceIn(0.04f, 1f)
            val previous = levels[index]
            previous + (target - previous) * (if (target > previous) 0.62f else 0.24f)
        }
        levels = next
        postInvalidateOnAnimation()
    }
    var progress: Float = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }
    var activeColor: Int? = null
    var activeColors: IntArray? = null
    var inactiveColor: Int? = null
    var onSeek: ((Float) -> Unit)? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val gap = dp(2).toFloat()
        val barWidth = ((width - gap * (levels.size - 1)) / levels.size).coerceAtLeast(dp(1).toFloat())
        val center = height / 2f
        val maxHeight = height * 0.88f
        levels.forEachIndexed { index, level ->
            val left = index * (barWidth + gap)
            val barHeight = maxHeight * level
            val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            paint.color = if (index.toFloat() / levels.size <= progress) {
                activeColors?.takeIf { it.isNotEmpty() }?.let { it[index % it.size] } ?: activeColor ?: if (dark) 0xFFD0BCFF.toInt() else 0xFF6750A4.toInt()
            } else {
                inactiveColor ?: if (dark) 0xFF49454F.toInt() else 0xFFCAC4D0.toInt()
            }
            canvas.drawRoundRect(RectF(left, center - barHeight / 2f, left + barWidth, center + barHeight / 2f), barWidth, barWidth, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (width > 0) onSeek?.invoke((event.x / width).coerceIn(0f, 1f))
                return true
            }
        }
        return true
    }


    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

private class AudioVisualizerView(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var levels = FloatArray(32) { 0.08f }
    var paletteColors: IntArray? = null

    fun update(raw: FloatArray) {
        levels = raw.copyOf(32)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val gap = dp(3).toFloat()
        val barWidth = ((width - gap * (levels.size - 1)) / levels.size).coerceAtLeast(dp(1).toFloat())
        val center = height / 2f
        levels.forEachIndexed { index, level ->
            val h = (height * 0.82f * level.coerceIn(0.04f, 1f)).coerceAtLeast(dp(3).toFloat())
            paint.color = paletteColors?.takeIf { it.isNotEmpty() }?.let { it[index % it.size] } ?: 0xFF6750A4.toInt()
            val left = index * (barWidth + gap)
            canvas.drawRoundRect(RectF(left, center - h / 2f, left + barWidth, center + h / 2f), barWidth, barWidth, paint)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

private data class Track(
    val uri: Uri,
    val title: String,
    val artist: String,
    val size: Long,
    val album: String = "",
    val dateModified: Long = 0L,
    val fingerprint: String? = null,
    val contentHash: String? = null,
    val folderName: String = "",
    val dateAdded: Long = 0L,
    val durationMs: Long = 0L,
    val year: Int = 0,
    val filePath: String = "",
    val genre: String = "",
    val cueStartMs: Long = 0L,
    val cueEndMs: Long? = null
)

class MainActivity : AppCompatActivity() {
    private var activeDlnaDevice: DlnaDevice? = null
    // Очередь DLNA: снимок очереди плеера и номер песни, которая сейчас отправлена на устройство.
    // Очередь Chromecast: следующая песня включается сама, когда текущая закончилась.
    private var castQueue: List<MediaItem> = emptyList()
    private var castQueueIndex = -1
    private var castAdvanceBusy = false
    private var castCallbackClient: RemoteMediaClient? = null
    private val castCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() { handleCastStatus() }
    }
    private var dlnaQueue: List<MediaItem> = emptyList()
    private var dlnaQueueIndex = -1
    private var dlnaPolling = false
    private var dlnaAdvanceBusy = false
    private val dlnaPoller = object : Runnable { override fun run() { pollDlna() } }
    private lateinit var appRoot: LinearLayout
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var toolbarContainer: LinearLayout
    private lateinit var drawerPanelContainer: LinearLayout
    private lateinit var drawerHeaderContainer: LinearLayout
    private lateinit var drawerFooterLabel: TextView
    private lateinit var toolbarTitle: TextView
    private lateinit var contentHost: LinearLayout
    private lateinit var status: TextView
    private lateinit var nowPlaying: TextView
    private lateinit var artistPlaying: TextView
    private lateinit var trackSubline: TextView
    private lateinit var coverImage: ImageView
    private lateinit var playerCoverFrame: View
    private lateinit var searchField: EditText
    private lateinit var repeatButton: TextView
    private lateinit var shuffleButton: TextView
    private lateinit var scanButton: Button
    private lateinit var list: ListView
    private var trackListAdapter: BaseAdapter? = null
    private var visibleTrackItems: List<Track> = emptyList()
    private var currentTrackPlaybackSource: List<Track> = emptyList()
    private var emptyTrackListMessage: String = ""
    private data class TrackRowHolder(
        val root: LinearLayout,
        val number: TextView,
        val title: TextView,
        val artist: TextView,
        val favorite: TextView,
        val bookmark: TextView,
        val playing: TextView,
        val menu: TextView
    )
    private lateinit var waveformView: WaveformView
    private var audioVisualizerView: AudioVisualizerView? = null
    private var audioVisualizer: Visualizer? = null
    @Volatile private var lastVisualizerUiUpdateAt = 0L
    private val homePrefs by lazy { getSharedPreferences("home_screen", MODE_PRIVATE) }
    private fun homeOption(key: String, default: Boolean = true): Boolean = homePrefs.getBoolean(key, default)
    private lateinit var currentTime: TextView
    private lateinit var totalTime: TextView
    private lateinit var playPauseButton: TextView
    private lateinit var controllerFuture: ListenableFuture<MediaController>

    private var controller: MediaController? = null
    private var lastPlaybackError: String? = null
    // A tap made while Media3 is still connecting must not be silently discarded.
    private var pendingPlayback: Pair<List<Track>, Track>? = null
    private val tracks = mutableListOf<Track>()
    private val cachedScanByUri = mutableMapOf<String, Track>()
    private var lastScanCache: List<Track> = emptyList()
    private var hasCompletedInitialScan = false
    private var lastSeenScanRevision = 0
    private var speed = 1.0f
    private var pitch = 1.0f
    private var currentScreen = SCREEN_PLAYER
    private val drawerItemViews = mutableListOf<LinearLayout>()
    private var activeDrawerIndex = 0
    private var goydaLogoTapCount = 0
    private var goydaLogoTapWindowStartedAt = 0L
    private var requestedDrawerIndex = 3
    // По умолчанию новые добавленные песни находятся в начале библиотеки.
    private var sortField = "dateAdded"
    private var sortDescending = true
    private var activeArtistFilter: String? = null
    private var displayedTracksOverride: List<Track>? = null
    private var showingBookmarks = false
    private var requestedPlaylistTitle = "Default"
    private val customPlaylists = linkedMapOf<String, MutableList<String>>()
    private val cueVirtualTracks = linkedMapOf<String, MutableList<Track>>()
    private val autoPlaylists = linkedMapOf<String, MutableList<String>>()
    private var activeCustomPlaylistName: String? = null
    private var activeAutoPlaylistName: String? = null
    private val favoriteUris = linkedSetOf<String>()
    private val blacklistedUris = linkedSetOf<String>()
    private val bookmarkPositions = linkedMapOf<String, Long>()
    // Все закладки внутри песни (bookmarkPositions хранит последнюю — для совместимости со старым кодом и копиями).
    private val bookmarkMarks = linkedMapOf<String, MutableList<Long>>()
    private var lastArtworkUri: String? = null
    private var lyricsForUri: String? = null
    private var lyricsRows: List<Pair<Long, String>> = emptyList()
    private var activeLyricsIndex = -1
    private var lyricsRequestToken = 0
    private var lyricsContainer: LinearLayout? = null
    private var lyricsScroll: ScrollView? = null
    private var lyricsStatusView: TextView? = null
    private val lyricsExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val artworkExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private var scanStartedAt = 0L
    private var scanStatusBase = "Ищу гойду…"
    private val scanTimerUpdater = object : Runnable {
        override fun run() {
            if (!scanInProgress || !::status.isInitialized) return
            val elapsed = ((SystemClock.elapsedRealtime() - scanStartedAt) / 1000L).coerceAtLeast(0L)
            status.text = "$scanStatusBase · ${formatElapsed(elapsed)}"
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val themePrefs by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private val themeMode: String get() = themePrefs.getString("theme_mode", "system") ?: "system"
    private val paletteName: String get() = (themePrefs.getString("palette", "Лавандовая") ?: "Лавандовая").let { if (palettes.containsKey(it)) it else "Лавандовая" }
    private fun savedColor(key: String): Int? = themePrefs.getString(key, null)?.let { raw ->
        try { Color.parseColor(if (raw.startsWith("#")) raw else "#$raw") } catch (_: Exception) { null }
    }
    private fun colorHex(color: Int): String = String.format(Locale.ROOT, "#%06X", 0xFFFFFF and color)
    private fun editCustomColor(key: String, title: String, fallback: Int, onSaved: () -> Unit) {
        val input = EditText(this).apply {
            hint = "#6750A4"
            setSingleLine(true)
            setText(themePrefs.getString(key, colorHex(fallback)) ?: colorHex(fallback))
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this).setTitle(title).setMessage(goydaText("Введи HEX-код цвета, например #6750A4."))
            .setView(input).setNegativeButton(goydaText("Отмена"), null)
            .setPositiveButton(goydaText("Применить")) { _, _ ->
                val raw = input.text.toString().trim()
                try {
                    val parsed = Color.parseColor(if (raw.startsWith("#")) raw else "#$raw")
                    themePrefs.edit().putString(key, colorHex(parsed)).apply()
                    onSaved()
                } catch (_: Exception) {
                    status.text = "Неверный HEX-код цвета. Используй формат #RRGGBB."
                }
            }.show()
    }
    private val isDarkTheme: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private data class Palette(
        val light: Int, val lightDark: Int, val lightContainer: Int,
        val dark: Int, val darkOn: Int, val darkContainer: Int,
        val secondaryLight: Int = light, val secondaryDark: Int = dark,
        val tertiaryLight: Int = light, val tertiaryDark: Int = dark,
        val swatches: List<Int> = listOf(light, light, light)
    )
    private val palettes = linkedMapOf(
        "Лавандовая" to Palette(0xFF6750A4.toInt(), 0xFF21005D.toInt(), 0xFFEADDFF.toInt(), 0xFFD0BCFF.toInt(), 0xFF381E72.toInt(), 0xFF4F378B.toInt()),
        "Синяя" to Palette(0xFF315DA8.toInt(), 0xFF102D62.toInt(), 0xFFD9E2FF.toInt(), 0xFFB4C7FF.toInt(), 0xFF17366F.toInt(), 0xFF294A86.toInt()),
        "Бирюзовая" to Palette(0xFF006A68.toInt(), 0xFF003736.toInt(), 0xFF9CF1EC.toInt(), 0xFF80D5D1.toInt(), 0xFF003B39.toInt(), 0xFF00504E.toInt()),
        "Зелёная" to Palette(0xFF386A20.toInt(), 0xFF153900.toInt(), 0xFFB8F397.toInt(), 0xFF9CD67D.toInt(), 0xFF203B0D.toInt(), 0xFF31551A.toInt()),
        "Изумрудная" to Palette(0xFF006C4C.toInt(), 0xFF003825.toInt(), 0xFF9EF2C8.toInt(), 0xFF7ADBB1.toInt(), 0xFF003B2A.toInt(), 0xFF005238.toInt()),
        "Оранжевая" to Palette(0xFF9A4600.toInt(), 0xFF522300.toInt(), 0xFFFFDCC2.toInt(), 0xFFFFB783.toInt(), 0xFF542000.toInt(), 0xFF783300.toInt()),
        "Красная" to Palette(0xFFB3261E.toInt(), 0xFF690005.toInt(), 0xFFF9DEDC.toInt(), 0xFFFFB4AB.toInt(), 0xFF690005.toInt(), 0xFF93000A.toInt()),
        "Розовая" to Palette(0xFF9A4078.toInt(), 0xFF5E1648.toInt(), 0xFFFFD8E9.toInt(), 0xFFFFB0D2.toInt(), 0xFF641044.toInt(), 0xFF81265D.toInt()),
        "Монохромная" to Palette(0xFF555555.toInt(), 0xFF202020.toInt(), 0xFFE2E2E2.toInt(), 0xFFD0D0D0.toInt(), 0xFF303030.toInt(), 0xFF494949.toInt()),
        "Графитовая" to Palette(0xFF59636F.toInt(), 0xFF202832.toInt(), 0xFFE0E5EB.toInt(), 0xFFBBC5D0.toInt(), 0xFF303A46.toInt(), 0xFF46515E.toInt(), swatches = listOf(0xFF59636F.toInt(), 0xFF303A46.toInt(), 0xFFBBC5D0.toInt())),
        "Мятная" to Palette(0xFF287C70.toInt(), 0xFF073D36.toInt(), 0xFFD2F2EA.toInt(), 0xFFA8DED2.toInt(), 0xFF164E45.toInt(), 0xFF21665A.toInt(), swatches = listOf(0xFF287C70.toInt(), 0xFF164E45.toInt(), 0xFFA8DED2.toInt())),
        "Небесная" to Palette(0xFF3977B8.toInt(), 0xFF12385F.toInt(), 0xFFD9EBFF.toInt(), 0xFFB6D7FA.toInt(), 0xFF1E4F80.toInt(), 0xFF2C639B.toInt(), swatches = listOf(0xFF3977B8.toInt(), 0xFF1E4F80.toInt(), 0xFFB6D7FA.toInt())),
        "Бордовая" to Palette(0xFF8C354D.toInt(), 0xFF481321.toInt(), 0xFFF6DCE2.toInt(), 0xFFE8B7C3.toInt(), 0xFF5B2030.toInt(), 0xFF762B40.toInt(), swatches = listOf(0xFF8C354D.toInt(), 0xFF5B2030.toInt(), 0xFFE8B7C3.toInt())),
        "Золотая" to Palette(0xFF8A641D.toInt(), 0xFF49320A.toInt(), 0xFFF4E5C5.toInt(), 0xFFE8CF98.toInt(), 0xFF5E4514.toInt(), 0xFF76551A.toInt(), swatches = listOf(0xFF8A641D.toInt(), 0xFF5E4514.toInt(), 0xFFE8CF98.toInt())),
        "Сиреневая" to Palette(0xFF795A9B.toInt(), 0xFF39244F.toInt(), 0xFFEDE0FA.toInt(), 0xFFD7C0EE.toInt(), 0xFF4C3565.toInt(), 0xFF65477F.toInt(), swatches = listOf(0xFF795A9B.toInt(), 0xFF4C3565.toInt(), 0xFFD7C0EE.toInt()))
    )
    private val activePalette: Palette get() {
        val base = palettes[paletteName] ?: palettes.getValue("Лавандовая")
        val custom = savedColor("custom_accent_hex") ?: return base
        fun blend(color: Int, target: Int, amount: Float): Int {
            fun ch(shift: Int) = (((color shr shift) and 255) * (1f - amount) + ((target shr shift) and 255) * amount).toInt().coerceIn(0, 255)
            return Color.rgb(ch(16), ch(8), ch(0))
        }
        return base.copy(light = custom, lightDark = blend(custom, Color.BLACK, .62f), lightContainer = blend(custom, Color.WHITE, .78f), dark = blend(custom, Color.WHITE, .28f), darkOn = blend(custom, Color.BLACK, .72f), darkContainer = blend(custom, Color.BLACK, .48f))
    }
    private val COLOR_ORANGE: Int get() = if (isDarkTheme) activePalette.dark else activePalette.light
    private val COLOR_ORANGE_DARK: Int get() = if (isDarkTheme) activePalette.darkOn else activePalette.lightDark
    private val COLOR_ORANGE_PALE: Int get() = if (isDarkTheme) activePalette.darkContainer else activePalette.lightContainer
    private val COLOR_ON_ACCENT: Int get() = if (isDarkTheme) activePalette.darkOn else 0xFFFFFFFF.toInt()
    private val COLOR_ACCENT_SECONDARY: Int get() = if (isDarkTheme) activePalette.secondaryDark else activePalette.secondaryLight
    private val COLOR_ACCENT_TERTIARY: Int get() = if (isDarkTheme) activePalette.tertiaryDark else activePalette.tertiaryLight
    private fun paletteSwatch(colors: List<Int>): android.graphics.drawable.Drawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(colors.firstOrNull() ?: COLOR_ORANGE)
            cornerRadius = dp(18).toFloat()
        }
    private fun tintSurface(base: Int, amount: Float, accent: Int = if (isDarkTheme) activePalette.dark else activePalette.light): Int {
        fun channel(shift: Int): Int {
            val a = (base shr shift) and 0xFF
            val b = (accent shr shift) and 0xFF
            return (a + (b - a) * amount).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
    private val COLOR_DARK: Int get() = tintSurface(if (isDarkTheme) 0xFFE6E1E5.toInt() else 0xFF1D1B20.toInt(), 0.035f)
    private val COLOR_MUTED: Int get() = tintSurface(if (isDarkTheme) 0xFFCAC4D0.toInt() else 0xFF49454F.toInt(), 0.08f, COLOR_ACCENT_SECONDARY)
    private val COLOR_WHITE: Int get() = savedColor("custom_surface_hex") ?: tintSurface(if (isDarkTheme) 0xFF141218.toInt() else 0xFFFFFBFE.toInt(), 0.025f)
    private val COLOR_TOOLBAR: Int get() = tintSurface(if (isDarkTheme) 0xFF211F26.toInt() else 0xFFF3EDF7.toInt(), 0.16f, COLOR_ACCENT_SECONDARY)
    private val COLOR_SEARCH: Int get() = tintSurface(if (isDarkTheme) 0xFF211F26.toInt() else 0xFFF3EDF7.toInt(), 0.13f, COLOR_ACCENT_TERTIARY)
    private val COLOR_DIVIDER: Int get() = tintSurface(if (isDarkTheme) 0xFF49454F.toInt() else 0xFFE7E0EC.toInt(), 0.18f, COLOR_ACCENT_SECONDARY)
    private val COLOR_ART_PLACEHOLDER: Int get() = tintSurface(if (isDarkTheme) 0xFF332D41.toInt() else 0xFFE8DEF8.toInt(), 0.24f, COLOR_ACCENT_TERTIARY)

    private val progressUpdater = object : Runnable {
        override fun run() {
            updatePlaybackProgress()
            if (scanRevision != lastSeenScanRevision && !scanInProgress) {
                lastSeenScanRevision = scanRevision
                loadSavedLibrary()
                if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
                prepareQueue()
                if (::status.isInitialized) status.text = "Сканирование завершено. Найдено песен: ${tracks.size}"
            }
            uiHandler.postDelayed(this, 500)
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (!hasCompletedInitialScan) {
                scanMusic()
            } else {
                status.text = "Загружена сохранённая библиотека: ${tracks.size} песен. Чтобы найти новую гойду, нажми кнопку поиска."
                if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
                if (controller?.mediaItemCount == 0) prepareQueue()
            }
            requestNotificationPermission()
        } else if (::status.isInitialized) status.text = "Разреши доступ к аудиофайлам, чтобы найти гойду."
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (::status.isInitialized && !granted) {
            status.text = "Уведомления отключены в Android. Управление с экрана блокировки может быть ограничено."
        }
    }

    private var duplicateStatusView: TextView? = null
    private val duplicateDeleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val statusView = duplicateStatusView
        if (result.resultCode == RESULT_OK) {
            statusView?.text = "Удаление подтверждено. Обновляю библиотеку и плейлисты…"
            // Android has completed the delete request. Re-query MediaStore so the
            // library and generated playlists no longer retain deleted URIs.
            scanMusic()
        } else {
            statusView?.text = "Удаление отменено. Файлы не изменены."
        }
    }

    private var pendingTagUris: List<Uri> = emptyList()
    private var pendingTagValues: ContentValues? = null
    private val tagWriteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            applyPendingTagChanges()
        } else {
            if (::status.isInitialized) status.text = "Изменение тегов отменено. Файлы не изменены."
            pendingTagUris = emptyList()
            pendingTagValues = null
        }
    }

    private var pendingDocumentAction = ""
    private var pendingLrcText = ""
    private val exportLrcLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(pendingLrcText) }
                if (::status.isInitialized) status.text = "LRC-файл сохранён."
            } catch (e: Exception) { if (::status.isInitialized) status.text = "Не удалось сохранить LRC: ${e.message}" }
        }
    }
    private val importLrcLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val parsed = parseLrc(raw)
            if (parsed.isEmpty()) status.text = "В выбранном файле не найдено синхронизированных строк LRC."
            else {
                pendingLrcText = raw
                lyricsForUri = controller?.currentMediaItem?.localConfiguration?.uri?.toString()
                renderLyrics(parsed, "Импортированный LRC · ${parsed.size} строк")
                status.text = "LRC загружен. Открой редактор, чтобы изменить и сохранить его."
            }
        } catch (e: Exception) { status.text = "Не удалось открыть LRC: ${e.message}" }
    }
    private val importCueLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCue(uri)
    }
    private val exportDocumentLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) writeBackup(uri)
    }
    private val importDocumentLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) readBackup(uri)
    }
    private var pendingAppearanceProfilesJson = ""
    private var pendingFullSettingsJson = ""
    private val fullSettingsExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) try {
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(pendingFullSettingsJson) }
            if (::status.isInitialized) status.text = "Все настройки и оформление экспортированы."
        } catch (e: Exception) { if (::status.isInitialized) status.text = "Ошибка экспорта настроек: ${e.message}" }
    }
    private val fullSettingsImportLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            val root = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.let { JSONObject(it) }
                ?: throw IllegalArgumentException("Пустой файл")
            if (root.optString("format") != "goyda-full-settings-v1") throw IllegalArgumentException("Неподдерживаемый формат файла")
            val prefsMap = mapOf(
                "appearance" to themePrefs,
                "home_screen" to homePrefs,
                "appearance_profiles" to getSharedPreferences("appearance_profiles", MODE_PRIVATE),
                "playback_audio" to getSharedPreferences("playback_audio", MODE_PRIVATE),
                "playback_rules" to getSharedPreferences("playback_rules", MODE_PRIVATE),
                "equalizer_presets" to getSharedPreferences("equalizer_presets", MODE_PRIVATE)
            )
            val data = root.optJSONObject("settings") ?: throw IllegalArgumentException("Настройки не найдены")
            var restored = 0
            prefsMap.forEach { (name, prefs) ->
                val json = data.optJSONObject(name) ?: return@forEach
                val editor = prefs.edit().clear()
                json.keys().forEach { key ->
                    when (val value = json.opt(key)) {
                        is String -> editor.putString(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Double -> editor.putFloat(key, value.toFloat())
                        is org.json.JSONArray -> {
                            val set = mutableSetOf<String>()
                            for (i in 0 until value.length()) if (!value.isNull(i)) set.add(value.optString(i))
                            editor.putStringSet(key, set)
                        }
                    }
                }
                editor.apply(); restored++
            }
            if (restored == 0) throw IllegalArgumentException("В файле нет поддерживаемых настроек")
            if (::status.isInitialized) status.text = "Импортированы настройки: $restored разделов. Перезапускаю интерфейс."
            recreate()
        } catch (e: Exception) { if (::status.isInitialized) status.text = "Не удалось импортировать настройки: ${e.message}" }
    }
    private val appearanceProfilesExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) try {
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(pendingAppearanceProfilesJson) }
            if (::status.isInitialized) status.text = "Профили оформления экспортированы."
        } catch (e: Exception) { if (::status.isInitialized) status.text = "Ошибка экспорта профилей: ${e.message}" }
    }
    private val appBackgroundImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            themePrefs.edit().putString("app_background_image_uri", uri.toString()).apply()
            applyContentBackground()
            if (::status.isInitialized) status.text = "Общий фон приложения сохранён."
            showAppearanceSettings()
        } catch (e: Exception) { if (::status.isInitialized) status.text = "Не удалось сохранить общий фон: ${e.message}" }
    }
    private val playerBackgroundImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            themePrefs.edit().putString("player_background_image_uri", uri.toString()).apply()
            if (::status.isInitialized) status.text = "Фоновое изображение плеера сохранено."
            showAppearanceSettings()
        } catch (e: Exception) {
            if (::status.isInitialized) status.text = "Не удалось сохранить фон: ${e.message}"
        }
    }
    private val appearanceProfilesImportLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try {
            val root = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.let { JSONObject(it) }
                ?: throw IllegalArgumentException("Пустой файл")
            if (root.optString("format") != "goyda-appearance-profiles-v1") throw IllegalArgumentException("Неподдерживаемый формат файла")
            val incoming = root.optJSONObject("profiles") ?: throw IllegalArgumentException("Профили не найдены")
            val target = getSharedPreferences("appearance_profiles", MODE_PRIVATE)
            val merged = try { JSONObject(target.getString("profiles", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
            var added = 0
            incoming.keys().forEach { key -> merged.put(key, incoming.getJSONObject(key)); added++ }
            target.edit().putString("profiles", merged.toString()).apply()
            if (::status.isInitialized) status.text = "Импортировано профилей: $added."
            showAppearanceSettings()
        } catch (e: Exception) { if (::status.isInitialized) status.text = "Не удалось импортировать профили: ${e.message}" }
    }
    private val convJobs = mutableListOf<ConversionManager.Job>()
    private val convPrefs by lazy { getSharedPreferences("converter", MODE_PRIVATE) }
    private var convRoot: View? = null
    private var convProgressBar: ProgressBar? = null
    private var convProgressText: TextView? = null
    private val convFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        var added = 0
        uris.forEach { uri ->
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            if (convJobs.none { it.uri == uri }) {
                var name: String? = null
                try {
                    contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) name = it.getString(0)
                    }
                } catch (_: Exception) {}
                convJobs.add(ConversionManager.Job(uri, name ?: uri.lastPathSegment?.let { Uri.decode(it) }.orEmpty().ifBlank { "audio" }))
                added++
            }
        }
        status.text = "В конвертер добавлено файлов: $added"
        if (currentScreen == SCREEN_GROUPS && convRoot?.isAttachedToWindow == true) showAudioConverter()
    }
    private var pendingArtworkTrack: Track? = null
    private val artworkPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val track = pendingArtworkTrack
        pendingArtworkTrack = null
        if (track != null) {
            if (result.resultCode == RESULT_OK) runArtworkEmbed(track)
            else if (::status.isInitialized) status.text = "Обложка не встроена: доступ к изменению файла не предоставлен."
        }
    }
    private var pendingRename: Pair<Track, String>? = null
    private val renamePermissionLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == RESULT_OK) applyPendingRename()
        else if (::status.isInitialized) status.text = "Переименование отменено: доступ не предоставлен."
    }
    private val exportM3uLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        if (uri != null) writeM3u(uri)
    }
    private val importM3uLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) readM3u(uri)
    }

    private fun preferencesToJson(name: String): JSONObject {
        val json = JSONObject()
        getSharedPreferences(name, MODE_PRIVATE).all.forEach { (key, value) ->
            when (value) {
                is String -> json.put(key, value)
                is Boolean, is Int, is Long, is Float -> json.put(key, value)
                is Set<*> -> json.put(key, JSONArray(value.filterIsInstance<String>()))
            }
        }
        return json
    }

    private fun restorePreferences(name: String, json: JSONObject) {
        val editor = getSharedPreferences(name, MODE_PRIVATE).edit()
        json.keys().forEach { key ->
            when (val value = json.opt(key)) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Double -> editor.putFloat(key, value.toFloat())
                is JSONArray -> editor.putStringSet(key, (0 until value.length()).map { value.optString(it) }.toSet())
            }
        }
        editor.apply()
    }

    private fun writeBackup(uri: Uri) {
        try {
            val root = JSONObject()
            root.put("format", "goyda-backup")
            root.put("version", 2)
            root.put("createdAt", System.currentTimeMillis())
            root.put("favorites", JSONArray(favoriteUris.toList()))
            root.put("blacklist", JSONArray(blacklistedUris.toList()))
            val marks = JSONObject(); bookmarkPositions.forEach { (k, v) -> marks.put(k, v) }; root.put("bookmarks", marks)
            val multiMarks = JSONObject(); bookmarkMarks.forEach { (k, v) -> multiMarks.put(k, JSONArray(v)) }; root.put("bookmarksMulti", multiMarks)
            val playlists = JSONObject(); customPlaylists.forEach { (k, v) -> playlists.put(k, JSONArray(v)) }; root.put("playlists", playlists)
            val preferenceNames = listOf("listening_history", "appearance", "equalizer_presets", "home_screen", "playback_audio", "playback_rules")
            val preferences = JSONObject()
            preferenceNames.forEach { preferences.put(it, preferencesToJson(it)) }
            root.put("preferences", preferences)
            // Keep the legacy fields for backups created by older 0.7 builds.
            root.put("history", JSONArray(getSharedPreferences("listening_history", MODE_PRIVATE).getString("items", "[]") ?: "[]"))
            root.put("appearance", preferencesToJson("appearance"))
            root.put("equalizerPresets", preferencesToJson("equalizer_presets"))
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(root.toString(2)) }
                ?: error("Не удалось открыть файл для записи")
            status.text = "Резервная копия v2 сохранена."
        } catch (e: Exception) { status.text = "Не удалось сохранить копию: ${e.message}" }
    }

    private fun readBackup(uri: Uri) {
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: error("Файл пуст")
            val root = JSONObject(raw)
            require(root.optString("format") == "goyda-backup") { "Это не резервная копия Goyda Player" }
            val version = root.optInt("version", 1)
            require(version in 1..2) { "Неподдерживаемая версия резервной копии: $version" }

            val fav = root.optJSONArray("favorites") ?: JSONArray()
            for (i in 0 until fav.length()) favoriteUris.add(fav.optString(i))
            val blocked = root.optJSONArray("blacklist") ?: JSONArray()
            for (i in 0 until blocked.length()) blacklistedUris.add(blocked.optString(i))
            val marks = root.optJSONObject("bookmarks") ?: JSONObject()
            marks.keys().forEach { key -> bookmarkPositions[key] = marks.optLong(key) }
            root.optJSONObject("bookmarksMulti")?.let { multi ->
                multi.keys().forEach { key ->
                    val arr = multi.optJSONArray(key) ?: return@forEach
                    val list = bookmarkMarks.getOrPut(key) { mutableListOf() }
                    for (i in 0 until arr.length()) {
                        val value = arr.optLong(i)
                        if (!list.contains(value)) list.add(value)
                    }
                    list.sort()
                }
            }
            bookmarkPositions.forEach { (key, position) ->
                val list = bookmarkMarks.getOrPut(key) { mutableListOf() }
                if (!list.contains(position)) { list.add(position); list.sort() }
            }
            val playlists = root.optJSONObject("playlists") ?: JSONObject()
            playlists.keys().forEach { key ->
                val arr = playlists.optJSONArray(key) ?: JSONArray()
                val restored = (0 until arr.length()).map { arr.optString(it) }
                customPlaylists[key] = (customPlaylists[key].orEmpty() + restored).distinct().toMutableList()
            }
            root.optJSONObject("preferences")?.let { preferences ->
                preferences.keys().forEach { name -> preferences.optJSONObject(name)?.let { restorePreferences(name, it) } }
            }
            // Compatibility with version 1 backup format.
            root.optJSONArray("history")?.let { history ->
                getSharedPreferences("listening_history", MODE_PRIVATE).edit().putString("items", history.toString()).apply()
            }
            root.optJSONObject("appearance")?.let { restorePreferences("appearance", it) }
            root.optJSONObject("equalizerPresets")?.let { restorePreferences("equalizer_presets", it) }
            getSharedPreferences("playback_rules", MODE_PRIVATE).edit().putStringSet("blacklisted_uris", blacklistedUris.toSet()).apply()
            saveFavorites()
            saveBookmarks()
            saveCustomPlaylists()
            status.text = "Резервная копия v$version восстановлена. Данные объединены с текущими; перезапусти приложение для применения всех настроек."
        } catch (e: Exception) { status.text = "Не удалось восстановить копию: ${e.message}" }
    }

    private var pendingM3uTracks: List<Track>? = null

    private fun writeM3u(uri: Uri) {
        try {
            val source = pendingM3uTracks ?: displayedTracksOverride ?: tracks
            pendingM3uTracks = null
            val lines = buildList {
                add("#EXTM3U")
                source.forEach { track ->
                    add("#EXTINF:${(track.durationMs / 1000L).toInt()},${track.artist} - ${track.title}")
                    add(track.filePath.ifBlank { track.uri.toString() })
                }
            }
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(lines.joinToString("\n")) }
            status.text = "M3U экспортирован: ${source.size} треков."
        } catch (e: Exception) { status.text = "Ошибка экспорта M3U: ${e.message}" }
    }

    private fun readM3u(uri: Uri) {
        try {
            val lines = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readLines() } ?: emptyList()
            val paths = lines.filter { it.isNotBlank() && !it.trim().startsWith("#") }.map { it.trim() }
            fun normalized(value: String) = value.replace('\\', '/').substringAfterLast("/").trim().lowercase(Locale.ROOT)
            val matched = paths.flatMap { entry ->
                val exact = tracks.filter { track ->
                    track.filePath == entry || track.uri.toString() == entry || track.uri.lastPathSegment == entry
                }
                if (exact.isNotEmpty()) exact else tracks.filter { track ->
                    normalized(track.filePath) == normalized(entry) || normalized(track.uri.lastPathSegment.orEmpty()) == normalized(entry)
                }
            }.distinctBy { it.uri.toString() }
            if (matched.isEmpty()) { status.text = "В M3U не найдено совпадений с текущей библиотекой."; return }
            val name = "Импорт ${System.currentTimeMillis() % 100000}"
            customPlaylists[name] = matched.map { it.uri.toString() }.toMutableList()
            saveCustomPlaylists()
            status.text = "Импортирован плейлист «$name»: ${matched.size} треков."
        } catch (e: Exception) { status.text = "Ошибка импорта M3U: ${e.message}" }
    }

    private fun importCue(uri: Uri) {
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: error("CUE-файл пуст")
            data class CueEntry(val file: String, val number: Int, val title: String, val performer: String, val indexMs: Long)
            val entries = mutableListOf<CueEntry>()
            var currentFile = ""
            var currentTitle = ""
            var currentPerformer = ""
            var albumTitle = ""
            var albumPerformer = ""
            var currentNumber = 0
            var currentIndex: Long? = null
            fun framesToMs(value: String): Long? {
                val match = Regex("^(\\d{1,3}):(\\d{2}):(\\d{2})$").matchEntire(value.trim()) ?: return null
                val minutes = match.groupValues[1].toLongOrNull() ?: return null
                val seconds = match.groupValues[2].toLongOrNull() ?: return null
                val frames = match.groupValues[3].toLongOrNull() ?: return null
                if (seconds >= 60 || frames >= 75) return null
                return ((minutes * 60 + seconds) * 1000L) + (frames * 1000L / 75L)
            }
            fun flushEntry() {
                val index = currentIndex
                if (currentFile.isNotBlank() && currentNumber > 0 && index != null) {
                    entries.add(CueEntry(currentFile, currentNumber, currentTitle.ifBlank { "Track $currentNumber" }, currentPerformer.ifBlank { albumPerformer }, index))
                }
            }
            raw.lineSequence().forEach { sourceLine ->
                val line = sourceLine.trim()
                Regex("(?i)^FILE\\s+\"?(.+?)\"?\\s+(?:WAVE|MP3|AIFF|FLAC|BINARY|MOTOROLA).*$").find(line)?.let { currentFile = it.groupValues[1].trim().trim('\"') }
                Regex("(?i)^TITLE\\s+\"(.*)\"$").find(line)?.let {
                    if (currentNumber == 0) albumTitle = it.groupValues[1] else currentTitle = it.groupValues[1]
                }
                Regex("(?i)^PERFORMER\\s+\"(.*)\"$").find(line)?.let {
                    if (currentNumber == 0) albumPerformer = it.groupValues[1] else currentPerformer = it.groupValues[1]
                }
                Regex("(?i)^TRACK\\s+(\\d+)\\s+\\w+").find(line)?.let {
                    flushEntry()
                    currentNumber = it.groupValues[1].toIntOrNull() ?: 0
                    currentTitle = ""
                    currentPerformer = ""
                    currentIndex = null
                }
                Regex("(?i)^INDEX\\s+01\\s+(\\d{1,3}:\\d{2}:\\d{2})").find(line)?.let { currentIndex = framesToMs(it.groupValues[1]) }
            }
            flushEntry()
            if (entries.isEmpty()) { status.text = "В CUE не найдены дорожки с корректным INDEX 01."; return }
            fun base(value: String) = value.replace('\\', '/').substringAfterLast('/').trim().lowercase(Locale.ROOT)
            val available = tracks.associateBy { base(it.filePath.ifBlank { it.uri.lastPathSegment.orEmpty() }) }
            val resolved = entries.mapNotNull { entry ->
                val source = available[base(entry.file)] ?: return@mapNotNull null
                source.copy(
                    title = entry.title,
                    artist = entry.performer.ifBlank { source.artist },
                    album = albumTitle.ifBlank { source.album },
                    cueStartMs = entry.indexMs,
                    cueEndMs = null
                )
            }.toMutableList()
            if (resolved.isEmpty()) {
                status.text = "CUE прочитан, но файл FILE не найден в библиотеке. Сначала просканируй папку с музыкой."
                return
            }
            resolved.forEachIndexed { index, track ->
                val next = resolved.getOrNull(index + 1)
                val end = if (next != null && next.uri == track.uri && next.cueStartMs > track.cueStartMs) {
                    next.cueStartMs
                } else track.durationMs.takeIf { it > track.cueStartMs }
                if (end != null) resolved[index] = track.copy(cueEndMs = end)
            }
            val nameFromCue = albumTitle.ifBlank { Regex("(?im)^\\s*TITLE\\s+\"([^\"]+)\"").find(raw)?.groupValues?.get(1).orEmpty() }
            val candidate = nameFromCue.ifBlank { "CUE ${System.currentTimeMillis() % 100000}" }.take(50)
            val playlistName = if (customPlaylists.keys.any { it.equals(candidate, true) }) "$candidate (CUE)" else candidate
            cueVirtualTracks[playlistName] = resolved
            customPlaylists[playlistName] = resolved.map { "${it.uri}#cue=${it.cueStartMs}" }.toMutableList()
            saveCustomPlaylists()
            saveCueVirtualTracks()
            status.text = "CUE импортирован: ${resolved.size} виртуальных дорожек из ${resolved.map { it.uri }.distinct().size} аудиофайлов. INDEX 01 применяется."
        } catch (e: Exception) {
            status.text = "Ошибка импорта CUE: ${e.message}"
        }
    }

    private fun saveCueVirtualTracks() {
        val root = JSONObject()
        cueVirtualTracks.forEach { (name, items) ->
            val array = JSONArray()
            items.forEach { track ->
                array.put(JSONObject().put("uri", track.uri.toString()).put("title", track.title)
                    .put("artist", track.artist).put("album", track.album)
                    .put("start", track.cueStartMs).put("end", track.cueEndMs ?: -1L))
            }
            root.put(name, array)
        }
        getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit().putString("cue_virtual_tracks_v1", root.toString()).apply()
    }

    private fun loadCueVirtualTracks() {
        cueVirtualTracks.clear()
        val raw = getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).getString("cue_virtual_tracks_v1", null) ?: return
        try {
            val root = JSONObject(raw)
            root.keys().forEach { name ->
                val array = root.optJSONArray(name) ?: return@forEach
                val items = mutableListOf<Track>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val uri = Uri.parse(item.optString("uri"))
                    val source = tracks.firstOrNull { it.uri == uri } ?: continue
                    val end = item.optLong("end", -1L).takeIf { it > 0L }
                    items.add(source.copy(title = item.optString("title", source.title), artist = item.optString("artist", source.artist),
                        album = item.optString("album", source.album), cueStartMs = item.optLong("start", 0L), cueEndMs = end))
                }
                if (items.isNotEmpty()) cueVirtualTracks[name] = items
            }
        } catch (_: Exception) { cueVirtualTracks.clear() }
    }

    private fun showBackupAndM3u() {
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Копии и M3U")
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(20)) }
        body.addView(label("Резервная копия сохраняет избранное, чёрный список, закладки, историю и пользовательские плейлисты.", 14f, COLOR_MUTED))
        fun action(title: String, subtitle: String, click: () -> Unit) {
            val b = Button(this).apply { text = title; isAllCaps = false; setOnClickListener { click() } }
            body.addView(b, matchWidth())
            body.addView(label(subtitle, 12f, COLOR_MUTED).apply { setPadding(dp(4), 0, 0, dp(8)) })
        }
        action("Экспортировать резервную копию", "Создать JSON-файл") { exportDocumentLauncher.launch("GoydaPlayer_backup.json") }
        action("Восстановить резервную копию", "Сначала покажем подтверждение; существующие данные не будут автоматически удалены") {
            AlertDialog.Builder(this)
                .setTitle(goydaText("Восстановить резервную копию?"))
                .setMessage(goydaText("Избранное, чёрный список, закладки и плейлисты будут объединены с текущими. Некоторые настройки будут заменены значениями из копии. Продолжить?"))
                .setNegativeButton(goydaText("Отмена"), null)
                .setPositiveButton(goydaText("Выбрать файл")) { _, _ -> importDocumentLauncher.launch(arrayOf("application/json", "text/*")) }
                .show()
        }
        action("Проверить целостность библиотеки", "Проверить доступность файлов без удаления и изменения данных") { runIntegrityCheck() }
        action("Экспортировать текущий список M3U", "Сохранить открытый список или всю библиотеку") {
            pendingM3uTracks = displayedTracksOverride ?: tracks
            exportM3uLauncher.launch("GoydaPlayer_playlist.m3u")
        }
        action("Экспортировать избранное M3U", "Отдельный файл со всеми избранными песнями") {
            pendingM3uTracks = tracks.filter { favoriteUris.contains(it.uri.toString()) }
            exportM3uLauncher.launch("GoydaPlayer_favorites.m3u")
        }
        customPlaylists.keys.sorted().forEach { playlistName ->
            action("Экспорт: $playlistName", "Сохранить пользовательский плейлист в M3U") {
                val ids = customPlaylists[playlistName].orEmpty().toSet()
                pendingM3uTracks = tracks.filter { ids.contains(it.uri.toString()) }
                val safeName = playlistName.replace(Regex("[^\\p{L}\\p{N}_ -]"), "_").take(50)
                exportM3uLauncher.launch("$safeName.m3u")
            }
        }
        action("Импортировать M3U / M3U8", "Совпадающие треки добавятся в новый плейлист без повторов") { importM3uLauncher.launch(arrayOf("audio/x-mpegurl", "audio/mpegurl", "application/vnd.apple.mpegurl", "text/plain", "application/octet-stream")) }
        action("Импортировать CUE", "Создаёт плейлист из многoфайлового CUE, сопоставляя FILE с файлами библиотеки") { importCueLauncher.launch(arrayOf("*/*")) }
        val scroll = ScrollView(this).apply { addView(body) }
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(when (themeMode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
        super.onCreate(savedInstanceState)
        try {
            // Never overwrite the user's selected palette or custom accent during an app update.
            val audioPrefs = getSharedPreferences("playback_audio", MODE_PRIVATE)
            speed = audioPrefs.getFloat("playback_speed", 1.0f).coerceIn(0.5f, 3.0f)
            pitch = audioPrefs.getFloat("playback_pitch", 1.0f).coerceIn(0.5f, 2.0f)
            buildUi()
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (::drawerLayout.isInitialized && drawerLayout.isDrawerOpen(Gravity.START)) {
                        drawerLayout.closeDrawer(Gravity.START)
                        return
                    }
                    when {
                        currentScreen == SCREEN_PLAYLIST && activeArtistFilter?.startsWith("ALBUM:") == true -> showAlbumGroups()
                        currentScreen == SCREEN_PLAYLIST && activeArtistFilter != null -> showArtistGroups()
                        currentScreen == SCREEN_PLAYLIST && (activeCustomPlaylistName != null || activeAutoPlaylistName != null) -> showCustomPlaylists()
                        currentScreen != SCREEN_PLAYER -> showPlayerScreen()
                        else -> finish()
                    }
                }
            })
            if (savedInstanceState?.getBoolean("restoreAppearance") == true) {
                showAppearanceSettings()
            }
            connectPlayback()
            loadSavedLibrary()
            lastSeenScanRevision = scanRevision
            requestMusicPermission()
            if (scanInProgress) status.text = "Ищу гойду в фоне…"
            uiHandler.post(progressUpdater)
        } catch (e: Exception) {
            showStartupError(e)
        }
    }


    private fun dp(value: Int): Int {
        val scale = homePrefs.getFloat("layout_scale", 1.0f).coerceIn(0.85f, 1.15f)
        return (value * resources.displayMetrics.density * scale).toInt()
    }

    private fun buildUi() {
        // Android 15+ enforces edge-to-edge for apps targeting API 35.
        // Apply system-bar insets to the app content so controls never sit
        // underneath the status bar or the bottom navigation/gesture area.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDarkTheme
            isAppearanceLightNavigationBars = !isDarkTheme
        }

        drawerLayout = DrawerLayout(this)
        appRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
        }

        toolbarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(COLOR_WHITE)
            elevation = dp(0).toFloat()
        }
        val menuButton = label("☰", 24f, COLOR_ORANGE_DARK).apply {
            gravity = Gravity.CENTER
            background = goydaPanel(COLOR_ORANGE_PALE, 28)
            elevation = dp(1).toFloat()
            setOnClickListener { drawerLayout.openDrawer(Gravity.START) }
        }
        toolbarContainer.addView(menuButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        toolbarTitle = label("Goyda Player", 22f, COLOR_DARK).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = -0.025f
            setOnLongClickListener { showGoydaEasterEgg("toolbar_long_press"); true }
        }
        toolbarContainer.addView(toolbarTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val searchTop = label("⌕", 25f, COLOR_DARK).apply {
            gravity = Gravity.CENTER
            background = roundedBackground(COLOR_TOOLBAR, 24)
            setOnClickListener { requestedDrawerIndex = 3; requestedPlaylistTitle = "Default"; activeCustomPlaylistName = null; activeAutoPlaylistName = null; displayedTracksOverride = null; showingBookmarks = false; openPlaylistScreen(true) }
        }
        toolbarContainer.addView(searchTop, LinearLayout.LayoutParams(dp(44), dp(48)))
        val shareTop = label("↗", 23f, COLOR_DARK).apply {
            gravity = Gravity.CENTER
            background = roundedBackground(COLOR_TOOLBAR, 24)
            contentDescription = "Поделиться текущей песней"
            setOnClickListener {
                val uri = controller?.currentMediaItem?.localConfiguration?.uri
                val track = uri?.let { currentUri -> tracks.firstOrNull { it.uri == currentUri } }
                if (track != null) shareTrack(track) else if (::status.isInitialized) status.text = "Сначала включи песню, которой хочешь поделиться."
            }
        }
        toolbarContainer.addView(shareTop, LinearLayout.LayoutParams(dp(44), dp(48)))
        appRoot.addView(toolbarContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)))

        contentHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
            setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    if (child != null && currentScreen != SCREEN_PLAYER) applyUnifiedTabStyle(child)
                }
                override fun onChildViewRemoved(parent: View?, child: View?) {}
            })
        }
        applyContentBackground()
        appRoot.addView(contentHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        drawerLayout.addView(appRoot, DrawerLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        drawerPanelContainer = buildDrawer()
        drawerLayout.addView(drawerPanelContainer, DrawerLayout.LayoutParams(dp(292), ViewGroup.LayoutParams.MATCH_PARENT).apply { gravity = Gravity.START })

        ViewCompat.setOnApplyWindowInsetsListener(drawerLayout) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            appRoot.setPadding(0, systemBars.top, 0, systemBars.bottom)
            drawerPanelContainer.setPadding(
                drawerPanelContainer.paddingLeft,
                systemBars.top,
                drawerPanelContainer.paddingRight,
                systemBars.bottom
            )
            insets
        }
        setContentView(drawerLayout)
        ViewCompat.requestApplyInsets(drawerLayout)
        showPlayerScreen()
    }

    // Фирменные формулировки Goyda: только там, где они не мешают ясности интерфейса.
    // Названия приложения, технических функций и стандартных разделов остаются привычными.

    private fun goydaText(value: String): String {
        val language = themePrefs.getString("app_language", "ru") ?: "ru"
        val goydaMode = (themePrefs.getString("interface_wording_mode", "goyda") ?: "goyda") == "goyda"
        if (language == "ru") return if (goydaMode) brandedText(value) else value
        if (language == "ru_pre1918" || language == "cu" || language == "ru_chronicle") {
            return translateUi(if (goydaMode) brandedText(value) else value)
        }
        val translated = translateUi(value)
        if (!goydaMode) return translated
        val localizedBrand = when (language) {
            "en" -> mapOf("Home" to "Goyda HQ", "Favorites" to "Gold stash", "Artists" to "Stage legends", "Albums" to "Vibe collections", "Tracks" to "All the Goyda", "Queue" to "Up next", "Listening history" to "Goyda chronicles", "Playback statistics" to "Goyda stats", "Appearance" to "Goyda style", "Create playlist" to "Build a Goyda mix", "Scan for new songs" to "Find fresh Goyda", "Random track" to "Goyda of the day")
            "uk" -> mapOf("Головна" to "Штаб Гойди", "Обране" to "Золотий фонд", "Виконавці" to "Легенди сцени", "Альбоми" to "Колекції вайбу", "Треки" to "Уся гойда", "Черга" to "На підході", "Зовнішній вигляд" to "Стиль Гойди")
            "de" -> mapOf("Startseite" to "Goyda-Zentrale", "Favoriten" to "Goldfundus", "Interpreten" to "Bühnenlegenden", "Alben" to "Vibe-Sammlungen", "Titel" to "Alle Goyda", "Warteschlange" to "Als Nächstes", "Darstellung" to "Goyda-Stil")
            "fr" -> mapOf("Accueil" to "QG Goyda", "Favoris" to "Trésor doré", "Artistes" to "Légendes de scène", "Albums" to "Collections de vibe", "Titres" to "Toute la Goyda", "File d’attente" to "À suivre", "Apparence" to "Style Goyda")
            "es" -> mapOf("Inicio" to "Cuartel Goyda", "Favoritos" to "Tesoro dorado", "Artistas" to "Leyendas del escenario", "Álbumes" to "Colecciones de vibra", "Pistas" to "Toda la Goyda", "Cola" to "A continuación", "Apariencia" to "Estilo Goyda")
            "pl" -> mapOf("Strona główna" to "Sztab Goydy", "Ulubione" to "Złoty skarbiec", "Wykonawcy" to "Legendy sceny", "Albumy" to "Kolekcje klimatu", "Utwory" to "Cała Goyda", "Kolejka" to "W następnej kolejności", "Wygląd" to "Styl Goydy")
            "pt-BR" -> mapOf("Início" to "QG da Goyda", "Favoritos" to "Tesouro dourado", "Artistas" to "Lendas do palco", "Álbuns" to "Coleções de vibe", "Faixas" to "Toda a Goyda", "Fila" to "A seguir", "Aparência" to "Estilo Goyda")
            "ru_pre1918" -> mapOf("Штаб-квартира" to "Штабъ музыкальный", "Золотой фонд" to "Золотой запасъ", "Легенды сцены" to "Легенды подмостковъ", "Коллекции вайба" to "Собранія настроенія", "Вся гойда" to "Вся гойда", "На подходе" to "На подходѣ")
            "cu" -> mapOf("Штаб-квартира" to "Чертогъ пѣсней", "Золотой фонд" to "Сокровищница пѣснопѣній", "Легенды сцены" to "Пѣвцы прославленныя", "Коллекции вайба" to "Собранія напѣвовъ", "Вся гойда" to "Всѣ пѣснопѣнія")
            else -> mapOf("Штаб-квартира" to "Град музыкальный", "Золотой фонд" to "Сокровищница летописца", "Легенды сцены" to "Сказители славные", "Коллекции вайба" to "Собрания напевов", "Вся гойда" to "Все напевы")
        }
        return localizedBrand[translated] ?: translated
    }

    private fun translateUi(value: String): String {
        val language = themePrefs.getString("app_language", "ru") ?: "ru"
        if (language == "ru") return value
        if (language == "ru_pre1918") {
            val replacements = listOf(
                "библиотека" to "библіотека", "история" to "исторія", "приложение" to "приложеніе",
                "воспроизведение" to "воспроизведеніе", "песни" to "пѣсни", "песня" to "пѣсня",
                "альбом" to "альбомъ", "трек" to "трекъ", "список" to "списокъ",
                "плейлист" to "плейлистъ", "выбор" to "выборъ", "поиск" to "поискъ",
                "экран" to "экранъ", "звук" to "звукъ", "язык" to "языкъ", "цвет" to "цвѣтъ",
                "отмена" to "отмѣна"
            )
            var result = value
            replacements.forEach { result = result.replace(it.first, it.second, ignoreCase = true) }
            return result.replace("ё", "е").replace("Ё", "Е")
        }
        val archaic = when (language) {
            "cu" -> mapOf(
                "Главная" to "Чертогъ пѣсней", "Библиотека" to "Книгохранилище пѣснопѣній",
                "Избранное" to "Избранныя пѣснопѣнія", "Настройки" to "Устроеніе приложенія",
                "Плейлисты" to "Сборы пѣснопѣній", "Исполнители" to "Пѣвцы",
                "Альбомы" to "Собранія пѣснопѣній", "Треки" to "Пѣснопѣнія",
                "История" to "Лѣтописаніе", "Статистика" to "Счетъ свершеній",
                "Поиск" to "Исканіе", "Очередь" to "Чреда пѣснопѣній",
                "Сохранить" to "Сохранити", "Отмена" to "Отложити", "Удалить" to "Изгнати",
                "Внешний вид" to "Видъ и благолѣпіе", "Язык интерфейса" to "Языкъ сего приложенія",
                "Обычные названия" to "Простыя наименованія", "Гойда-режим" to "Режимъ веселія"
            )
            else -> mapOf(
                "Главная" to "Град музыкальный", "Библиотека" to "Хранилище песен",
                "Избранное" to "Избранные напевы", "Настройки" to "Устав приложения",
                "Плейлисты" to "Сборники напевов", "Исполнители" to "Сказители",
                "Альбомы" to "Собрания песен", "Треки" to "Напевы",
                "История" to "Летопись", "Статистика" to "Счёт деяний",
                "Поиск" to "Розыск", "Очередь" to "Череда напевов",
                "Сохранить" to "Сберечь", "Отмена" to "Отменить указ", "Удалить" to "Изъять",
                "Внешний вид" to "Лик приложения", "Язык интерфейса" to "Язык летописца",
                "Обычные названия" to "Простые наименования"
            )
        }
        if (language == "cu" || language == "ru_chronicle") return archaic[value] ?: value

        val translations = mapOf(
            "en" to mapOf("Главная" to "Home", "Библиотека" to "Library", "Избранное" to "Favorites", "Плейлисты" to "Playlists", "Исполнители" to "Artists", "Альбомы" to "Albums", "Треки" to "Tracks", "Жанры" to "Genres", "Папки" to "Folders", "Настройки" to "Settings", "Внешний вид" to "Appearance", "Персонализация" to "Personalization", "Режим оформления" to "Theme mode", "Светлая" to "Light", "Тёмная" to "Dark", "Как в системе" to "System default", "Стиль названий интерфейса" to "Interface wording", "Гойда-режим" to "Goyda mode", "Обычные названия" to "Standard labels", "Язык интерфейса" to "App language", "Сохранить" to "Save", "Отмена" to "Cancel", "Применить" to "Apply", "Удалить" to "Delete", "Поиск" to "Search", "Очередь" to "Queue", "История прослушиваний" to "Listening history", "Звук и переходы" to "Audio & transitions", "Сканировать новые песни" to "Scan for new songs", "Случайная песня" to "Random track", "Перемешать" to "Shuffle", "Ничего не воспроизводится" to "Nothing is playing", "Достижения" to "Achievements"),
            "uk" to mapOf("Главная" to "Головна", "Библиотека" to "Бібліотека", "Избранное" to "Обране", "Плейлисты" to "Плейлисти", "Исполнители" to "Виконавці", "Альбомы" to "Альбоми", "Треки" to "Треки", "Жанры" to "Жанри", "Папки" to "Теки", "Настройки" to "Налаштування", "Внешний вид" to "Зовнішній вигляд", "Персонализация" to "Персоналізація", "Режим оформления" to "Режим оформлення", "Светлая" to "Світла", "Тёмная" to "Темна", "Как в системе" to "Як у системі", "Стиль названий интерфейса" to "Стиль назв інтерфейсу", "Гойда-режим" to "Гойда-режим", "Обычные названия" to "Звичайні назви", "Язык интерфейса" to "Мова інтерфейсу", "Сохранить" to "Зберегти", "Отмена" to "Скасувати", "Применить" to "Застосувати", "Удалить" to "Видалити", "Поиск" to "Пошук", "Очередь" to "Черга", "История прослушиваний" to "Історія прослуховувань", "Звук и переходы" to "Звук і переходи", "Сканировать новые песни" to "Шукати нові пісні", "Случайная песня" to "Випадкова пісня", "Перемешать" to "Перемішати", "Ничего не воспроизводится" to "Нічого не відтворюється", "Достижения" to "Досягнення"),
            "de" to mapOf("Главная" to "Startseite", "Библиотека" to "Mediathek", "Избранное" to "Favoriten", "Плейлисты" to "Wiedergabelisten", "Исполнители" to "Interpreten", "Альбомы" to "Alben", "Треки" to "Titel", "Жанры" to "Genres", "Папки" to "Ordner", "Настройки" to "Einstellungen", "Внешний вид" to "Darstellung", "Персонализация" to "Personalisierung", "Режим оформления" to "Darstellungsmodus", "Светлая" to "Hell", "Тёмная" to "Dunkel", "Как в системе" to "Wie im System", "Стиль названий интерфейса" to "Bezeichnungen", "Гойда-режим" to "Goyda-Modus", "Обычные названия" to "Standardbezeichnungen", "Язык интерфейса" to "App-Sprache", "Сохранить" to "Speichern", "Отмена" to "Abbrechen", "Применить" to "Anwenden", "Удалить" to "Löschen", "Поиск" to "Suche", "Очередь" to "Warteschlange", "История прослушиваний" to "Wiedergabeverlauf", "Звук и переходы" to "Audio und Übergänge", "Сканировать новые песни" to "Neue Titel suchen", "Случайная песня" to "Zufälliger Titel", "Перемешать" to "Zufallswiedergabe", "Ничего не воспроизводится" to "Keine Wiedergabe", "Достижения" to "Erfolge"),
            "fr" to mapOf("Главная" to "Accueil", "Библиотека" to "Bibliothèque", "Избранное" to "Favoris", "Плейлисты" to "Listes de lecture", "Исполнители" to "Artistes", "Альбомы" to "Albums", "Треки" to "Titres", "Жанры" to "Genres", "Папки" to "Dossiers", "Настройки" to "Paramètres", "Внешний вид" to "Apparence", "Персонализация" to "Personnalisation", "Режим оформления" to "Thème", "Светлая" to "Clair", "Тёмная" to "Sombre", "Как в системе" to "Selon le système", "Стиль названий интерфейса" to "Style des libellés", "Гойда-режим" to "Mode Goyda", "Обычные названия" to "Libellés classiques", "Язык интерфейса" to "Langue de l’application", "Сохранить" to "Enregistrer", "Отмена" to "Annuler", "Применить" to "Appliquer", "Удалить" to "Supprimer", "Поиск" to "Rechercher", "Очередь" to "File d’attente", "История прослушиваний" to "Historique d’écoute", "Звук и переходы" to "Audio et transitions", "Сканировать новые песни" to "Rechercher de nouveaux titres", "Случайная песня" to "Titre aléatoire", "Перемешать" to "Lecture aléatoire", "Ничего не воспроизводится" to "Aucune lecture en cours", "Достижения" to "Succès"),
            "es" to mapOf("Главная" to "Inicio", "Библиотека" to "Biblioteca", "Избранное" to "Favoritos", "Плейлисты" to "Listas de reproducción", "Исполнители" to "Artistas", "Альбомы" to "Álbumes", "Треки" to "Pistas", "Жанры" to "Géneros", "Папки" to "Carpetas", "Настройки" to "Ajustes", "Внешний вид" to "Apariencia", "Персонализация" to "Personalización", "Режим оформления" to "Tema", "Светлая" to "Claro", "Тёмная" to "Oscuro", "Как в системе" to "Como el sistema", "Стиль названий интерфейса" to "Estilo de etiquetas", "Гойда-режим" to "Modo Goyda", "Обычные названия" to "Nombres estándar", "Язык интерфейса" to "Idioma de la aplicación", "Сохранить" to "Guardar", "Отмена" to "Cancelar", "Применить" to "Aplicar", "Удалить" to "Eliminar", "Поиск" to "Buscar", "Очередь" to "Cola", "История прослушиваний" to "Historial de escucha", "Звук и переходы" to "Audio y transiciones", "Сканировать новые песни" to "Buscar canciones nuevas", "Случайная песня" to "Pista aleatoria", "Перемешать" to "Aleatorio", "Ничего не воспроизводится" to "No se está reproduciendo nada", "Достижения" to "Logros"),
            "pl" to mapOf("Главная" to "Strona główna", "Библиотека" to "Biblioteka", "Избранное" to "Ulubione", "Плейлисты" to "Playlisty", "Исполнители" to "Wykonawcy", "Альбомы" to "Albumy", "Треки" to "Utwory", "Жанры" to "Gatunki", "Папки" to "Foldery", "Настройки" to "Ustawienia", "Внешний вид" to "Wygląd", "Персонализация" to "Personalizacja", "Режим оформления" to "Motyw", "Светлая" to "Jasny", "Тёмная" to "Ciemny", "Как в системе" to "Jak w systemie", "Стиль названий интерфейса" to "Styl nazw interfejsu", "Гойда-режим" to "Tryb Goyda", "Обычные названия" to "Standardowe nazwy", "Язык интерфейса" to "Język aplikacji", "Сохранить" to "Zapisz", "Отмена" to "Anuluj", "Применить" to "Zastosuj", "Удалить" to "Usuń", "Поиск" to "Szukaj", "Очередь" to "Kolejka", "История прослушиваний" to "Historia odtwarzania", "Звук и переходы" to "Dźwięk i przejścia", "Сканировать новые песни" to "Szukaj nowych utworów", "Случайная песня" to "Losowy utwór", "Перемешать" to "Losowo", "Ничего не воспроизводится" to "Nic nie jest odtwarzane", "Достижения" to "Osiągnięcia"),
            "pt-BR" to mapOf("Главная" to "Início", "Библиотека" to "Biblioteca", "Избранное" to "Favoritos", "Плейлисты" to "Playlists", "Исполнители" to "Artistas", "Альбомы" to "Álbuns", "Треки" to "Faixas", "Жанры" to "Gêneros", "Папки" to "Pastas", "Настройки" to "Configurações", "Внешний вид" to "Aparência", "Персонализация" to "Personalização", "Режим оформления" to "Tema", "Светлая" to "Claro", "Тёмная" to "Escuro", "Как в системе" to "Como no sistema", "Стиль названий интерфейса" to "Estilo dos nomes", "Гойда-режим" to "Modo Goyda", "Обычные названия" to "Nomes padrão", "Язык интерфейса" to "Idioma do aplicativo", "Сохранить" to "Salvar", "Отмена" to "Cancelar", "Применить" to "Aplicar", "Удалить" to "Excluir", "Поиск" to "Pesquisar", "Очередь" to "Fila", "История прослушиваний" to "Histórico de reprodução", "Звук и переходы" to "Áudio e transições", "Сканировать новые песни" to "Procurar novas músicas", "Случайная песня" to "Faixa aleatória", "Перемешать" to "Embaralhar", "Ничего не воспроизводится" to "Nada está tocando", "Достижения" to "Conquistas")
        )
        translations[language]?.get(value)?.let { return it }

        // Дополнительные подписи и пояснения, встречающиеся в настройках,
        // плеере, списках и диалогах. Переводим только известные фразы;
        // пользовательские названия песен и исполнителей остаются нетронутыми.
        val common = when (language) {
            "en" -> mapOf(
                "Твоя музыка. Твои правила." to "Your music. Your rules.",
                "Свой ритм • своя гойда" to "Your rhythm • your Goyda",
                "СВОЙ РИТМ  •  СВОЯ ГОЙДА" to "YOUR RHYTHM  •  YOUR GOYDA",
                "Готов к разгону" to "Ready to play", "Выбери песню из плейлиста" to "Choose a playlist track",
                "Текст песни" to "Lyrics", "Ничего не воспроизводится" to "Nothing is playing",
                "О песне" to "Track information", "Предыдущий трек" to "Previous track",
                "Следующий трек" to "Next track", "Воспроизведение / пауза" to "Play / pause",
                "Сбросить скорость" to "Reset speed", "Сбросить тональность" to "Reset pitch",
                "Длительность" to "Duration", "Скорость" to "Speed", "Тональность" to "Pitch",
                "Пока ничего нет" to "Nothing here yet", "История появится после начала воспроизведения песен." to "History will appear after you play some tracks.",
                "Статистика появится после прослушивания музыки." to "Statistics will appear after you listen to music.",
                "Настройки сохраняются автоматически." to "Settings are saved automatically.",
                "Настрой внешний вид Goyda Player отдельно от остальных функций." to "Customize Goyda Player independently from other features.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "COLOR PALETTE", "СВОИ ЦВЕТА" to "CUSTOM COLORS",
                "УВЕДОМЛЕНИЯ И ЭКРАН БЛОКИРОВКИ" to "NOTIFICATIONS AND LOCK SCREEN",
                "КОМПОНОВКА И ЭЛЕМЕНТЫ" to "LAYOUT AND ELEMENTS",
                "МУЗЫКАЛЬНЫЕ РЕЖИМЫ  •  ВЫБИРАЙ ПО-СВОЕМУ" to "MUSIC MODES • MAKE IT YOURS",
                "ТВОИ ДОСТИЖЕНИЯ" to "YOUR ACHIEVEMENTS",
                "Найдено секретов" to "Secrets found", "Проверка ещё не запускалась." to "The check has not been run yet.",
                "Сканировать новые песни" to "Scan for new songs", "Ищу текст песни…" to "Searching for lyrics…",
                "Закрыть" to "Close", "Готово" to "Done", "Выбрать файл" to "Choose file",
                "Импорт настроек" to "Import settings", "Экспорт настроек" to "Export settings",
                "Сбросить" to "Reset", "Создать плейлист" to "Create playlist",
                "Добавить песни" to "Add tracks", "Переименовать" to "Rename", "Удалить плейлист" to "Delete playlist",
                "Плейлист по умолчанию" to "Default playlist", "Мои сборники" to "My playlists",
                "Папки" to "Folders", "Исполнители" to "Artists", "Альбомы" to "Albums",
                "Треки" to "Tracks", "Жанры" to "Genres", "Избранное" to "Favorites",
                "Очередь" to "Queue", "Закладки" to "Bookmarks", "Статистика разгона" to "Playback statistics",
                "Летопись прослушиваний" to "Listening history", "Зал славы" to "Hall of Fame",
                "Аудиоконвертер" to "Audio converter", "Эквалайзер" to "Equalizer",
                "Настройки воспроизведения" to "Playback settings", "Настройка главного экрана" to "Home screen layout",
                "Передача музыки на устройства" to "Cast music to devices", "Чёрный список песен" to "Blocked tracks",
                "Поиск одинаковых файлов" to "Find duplicate files", "Персонализация" to "Personalization",
                "Звук и переходы" to "Audio and transitions", "Общая статистика" to "Overall statistics",
                "Внешний вид" to "Appearance", "Тёмная" to "Dark", "Светлая" to "Light",
                "Как в системе" to "System default", "Сохранить" to "Save", "Отмена" to "Cancel",
                "Применить" to "Apply", "Удалить" to "Delete", "Поиск" to "Search"
            )
            "uk" -> mapOf(
                "Твоя музыка. Твои правила." to "Твоя музика. Твої правила.",
                "Готов к разгону" to "Готовий до відтворення", "Выбери песню из плейлиста" to "Обери пісню зі списку",
                "Текст песни" to "Текст пісні", "Ничего не воспроизводится" to "Нічого не відтворюється",
                "О песне" to "Про пісню", "Предыдущий трек" to "Попередній трек",
                "Следующий трек" to "Наступний трек", "Воспроизведение / пауза" to "Відтворення / пауза",
                "Сбросить скорость" to "Скинути швидкість", "Сбросить тональность" to "Скинути тональність",
                "Длительность" to "Тривалість", "Скорость" to "Швидкість", "Тональность" to "Тональність",
                "Пока ничего нет" to "Поки що нічого немає", "Настройки сохраняются автоматически." to "Налаштування зберігаються автоматично.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "КОЛЬОРОВА ПАЛІТРА", "СВОИ ЦВЕТА" to "ВЛАСНІ КОЛЬОРИ",
                "ТВОИ ДОСТИЖЕНИЯ" to "ТВОЇ ДОСЯГНЕННЯ", "Текст песни" to "Текст пісні",
                "Закрыть" to "Закрити", "Готово" to "Готово", "Выбрать файл" to "Вибрати файл",
                "Создать плейлист" to "Створити плейлист", "Добавить песни" to "Додати пісні",
                "Переименовать" to "Перейменувати", "Удалить плейлист" to "Видалити плейлист",
                "Плейлист по умолчанию" to "Плейлист за замовчуванням", "Мои сборники" to "Мої добірки",
                "Закладки" to "Закладки", "Зал славы" to "Зала слави", "Аудиоконвертер" to "Аудіоконвертер",
                "Эквалайзер" to "Еквалайзер", "Настройки воспроизведения" to "Налаштування відтворення",
                "Настройка главного экрана" to "Налаштування головного екрана", "Сохранить" to "Зберегти",
                "Отмена" to "Скасувати", "Применить" to "Застосувати", "Удалить" to "Видалити"
            )
            "de" -> mapOf(
                "Твоя музыка. Твои правила." to "Deine Musik. Deine Regeln.",
                "Готов к разгону" to "Bereit zur Wiedergabe", "Выбери песню из плейлиста" to "Titel aus der Playlist wählen",
                "Текст песни" to "Liedtext", "Ничего не воспроизводится" to "Keine Wiedergabe",
                "О песне" to "Titelinformationen", "Предыдущий трек" to "Vorheriger Titel",
                "Следующий трек" to "Nächster Titel", "Воспроизведение / пауза" to "Wiedergabe / Pause",
                "Сбросить скорость" to "Geschwindigkeit zurücksetzen", "Сбросить тональность" to "Tonhöhe zurücksetzen",
                "Длительность" to "Dauer", "Скорость" to "Geschwindigkeit", "Тональность" to "Tonhöhe",
                "Пока ничего нет" to "Noch nichts vorhanden", "Настройки сохраняются автоматически." to "Einstellungen werden automatisch gespeichert.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "FARBPALETTE", "СВОИ ЦВЕТА" to "EIGENE FARBEN",
                "ТВОИ ДОСТИЖЕНИЯ" to "DEINE ERFOLGE", "Закрыть" to "Schließen", "Готово" to "Fertig",
                "Выбрать файл" to "Datei auswählen", "Создать плейлист" to "Wiedergabeliste erstellen",
                "Добавить песни" to "Titel hinzufügen", "Переименовать" to "Umbenennen",
                "Удалить плейлист" to "Wiedergabeliste löschen", "Зал славы" to "Ruhmeshalle",
                "Аудиоконвертер" to "Audiokonverter", "Эквалайзер" to "Equalizer",
                "Настройки воспроизведения" to "Wiedergabeeinstellungen", "Сохранить" to "Speichern",
                "Отмена" to "Abbrechen", "Применить" to "Anwenden", "Удалить" to "Löschen"
            )
            "fr" -> mapOf(
                "Твоя музыка. Твои правила." to "Votre musique. Vos règles.",
                "Готов к разгону" to "Prêt à écouter", "Выбери песню из плейлиста" to "Choisissez un titre dans la liste",
                "Текст песни" to "Paroles", "Ничего не воспроизводится" to "Aucune lecture en cours",
                "О песне" to "Informations sur le titre", "Предыдущий трек" to "Titre précédent",
                "Следующий трек" to "Titre suivant", "Воспроизведение / пауза" to "Lecture / pause",
                "Сбросить скорость" to "Réinitialiser la vitesse", "Сбросить тональность" to "Réinitialiser la tonalité",
                "Длительность" to "Durée", "Скорость" to "Vitesse", "Тональность" to "Tonalité",
                "Пока ничего нет" to "Rien pour le moment", "Настройки сохраняются автоматически." to "Les paramètres sont enregistrés automatiquement.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "PALETTE DE COULEURS", "СВОИ ЦВЕТА" to "COULEURS PERSONNALISÉES",
                "ТВОИ ДОСТИЖЕНИЯ" to "VOS SUCCÈS", "Закрыть" to "Fermer", "Готово" to "Terminé",
                "Выбрать файл" to "Choisir un fichier", "Создать плейлист" to "Créer une liste de lecture",
                "Добавить песни" to "Ajouter des titres", "Переименовать" to "Renommer",
                "Удалить плейлист" to "Supprimer la liste", "Зал славы" to "Temple de la renommée",
                "Аудиоконвертер" to "Convertisseur audio", "Эквалайзер" to "Égaliseur",
                "Настройки воспроизведения" to "Paramètres de lecture", "Сохранить" to "Enregistrer",
                "Отмена" to "Annuler", "Применить" to "Appliquer", "Удалить" to "Supprimer"
            )
            "es" -> mapOf(
                "Твоя музыка. Твои правила." to "Tu música. Tus reglas.",
                "Готов к разгону" to "Listo para reproducir", "Выбери песню из плейлиста" to "Elige una canción de la lista",
                "Текст песни" to "Letra", "Ничего не воспроизводится" to "No se está reproduciendo nada",
                "О песне" to "Información de la canción", "Предыдущий трек" to "Pista anterior",
                "Следующий трек" to "Pista siguiente", "Воспроизведение / пауза" to "Reproducir / pausar",
                "Сбросить скорость" to "Restablecer velocidad", "Сбросить тональность" to "Restablecer tono",
                "Длительность" to "Duración", "Скорость" to "Velocidad", "Тональность" to "Tono",
                "Пока ничего нет" to "Todavía no hay nada", "Настройки сохраняются автоматически." to "La configuración se guarda automáticamente.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "PALETA DE COLORES", "СВОИ ЦВЕТА" to "COLORES PERSONALIZADOS",
                "ТВОИ ДОСТИЖЕНИЯ" to "TUS LOGROS", "Закрыть" to "Cerrar", "Готово" to "Listo",
                "Выбрать файл" to "Elegir archivo", "Создать плейлист" to "Crear lista de reproducción",
                "Добавить песни" to "Añadir canciones", "Переименовать" to "Renombrar",
                "Удалить плейлист" to "Eliminar lista", "Зал славы" to "Salón de la fama",
                "Аудиоконвертер" to "Convertidor de audio", "Эквалайзер" to "Ecualizador",
                "Настройки воспроизведения" to "Ajustes de reproducción", "Сохранить" to "Guardar",
                "Отмена" to "Cancelar", "Применить" to "Aplicar", "Удалить" to "Eliminar"
            )
            "pl" -> mapOf(
                "Твоя музыка. Твои правила." to "Twoja muzyka. Twoje zasady.",
                "Готов к разгону" to "Gotowy do odtwarzania", "Выбери песню из плейлиста" to "Wybierz utwór z playlisty",
                "Текст песни" to "Tekst utworu", "Ничего не воспроизводится" to "Nic nie jest odtwarzane",
                "О песне" to "Informacje o utworze", "Предыдущий трек" to "Poprzedni utwór",
                "Следующий трек" to "Następny utwór", "Воспроизведение / пауза" to "Odtwarzaj / pauza",
                "Сбросить скорость" to "Resetuj prędkość", "Сбросить тональность" to "Resetuj tonację",
                "Длительность" to "Czas trwania", "Скорость" to "Prędkość", "Тональность" to "Tonacja",
                "Пока ничего нет" to "Na razie nic tu nie ma", "Настройки сохраняются автоматически." to "Ustawienia zapisują się automatycznie.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "PALETA KOLORÓW", "СВОИ ЦВЕТА" to "WŁASNE KOLORY",
                "ТВОИ ДОСТИЖЕНИЯ" to "TWOJE OSIĄGNIĘCIA", "Закрыть" to "Zamknij", "Готово" to "Gotowe",
                "Выбрать файл" to "Wybierz plik", "Создать плейлист" to "Utwórz playlistę",
                "Добавить песни" to "Dodaj utwory", "Переименовать" to "Zmień nazwę",
                "Удалить плейлист" to "Usuń playlistę", "Зал славы" to "Galeria sławy",
                "Аудиоконвертер" to "Konwerter audio", "Эквалайзер" to "Korektor",
                "Настройки воспроизведения" to "Ustawienia odtwarzania", "Сохранить" to "Zapisz",
                "Отмена" to "Anuluj", "Применить" to "Zastosuj", "Удалить" to "Usuń"
            )
            "pt-BR" -> mapOf(
                "Твоя музыка. Твои правила." to "Sua música. Suas regras.",
                "Готов к разгону" to "Pronto para tocar", "Выбери песню из плейлиста" to "Escolha uma faixa da playlist",
                "Текст песни" to "Letra da música", "Ничего не воспроизводится" to "Nada está tocando",
                "О песне" to "Informações da faixa", "Предыдущий трек" to "Faixa anterior",
                "Следующий трек" to "Próxima faixa", "Воспроизведение / пауза" to "Reproduzir / pausar",
                "Сбросить скорость" to "Redefinir velocidade", "Сбросить тональность" to "Redefinir tom",
                "Длительность" to "Duração", "Скорость" to "Velocidade", "Тональность" to "Tom",
                "Пока ничего нет" to "Ainda não há nada", "Настройки сохраняются автоматически." to "As configurações são salvas automaticamente.",
                "ЦВЕТОВАЯ ПАЛИТРА" to "PALETA DE CORES", "СВОИ ЦВЕТА" to "CORES PERSONALIZADAS",
                "ТВОИ ДОСТИЖЕНИЯ" to "SUAS CONQUISTAS", "Закрыть" to "Fechar", "Готово" to "Concluído",
                "Выбрать файл" to "Escolher arquivo", "Создать плейлист" to "Criar playlist",
                "Добавить песни" to "Adicionar faixas", "Переименовать" to "Renomear",
                "Удалить плейлист" to "Excluir playlist", "Зал славы" to "Hall da fama",
                "Аудиоконвертер" to "Conversor de áudio", "Эквалайзер" to "Equalizador",
                "Настройки воспроизведения" to "Configurações de reprodução", "Сохранить" to "Salvar",
                "Отмена" to "Cancelar", "Применить" to "Aplicar", "Удалить" to "Excluir"
            )
            else -> emptyMap()
        }
        return common[value] ?: value
    }

    private fun brandedText(value: String): String {
        if ((themePrefs.getString("interface_wording_mode", "goyda") ?: "goyda") != "goyda") return value
        return when (value) {
        "Главная" -> "Штаб-квартира"
        "Без альбома" -> "Без обложки и без стыда"
        "Без жанра" -> "Вне жанровых рамок"
        "Без имени папки" -> "Потерянная папка"
        "Избранное" -> "Золотой фонд"
        "Плейлисты исполнителей и мои" -> "Мои музыкальные сборки"
        "Создать плейлист" -> "Собрать свою гойду"
        "Проверка ещё не запускалась." -> "Антиклон ещё не выходил на охоту."
        "Поиск одинаковых файлов" -> "Операция «Антиклон»"
        "Персонализация" -> "Настройка вайба"
        "Звук и переходы" -> "Звуковая лаборатория"
        "Настройка главного экрана" -> "Собери свою главную"
        "Общая статистика" -> "Летопись твоего разгона"
        "Очистить историю" -> "Стереть следы прослушивания"
        "Исполнители" -> "Легенды сцены"
        "Альбомы" -> "Коллекции вайба"
        "Треки" -> "Вся гойда"
        "Жанры" -> "Музыкальные племена"
        "Папки" -> "Музыкальные архивы"
        "Закладки" -> "На потом, брат"
        "Очередь" -> "На подходе"
        "Плейлист по умолчанию" -> "Основной разгон"
        "Мои сборники" -> "Мои сборки"
        "Охота на копии" -> "Антиклон"
        "Статистика разгона" -> "Статистика разгона"
        "Чёрный список песен" -> "Чёрный список треков"
        "Музыкальные инструменты" -> "Гойда-режимы"
        "Настройки воспроизведения" -> "Настройки звука"
        "Настройка главного экрана" -> "Настроить главную"
        "Аудиоконвертер" -> "Конвертер аудио"
        "Сканировать новые песни" -> "Найти новую гойду"
        "Случайная песня" -> "Гойда дня"
        "Перемешать" -> "Гойда-микс"
        "Звуковые эффекты" -> "Звуковая лаборатория"
        "Внешний вид" -> "Стиль Goyda"
        "Стиль гойды" -> "Стиль Goyda"
        "Трансляция на устройства" -> "Goyda на устройствах"
        "История прослушиваний" -> "Летопись прослушиваний"
        "Музыкальный календарь" -> "Календарь прослушиваний"
        "СЕЙЧАС ИГРАЕТ" -> "ГОЙДА В ЭФИРЕ"
        "Ничего не воспроизводится" -> "Пока тишина — выбирай музыку"
        "Умный микс" -> "Гойда-микс"
        "Случайная рулетка" -> "Гойда судьбы (рулетка)"
        "Готов к разгону" -> "Готов к музыкальному разгону"
        "Музыкальная рулетка выбрала:" -> "Гойда-рулетка выбрала:"
        "Новые способы выбирать музыку из твоей библиотеки." -> "Новые способы находить музыку в твоей библиотеке."
        "Пока ничего нет" -> "Пока здесь пусто — добавь музыку в библиотеку."
        "Слепой выбор" -> "Судьба решит"
        "Умная очередь похожих песен" -> "Следующая гойда"
        "Музыкальный календарь" -> "Календарь разгона"
        "Музыкальный паспорт" -> "Паспорт меломана"
        "История появится после начала воспроизведения песен." -> "Здесь пока тихо. Запусти пару треков — начнётся летопись."
        "Пока нет доступных треков. Добавь музыку в библиотеку и возвращайся за сюрпризом." -> "Колода пуста. Сначала завези музыку — судьбе нужен материал."
        else -> value
        }
    }

    private fun showGoydaEasterEgg(secretId: String = "logo_seven_taps") {
        val prefs = getSharedPreferences("goyda_secrets", MODE_PRIVATE)
        val found = prefs.getStringSet("found_ids", emptySet()).orEmpty().toMutableSet()
        val isNew = found.add(secretId)
        if (isNew) {
            prefs.edit().putStringSet("found_ids", found).putBoolean("first_secret_found", true).apply()
            unlockGoydaAchievement("first_secret", "Охотник за секретами", "Ты нашёл свою первую пасхалку.")
            if (found.size >= 3) unlockGoydaAchievement("secret_hunter", "Тайный агент", "Найдены все три спрятанные пасхалки.")
        }
        val lines = listOf(
            "Ты нашёл тайный вход. Теперь музыка знает, кто здесь главный.",
            "Семь нажатий. Один избранный. Гойда была рядом всё это время.",
            "Разработчики предупреждали: не нажимать. Но кто их слушает?",
            "Секрет открыт. Уровень гойды повышен. Обратно дороги нет."
        )
        AlertDialog.Builder(this)
            .setTitle(if (isNew) "💀 НОВАЯ ПАСХАЛКА!" else "💀 СЕКРЕТ УЖЕ ТВОЙ")
            .setMessage((if (isNew) lines.random() else "Ты уже находил этот секрет. Но перепроверить никогда не лишнее.") + "\n\nОткрыто секретов: " + found.size)
            .setPositiveButton(goydaText("ГОЙДА!"), null)
            .show()
    }

    private fun unlockGoydaAchievement(id: String, title: String, description: String) {
        val prefs = getSharedPreferences("goyda_achievements", MODE_PRIVATE)
        val unlocked = prefs.getStringSet("unlocked", emptySet()).orEmpty().toMutableSet()
        if (!unlocked.add(id)) return
        prefs.edit().putStringSet("unlocked", unlocked).apply()
        Toast.makeText(this, goydaText("🏆 $title\n$description"), Toast.LENGTH_LONG).show()
    }

    private fun recordGoydaPlay() {
        val prefs = getSharedPreferences("goyda_achievements", MODE_PRIVATE)
        val count = prefs.getInt("tracks_started", 0) + 1
        prefs.edit().putInt("tracks_started", count).apply()
        if (count == 1) unlockGoydaAchievement("first_track", "Первый разгон", "Первая гойда отправилась в эфир.")
        if (count >= 10) unlockGoydaAchievement("ten_tracks", "Разогрев окончен", "Уже десять запусков. Это только начало.")
        if (count >= 100) unlockGoydaAchievement("hundred_tracks", "Сто из ста", "Ты запустил уже 100 треков. Легенда библиотеки.")
        if (count >= 1000) unlockGoydaAchievement("thousand_tracks", "Музыкальный ветеран", "Ты запустил тысячу треков. Почёт и уважение.")
    }

    private fun showHallOfFame() {
        setActiveDrawerItem(22)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = "Зал славы"
        contentHost.removeAllViews()
        val achievementPrefs = getSharedPreferences("goyda_achievements", MODE_PRIVATE)
        val unlocked = achievementPrefs.getStringSet("unlocked", emptySet()).orEmpty()
        val playCount = achievementPrefs.getInt("tracks_started", 0)
        val foundSecrets = getSharedPreferences("goyda_secrets", MODE_PRIVATE)
            .getStringSet("found_ids", emptySet()).orEmpty()
        val achievements = listOf(
            Triple("first_track", "Первый разгон", "Запусти свой первый трек."),
            Triple("ten_tracks", "Разогрев окончен", "Запусти 10 треков."),
            Triple("hundred_tracks", "Сто из ста", "Запусти 100 треков."),
            Triple("thousand_tracks", "Музыкальный ветеран", "Запусти 1000 треков."),
            Triple("first_favorite", "В золотом фонде", "Добавь первую песню в избранное."),
            Triple("library_500", "Библиотечный магнат", "Собери библиотеку из 500 треков."),
            Triple("first_secret", "Охотник за секретами", "Найди первую пасхалку."),
            Triple("secret_hunter", "Тайный агент", "Найди все три пасхалки.")
        )
        val secrets = listOf(
            "logo_seven_taps" to "Секрет №1",
            "toolbar_long_press" to "Секрет №2",
            "cover_long_press" to "Секрет №3"
        )
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        body.addView(label("ТВОИ ДОСТИЖЕНИЯ", 12f, COLOR_ORANGE).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        })
        body.addView(label("Открыто: ${unlocked.size} из ${achievements.size}", 23f, COLOR_DARK).apply {
            typeface = Typeface.DEFAULT_BOLD
        })
        body.addView(label("Запусков треков: $playCount", 13f, COLOR_MUTED).apply {
            setPadding(0, dp(4), 0, dp(16))
        })
        achievements.forEach { (id, title, description) ->
            val isUnlocked = unlocked.contains(id)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = goydaPanel(if (isUnlocked) COLOR_ORANGE_PALE else COLOR_TOOLBAR, 18)
                alpha = if (isUnlocked) 1f else 0.72f
            }
            card.addView(label((if (isUnlocked) "🏆  " else "🔒  ") + title, 16f, COLOR_DARK).apply {
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(label(description, 12f, COLOR_MUTED).apply { setPadding(0, dp(4), 0, 0) })
            body.addView(card, matchWidth())
            body.addView(View(this).apply { setBackgroundColor(Color.TRANSPARENT) }, LinearLayout.LayoutParams(1, dp(8)))
        }
        body.addView(label("ТАЙНИК ПАСХАЛОК", 12f, COLOR_ORANGE).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(18), 0, dp(8))
        })
        body.addView(label("Найдено секретов: ${foundSecrets.size} из ${secrets.size}", 18f, COLOR_DARK).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(10))
        })
        secrets.forEach { (id, title) ->
            val found = foundSecrets.contains(id)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedBackground(COLOR_TOOLBAR, 16)
            }
            card.addView(label((if (found) "✦  " else "？  ") + if (found) title else "Секрет не найден", 15f, COLOR_DARK).apply {
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(label(if (found) "Открыто. Ни слова больше." else "Не найдено. Никаких подсказок.", 12f, COLOR_MUTED).apply {
                setPadding(0, dp(4), 0, 0)
            })
            body.addView(card, matchWidth())
            body.addView(View(this).apply { setBackgroundColor(Color.TRANSPARENT) }, LinearLayout.LayoutParams(1, dp(8)))
        }
        val scroll = ScrollView(this).apply { addView(body) }
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun label(textValue: String, size: Float, color: Int): TextView = TextView(this).apply {
        text = goydaText(textValue)
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        includeFontPadding = true
    }

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun buildDrawer(): LinearLayout {
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_WHITE)
            elevation = dp(12).toFloat()
        }
        drawerHeaderContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(18), dp(16))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(COLOR_ORANGE_PALE, COLOR_ORANGE, COLOR_TOOLBAR)
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), COLOR_ORANGE)
            }
        }
        val identityMark = TextView(this).apply {
            text = "♫"
            textSize = 25f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            contentDescription = "Секретный знак Goyda Player"
            setTextColor(COLOR_ON_ACCENT)
            background = roundedBackground(COLOR_ORANGE, 16)
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - goydaLogoTapWindowStartedAt > 3500L) {
                    goydaLogoTapCount = 0
                    goydaLogoTapWindowStartedAt = now
                }
                goydaLogoTapCount++
                if (goydaLogoTapCount >= 7) {
                    goydaLogoTapCount = 0
                    showGoydaEasterEgg()
                }
            }
        }
        drawerHeaderContainer.addView(identityMark, LinearLayout.LayoutParams(dp(46), dp(46)))
        drawerHeaderContainer.addView(label("Goyda Player", 22f, COLOR_ORANGE_DARK).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = -0.02f
            setPadding(0, dp(8), 0, 0)
        })
        drawerHeaderContainer.addView(label("Твоя музыка. Твои правила.", 13f, COLOR_MUTED).apply { setPadding(0, dp(2), 0, 0) })
        val signature = label("СВОЙ РИТМ  •  СВОЯ ГОЙДА", 10f, COLOR_ORANGE_DARK).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(10), 0, 0)
            letterSpacing = 0.13f
        }
        drawerHeaderContainer.addView(signature)
        drawer.addView(drawerHeaderContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)).apply {
            leftMargin = dp(8); rightMargin = dp(8); topMargin = dp(8); bottomMargin = dp(4)
        })

        val menuScroll = ScrollView(this)
        val menuItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        drawerItemViews.clear()
        val entries = listOf(
            "⌂" to "Главная",
            "♫" to "Исполнители",
            "▧" to "Альбомы",
            "☷" to "Треки",
            "▤" to "Жанры",
            "▣" to "Папки",
            "☷" to "Звуковые эффекты",
            "▣" to "Закладки",
            "♡" to "Избранное",
            "≡" to "Очередь",
            "♫" to "Плейлист по умолчанию",
            "☷" to "Мои сборники",
            "⚙" to "Стиль гойды",
            "⧉" to "Охота на копии",
            "◷" to "Летопись прослушиваний",
            "▥" to "Статистика разгона",
            "⊘" to "Чёрный список песен",
            "✦" to "Музыкальные инструменты",
            "♫" to "Настройки воспроизведения",
            "▦" to "Настройка главного экрана",
            "⇄" to "Аудиоконвертер",
            "⌁" to "Трансляция на устройства",
            "🏆" to "Зал славы",
            "☷" to "Настройки меню"
        )
        entries.forEachIndexed { index, pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(12), 0)
                setOnClickListener {
                    setActiveDrawerItem(index)
                    drawerLayout.closeDrawer(Gravity.START)
                    when (index) {
                        0 -> showPlayerScreen()
                        1 -> showArtistGroups()
                        2 -> showAlbumGroups()
                        3, 9, 10 -> {
                            requestedDrawerIndex = index
                            requestedPlaylistTitle = if (index == 9) "Очередь" else "Default"
                            activeCustomPlaylistName = null
                            activeAutoPlaylistName = null
                            displayedTracksOverride = null
                            showingBookmarks = false
                            activeArtistFilter = null
                            openPlaylistScreen(false)
                        }
                        4 -> showGenreGroups()
                        5 -> showFolderGroups()
                        6 -> {
                            showPlayerScreen()
                            playerEqualizerCard?.post {
                                playerEqualizerCard?.requestRectangleOnScreen(
                                    android.graphics.Rect(0, 0, playerEqualizerCard?.width ?: 0, playerEqualizerCard?.height ?: 0), true
                                )
                            }
                        }
                        7 -> showBookmarks()
                        8 -> showFavorites()
                        11 -> showCustomPlaylists()
                        12 -> showAppearanceSettings()
                        13 -> showDuplicateFinder()
                        14 -> showListeningHistory()
                        15 -> showMusicStatistics()
                        16 -> showBlacklist()
                        17 -> showMusicTools()
                        18 -> showPlaybackSettings()
                        19 -> showHomeScreenSettings()
                        20 -> showAudioConverter()
                        21 -> showCastingScreen()
                        22 -> showHallOfFame()
                        23 -> showDrawerMenuSettings()
                    }
                }
            }
            row.addView(label(pair.first, 21f, COLOR_ORANGE_DARK).apply {
                gravity = Gravity.CENTER
                background = roundedBackground(COLOR_TOOLBAR, 14)
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            row.addView(label(goydaText(pair.second), 14f, COLOR_DARK).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, dp(52), 1f))
            if (index < 24 && !homeOption("drawer_item_$index", true)) row.visibility = View.GONE
            drawerItemViews.add(row)
            menuItems.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8); rightMargin = dp(8); topMargin = dp(2); bottomMargin = dp(2)
            })
        }
        updateDrawerSelection()
        menuItems.addView(View(this).apply { setBackgroundColor(COLOR_DIVIDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(8) })
        val refresh = label("⟳     Сканировать новые песни", 15f, COLOR_DARK).apply {
            setPadding(dp(22), 0, dp(12), 0)
            setOnClickListener { drawerLayout.closeDrawer(Gravity.START); scanMusic() }
        }
        menuItems.addView(refresh, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        menuScroll.addView(menuItems)
        drawer.addView(menuScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10) })
        drawerFooterLabel = label("Goyda Player  ·  ${BuildConfig.VERSION_NAME}", 11f, COLOR_MUTED).apply { setPadding(dp(22), dp(10), dp(12), dp(14)) }
        drawer.addView(drawerFooterLabel, matchWidth())
        return drawer
    }


    private fun applyContentBackground() {
        if (!::contentHost.isInitialized) return
        val uri = themePrefs.getString("app_background_image_uri", null)
        if (uri.isNullOrBlank()) { contentHost.setBackgroundColor(COLOR_WHITE); return }
        try {
            val bitmap = contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it) }
            if (bitmap == null) { themePrefs.edit().remove("app_background_image_uri").apply(); contentHost.setBackgroundColor(COLOR_WHITE); return }
            contentHost.background = android.graphics.drawable.BitmapDrawable(resources, bitmap).apply { alpha = 72; gravity = Gravity.FILL }
        } catch (_: Exception) {
            themePrefs.edit().remove("app_background_image_uri").apply()
            contentHost.setBackgroundColor(COLOR_WHITE)
        }
    }

    private fun refreshPaletteChrome() {
        if (::appRoot.isInitialized) appRoot.setBackgroundColor(COLOR_WHITE)
        if (::toolbarContainer.isInitialized) {
            toolbarContainer.setBackgroundColor(COLOR_WHITE)
            for (index in intArrayOf(0, 2, 3)) {
                (toolbarContainer.getChildAt(index) as? TextView)?.background = roundedBackground(COLOR_TOOLBAR, 24)
            }
            (toolbarContainer.getChildAt(1) as? TextView)?.setTextColor(COLOR_DARK)
        }
        applyContentBackground()
        if (::drawerPanelContainer.isInitialized) drawerPanelContainer.setBackgroundColor(COLOR_WHITE)
        if (::drawerHeaderContainer.isInitialized) {
            drawerHeaderContainer.background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(COLOR_ORANGE_PALE, COLOR_ORANGE, COLOR_TOOLBAR)
            ).apply { cornerRadius = dp(26).toFloat() }
            (drawerHeaderContainer.getChildAt(0) as? TextView)?.setTextColor(COLOR_ORANGE_DARK)
            (drawerHeaderContainer.getChildAt(1) as? TextView)?.setTextColor(COLOR_ORANGE_DARK)
        }
        if (::drawerFooterLabel.isInitialized) drawerFooterLabel.setTextColor(COLOR_MUTED)
        if (::waveformView.isInitialized) {
            waveformView.activeColor = COLOR_ORANGE
            waveformView.activeColors = null
            waveformView.inactiveColor = COLOR_DIVIDER
            waveformView.invalidate()
        }
        audioVisualizerView?.let { it.paletteColors = null; it.invalidate() }
        updateDrawerSelection()
    }

    private fun setActiveDrawerItem(index: Int) {
        activeDrawerIndex = index.coerceIn(0, (drawerItemViews.size - 1).coerceAtLeast(0))
        updateDrawerSelection()
    }

    private fun updateDrawerSelection() {
        drawerItemViews.forEachIndexed { index, row ->
            val selected = index == activeDrawerIndex
            row.background = if (selected) goydaPanel(COLOR_ORANGE_PALE, 18) else roundedBackground(Color.TRANSPARENT, 18)
            row.elevation = if (selected) dp(2).toFloat() else 0f
            row.setPadding(dp(12), 0, dp(10), 0)
            for (childIndex in 0 until row.childCount) {
                val child = row.getChildAt(childIndex) as? TextView ?: continue
                if (childIndex == 0) {
                    child.background = roundedBackground(if (selected) COLOR_ORANGE else COLOR_TOOLBAR, 14)
                    child.setTextColor(if (selected) COLOR_ON_ACCENT else COLOR_ORANGE_DARK)
                } else {
                    child.setTextColor(if (selected) COLOR_ORANGE_DARK else COLOR_DARK)
                }
                child.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
    }

    private fun showCastingScreen() {
        currentScreen = SCREEN_GROUPS
        contentHost.removeAllViews()
        toolbarTitle.text = goydaText("Трансляция на устройства")
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(label("Передача музыки на устройства", 23f, COLOR_DARK).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        body.addView(label("Телевизоры, приставки и колонки должны быть подключены к той же Wi-Fi сети, что и телефон.", 14f, COLOR_MUTED).apply {
            setPadding(0, dp(7), 0, dp(18))
        })

        body.addView(label("CHROMECAST", 12f, COLOR_ORANGE).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(8))
        })
        val castRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val castButton = MediaRouteButton(this).apply {
            contentDescription = "Выбрать Chromecast"
            try {
                CastButtonFactory.setUpMediaRouteButton(this@MainActivity, this)
            } catch (e: Exception) {
                // The route picker remains unavailable if Google Play services/Cast is missing.
            }
        }
        castRow.addView(castButton, LinearLayout.LayoutParams(dp(56), dp(56)))
        castRow.addView(label("Нажми значок, чтобы выбрать Chromecast. После подключения нажми кнопку ниже.", 13f, COLOR_MUTED).apply {
            setPadding(dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(castRow, matchWidth())
        val castCurrent = Button(this).apply {
            text = "Отправить текущую гойду на Chromecast"
            setOnClickListener { castCurrentTrack() }
        }
        body.addView(castCurrent, matchWidth())
        val castQueueRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        castQueueRow.addView(Button(this).apply {
            text = "⏮ Предыдущая"
            isAllCaps = false
            setOnClickListener {
                if (castQueue.isEmpty()) status.text = "Очередь Chromecast пуста: сначала передай песню."
                else if (castQueueIndex > 0) loadCastItem(castQueueIndex - 1)
                else status.text = "Это первая песня очереди Chromecast."
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        castQueueRow.addView(Button(this).apply {
            text = "Следующая ⏭"
            isAllCaps = false
            setOnClickListener {
                if (castQueue.isEmpty()) status.text = "Очередь Chromecast пуста: сначала передай песню."
                else if (castQueueIndex + 1 < castQueue.size) loadCastItem(castQueueIndex + 1)
                else status.text = "Это последняя песня очереди Chromecast."
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(castQueueRow, matchWidth())

        body.addView(label("DLNA / UPnP", 12f, COLOR_ORANGE).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(24), 0, dp(8))
        })
        val scanStatus = label("Устройства ещё не искались.", 13f, COLOR_MUTED).apply {
            setPadding(0, 0, 0, dp(8))
        }
        body.addView(scanStatus, matchWidth())
        val deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scanButton = Button(this).apply {
            text = "Найти устройства для разгона (DLNA / UPnP)"
            setOnClickListener {
                isEnabled = false
                text = "Ищу устройства…"
                scanStatus.text = "Поиск устройств в локальной сети…"
                deviceList.removeAllViews()
                DlnaDiscovery.scan(this@MainActivity) { devices, error ->
                    runOnUiThread {
                        isEnabled = true
                        text = "Найти устройства для разгона (DLNA / UPnP)"
                        if (error != null) {
                            scanStatus.text = "Ошибка поиска: $error"
                        } else if (devices.isEmpty()) {
                            scanStatus.text = "Совместимые DLNA-устройства не найдены. Проверь одну Wi-Fi сеть и поддержку DLNA на телевизоре/приставке."
                        } else {
                            scanStatus.text = "Найдено устройств: ${devices.size}. Нажми на устройство, чтобы отправить текущую песню."
                            devices.forEach { device ->
                                val item = Button(this@MainActivity).apply {
                                    text = "${device.name}\nОтправить текущую песню"
                                    setOnClickListener { castCurrentTrackToDlna(device, scanStatus) }
                                }
                                deviceList.addView(item, matchWidth())
                            }
                        }
                    }
                }
            }
        }
        body.addView(scanButton, matchWidth())
        body.addView(deviceList, matchWidth())
        val remoteStatus = label("Пульт DLNA появится после отправки песни на устройство.", 13f, COLOR_MUTED).apply {
            setPadding(0, dp(14), 0, dp(6))
        }
        body.addView(remoteStatus, matchWidth())
        val remoteRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun remoteButton(caption: String, command: String) {
            remoteRow.addView(Button(this).apply {
                text = caption
                isAllCaps = false
                setOnClickListener {
                    val device = activeDlnaDevice
                    if (device == null) remoteStatus.text = "Сначала отправь песню на DLNA-устройство."
                    else {
                        isEnabled = false
                        DlnaDiscovery.transport(device, command) { error -> runOnUiThread {
                            isEnabled = true
                            remoteStatus.text = error ?: "Команда $caption отправлена на ${device.name}."
                        } }
                    }
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        remoteButton("▶", "Play")
        remoteButton("Ⅱ", "Pause")
        remoteButton("■", "Stop")
        body.addView(remoteRow, matchWidth())
        val queueRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        queueRow.addView(Button(this).apply {
            text = "⏮ Предыдущая"
            isAllCaps = false
            setOnClickListener {
                if (dlnaQueue.isEmpty()) remoteStatus.text = "Очередь DLNA пуста: сначала отправь песню на устройство."
                else sendDlnaQueueItem((dlnaQueueIndex - 1).coerceAtLeast(0), remoteStatus)
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        queueRow.addView(Button(this).apply {
            text = "Следующая ⏭"
            isAllCaps = false
            setOnClickListener {
                if (dlnaQueue.isEmpty()) remoteStatus.text = "Очередь DLNA пуста: сначала отправь песню на устройство."
                else sendDlnaQueueItem(dlnaQueueIndex + 1, remoteStatus)
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(queueRow, matchWidth())
        body.addView(label("Очередь DLNA — это очередь плеера на момент отправки. Следующая песня включается сама, когда текущая доиграла.", 12f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, 0) })
        body.addView(label("Перемотка DLNA (секунды)", 13f, COLOR_MUTED).apply { setPadding(0, dp(10), 0, dp(4)) })
        val seekRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val seekInput = EditText(this).apply { hint = "Например, 90"; inputType = android.text.InputType.TYPE_CLASS_NUMBER; setSingleLine(true) }
        seekRow.addView(seekInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        seekRow.addView(Button(this).apply {
            text = "Перейти"
            setOnClickListener {
                val device = activeDlnaDevice
                val seconds = seekInput.text.toString().toLongOrNull()
                if (device == null || seconds == null) remoteStatus.text = "Выбери устройство и укажи время в секундах."
                else DlnaDiscovery.seek(device, seconds * 1000L) { error -> runOnUiThread { remoteStatus.text = error ?: "Позиция изменена на ${seconds} с." } }
            }
        })
        body.addView(seekRow, matchWidth())
        body.addView(label("Примечание: передача работает для локальных файлов, доступных плееру. Телефон и принимающее устройство должны оставаться в одной сети; некоторые роутеры изолируют Wi-Fi-клиентов.", 12f, COLOR_MUTED).apply {
            setPadding(0, dp(18), 0, 0)
        })
    }

    private fun currentCastingTrack(): Triple<Uri, String, String>? {
        val item = controller?.currentMediaItem ?: return null
        val uri = item.localConfiguration?.uri ?: return null
        val title = item.mediaMetadata.title?.toString().orEmpty().ifBlank { "Goyda Player" }
        val artist = item.mediaMetadata.artist?.toString().orEmpty()
        return Triple(uri, title, artist)
    }

    private fun handleCastStatus() {
        val client = castCallbackClient ?: return
        val mediaStatus = client.mediaStatus ?: return
        if (mediaStatus.playerState != MediaStatus.PLAYER_STATE_IDLE) {
            castAdvanceBusy = false
            return
        }
        if (mediaStatus.idleReason == MediaStatus.IDLE_REASON_FINISHED && !castAdvanceBusy && castQueueIndex + 1 < castQueue.size) {
            castAdvanceBusy = true
            loadCastItem(castQueueIndex + 1)
        }
    }

    private fun loadCastItem(index: Int) {
        val client = castCallbackClient
        val item = castQueue.getOrNull(index)
        val uri = item?.localConfiguration?.uri
        if (client == null || item == null || uri == null) {
            castAdvanceBusy = false
            return
        }
        try {
            val mediaUrl = LocalMediaHttpServer.url(this, uri)
            val mime = contentResolver.getType(uri) ?: "audio/mpeg"
            val metadata = CastMediaMetadata(CastMediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(CastMediaMetadata.KEY_TITLE, item.mediaMetadata.title?.toString().orEmpty())
                putString(CastMediaMetadata.KEY_ARTIST, item.mediaMetadata.artist?.toString().orEmpty())
            }
            val info = MediaInfo.Builder(mediaUrl)
                .setContentType(mime)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setMetadata(metadata)
                .build()
            castQueueIndex = index
            client.load(MediaLoadRequestData.Builder().setMediaInfo(info).build())
            if (::status.isInitialized) status.text = "Chromecast: ${index + 1} из ${castQueue.size}"
        } catch (e: Exception) {
            castAdvanceBusy = false
            if (::status.isInitialized) status.text = "Chromecast: не удалось включить следующую песню (${e.message})"
        }
    }

    private fun castCurrentTrack() {
        val track = currentCastingTrack()
        if (track == null) {
            status.text = "Сначала включи песню в плеере."
            return
        }
        try {
            val castContext = CastContext.getSharedInstance(this)
            val session = castContext.sessionManager.currentCastSession
            val remote = session?.remoteMediaClient
            if (session == null || remote == null) {
                AlertDialog.Builder(this)
                    .setTitle(goydaText("Chromecast не подключён"))
                    .setMessage(goydaText("Сначала нажми значок трансляции и выбери устройство."))
                    .setPositiveButton(goydaText("Понятно"), null)
                    .show()
                return
            }
            val mediaUrl = LocalMediaHttpServer.url(this, track.first)
            val mime = contentResolver.getType(track.first) ?: "audio/mpeg"
            val metadata = CastMediaMetadata(CastMediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(CastMediaMetadata.KEY_TITLE, track.second)
                putString(CastMediaMetadata.KEY_ARTIST, track.third)
            }
            val info = MediaInfo.Builder(mediaUrl)
                .setContentType(mime)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setMetadata(metadata)
                .build()
            remote.load(MediaLoadRequestData.Builder().setMediaInfo(info).build())
            val queuePlayer = controller
            if (queuePlayer != null && queuePlayer.mediaItemCount > 0) {
                castQueue = (0 until queuePlayer.mediaItemCount).map { queuePlayer.getMediaItemAt(it) }
                castQueueIndex = queuePlayer.currentMediaItemIndex
            } else {
                castQueue = emptyList()
                castQueueIndex = -1
            }
            castAdvanceBusy = false
            if (castCallbackClient !== remote) {
                castCallbackClient?.unregisterCallback(castCallback)
                castCallbackClient = remote
                remote.registerCallback(castCallback)
            }
            status.text = "Отправляю «${track.second}» на Chromecast…"
        } catch (e: Exception) {
            AlertDialog.Builder(this)
                .setTitle(goydaText("Не удалось запустить Chromecast"))
                .setMessage(e.message ?: "Проверь Google Play services и подключение к Wi-Fi.")
                .setPositiveButton(goydaText("ОК"), null)
                .show()
        }
    }

    private fun sendDlnaQueueItem(index: Int, resultView: TextView?) {
        val device = activeDlnaDevice
        val item = dlnaQueue.getOrNull(index)
        if (device == null || item == null) {
            dlnaAdvanceBusy = false
            resultView?.text = if (device == null) "Сначала отправь песню на DLNA-устройство." else "В очереди больше нет песен."
            return
        }
        val uri = item.localConfiguration?.uri
        if (uri == null) {
            dlnaAdvanceBusy = false
            return
        }
        val title = item.mediaMetadata.title?.toString().orEmpty().ifBlank { "Goyda Player" }
        val artist = item.mediaMetadata.artist?.toString().orEmpty()
        try {
            val mediaUrl = LocalMediaHttpServer.url(this, uri)
            val mime = contentResolver.getType(uri) ?: "audio/mpeg"
            dlnaQueueIndex = index
            DlnaDiscovery.play(device, mediaUrl, title, artist, mime) { error ->
                runOnUiThread {
                    dlnaAdvanceBusy = false
                    resultView?.text = if (error == null) "DLNA: ${index + 1} из ${dlnaQueue.size} · $title" else "Ошибка ${device.name}: $error"
                }
            }
        } catch (e: Exception) {
            dlnaAdvanceBusy = false
            resultView?.text = "Не удалось подготовить поток: ${e.message}"
        }
    }

    private fun startDlnaPolling() {
        if (dlnaPolling) return
        dlnaPolling = true
        uiHandler.postDelayed(dlnaPoller, 3000L)
    }

    /** Раз в 3 секунды спрашивает позицию на устройстве и включает следующую песню очереди, когда текущая заканчивается. */
    private fun pollDlna() {
        val device = activeDlnaDevice
        if (device == null || dlnaQueue.isEmpty() || isFinishing || isDestroyed) {
            dlnaPolling = false
            return
        }
        DlnaDiscovery.positionInfo(device) { position, duration, error ->
            runOnUiThread {
                if (error == null && duration > 0L && position >= duration - 2500L && !dlnaAdvanceBusy && dlnaQueueIndex + 1 < dlnaQueue.size) {
                    dlnaAdvanceBusy = true
                    sendDlnaQueueItem(dlnaQueueIndex + 1, null)
                }
                if (!isFinishing && !isDestroyed && activeDlnaDevice != null) uiHandler.postDelayed(dlnaPoller, 3000L)
                else dlnaPolling = false
            }
        }
    }

    private fun castCurrentTrackToDlna(device: DlnaDevice, resultView: TextView) {
        activeDlnaDevice = device
        val track = currentCastingTrack()
        if (track == null) {
            resultView.text = "Сначала включи песню в плеере, затем выбери устройство."
            return
        }
        val queuePlayer = controller
        if (queuePlayer != null && queuePlayer.mediaItemCount > 0) {
            dlnaQueue = (0 until queuePlayer.mediaItemCount).map { queuePlayer.getMediaItemAt(it) }
            dlnaQueueIndex = queuePlayer.currentMediaItemIndex
        } else {
            dlnaQueue = emptyList()
            dlnaQueueIndex = -1
        }
        dlnaAdvanceBusy = false
        startDlnaPolling()
        try {
            val mediaUrl = LocalMediaHttpServer.url(this, track.first)
            val mime = contentResolver.getType(track.first) ?: "audio/mpeg"
            resultView.text = "Подключаюсь к ${device.name}…"
            DlnaDiscovery.play(device, mediaUrl, track.second, track.third, mime) { error ->
                runOnUiThread {
                    resultView.text = if (error == null) "Команда воспроизведения отправлена на ${device.name}." else "Ошибка ${device.name}: $error"
                }
            }
        } catch (e: Exception) {
            resultView.text = "Не удалось подготовить поток: ${e.message}"
        }
    }

    private fun showPlaybackSettings() {
        setActiveDrawerItem(18)
        currentScreen = SCREEN_GROUPS
        activeArtistFilter = null
        toolbarTitle.text = goydaText("Воспроизведение")
        contentHost.removeAllViews()
        val prefs = getSharedPreferences("playback_audio", MODE_PRIVATE)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.TRANSPARENT); addView(body) }
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(label("Звук и переходы", 23f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        body.addView(label("Настройки сохраняются автоматически.", 13f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(18)) })

        val crossfade = Switch(this).apply {
            text = "Плавный переход (Crossfade)"
            isChecked = prefs.getBoolean("crossfade_enabled", false)
            setTextColor(COLOR_DARK)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("crossfade_enabled", checked).apply()
                status.text = if (checked) "Плавный переход включён и применится автоматически у конца текущего трека." else "Плавный переход выключен."
            }
        }
        body.addView(crossfade, matchWidth())
        body.addView(label("Длительность затухания: ${prefs.getInt("crossfade_seconds", 4)} сек.", 13f, COLOR_MUTED).apply { setPadding(0, dp(4), 0, dp(6)) })
        val fadeSeek = SeekBar(this).apply {
            max = 11
            progress = prefs.getInt("crossfade_seconds", 4).coerceIn(1, 12) - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    prefs.edit().putInt("crossfade_seconds", progress + 1).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    body.getChildAt(2).let { (it as? TextView)?.text = "Длительность затухания: ${(seekBar?.progress ?: 3) + 1} сек." }
                }
            })
        }
        body.addView(fadeSeek, matchWidth())
        body.addView(label("Gapless Playback", 17f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(20), 0, dp(4)) })
        body.addView(label("Воспроизведение без искусственных пауз. Media3 автоматически использует gapless-метаданные файлов (encoder delay/padding), когда они доступны. Отдельный переключатель не требуется.", 13f, COLOR_MUTED))
        body.addView(label("ReplayGain", 17f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(20), 0, dp(4)) })
        val replayGain = Switch(this).apply {
            text = "Выравнивать громкость треков"
            isChecked = prefs.getBoolean("replaygain_enabled", false)
            setTextColor(COLOR_DARK)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("replaygain_enabled", checked).apply()
                status.text = if (checked) "ReplayGain включён. Поддерживаемые теги будут применяться при воспроизведении." else "ReplayGain выключен."
            }
        }
        body.addView(replayGain, matchWidth())
        body.addView(label("Используются ReplayGain Track Gain, Album Gain и R128 Track Gain, если они присутствуют в метаданных файла. При отсутствии тегов исходная громкость сохраняется.", 13f, COLOR_MUTED))
    }

    private fun showHomeScreenSettings() {
        setActiveDrawerItem(19)
        currentScreen = SCREEN_GROUPS
        activeArtistFilter = null
        toolbarTitle.text = goydaText("Главный экран")
        contentHost.removeAllViews()
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(label("Настройка главного экрана", 23f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        body.addView(label("Выбери элементы плеера и способ управления. Настройки сохраняются на устройстве.", 14f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(18)) })

        fun option(title: String, subtitle: String, key: String, default: Boolean = true) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(12), dp(10))
                background = roundedBackground(COLOR_TOOLBAR, 18)
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label(title, 15f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
            texts.addView(label(subtitle, 12f, COLOR_MUTED).apply { setPadding(0, dp(3), 0, 0) })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val toggle = Switch(this).apply {
                isChecked = homeOption(key, default)
                setOnCheckedChangeListener { _, checked ->
                    homePrefs.edit().putBoolean(key, checked).apply()
                    if (key == "visualizer") {
                        audioVisualizerView?.visibility = if (checked) View.VISIBLE else View.GONE
                    }
                    if (key == "waveform") waveformView.visibility = if (checked) View.VISIBLE else View.GONE
                    if (key == "visualizer" || key == "waveform") attachAudioVisualizer()
                    if (key == "album_line" && ::trackSubline.isInitialized) trackSubline.visibility = if (checked) View.VISIBLE else View.GONE
                    if (key == "artist_line" && ::artistPlaying.isInitialized) artistPlaying.visibility = if (checked) View.VISIBLE else View.GONE
                    if (key == "cover" && ::playerCoverFrame.isInitialized) playerCoverFrame.visibility = if (checked) View.VISIBLE else View.GONE
                    if (key == "gestures") status.text = if (checked) "Жесты включены" else "Жесты отключены"
                }
            }
            row.addView(toggle)
            body.addView(row, matchWidth().apply { bottomMargin = dp(8) })
        }
        option("Аудиовизуализатор", "Полосы частот, реагирующие на музыку", "visualizer", true)
        option("Волновая шкала", "Перемотка касанием шкалы", "waveform", true)
        option("Жесты на обложке", "Свайп влево/вправо — следующий/предыдущий трек; вверх/вниз — громкость", "gestures", true)
        option("Строка альбома под исполнителем", "Показывать или скрывать дополнительную информацию о текущем треке", "album_line", true)
        option("Обложка текущего трека", "Показывать или скрывать большую обложку на экране плеера", "cover", true)
        option("Имя исполнителя", "Показывать или скрывать строку исполнителя под названием песни", "artist_line", true)
        option("Кнопка перемешивания", "Показывать или скрывать кнопку случайного порядка", "shuffle_button", true)
        option("Кнопка повтора", "Показывать или скрывать режим повтора", "repeat_button", true)
        option("Кнопка предыдущего трека", "Показывать или скрывать переход назад", "previous_button", true)
        option("Кнопка следующего трека", "Показывать или скрывать переход вперёд", "next_button", true)
        body.addView(settingsCard("Порядок кнопок плеера", "Настроить расположение", "Переставить кнопки управления воспроизведением") { showPlayerControlsSettings() }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Настроить действия жестов", "Назначить действие каждому направлению", "Выбери, что будет происходить при свайпе по обложке") {
            showGestureSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Настроить боковое меню", "Скрыть ненужные разделы", "Управление видимостью пунктов меню") {
            showDrawerMenuSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Настроить нижнюю панель", "Порядок и видимость вкладок", "Переставляй вкладки плеера и плейлиста") {
            showBottomNavigationSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Размер и плотность интерфейса", when (homePrefs.getFloat("layout_scale", 1.0f)) { in 0.0f..0.94f -> "Компактный"; in 1.06f..2.0f -> "Крупный"; else -> "Стандартный" }, "Изменить размеры отступов и основных элементов интерфейса") {
            val labels = arrayOf("Компактный", "Стандартный", "Крупный")
            val values = floatArrayOf(.90f, 1.0f, 1.10f)
            val selectedIndex = values.indexOfFirst { kotlin.math.abs(it - homePrefs.getFloat("layout_scale", 1.0f)) < .01f }
            val selected = if (selectedIndex >= 0) selectedIndex else 1
            AlertDialog.Builder(this).setTitle(goydaText("Плотность интерфейса")).setSingleChoiceItems(labels, selected) { dialog, which ->
                homePrefs.edit().putFloat("layout_scale", values[which]).apply()
                dialog.dismiss(); recreate()
            }.setNegativeButton(goydaText("Отмена"), null).show()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(label("Размеры интерфейса применяются после перезапуска экрана. Жесты работают только при включённой настройке.", 12f, COLOR_MUTED).apply { setPadding(dp(2), dp(10), dp(2), 0) })
        body.addView(settingsCard("Размер обложки плеера", when (homePrefs.getInt("player_cover_size", 292)) { in 0..250 -> "Компактная"; in 330..500 -> "Крупная"; else -> "Стандартная" }, "Изменить размер главной обложки на экране воспроизведения") {
            val labels = arrayOf("Компактная", "Стандартная", "Крупная")
            val values = intArrayOf(220, 292, 360)
            val selected = values.indexOf(homePrefs.getInt("player_cover_size", 292)).coerceAtLeast(0)
            AlertDialog.Builder(this).setTitle(goydaText("Размер обложки")).setSingleChoiceItems(labels, selected) { dialog, which ->
                homePrefs.edit().putInt("player_cover_size", values[which]).apply()
                dialog.dismiss(); showPlayerScreen()
            }.setNegativeButton(goydaText("Отмена"), null).show()
        }, matchWidth().apply { topMargin = dp(8) })
        val reset = Button(this).apply {
            text = "Сбросить настройки главного экрана"
            isAllCaps = false
            setOnClickListener {
                homePrefs.edit().clear().apply()
                showHomeScreenSettings()
            }
        }
        body.addView(reset, matchWidth().apply { topMargin = dp(16) })
    }

    private fun showPlayerControlsSettings() {
        val defaults = listOf("shuffle", "previous", "play", "next", "repeat")
        val labels = mapOf("shuffle" to "Перемешивание", "previous" to "Предыдущий трек", "play" to "Воспроизведение", "next" to "Следующий трек", "repeat" to "Повтор")
        val keys = (homePrefs.getString("player_controls_order", defaults.joinToString(",")) ?: defaults.joinToString(","))
            .split(",").filter { it in defaults }.distinct().toMutableList()
        defaults.forEach { if (it !in keys) keys.add(it) }
        val rows = keys.mapIndexed { index, key -> "${index + 1}. ${labels[key]}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle(goydaText("Порядок кнопок плеера")).setItems(rows) { _, selected ->
            val actions = arrayOf("Переместить выше", "Переместить ниже")
            AlertDialog.Builder(this).setTitle(labels[keys[selected]] ?: "Кнопка").setItems(actions.map { goydaText(it) }.toTypedArray()) { _, direction ->
                val target = if (direction == 0) selected - 1 else selected + 1
                if (target in keys.indices) { val item = keys.removeAt(selected); keys.add(target, item); homePrefs.edit().putString("player_controls_order", keys.joinToString(",")).apply() }
                showPlayerControlsSettings()
            }.setNegativeButton(goydaText("Отмена"), null).show()
        }.setNeutralButton(goydaText("Сбросить порядок")) { _, _ -> homePrefs.edit().remove("player_controls_order").apply(); showPlayerControlsSettings() }
            .setNegativeButton(goydaText("Закрыть"), null).show()
    }

    private fun showDrawerMenuSettings() {
        setActiveDrawerItem(22)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Настройка меню")
        contentHost.removeAllViews()
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(label("Элементы бокового меню", 23f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        body.addView(label("Скрывай разделы, которыми не пользуешься. Настройки и этот экран всегда остаются доступными.", 14f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(16)) })
        val items = listOf(
            "Главная", "Исполнители", "Альбомы", "Треки", "Жанры", "Папки", "Звуковые эффекты", "Закладки", "Избранное", "Очередь", "Плейлист по умолчанию", "Мои плейлисты", "Настройки внешнего вида", "Поиск копий музыки", "История прослушиваний", "Музыкальная статистика", "Чёрный список песен", "Музыкальные инструменты", "Настройки воспроизведения", "Настройка главного экрана", "Аудиоконвертер", "Трансляция на устройства"
        )
        items.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(12), dp(8))
                background = roundedBackground(COLOR_TOOLBAR, 16)
            }
            row.addView(label(item, 14f, COLOR_DARK), LinearLayout.LayoutParams(0, dp(48), 1f).apply { gravity = Gravity.CENTER_VERTICAL })
            val toggle = Switch(this).apply {
                isChecked = homeOption("drawer_item_$index", true)
                setOnCheckedChangeListener { _, checked -> homePrefs.edit().putBoolean("drawer_item_$index", checked).apply() }
            }
            row.addView(toggle)
            body.addView(row, matchWidth().apply { bottomMargin = dp(7) })
        }
        body.addView(settingsCard("Показать все пункты", "Вернуть полное боковое меню", "Включить все разделы") {
            val editor = homePrefs.edit()
            items.indices.forEach { editor.putBoolean("drawer_item_$it", true) }
            editor.apply()
            showDrawerMenuSettings()
        }, matchWidth().apply { topMargin = dp(8) })
    }

    private fun bottomNavigationOrder(): MutableList<String> {
        val raw = homePrefs.getString("bottom_nav_order", "player,playlist") ?: "player,playlist"
        val parsed = raw.split(",").filter { it == "player" || it == "playlist" }.distinct().toMutableList()
        listOf("player", "playlist").forEach { if (it !in parsed) parsed.add(it) }
        return parsed
    }

    private fun showBottomNavigationSettings() {
        setActiveDrawerItem(19)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Нижняя панель")
        contentHost.removeAllViews()
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(28)) }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(label("Вкладки нижней панели", 23f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        body.addView(label("Меняй порядок вкладок и скрывай те, которыми не пользуешься. Изменения применяются при следующем открытии экрана.", 14f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(16)) })
        val order = bottomNavigationOrder()
        val names = mapOf("player" to "Плеер", "playlist" to "Плейлист")
        fun render() {
            body.removeViews(2, (body.childCount - 2).coerceAtLeast(0))
            order.forEachIndexed { index, key ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(8), dp(8), dp(8)); background = roundedBackground(COLOR_TOOLBAR, 16) }
                row.addView(label(names[key] ?: key, 15f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(46), 1f))
                val visible = Switch(this).apply {
                    isChecked = homeOption("bottom_nav_$key", true)
                    setOnCheckedChangeListener { _, checked -> homePrefs.edit().putBoolean("bottom_nav_$key", checked).apply() }
                }
                row.addView(visible)
                val up = Button(this).apply { text = "↑"; isAllCaps = false; isEnabled = index > 0; setOnClickListener { val item = order.removeAt(index); order.add(index - 1, item); homePrefs.edit().putString("bottom_nav_order", order.joinToString(",")).apply(); render() } }
                val down = Button(this).apply { text = "↓"; isAllCaps = false; isEnabled = index < order.lastIndex; setOnClickListener { val item = order.removeAt(index); order.add(index + 1, item); homePrefs.edit().putString("bottom_nav_order", order.joinToString(",")).apply(); render() } }
                row.addView(up); row.addView(down)
                body.addView(row, matchWidth().apply { bottomMargin = dp(8) })
            }
            body.addView(settingsCard("Вернуть стандартный порядок", "Плеер → Плейлист", "Сбросить порядок и снова показать обе вкладки") {
                order.clear(); order.addAll(listOf("player", "playlist"))
                homePrefs.edit().putString("bottom_nav_order", "player,playlist").putBoolean("bottom_nav_player", true).putBoolean("bottom_nav_playlist", true).apply()
                showBottomNavigationSettings()
            }, matchWidth().apply { topMargin = dp(8) })
        }
        render()
    }

    private fun addBottomNavigation(container: LinearLayout, selected: String) {
        val order = bottomNavigationOrder()
        order.forEach { key ->
            if (!homeOption("bottom_nav_$key", true)) return@forEach
            val button = when (key) {
                "player" -> navButton("ПЛЕЕР", selected == "player") { showPlayerScreen() }
                else -> navButton("ПЛЕЙЛИСТ", selected == "playlist") {
                    requestedDrawerIndex = 3; requestedPlaylistTitle = "Default"; activeCustomPlaylistName = null
                    activeAutoPlaylistName = null; displayedTracksOverride = null; showingBookmarks = false; openPlaylistScreen(false)
                }
            }
            container.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
    }

    private fun showGestureSettings() {
        setActiveDrawerItem(19)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Действия жестов")
        contentHost.removeAllViews()
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(28)) }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(label("Действия свайпов", 23f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        body.addView(label("Назначь отдельное действие для каждого направления на обложке.", 14f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(16)) })
        val actions = arrayOf("Следующий трек", "Предыдущий трек", "Увеличить громкость", "Уменьшить громкость", "Ничего не делать")
        val values = arrayOf("next", "previous", "volume_up", "volume_down", "none")
        val directions = listOf("Свайп влево" to "gesture_left", "Свайп вправо" to "gesture_right", "Свайп вверх" to "gesture_up", "Свайп вниз" to "gesture_down")
        directions.forEach { (title, key) ->
            val current = homePrefs.getString(key, when (key) { "gesture_left" -> "next"; "gesture_right" -> "previous"; "gesture_up" -> "volume_up"; else -> "volume_down" }) ?: "none"
            val index = values.indexOf(current).coerceAtLeast(0)
            body.addView(settingsCard(title, actions[index], "Выбрать действие для этого направления") {
                AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(actions, index) { dialog, which ->
                    homePrefs.edit().putString(key, values[which]).apply()
                    dialog.dismiss(); showGestureSettings()
                }.setNegativeButton(goydaText("Отмена"), null).show()
            }, matchWidth().apply { bottomMargin = dp(8) })
        }
        body.addView(settingsCard("Вернуть стандартные жесты", "Влево — следующий; вправо — предыдущий; вверх/вниз — громкость", "Сбросить назначения свайпов") {
            homePrefs.edit().remove("gesture_left").remove("gesture_right").remove("gesture_up").remove("gesture_down").apply()
            showGestureSettings()
        }, matchWidth().apply { topMargin = dp(8) })
    }

    private fun performCoverGesture(key: String) {
        val defaultAction = when (key) { "gesture_left" -> "next"; "gesture_right" -> "previous"; "gesture_up" -> "volume_up"; else -> "volume_down" }
        when (homePrefs.getString(key, defaultAction) ?: defaultAction) {
            "next" -> controller?.seekToNextMediaItem()
            "previous" -> controller?.seekToPreviousMediaItem()
            "volume_up", "volume_down" -> {
                val audio = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
                val direction = if (homePrefs.getString(key, defaultAction) == "volume_up") android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER
                audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction, 0)
            }
        }
        updateNowPlaying()
    }

    private fun buildFullSettingsSnapshot(): JSONObject {
        val prefsMap = linkedMapOf(
            "appearance" to themePrefs,
            "home_screen" to homePrefs,
            "appearance_profiles" to getSharedPreferences("appearance_profiles", MODE_PRIVATE),
            "playback_audio" to getSharedPreferences("playback_audio", MODE_PRIVATE),
            "playback_rules" to getSharedPreferences("playback_rules", MODE_PRIVATE),
            "equalizer_presets" to getSharedPreferences("equalizer_presets", MODE_PRIVATE)
        )
        val settings = JSONObject()
        prefsMap.forEach { (name, prefs) ->
            val values = JSONObject()
            prefs.all.forEach { (key, value) ->
                when (value) {
                    is String, is Boolean, is Int, is Long, is Float -> values.put(key, value)
                    is Set<*> -> values.put(key, org.json.JSONArray(value.filterIsInstance<String>()))
                }
            }
            settings.put(name, values)
        }
        return JSONObject().put("format", "goyda-full-settings-v1").put("version", BuildConfig.VERSION_NAME).put("settings", settings)
    }

    private fun openNotificationSettings() {
        try {
            val intent = Intent("android.settings.APP_NOTIFICATION_SETTINGS").putExtra("android.provider.extra.APP_PACKAGE", packageName)
            startActivity(intent)
        } catch (_: Exception) {
            try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            catch (e: Exception) { if (::status.isInitialized) status.text = "Не удалось открыть настройки уведомлений: ${e.message}" }
        }
    }

    private fun showAppearanceSettings() {
        setActiveDrawerItem(12)
        currentScreen = SCREEN_GROUPS
        activeArtistFilter = null
        toolbarTitle.text = goydaText("Внешний вид")
        contentHost.removeAllViews()
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        body.addView(label("Персонализация", 23f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        body.addView(label("Настрой внешний вид Goyda Player отдельно от остальных функций.", 14f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(18)) })
        body.addView(label("ТЕМА", 12f, COLOR_ORANGE).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(8), 0, dp(8)) })
        val themeLabel = when (themeMode) { "light" -> "Светлая"; "dark" -> "Тёмная"; else -> "Как в системе" }
        val themeCard = settingsCard("Режим оформления", themeLabel, "Выбрать светлую, тёмную или системную тему") {
            val labels = arrayOf("Как в системе", "Светлая", "Тёмная")
            val values = arrayOf("system", "light", "dark")
            val selected = values.indexOf(themeMode).coerceAtLeast(0)
            AlertDialog.Builder(this).setTitle(goydaText("Режим оформления")).setSingleChoiceItems(labels, selected) { dialog, which ->
                themePrefs.edit().putString("theme_mode", values[which]).apply()
                dialog.dismiss()
                recreate()
            }.setNegativeButton(goydaText("Отмена"), null).show()
        }
        body.addView(themeCard, matchWidth())
        val wordingMode = themePrefs.getString("interface_wording_mode", "goyda") ?: "goyda"
        body.addView(settingsCard(
            "Стиль названий интерфейса",
            if (wordingMode == "goyda") "Гойда-режим" else "Обычные названия",
            "Переключает фирменные мемные формулировки и стандартные названия разделов"
        ) {
            val labels = arrayOf("Гойда-режим", "Обычные названия")
            val values = arrayOf("goyda", "standard")
            val selected = values.indexOf(wordingMode).coerceAtLeast(0)
            AlertDialog.Builder(this).setTitle(goydaText("Стиль названий интерфейса"))
                .setSingleChoiceItems(labels, selected) { dialog, which ->
                    themePrefs.edit().putString("interface_wording_mode", values[which]).apply()
                    dialog.dismiss()
                    recreate()
                }.setNegativeButton(goydaText("Отмена"), null).show()
        }, matchWidth().apply { topMargin = dp(10) })
        val languageValues = arrayOf("ru", "en", "uk", "de", "fr", "es", "pl", "pt-BR", "ru_pre1918", "cu", "ru_chronicle")
        val languageNames = arrayOf("Русский", "English", "Українська", "Deutsch", "Français", "Español", "Polski", "Português (Brasil)", "Русский дореформенный", "Церковнославянский (стилиз.)", "Летописный")
        val currentLanguage = themePrefs.getString("app_language", "ru") ?: "ru"
        val currentLanguageName = languageNames.getOrElse(languageValues.indexOf(currentLanguage).coerceAtLeast(0)) { "Русский" }
        body.addView(settingsCard("Язык интерфейса", currentLanguageName, "8 языков и 3 шуточных старинных стиля") {
            val selectedLanguage = languageValues.indexOf(currentLanguage).coerceAtLeast(0)
            AlertDialog.Builder(this).setTitle(goydaText("Язык интерфейса"))
                .setSingleChoiceItems(languageNames, selectedLanguage) { dialog, which ->
                    themePrefs.edit().putString("app_language", languageValues[which]).apply()
                    dialog.dismiss()
                    recreate()
                }.setNegativeButton(goydaText("Отмена"), null).show()
        }, matchWidth().apply { topMargin = dp(10) })
        body.addView(settingsCard("Профили оформления", "Сохранение и переключение", "Сохраняй несколько вариантов темы, палитры и настроек главного экрана") {
            showAppearanceProfiles()
        }, matchWidth().apply { topMargin = dp(10) })
        body.addView(settingsCard("Полный экспорт настроек", "Сохранить оформление и параметры", "Экспортирует темы, компоновку, профили, настройки воспроизведения и эквалайзера в один JSON-файл") {
            pendingFullSettingsJson = buildFullSettingsSnapshot().toString(2)
            fullSettingsExportLauncher.launch("GoydaPlayer_settings_backup.json")
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Полный импорт настроек", "Восстановить из JSON", "Заменяет соответствующие настройки приложения данными из резервного файла") {
            AlertDialog.Builder(this).setTitle(goydaText("Импорт настроек")).setMessage(goydaText("Текущие параметры оформления, компоновки, воспроизведения и эквалайзера в поддерживаемых разделах будут заменены."))
                .setNegativeButton(goydaText("Отмена"), null).setPositiveButton(goydaText("Выбрать файл")) { _, _ -> fullSettingsImportLauncher.launch(arrayOf("application/json", "text/*")) }.show()
        }, matchWidth().apply { topMargin = dp(8) })

        body.addView(label("ЦВЕТОВАЯ ПАЛИТРА", 12f, COLOR_ORANGE).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(22), 0, dp(8)) })
        body.addView(label("Акцентный цвет применяется к кнопкам, выделению, индикаторам и другим элементам. Настройка сохраняется отдельно.", 13f, COLOR_MUTED).apply { setPadding(0, 0, 0, dp(12)) })
        palettes.forEach { (name, palette) ->
            val selected = name == paletteName
            val swatch = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = roundedBackground(Color.TRANSPARENT, 10)
                clipToOutline = true
                palette.swatches.forEach { color ->
                    val shownColor = if (isDarkTheme) Color.rgb((Color.red(color) * .82f).toInt(), (Color.green(color) * .82f).toInt(), (Color.blue(color) * .82f).toInt()) else color
                    addView(View(this@MainActivity).apply { setBackgroundColor(shownColor) },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = goydaPanel(if (selected) COLOR_ORANGE_PALE else COLOR_TOOLBAR, 18)
                setOnClickListener {
                    themePrefs.edit().putString("palette", name).remove("custom_accent_hex").apply()
                    refreshPaletteChrome()
                    showAppearanceSettings()
                }
            }
            row.addView(swatch, LinearLayout.LayoutParams(dp(38), dp(38)))
            val nameText = label(name, 15f, COLOR_DARK).apply { typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT; setPadding(dp(14), 0, 0, 0) }
            row.addView(nameText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(label(if (selected) "✓" else "", 20f, COLOR_ORANGE).apply { typeface = Typeface.DEFAULT_BOLD })
            body.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply { bottomMargin = dp(7) })
        }
        body.addView(settingsCard("Фон экрана плеера", themePrefs.getString("player_surface_hex", "По умолчанию") ?: "По умолчанию", "Отдельный цвет фона экрана воспроизведения") {
            editCustomColor("player_surface_hex", "Фон экрана плеера", COLOR_WHITE) { showAppearanceSettings() }
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Сбросить фон плеера", "Вернуть стандартный фон", "Удаляет только отдельный цвет экрана воспроизведения") {
            themePrefs.edit().remove("player_surface_hex").apply(); showAppearanceSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        val playerBackgroundUri = themePrefs.getString("player_background_image_uri", null)
        body.addView(settingsCard("Фоновое изображение плеера", if (playerBackgroundUri.isNullOrBlank()) "Не выбрано" else "Изображение установлено", "Выбрать изображение из памяти устройства") {
            playerBackgroundImageLauncher.launch(arrayOf("image/*"))
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Убрать изображение фона", "Оставить однотонный фон", "Удалить пользовательскую картинку экрана плеера") {
            themePrefs.edit().remove("player_background_image_uri").apply(); showAppearanceSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        val appBackgroundUri = themePrefs.getString("app_background_image_uri", null)
        body.addView(settingsCard("Общий фон экранов приложения", if (appBackgroundUri.isNullOrBlank()) "Не выбран" else "Изображение установлено", "Фоновое изображение для экранов библиотеки, настроек и разделов приложения") {
            appBackgroundImageLauncher.launch(arrayOf("image/*"))
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Убрать общий фон", "Вернуть стандартное оформление экранов", "Удалить пользовательское фоновое изображение всех разделов") {
            themePrefs.edit().remove("app_background_image_uri").apply(); applyContentBackground(); showAppearanceSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(label("СВОИ ЦВЕТА", 12f, COLOR_ORANGE).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(22), 0, dp(8)) })
        body.addView(settingsCard("Собственный акцент", themePrefs.getString("custom_accent_hex", "Не задан") ?: "Не задан", "Свой цвет кнопок, выделений и индикаторов по HEX-коду") {
            editCustomColor("custom_accent_hex", "Свой акцентный цвет", COLOR_ORANGE) { refreshPaletteChrome(); showAppearanceSettings() }
        }, matchWidth())
        body.addView(settingsCard("Цвет фона приложения", themePrefs.getString("custom_surface_hex", "Автоматический") ?: "Автоматический", "Задать собственный цвет основных поверхностей приложения") {
            editCustomColor("custom_surface_hex", "Свой цвет фона", COLOR_WHITE) { refreshPaletteChrome(); showAppearanceSettings() }
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(settingsCard("Сбросить собственные цвета", "Вернуться к выбранной палитре", "Удаляет только пользовательские HEX-цвета") {
            themePrefs.edit().remove("custom_accent_hex").remove("custom_surface_hex").apply()
            refreshPaletteChrome(); showAppearanceSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(label("КОМПОНОВКА И ЭЛЕМЕНТЫ", 12f, COLOR_ORANGE).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(22), 0, dp(8)) })
        body.addView(settingsCard("Настроить главный экран", "Визуализатор, волна и жесты", "Включай и отключай элементы плеера") { showHomeScreenSettings() }, matchWidth())
        body.addView(settingsCard("Профили оформления", "Сохранение, загрузка, импорт и экспорт", "Переноси собственные темы и параметры между устройствами") { showAppearanceProfiles() }, matchWidth().apply { topMargin = dp(8) })
        body.addView(label("УВЕДОМЛЕНИЯ И ЭКРАН БЛОКИРОВКИ", 12f, COLOR_ORANGE).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(22), 0, dp(8)) })
        body.addView(settingsCard("Управление уведомлениями плеера", "Настройки Android", "Разрешения, звук, отображение и приоритет уведомлений Goyda Player") {
            openNotificationSettings()
        }, matchWidth())
        body.addView(settingsCard("Экран блокировки и медиапанель", "Системные элементы управления", "Настрой отображение медиаплеера и уведомлений на экране блокировки в параметрах Android") {
            openNotificationSettings()
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(label("Выбранная палитра: $paletteName", 13f, COLOR_MUTED).apply { setPadding(dp(2), dp(10), 0, 0) })
        body.addView(label("Пользовательские цвета сохраняются отдельно от палитры. Сброс не затрагивает музыкальную библиотеку и плейлисты.", 12f, COLOR_MUTED).apply { setPadding(dp(2), dp(18), 0, 0) })
    }

    private fun showDuplicateFinder() {
        setActiveDrawerItem(13)
        currentScreen = SCREEN_GROUPS
        activeArtistFilter = null
        toolbarTitle.text = goydaText("Копии музыки")
        contentHost.removeAllViews()

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        body.addView(label("Поиск одинаковых файлов", 22f, COLOR_DARK).apply {
            typeface = Typeface.DEFAULT_BOLD
        })
        body.addView(label(
            "Плеер сравнит файлы по SHA-256. Кнопка автоматического отбора отметит файлы из известных папок сортировщика, только если в той же группе есть экземпляр вне этих папок. Проверь отметки перед удалением. Ничего не удаляется без двух подтверждений.",
            14f, COLOR_MUTED
        ).apply { setPadding(0, dp(8), 0, dp(16)) })

        val progress = label("Проверка ещё не запускалась.", 14f, COLOR_DARK).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBackground(COLOR_TOOLBAR, 16)
        }
        duplicateStatusView = progress
        body.addView(progress, matchWidth())

        val selectedTracks = linkedMapOf<String, Track>()
        val selectionSummary = label("Выбрано файлов: 0 · размер: 0 КБ", 13f, COLOR_DARK).apply {
            setPadding(0, dp(12), 0, dp(5))
        }
        val deleteSelectedButton = Button(this).apply {
            text = "Удалить выбранные копии"
            isAllCaps = false
            isEnabled = false
            setOnClickListener {
                val selected = selectedTracks.values.toList()
                if (selected.isEmpty()) return@setOnClickListener
                if (Build.VERSION.SDK_INT < 30) {
                    progress.text = "Безопасное удаление через системное подтверждение доступно на Android 11 и новее. Ничего не удалено."
                    return@setOnClickListener
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(goydaText("Удалить выбранные файлы?"))
                    .setMessage(goydaText("Будет передано Android на подтверждение: ${selected.size} файлов, ${(selected.sumOf { it.size } / 1024)} КБ. Проверь пути ещё раз. Отменить удаление после подтверждения может быть невозможно."))
                    .setNegativeButton(goydaText("Отмена"), null)
                    .setPositiveButton(goydaText("Продолжить")) { _, _ ->
                        try {
                            val request = MediaStore.createDeleteRequest(contentResolver, selected.map { it.uri })
                            duplicateDeleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                        } catch (e: Exception) {
                            progress.text = "Не удалось запросить удаление: ${e.localizedMessage ?: e.javaClass.simpleName}. Файлы не изменены."
                        }
                    }
                    .show()
            }
        }
        body.addView(selectionSummary, matchWidth())
        body.addView(deleteSelectedButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))

        val results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        val duplicateChecks = mutableListOf<Triple<Int, CheckBox, Track>>()
        val autoSelectButton = Button(this).apply {
            text = "Автоматически отметить вероятные копии"
            isAllCaps = false
            setOnClickListener {
                selectedTracks.clear()
                duplicateChecks.forEach { (_, box, _) -> box.isChecked = false }
                val byGroup = duplicateChecks.groupBy { (groupIndex, _, _) -> groupIndex }
                byGroup.values.forEach { entries ->
                    if (entries.size < 2) return@forEach
                    val originals = entries.filterNot { (_, _, track) -> isKnownSorterPath(track.filePath) }
                    if (originals.isEmpty()) return@forEach
                    entries.filter { (_, _, track) -> isKnownSorterPath(track.filePath) }.forEach { (_, box, _) -> box.isChecked = true }
                }
                progress.text = "Автоматически отмечены вероятные копии. Проверь список: ничего не удалено."
            }
        }
        val clearSelectionButton = Button(this).apply {
            text = "Снять все отметки"
            isAllCaps = false
            setOnClickListener {
                duplicateChecks.forEach { (_, box, _) -> box.isChecked = false }
                progress.text = "Все отметки сняты. Файлы не изменены."
            }
        }
        body.addView(autoSelectButton, matchWidth())
        body.addView(clearSelectionButton, matchWidth())
        body.addView(results, matchWidth())

        val startButton = Button(this)
        startButton.apply {
            text = "Проверить копии"
            isAllCaps = false
            setOnClickListener {
                val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
                if (ContextCompat.checkSelfPermission(this@MainActivity, permission) != PackageManager.PERMISSION_GRANTED) {
                    permissionLauncher.launch(permission)
                    return@setOnClickListener
                }
                if (scanInProgress) {
                    progress.text = "Сначала дождись завершения сканирования библиотеки."
                    return@setOnClickListener
                }
                isEnabled = false
                results.removeAllViews()
                selectedTracks.clear()
                duplicateChecks.clear()
                selectionSummary.text = "Выбрано файлов: 0 · размер: 0 КБ"
                deleteSelectedButton.isEnabled = false
                progress.text = "Получаю список музыкальных файлов…"
                scanExecutor.execute {
                    try {
                        val candidates = queryMusicFiles()
                        val possibleGroups = candidates.groupBy { it.size }.values.filter { it.size > 1 }
                        val duplicates = mutableListOf<List<Track>>()
                        var checked = 0
                        val total = possibleGroups.sumOf { it.size }
                        for (sizeGroup in possibleGroups) {
                            val byHash = sizeGroup.mapNotNull { track ->
                                val hash = sha256(track.uri)
                                checked++
                                if (checked % 5 == 0 || checked == total) {
                                    val count = checked
                                    runOnUiThread {
                                        if (!isFinishing && !isDestroyed) progress.text = "Проверено файлов: $count из $total…"
                                    }
                                }
                                if (hash == null) null else hash to track
                            }.groupBy({ it.first }, { it.second })
                            byHash.values.filterTo(duplicates) { it.size > 1 }
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            startButton.isEnabled = true
                            val duplicateFiles = duplicates.sumOf { it.size }
                            val extraCopies = duplicates.sumOf { it.size - 1 }
                            progress.text = if (duplicates.isEmpty()) {
                                "Готово. Точных копий не найдено. Проверено файлов-кандидатов: $checked."
                            } else {
                                "Готово. Групп одинаковых файлов: ${duplicates.size}; файлов в группах: $duplicateFiles; лишних копий сверх одного экземпляра: $extraCopies. Ничего не удалено."
                            }
                            duplicates.forEachIndexed { index, group ->
                                val heading = label("${index + 1}. ${group.first().title}", 16f, COLOR_DARK).apply {
                                    typeface = Typeface.DEFAULT_BOLD
                                    setPadding(0, dp(14), 0, dp(5))
                                }
                                results.addView(heading, matchWidth())
                                group.forEach { track ->
                                    val location = track.folderName.ifBlank { "Папка не определена" }
                                    val fullPath = track.filePath.ifBlank { "Путь недоступен в MediaStore" }
                                    val pathLower = fullPath.lowercase(Locale.ROOT)
                                    val sorterFolder = when {
                                        "aimp_по_исполнителям" in pathLower -> "Похоже на папку сортировщика: по исполнителям"
                                        "aimp_сортировка_3песни" in pathLower -> "Похоже на папку сортировщика: 3+ песни"
                                        "музыкальная сортировка" in pathLower -> "Похоже на папку сортировщика"
                                        else -> "Расположение файла"
                                    }
                                    val card = LinearLayout(this@MainActivity).apply {
                                        orientation = LinearLayout.VERTICAL
                                        setPadding(dp(10), dp(7), dp(10), dp(9))
                                        background = roundedBackground(COLOR_TOOLBAR, 12)
                                    }
                                    val check = CheckBox(this@MainActivity).apply {
                                        text = "Выбрать для удаления"
                                        textSize = 13f
                                    }
                                    duplicateChecks.add(Triple(index, check, track))
                                    check.setOnCheckedChangeListener { _, checked ->
                                        val key = track.uri.toString()
                                        if (checked) selectedTracks[key] = track else selectedTracks.remove(key)
                                        val selectedSize = selectedTracks.values.sumOf { it.size }
                                        selectionSummary.text = "Выбрано файлов: ${selectedTracks.size} · размер: ${selectedSize / 1024} КБ"
                                        deleteSelectedButton.isEnabled = selectedTracks.isNotEmpty()
                                    }
                                    card.addView(check)
                                    val details = label("$location · ${track.artist} · ${track.size / 1024} КБ\n$sorterFolder\nПуть: $fullPath", 13f, COLOR_MUTED).apply {
                                        setTextIsSelectable(true)
                                    }
                                    card.addView(details, matchWidth())
                                    results.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                        bottomMargin = dp(6)
                                    })
                                }
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                startButton.isEnabled = true
                                progress.text = "Не удалось проверить файлы: ${e.localizedMessage ?: e.javaClass.simpleName}"
                            }
                        }
                    }
                }
            }
        }
        body.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply {
            topMargin = dp(14)
        })
    }

    private fun isKnownSorterPath(path: String): Boolean {
        val value = path.lowercase(Locale.ROOT)
        return listOf("aimp_по_исполнителям", "aimp_сортировка_3песни", "музыкальная сортировка").any { it in value }
    }

    private fun settingsCard(title: String, value: String, subtitle: String, action: () -> Unit): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = goydaPanel(COLOR_TOOLBAR, 22)
            elevation = dp(1).toFloat()
            setOnClickListener { action() }
        }
        card.addView(label(title, 16f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        card.addView(label(value, 14f, COLOR_ORANGE_DARK).apply { setPadding(0, dp(5), 0, dp(3)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
        card.addView(label(subtitle, 12f, COLOR_MUTED))
        return card
    }

    private var playerEqualizerCard: View? = null

    private fun showPlayerScreen() {
        setActiveDrawerItem(0)
        currentScreen = SCREEN_PLAYER
        activeArtistFilter = null
        toolbarTitle.text = goydaText("Goyda Player")
        contentHost.removeAllViews()

        val playerSurface = try { Color.parseColor(themePrefs.getString("player_surface_hex", "") ?: "") } catch (_: Exception) { COLOR_WHITE }
        val scroll = ScrollView(this).apply { isFillViewport = true; setBackgroundColor(playerSurface) }
        val backgroundUri = themePrefs.getString("player_background_image_uri", null)
        if (!backgroundUri.isNullOrBlank()) try {
            contentResolver.openInputStream(Uri.parse(backgroundUri))?.use { input ->
                val bitmap = BitmapFactory.decodeStream(input)
                if (bitmap != null) {
                    val drawable = android.graphics.drawable.BitmapDrawable(resources, bitmap).apply {
                        alpha = 105
                        gravity = Gravity.FILL
                    }
                    scroll.background = drawable
                }
            }
        } catch (_: Exception) { themePrefs.edit().remove("player_background_image_uri").apply() }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(24), dp(16), dp(24), dp(24))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        coverImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackground(roundedBackground(COLOR_ART_PLACEHOLDER, 28))
            clipToOutline = true
            setImageResource(android.R.drawable.ic_media_play)
            setPadding(dp(72), dp(72), dp(72), dp(72))
        }
        val coverFrame = FrameLayout(this).apply {
            addView(coverImage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            background = goydaPanel(COLOR_ART_PLACEHOLDER, 32)
            clipToOutline = true
            elevation = dp(7).toFloat()
            var downX = 0f
            var downY = 0f
            var longPressTriggered = false
            val longPressHandler = Handler(Looper.getMainLooper())
            val longPressAction = Runnable {
                longPressTriggered = true
                showGoydaEasterEgg("cover_long_press")
            }
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        longPressTriggered = false
                        longPressHandler.removeCallbacks(longPressAction)
                        longPressHandler.postDelayed(longPressAction, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.abs(event.x - downX) > dp(12) || kotlin.math.abs(event.y - downY) > dp(12)) {
                            longPressHandler.removeCallbacks(longPressAction)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        longPressHandler.removeCallbacks(longPressAction)
                        if (!longPressTriggered && homeOption("gestures", true)) {
                            val dx = event.x - downX
                            val dy = event.y - downY
                            if (kotlin.math.abs(dx) > dp(48) && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                                performCoverGesture(if (dx < 0) "gesture_left" else "gesture_right")
                            } else if (kotlin.math.abs(dy) > dp(48) && kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                                performCoverGesture(if (dy < 0) "gesture_up" else "gesture_down")
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        longPressHandler.removeCallbacks(longPressAction)
                        true
                    }
                    else -> true
                }
            }
        }
        body.addView(label("ГОЙДА В ЭФИРЕ", 11f, COLOR_ORANGE_DARK).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.20f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)))
        playerCoverFrame = coverFrame
        coverFrame.visibility = if (homeOption("cover", true)) View.VISIBLE else View.GONE
        coverFrame.isClickable = true
        body.addView(coverFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(homePrefs.getInt("player_cover_size", 292).coerceIn(180, 420))).apply {
            leftMargin = dp(2); rightMargin = dp(2); topMargin = dp(4); bottomMargin = dp(24)
        })

        nowPlaying = label("Ничего не воспроизводится", 24f, COLOR_DARK).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            letterSpacing = -0.025f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        body.addView(nowPlaying, matchWidth())
        artistPlaying = label("Выбери песню из плейлиста", 15f, COLOR_MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(10))
        }
        artistPlaying.visibility = if (homeOption("artist_line", true)) View.VISIBLE else View.GONE
        body.addView(artistPlaying, matchWidth())

        trackSubline = label("", 12f, COLOR_MUTED).apply { gravity = Gravity.CENTER }
        trackSubline.visibility = if (homeOption("album_line", true)) View.VISIBLE else View.GONE
        body.addView(trackSubline, matchWidth())

        waveformView = WaveformView(this).apply {
            activeColor = COLOR_ORANGE
            activeColors = null
            inactiveColor = COLOR_DIVIDER
            onSeek = { fraction ->
                val duration = controller?.duration ?: 0L
                if (duration > 0) controller?.seekTo((duration * fraction).toLong())
            }
        }
        waveformView.visibility = if (homeOption("waveform", true)) View.VISIBLE else View.GONE
        body.addView(waveformView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
            topMargin = dp(10)
        })
        audioVisualizerView = AudioVisualizerView(this).apply { paletteColors = null }
        audioVisualizerView?.visibility = if (homeOption("visualizer", true)) View.VISIBLE else View.GONE
        body.addView(audioVisualizerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
            topMargin = dp(5)
        })
        attachAudioVisualizer()
        val times = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        currentTime = label("0:00", 12f, COLOR_MUTED)
        totalTime = label("0:00", 12f, COLOR_MUTED)
        times.addView(currentTime, LinearLayout.LayoutParams(0, dp(24), 1f))
        times.addView(totalTime, LinearLayout.LayoutParams(0, dp(24), 1f).apply { gravity = Gravity.END })
        body.addView(times, matchWidth())

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = goydaPanel(COLOR_TOOLBAR, 30)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            clipChildren = false
            clipToPadding = false
        }
        shuffleButton = control("⤨", 24f) {
            toggleShuffleMode()
        }
        shuffleButton.visibility = if (homeOption("shuffle_button", true)) View.VISIBLE else View.GONE
        val previousControl = control("|◀", 25f) { controller?.seekToPreviousMediaItem(); updateNowPlaying() }.apply {
            visibility = if (homeOption("previous_button", true)) View.VISIBLE else View.GONE
        }
        playPauseButton = control("▶", 32f) {
            controller?.let { if (it.isPlaying) it.pause() else it.play(); updateNowPlaying() }
        }
        val nextControl = control("▶|", 25f) { controller?.seekToNextMediaItem(); updateNowPlaying() }.apply {
            visibility = if (homeOption("next_button", true)) View.VISIBLE else View.GONE
        }
        repeatButton = control("↻", 25f) {
            controller?.let { player ->
                player.repeatMode = when (player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
                updateRepeatButton()
            }
        }
        repeatButton.visibility = if (homeOption("repeat_button", true)) View.VISIBLE else View.GONE
        val controlViews = mapOf("shuffle" to shuffleButton, "previous" to previousControl, "play" to playPauseButton, "next" to nextControl, "repeat" to repeatButton)
        val controlOrder = (homePrefs.getString("player_controls_order", "shuffle,previous,play,next,repeat") ?: "shuffle,previous,play,next,repeat")
            .split(",").filter { it in controlViews }.distinct().toMutableList()
        listOf("shuffle", "previous", "play", "next", "repeat").forEach { if (it !in controlOrder) controlOrder.add(it) }
        controlOrder.forEach { key ->
            val view = controlViews[key] ?: return@forEach
            controls.addView(view, if (key == "play") LinearLayout.LayoutParams(0, dp(56), 1.25f).apply { leftMargin = dp(2); rightMargin = dp(2) } else weightParams())
        }
        body.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76)).apply {
            topMargin = dp(18); bottomMargin = dp(18)
        })
        val equalizerPanel = buildPlayerEqualizerPanel()
        playerEqualizerCard = equalizerPanel
        body.addView(equalizerPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(14)
        })

        val lyricsButton = Button(this).apply {
            text = "♫  Текст песни"
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE_PALE)
            setTextColor(COLOR_ORANGE_DARK)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minHeight = dp(52)
            background = goydaPanel(COLOR_ORANGE_PALE, 20)
            elevation = dp(1).toFloat()
            setOnClickListener { showLyricsScreen() }
        }
        body.addView(lyricsButton, matchWidth())

        val bottomInfo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        status = label("Готов к разгону", 12f, COLOR_MUTED)
        bottomInfo.addView(status, LinearLayout.LayoutParams(0, dp(32), 1f))
        bottomInfo.addView(label("x${String.format(Locale.US, "%.2f", speed)}", 12f, COLOR_MUTED))
        body.addView(bottomInfo, matchWidth())

        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(COLOR_WHITE)
            elevation = dp(1).toFloat()
        }
        addBottomNavigation(bottomNav, "player")
        contentHost.addView(bottomNav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)))
        lastArtworkUri = null
        updateNowPlaying()
        updateRepeatButton()
    }

    private fun toolbarTitleOrPlaylistIsFavorites(): Boolean = requestedPlaylistTitle == "Избранное"

    private fun openPlaylistScreen(focusSearch: Boolean) {
        setActiveDrawerItem(when {
            activeCustomPlaylistName != null || activeAutoPlaylistName != null -> 11
            showingBookmarks -> 7
            toolbarTitleOrPlaylistIsFavorites() -> 8
            else -> requestedDrawerIndex
        })
        currentScreen = SCREEN_PLAYLIST
        toolbarTitle.text = requestedPlaylistTitle
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(COLOR_WHITE) }
        contentHost.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = goydaPanel(COLOR_TOOLBAR, 22)
            elevation = dp(1).toFloat()
        }
        val titleBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBlock.addView(label("${requestedPlaylistTitle}  →", 18f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        val displayedCount = when {
            activeCustomPlaylistName != null -> {
                val uris = activeCustomPlaylistName?.let { customPlaylists[it] }.orEmpty().toSet()
                tracks.count { uris.contains(it.uri.toString()) }
            }
            activeAutoPlaylistName != null -> {
                val uris = activeAutoPlaylistName?.let { autoPlaylists[it] }.orEmpty().toSet()
                tracks.count { uris.contains(it.uri.toString()) }
            }
            else -> displayedTracksOverride?.size ?: tracks.size
        }
        titleBlock.addView(label("$displayedCount треков", 12f, COLOR_MUTED))
        heading.addView(titleBlock, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        heading.addView(label("⇅", 22f, COLOR_ORANGE).apply {
            gravity = Gravity.CENTER
            contentDescription = "Сортировка библиотеки"
            setOnClickListener { showSortOptions() }
        }, LinearLayout.LayoutParams(dp(42), dp(44)))
        heading.addView(label("⋮", 25f, COLOR_DARK).apply { gravity = Gravity.CENTER; setOnClickListener { showPlaylistOptions() } }, LinearLayout.LayoutParams(dp(40), dp(44)))
        body.addView(heading, matchWidth())

        searchField = EditText(this).apply {
            hint = goydaText("Поиск по плейлисту")
            isSingleLine = true
            textSize = 14f
            setTextColor(COLOR_DARK)
            setHintTextColor(COLOR_MUTED)
            setPadding(dp(18), 0, dp(18), 0)
            background = goydaPanel(COLOR_SEARCH, 24)
        }
        body.addView(searchField, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
            leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(6)
        })
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderTrackList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        list = ListView(this).apply {
            divider = null
            dividerHeight = 0
            cacheColorHint = Color.TRANSPARENT
            setBackgroundColor(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(12))
            isVerticalScrollBarEnabled = true
        }
        trackListAdapter = object : BaseAdapter() {
            override fun getCount(): Int = if (visibleTrackItems.isEmpty()) 1 else visibleTrackItems.size
            override fun getItem(position: Int): Track? = visibleTrackItems.getOrNull(position)
            override fun getItemId(position: Int): Long = getItem(position)?.uri?.toString()?.hashCode()?.toLong() ?: Long.MIN_VALUE

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val track = getItem(position)
                if (track == null) {
                    val empty = if (convertView is TextView) convertView else label("", 14f, COLOR_MUTED)
                    empty.text = emptyTrackListMessage
                    empty.setPadding(dp(18), dp(20), dp(18), dp(20))
                    empty.setOnClickListener(null)
                    return empty
                }

                val holder = (convertView?.tag as? TrackRowHolder) ?: run {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(14), dp(13), dp(10), dp(13))
                    }
                    val number = label("", 13f, COLOR_MUTED).apply { gravity = Gravity.CENTER }
                    row.addView(number, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))

                    val textBlock = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                    val titleLine = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val title = label("", 16f, COLOR_DARK).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    titleLine.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val favorite = label("♥", 13f, COLOR_ORANGE_DARK).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "В избранном"
                        setPadding(dp(4), 0, dp(2), 0)
                    }
                    val bookmark = label("▣", 13f, COLOR_ORANGE).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "Есть музыкальные закладки"
                        setPadding(dp(3), 0, dp(2), 0)
                    }
                    val playing = label("▶", 11f, COLOR_ORANGE_DARK).apply {
                        gravity = Gravity.CENTER
                        contentDescription = "Сейчас воспроизводится"
                        setPadding(dp(3), 0, dp(2), 0)
                    }
                    titleLine.addView(favorite)
                    titleLine.addView(bookmark)
                    titleLine.addView(playing)
                    textBlock.addView(titleLine, matchWidth())
                    val artist = label("", 13f, COLOR_MUTED).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    textBlock.addView(artist, matchWidth())
                    row.addView(textBlock, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val menu = label("⋮", 23f, COLOR_DARK).apply { gravity = Gravity.CENTER }
                    row.addView(menu, LinearLayout.LayoutParams(dp(34), dp(42)))
                    val created = TrackRowHolder(row, number, title, artist, favorite, bookmark, playing, menu)
                    row.tag = created
                    created
                }

                val trackKey = track.uri.toString()
                val selected = controller?.currentMediaItem?.localConfiguration?.uri == track.uri &&
                    (controller?.currentMediaItem?.clippingConfiguration?.startPositionMs ?: 0L) == track.cueStartMs
                holder.root.background = goydaPanel(if (selected) COLOR_ORANGE_PALE else COLOR_TOOLBAR, 18)
                holder.number.text = "${position + 1}."
                holder.number.setTextColor(if (selected) COLOR_ORANGE_DARK else COLOR_MUTED)
                holder.title.text = track.title
                holder.title.setTextColor(if (selected) COLOR_ORANGE_DARK else COLOR_DARK)
                holder.artist.text = "${track.artist}${if (track.album.isNotBlank()) "  ·  ${track.album}" else ""}"
                holder.favorite.setTextColor(COLOR_ACCENT_TERTIARY)
                holder.bookmark.setTextColor(COLOR_ACCENT_SECONDARY)
                holder.playing.setTextColor(COLOR_ACCENT_TERTIARY)
                holder.menu.setTextColor(COLOR_ACCENT_SECONDARY)
                holder.favorite.visibility = if (favoriteUris.contains(trackKey)) View.VISIBLE else View.GONE
                holder.bookmark.visibility = if (bookmarkPositions.containsKey(trackKey) || bookmarkMarks[trackKey]?.isNotEmpty() == true) View.VISIBLE else View.GONE
                holder.playing.visibility = if (selected) View.VISIBLE else View.GONE

                holder.root.setOnClickListener {
                    if (showingBookmarks && (bookmarkMarks[trackKey]?.size ?: 0) > 1) {
                        showTrackBookmarks(track)
                    } else {
                        // Start playback from the exact list order currently shown on screen.
                        // This makes Next/Previous follow the selected sort and active filters.
                        playTrackList(visibleTrackItems.toList(), track)
                        if (showingBookmarks) controller?.seekTo(bookmarkPositions[trackKey] ?: 0L)
                    }
                }
                holder.menu.setOnClickListener { showTrackOptions(track) }
                return holder.root
            }
        }
        list.adapter = trackListAdapter
        body.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        scanButton = styleGoydaButton(Button(this), true).apply {
            text = goydaText("Сканировать новые песни")
            setOnClickListener { scanMusic() }
        }
        body.addView(scanButton, matchWidth())
        val bottomNav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(12), dp(6), dp(12), dp(6)); background = goydaPanel(COLOR_TOOLBAR, 24); elevation = dp(1).toFloat() }
        addBottomNavigation(bottomNav, "playlist")
        contentHost.addView(bottomNav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68)))
        renderTrackList()
        if (focusSearch) {
            searchField.requestFocus()
            searchField.post { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(searchField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
        }
    }

    private fun showSortOptions() {
        val labels = arrayOf(
            "Название", "Исполнитель", "Альбом", "Дата добавления",
            "Дата изменения", "Длительность", "Год выпуска"
        )
        val keys = arrayOf("title", "artist", "album", "dateAdded", "dateModified", "duration", "year")
        val current = keys.indexOf(sortField).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(goydaText("Сортировка"))
            .setSingleChoiceItems(labels, current) { dialog, which ->
                sortField = keys[which]
                dialog.dismiss()
                showSortDirectionDialog()
            }
            .setNeutralButton(if (sortDescending) "Сейчас: по убыванию" else "Сейчас: по возрастанию") { _, _ ->
                sortDescending = !sortDescending
                renderTrackList()
            }
            .setNegativeButton(goydaText("Готово"), null)
            .show()
    }

    private fun showSortDirectionDialog() {
        AlertDialog.Builder(this)
            .setTitle(goydaText("Порядок сортировки"))
            .setSingleChoiceItems(arrayOf("По возрастанию", "По убыванию"), if (sortDescending) 1 else 0) { dialog, which ->
                sortDescending = which == 1
                dialog.dismiss()
                renderTrackList()
            }
            .setNegativeButton(goydaText("Отмена"), null)
            .show()
    }

    /**
     * Сравнение текстовых полей без искусственного приоритета букв,
     * цифр или спецсимволов. Порядок задаётся только выбранным полем и направлением.
     */
    private fun compareLibraryText(left: String, right: String): Int =
        left.trim().compareTo(right.trim(), ignoreCase = true)

    private fun sortedTracks(source: List<Track>): List<Track> {
        // MediaStore.DATE_ADDED is Unix time in SECONDS. Some providers can
        // return 0 for older indexed files; fall back to DATE_MODIFIED for those
        // entries so they do not get incorrectly pinned to the very bottom.
        val comparator: Comparator<Track> = when (sortField) {
            "artist" -> Comparator { left, right ->
                compareLibraryText(left.artist, right.artist).takeIf { it != 0 }
                    ?: compareLibraryText(left.title, right.title)
            }
            "album" -> Comparator { left, right ->
                compareLibraryText(left.album, right.album).takeIf { it != 0 }
                    ?: compareLibraryText(left.title, right.title)
            }
            "dateAdded" -> compareBy<Track> { it.dateAdded.takeIf { value -> value > 0L } ?: it.dateModified }
                .thenBy { it.dateModified }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            "dateModified" -> compareBy<Track> { it.dateModified }
                .thenBy { it.dateAdded }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            "duration" -> compareBy<Track> { it.durationMs }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            "year" -> compareBy<Track> { it.year }
                .thenBy { it.title.lowercase(Locale.ROOT) }
            else -> Comparator { left, right -> compareLibraryText(left.title, right.title) }
        }
        // The selected direction applies to EVERY sort type, including text.
        return source.sortedWith(if (sortDescending) comparator.reversed() else comparator)
    }

    private fun weightParams() = LinearLayout.LayoutParams(0, dp(52), 1f)

    private fun control(textValue: String, size: Float, action: () -> Unit): TextView = TextView(this).apply {
        text = goydaText(textValue)
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(COLOR_DARK)
        setOnClickListener { action() }
        isClickable = true
        isFocusable = true
        background = goydaPanel(COLOR_TOOLBAR, 50)
        if (textValue == "▶" || textValue == "Ⅱ") {
            textSize = size + 5f
            background = goydaPanel(COLOR_ORANGE, 50)
            setTextColor(COLOR_ON_ACCENT)
            elevation = dp(3).toFloat()
        }
        contentDescription = when (textValue) {
            "|◀" -> "Предыдущий трек"
            "▶|" -> "Следующий трек"
            "▶", "Ⅱ" -> "ПОГНАЛИ! Воспроизвести или поставить на паузу"
            "↻", "↻¹", "↻̸" -> "Режим повтора"
            "⤨" -> "Гойда-микс"
            else -> textValue
        }
    }

    private fun navButton(textValue: String, selected: Boolean, action: () -> Unit): TextView = TextView(this).apply {
        val isPlayer = textValue.contains("ПЛЕЕР")
        val isPlaylist = textValue.contains("ПЛЕЙЛИСТ")
        text = when {
            isPlayer -> "⌂\n${goydaText("Главная")}"
            isPlaylist -> "☷\n${goydaText("Библиотека")}"
            else -> goydaText(textValue.lowercase(Locale.getDefault()).replaceFirstChar { it.titlecase(Locale.getDefault()) })
        }
        textSize = 12f
        gravity = Gravity.CENTER
        typeface = if (selected) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
        setTextColor(if (selected) COLOR_ORANGE_DARK else COLOR_MUTED)
        setPadding(dp(18), dp(3), dp(18), dp(3))
        background = if (selected) goydaPanel(COLOR_ORANGE_PALE, 18) else roundedBackground(Color.TRANSPARENT, 18)
        minHeight = dp(56)
        setOnClickListener { action() }
        isClickable = true
        isFocusable = true
        contentDescription = text.toString().replace("\n", " ")
    }

    // Visual identity refresh 0.8.6: shared lavender-aware surfaces and controls.
    // Фирменные поверхности Goyda без смены выбранной палитры.
    private fun goydaPanel(color: Int = COLOR_TOOLBAR, radius: Int = 24): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), COLOR_DIVIDER)
        }

    /**
     * Applies the shared Goyda visual language to every non-player tab:
     * consistent page gutters, transparent scroll surfaces and matching accent
     * treatment for interactive controls. The player keeps its own composition.
     */
    private fun applyUnifiedTabStyle(root: View) {
        // Переводим точные системные подписи во всём дереве экрана.
        // Имена исполнителей, альбомов и пользовательские названия не меняются,
        // поскольку отсутствуют в словаре локализации.
        fun translateTree(view: View) {
            when (view) {
                is TextView -> view.text = goydaText(view.text?.toString().orEmpty())
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) translateTree(view.getChildAt(index))
            }
        }
        translateTree(root)
        if (currentScreen == SCREEN_PLAYER) return

        fun styleTree(view: View) {
            when (view) {
                is Button -> styleGoydaButton(view)
                is Switch -> {
                    val accent = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                    view.thumbTintList = accent
                    view.trackTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE_PALE)
                    view.setTextColor(COLOR_DARK)
                    view.textSize = 14f
                }
                is SeekBar -> {
                    val accent = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                    view.progressTintList = accent
                    view.thumbTintList = accent
                }
                is ScrollView -> {
                    view.setBackgroundColor(Color.TRANSPARENT)
                    view.isFillViewport = true
                }
                is LinearLayout -> {
                    if (view.isClickable && view.childCount > 0) {
                        view.background = goydaPanel(COLOR_TOOLBAR, 20)
                        view.elevation = dp(1).toFloat()
                        (view.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                            if (params.bottomMargin < dp(6)) params.bottomMargin = dp(8)
                            view.layoutParams = params
                        }
                    }
                    for (index in 0 until view.childCount) styleTree(view.getChildAt(index))
                }
                is ViewGroup -> {
                    for (index in 0 until view.childCount) styleTree(view.getChildAt(index))
                }
            }
        }

        when (root) {
            is ScrollView -> {
                root.setBackgroundColor(Color.TRANSPARENT)
                root.isFillViewport = true
                val page = root.getChildAt(0)
                if (page is LinearLayout && page.orientation == LinearLayout.VERTICAL) {
                    page.setPadding(dp(20), dp(18), dp(20), dp(28))
                }
            }
            is LinearLayout -> {
                if (root.orientation == LinearLayout.VERTICAL) {
                    root.setPadding(dp(20), dp(18), dp(20), dp(28))
                }
            }
        }
        styleTree(root)
    }

    private fun styleGoydaButton(button: Button, filled: Boolean = false): Button = button.apply {
        isAllCaps = false
        minHeight = dp(48)
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        backgroundTintList = null
        background = goydaPanel(if (filled) COLOR_ORANGE else COLOR_ORANGE_PALE, 16)
        setTextColor(if (filled) COLOR_ON_ACCENT else COLOR_ORANGE_DARK)
        elevation = dp(1).toFloat()
        stateListAnimator = null
    }

    private fun roundedBackground(color: Int, radius: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

    private fun showPlaylistOptions() {
        val activeName = activeCustomPlaylistName
        val options = when {
            activeAutoPlaylistName != null -> arrayOf("Гойда-микс", "Повтор плейлиста", "Массовое редактирование тегов")
            activeName != null -> arrayOf("Гойда-микс", "Повтор плейлиста", "Добавить песни", "Переименовать подборку", "Удалить плейлист", "Массовое редактирование тегов")
            else -> arrayOf("Гойда-микс", "Повтор плейлиста", "Сканировать новые песни", "Информация о песне", "Массовое редактирование тегов")
        }
        AlertDialog.Builder(this).setItems(options.map { goydaText(it) }.toTypedArray()) { _, which ->
            when (which) {
                0 -> toggleShuffleMode()
                1 -> {
                    controller?.let { it.repeatMode = if (it.repeatMode == Player.REPEAT_MODE_ALL) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ALL }
                    updateRepeatButton()
                }
                2 -> when {
                    activeName != null -> showAddTracksToPlaylist(activeName)
                    activeAutoPlaylistName != null -> showBulkTagEditor(currentVisibleTracks())
                    else -> scanMusic()
                }
                3 -> if (activeName != null) renameCustomPlaylist(activeName) else showTrackDialog()
                4 -> if (activeName != null) deleteCustomPlaylist(activeName) else if (activeAutoPlaylistName == null) showBulkTagEditor(currentVisibleTracks())
                5 -> showBulkTagEditor(currentVisibleTracks())
            }
        }.show()
    }

    private fun currentVisibleTracks(): List<Track> {
        val source = when {
            activeCustomPlaylistName != null -> {
                val ids = customPlaylists[activeCustomPlaylistName].orEmpty().toSet()
                tracks.filter { ids.contains(it.uri.toString()) }
            }
            activeAutoPlaylistName != null -> {
                val ids = autoPlaylists[activeAutoPlaylistName].orEmpty().toSet()
                tracks.filter { ids.contains(it.uri.toString()) }
            }
            else -> displayedTracksOverride ?: tracks
        }
        return source.filterNot { blacklistedUris.contains(it.uri.toString()) }
    }

    private fun showBulkTagEditor(targets: List<Track>) {
        if (targets.isEmpty()) {
            status.text = "Нет треков для редактирования."
            return
        }
        showTagEditor(targets, null)
    }

    private fun showTagEditor(targets: List<Track>, single: Track?) {
        val bulk = single == null
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        fun field(hintText: String, value: String = ""): EditText = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            setText(value)
            textSize = 16f
        }.also { panel.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54))) }
        val titleField = field(if (bulk) "Название (оставь пустым — без изменений)" else "Название", single?.title.orEmpty())
        val artistField = field(if (bulk) "Исполнитель (оставь пустым — без изменений)" else "Исполнитель", single?.artist.orEmpty())
        val albumField = field(if (bulk) "Альбом (оставь пустым — без изменений)" else "Альбом", single?.album.orEmpty())
        val yearField = field(if (bulk) "Год (оставь пустым — без изменений)" else "Год", single?.year?.takeIf { it > 0 }?.toString().orEmpty()).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        if (bulk) panel.addView(label("Будут изменены ${targets.size} треков. Пустые поля останутся без изменений.", 12f, COLOR_MUTED))
        AlertDialog.Builder(this)
            .setTitle(if (bulk) "Массовое редактирование тегов" else "Редактор тегов")
            .setView(panel)
            .setNegativeButton(goydaText("Отмена"), null)
            .setPositiveButton(goydaText("Сохранить"), null)
            .show().apply {
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val values = ContentValues()
                    fun add(column: String, text: String) {
                        val v = text.trim()
                        if (!bulk || v.isNotEmpty()) values.put(column, v)
                    }
                    add(MediaStore.Audio.Media.TITLE, titleField.text.toString())
                    add(MediaStore.Audio.Media.ARTIST, artistField.text.toString())
                    add(MediaStore.Audio.Media.ALBUM, albumField.text.toString())
                    val yearText = yearField.text.toString().trim()
                    if (!bulk || yearText.isNotEmpty()) {
                        if (yearText.isNotEmpty() && yearText.toIntOrNull() == null) {
                            yearField.error = "Введи корректный год"
                            return@setOnClickListener
                        }
                        if (yearText.isEmpty()) values.put(MediaStore.Audio.Media.YEAR, 0)
                        else values.put(MediaStore.Audio.Media.YEAR, yearText.toInt())
                    }
                    if (values.size() == 0) {
                        dismiss()
                        return@setOnClickListener
                    }
                    dismiss()
                    requestTagWrite(targets.map { it.uri }, values)
                }
            }
    }

    private fun requestTagWrite(uris: List<Uri>, values: ContentValues) {
        pendingTagUris = uris.distinct()
        pendingTagValues = values
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val request = MediaStore.createWriteRequest(contentResolver, pendingTagUris)
                tagWriteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } else {
                applyPendingTagChanges()
            }
        } catch (e: Exception) {
            pendingTagUris = emptyList()
            pendingTagValues = null
            status.text = "Не удалось запросить доступ к изменению тегов: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun applyPendingTagChanges() {
        val uris = pendingTagUris
        val values = pendingTagValues
        pendingTagUris = emptyList()
        pendingTagValues = null
        if (values == null || uris.isEmpty()) return
        var changed = 0
        var failed = 0
        uris.forEach { uri ->
            try {
                if (contentResolver.update(uri, values, null, null) > 0) changed++ else failed++
            } catch (_: Exception) { failed++ }
        }
        status.text = "Теги обновлены в медиатеке: $changed · ошибок: $failed. Записываю в файлы…"
        val yearValue: Int? = values.getAsInteger(MediaStore.Audio.Media.YEAR)
        val edit = TagEdit(
            values.getAsString(MediaStore.Audio.Media.TITLE),
            values.getAsString(MediaStore.Audio.Media.ARTIST),
            values.getAsString(MediaStore.Audio.Media.ALBUM),
            yearValue
        )
        val extensions = uris.map { u -> u to tracks.firstOrNull { it.uri == u }?.filePath?.substringAfterLast('.', "").orEmpty() }
        artworkExecutor.execute {
            var written = 0
            var skipped = 0
            extensions.forEach { (u, ext) ->
                if (TagFileWriter.write(contentResolver, u, ext, edit)) written++ else skipped++
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::status.isInitialized) {
                    status.text = "Теги: медиатека $changed · записано в файлы $written · только в медиатеке $skipped. Обновляю библиотеку…"
                    scanMusic()
                }
            }
        }
    }

    private fun saveCustomPlaylists() {
        val json = JSONObject()
        customPlaylists.forEach { (name, uris) -> json.put(name, JSONArray(uris)) }
        getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit().putString(CUSTOM_PLAYLISTS_KEY, json.toString()).apply()
    }

    private fun loadCustomPlaylists() {
        customPlaylists.clear()
        val raw = getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).getString(CUSTOM_PLAYLISTS_KEY, null) ?: return
        try {
            val json = JSONObject(raw)
            json.keys().forEach { name ->
                val values = json.optJSONArray(name) ?: JSONArray()
                val uris = mutableListOf<String>()
                for (i in 0 until values.length()) uris.add(values.optString(i))
                customPlaylists[name] = uris
            }
        } catch (_: Exception) { customPlaylists.clear() }
    }

    private fun showCustomPlaylists() {
        requestedDrawerIndex = 11
        setActiveDrawerItem(11)
        val autoNames = autoPlaylists.keys.sortedBy { it.lowercase(Locale.getDefault()) }
        val customNames = customPlaylists.keys.sortedBy { it.lowercase(Locale.getDefault()) }
        val entries = mutableListOf<Pair<String, Boolean>>()
        autoNames.forEach { entries.add(it to true) }
        customNames.forEach { entries.add(it to false) }
        val labels = entries.map { (name, isAuto) ->
            if (isAuto) "📁  $name  ·  автоматически" else "♫  $name  ·  мой плейлист"
        }.toMutableList().apply { add("＋  Создать плейлист") }
        AlertDialog.Builder(this).setTitle(goydaText("Плейлисты исполнителей и мои")).setItems(labels.toTypedArray()) { _, which ->
            if (which == labels.lastIndex) {
                createCustomPlaylist()
            } else {
                val (name, isAuto) = entries[which]
                activeCustomPlaylistName = if (isAuto) null else name
                activeAutoPlaylistName = if (isAuto) name else null
                requestedPlaylistTitle = name
                displayedTracksOverride = null
                showingBookmarks = false
                activeArtistFilter = null
                openPlaylistScreen(false)
            }
        }.setNegativeButton(goydaText("Закрыть"), null).setNeutralButton(goydaText("＋ Создать"), null).show().apply {
            getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { dismiss(); createCustomPlaylist() }
        }
    }

    private fun createCustomPlaylist() {
        val field = EditText(this).apply { hint = "Название плейлиста"; setSingleLine(true) }
        AlertDialog.Builder(this).setTitle(goydaText("Новая подборка")).setView(field)
            .setNegativeButton(goydaText("Отмена"), null).setPositiveButton(goydaText("Создать"), null).show().apply {
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val name = field.text.toString().trim()
                    if (name.isBlank()) { field.error = "Введи название"; return@setOnClickListener }
                    if (customPlaylists.keys.any { it.equals(name, true) }) { field.error = "Такой плейлист уже есть"; return@setOnClickListener }
                    customPlaylists[name] = mutableListOf()
                    saveCustomPlaylists()
                    dismiss()
                    activeCustomPlaylistName = name
                    activeAutoPlaylistName = null
                    requestedPlaylistTitle = name
                    displayedTracksOverride = null
                    openPlaylistScreen(false)
                }
            }
    }

    private fun renameCustomPlaylist(oldName: String) {
        val field = EditText(this).apply { setSingleLine(true); setText(oldName); selectAll() }
        AlertDialog.Builder(this).setTitle(goydaText("Переименовать плейлист")).setView(field)
            .setNegativeButton(goydaText("Отмена"), null).setPositiveButton(goydaText("Сохранить"), null).show().apply {
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val newName = field.text.toString().trim()
                    if (newName.isBlank()) { field.error = "Введи название"; return@setOnClickListener }
                    if (newName != oldName && customPlaylists.keys.any { it.equals(newName, true) }) { field.error = "Такой плейлист уже есть"; return@setOnClickListener }
                    val songs = customPlaylists.remove(oldName) ?: mutableListOf()
                    customPlaylists[newName] = songs
                    activeCustomPlaylistName = newName
                    activeAutoPlaylistName = null
                    requestedPlaylistTitle = newName
                    saveCustomPlaylists()
                    dismiss()
                    openPlaylistScreen(false)
                }
            }
    }

    private fun deleteCustomPlaylist(name: String) {
        AlertDialog.Builder(this).setTitle(goydaText("Удалить подборку?"))
            .setMessage(goydaText("Плейлист «$name» будет удалён. Музыкальные файлы останутся на телефоне."))
            .setNegativeButton(goydaText("Отмена"), null).setPositiveButton(goydaText("Удалить")) { _, _ ->
                customPlaylists.remove(name)
                saveCustomPlaylists()
                activeCustomPlaylistName = null
                activeAutoPlaylistName = null
                requestedPlaylistTitle = "Default"
                displayedTracksOverride = null
                openPlaylistScreen(false)
            }.show()
    }

    private fun showAddTracksToPlaylist(track: Track) {
        if (customPlaylists.isEmpty()) {
            AlertDialog.Builder(this).setMessage(goydaText("Сначала создай свой плейлист."))
                .setPositiveButton(goydaText("Создать")) { _, _ -> createCustomPlaylist() }.setNegativeButton(goydaText("Отмена"), null).show()
            return
        }
        val names = customPlaylists.keys.toList()
        AlertDialog.Builder(this).setTitle(goydaText("Закинуть в плейлист")).setItems(names.toTypedArray()) { _, which ->
            val target = customPlaylists[names[which]] ?: return@setItems
            val uri = track.uri.toString()
            if (!target.contains(uri)) target.add(uri)
            saveCustomPlaylists()
            if (activeCustomPlaylistName == names[which]) renderTrackList()
            status.text = "Добавлено в «${names[which]}»"
        }.show()
    }

    private fun showAddTracksToPlaylist(name: String) {
        val candidates = tracks.toList()
        if (candidates.isEmpty()) {
            AlertDialog.Builder(this).setMessage(goydaText("Сначала найди гойду в музыкальной библиотеке."))
                .setPositiveButton(goydaText("Понятно"), null).show()
            return
        }
        val selectedUris = linkedSetOf<String>()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(4))
        }
        val search = EditText(this).apply {
            hint = goydaText("Найти песню или исполнителя")
            isSingleLine = true
            setTextColor(COLOR_DARK)
            setHintTextColor(COLOR_MUTED)
            background = roundedBackground(COLOR_SEARCH, 18)
            setPadding(dp(14), 0, dp(14), 0)
        }
        content.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        val selectedLabel = label("Выбрано: 0", 13f, COLOR_ORANGE_DARK).apply {
            setPadding(dp(2), dp(8), 0, dp(8))
        }
        content.addView(selectedLabel)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(rows)
        content.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340)))
        fun refreshRows(queryText: String = search.text?.toString().orEmpty()) {
            rows.removeAllViews()
            val query = queryText.trim().lowercase(Locale.getDefault())
            candidates.filter {
                query.isEmpty() || it.title.lowercase(Locale.getDefault()).contains(query) ||
                    it.artist.lowercase(Locale.getDefault()).contains(query) ||
                    it.album.lowercase(Locale.getDefault()).contains(query)
            }.forEach { track ->
                val uri = track.uri.toString()
                val check = android.widget.CheckBox(this).apply {
                    text = "${track.title}\n${track.artist}"
                    textSize = 14f
                    setTextColor(COLOR_DARK)
                    isChecked = selectedUris.contains(uri)
                    setPadding(dp(4), dp(5), dp(4), dp(5))
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedUris.add(uri) else selectedUris.remove(uri)
                        selectedLabel.text = "Выбрано: ${selectedUris.size}"
                    }
                }
                rows.addView(check, matchWidth())
            }
            selectedLabel.text = "Выбрано: ${selectedUris.size}"
        }
        refreshRows()
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refreshRows(s?.toString().orEmpty()) }
            override fun afterTextChanged(s: Editable?) {}
        })
        val dialog = AlertDialog.Builder(this).setTitle(goydaText("Добавить песни в «$name»"))
            .setView(content).setNegativeButton(goydaText("Отмена"), null)
            .setPositiveButton(goydaText("Добавить"), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val target = customPlaylists[name] ?: return@setOnClickListener
                val existing = target.toHashSet()
                selectedUris.forEach { uri -> if (existing.add(uri)) target.add(uri) }
                saveCustomPlaylists()
                if (activeCustomPlaylistName == name) renderTrackList()
                status.text = "Добавлено песен: ${selectedUris.size}. Плейлист «$name» обновлён."
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun mediaItemFor(track: Track): MediaItem {
        val builder = MediaItem.Builder().setUri(track.uri).setMediaMetadata(
            MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album).build()
        )
        if (track.cueStartMs > 0L || track.cueEndMs != null) {
            val clipping = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(track.cueStartMs.coerceAtLeast(0L))
            track.cueEndMs?.takeIf { it > track.cueStartMs }?.let { clipping.setEndPositionMs(it) }
            builder.setClippingConfiguration(clipping.build())
        }
        return builder.build()
    }

    private fun playTrackList(source: List<Track>, selectedTrack: Track) {
        val ordered = source.filterNot { blacklistedUris.contains(it.uri.toString()) }
            .distinctBy { "${it.uri}#${it.cueStartMs}" }
        val index = ordered.indexOfFirst { it.uri == selectedTrack.uri && it.cueStartMs == selectedTrack.cueStartMs }
        if (index < 0) {
            if (blacklistedUris.contains(selectedTrack.uri.toString())) status.text = "Эта песня находится в чёрном списке."
            return
        }
        val player = controller
        if (player == null) {
            pendingPlayback = ordered to selectedTrack
            if (::status.isInitialized) status.text = "Подключаю аудиодвижок… Запуск песни будет выполнен автоматически."
            return
        }
        try {
            lastPlaybackError = null
            getSharedPreferences("playback_debug", MODE_PRIVATE).edit()
                .remove("last_error")
                .remove("last_event")
                .apply()
            val items = ordered.map(::mediaItemFor)
            player.setMediaItems(items, index, 0L)
            player.prepare()
            player.playWhenReady = true
            player.play()
            showPlayerScreen()
            updateNowPlaying()
            recordGoydaPlay()
            val quip = listOf("Погнали, легенда.", "Соседи ещё не готовы.", "Громкость — по обстоятельствам, вайб — на максимум.", "Музыкальный совет директоров одобрил выбор.").random()
            if (::status.isInitialized) status.text = "$quip Сейчас играет: ${selectedTrack.title}"
        } catch (e: Exception) {
            if (::status.isInitialized) status.text = "Не удалось запустить «${selectedTrack.title}»: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun playPlaylistTrack(track: Track) {
        val uris = when {
            activeCustomPlaylistName != null -> activeCustomPlaylistName?.let { customPlaylists[it] }.orEmpty()
            activeAutoPlaylistName != null -> activeAutoPlaylistName?.let { autoPlaylists[it] }.orEmpty()
            else -> emptyList()
        }
        val ordered = activeCustomPlaylistName?.let { cueVirtualTracks[it]?.toList() }
            ?: uris.mapNotNull { uri -> tracks.firstOrNull { it.uri.toString() == uri } }
        playTrackList(ordered, track)
    }

    private fun showArtistGroups() {
        setActiveDrawerItem(1)
        activeCustomPlaylistName = null
        activeAutoPlaylistName = null
        displayedTracksOverride = null
        showGroupScreen("Исполнители", tracks.map { it.artist }.distinct().sortedBy { it.lowercase(Locale.getDefault()) }) { artist ->
            activeArtistFilter = artist
            openPlaylistScreen(false)
            toolbarTitle.text = artist
            renderTrackList()
        }
    }

    private fun showAlbumGroups() {
        setActiveDrawerItem(2)
        activeCustomPlaylistName = null
        activeAutoPlaylistName = null
        displayedTracksOverride = null
        val albums = tracks.map { it.album.ifBlank { "Без альбома" } }.distinct().sortedBy { it.lowercase(Locale.getDefault()) }
        showGroupScreen("Альбомы", albums) { album ->
            activeArtistFilter = "ALBUM:$album"
            openPlaylistScreen(false)
            toolbarTitle.text = album
            renderTrackList()
        }
    }

    private fun showGenreGroups() {
        setActiveDrawerItem(4)
        activeCustomPlaylistName = null
        activeAutoPlaylistName = null
        activeArtistFilter = null
        val grouped = tracks.groupBy { it.genre.split(",").firstOrNull()?.trim().orEmpty().ifBlank { "Без жанра" } }
        val genres = grouped.keys.sortedBy { it.lowercase(Locale.getDefault()) }
        showGroupScreen("Жанры", genres) { genre ->
            displayedTracksOverride = grouped[genre].orEmpty()
            requestedDrawerIndex = 3
            requestedPlaylistTitle = genre
            showingBookmarks = false
            openPlaylistScreen(false)
            toolbarTitle.text = genre
        }
    }

    private fun showFolderGroups() {
        setActiveDrawerItem(5)
        activeCustomPlaylistName = null
        activeAutoPlaylistName = null
        activeArtistFilter = null
        displayedTracksOverride = null
        val folders = tracks.groupBy { it.folderName.ifBlank { "Без имени папки" } }
        showGroupScreen("Папки", folders.keys.sortedBy { it.lowercase(Locale.getDefault()) }) { folder ->
            displayedTracksOverride = folders[folder].orEmpty()
            requestedDrawerIndex = 3
            requestedPlaylistTitle = folder
            showingBookmarks = false
            openPlaylistScreen(false)
            toolbarTitle.text = folder
        }
    }

    private fun showGroupScreen(title: String, values: List<String>, onChoose: (String) -> Unit) {
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText(title)
        contentHost.removeAllViews()
        val scroll = ScrollView(this)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (values.isEmpty()) rows.addView(label("Пока ничего нет", 14f, COLOR_MUTED).apply { setPadding(dp(18), dp(24), dp(18), dp(24)) })
        values.forEach { value ->
            val row = label(value, 16f, COLOR_DARK).apply {
                setPadding(dp(18), dp(16), dp(18), dp(16))
                setBackgroundColor(COLOR_WHITE)
                setOnClickListener { onChoose(value) }
            }
            rows.addView(row, matchWidth())
            val divider = View(this).apply { setBackgroundColor(COLOR_DIVIDER) }
            rows.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        }
        scroll.addView(rows)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(COLOR_TOOLBAR) }
        bottom.addView(navButton("ПЛЕЕР", false) { showPlayerScreen() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bottom.addView(navButton("ПЛЕЙЛИСТ", false) { requestedDrawerIndex = 3; requestedPlaylistTitle = "Default"; activeCustomPlaylistName = null; activeAutoPlaylistName = null; displayedTracksOverride = null; showingBookmarks = false; openPlaylistScreen(false) }, LinearLayout.LayoutParams(0, dp(48), 1f))
        contentHost.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
    }

    private fun recordListeningHistory(uri: String?) {
        if (uri.isNullOrBlank()) return
        val prefs = getSharedPreferences("listening_history", MODE_PRIVATE)
        val old = try { JSONArray(prefs.getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        val updated = JSONArray()
        updated.put(JSONObject().put("uri", uri).put("playedAt", System.currentTimeMillis()))
        for (i in 0 until old.length()) {
            if (updated.length() >= 500) break
            val item = old.optJSONObject(i) ?: continue
            updated.put(item)
        }
        prefs.edit().putString("items", updated.toString()).apply()
    }

    private fun showListeningHistory() {
        setActiveDrawerItem(14)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("История прослушиваний")
        contentHost.removeAllViews()
        val scroll = ScrollView(this)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val history = try { JSONArray(getSharedPreferences("listening_history", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        val byUri = tracks.associateBy { it.uri.toString() }
        var shown = 0
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            val track = byUri[item.optString("uri")] ?: continue
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(12), dp(18), dp(12))
                setOnClickListener { playTrackList(listOf(track), track) }
            }
            row.addView(label(track.title, 16f, COLOR_DARK))
            row.addView(label(track.artist, 13f, COLOR_MUTED))
            rows.addView(row, matchWidth())
            rows.addView(View(this).apply { setBackgroundColor(COLOR_DIVIDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            shown++
        }
        if (shown == 0) rows.addView(label("История появится после начала воспроизведения песен.", 14f, COLOR_MUTED).apply { setPadding(dp(20), dp(24), dp(20), dp(24)) })
        val clear = Button(this).apply {
            text = "Очистить историю"
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity).setMessage(goydaText("Очистить историю прослушиваний?"))
                    .setNegativeButton(goydaText("Отмена"), null)
                    .setPositiveButton(goydaText("Очистить")) { _, _ ->
                        getSharedPreferences("listening_history", MODE_PRIVATE).edit().remove("items").apply()
                        showListeningHistory()
                    }.show()
            }
        }
        rows.addView(clear, matchWidth())
        scroll.addView(rows)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun showMusicStatistics() {
        setActiveDrawerItem(15)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Музыкальная статистика")
        contentHost.removeAllViews()
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        val history = try {
            JSONArray(getSharedPreferences("listening_history", MODE_PRIVATE).getString("items", "[]") ?: "[]")
        } catch (_: Exception) { JSONArray() }
        val byUri = tracks.associateBy { it.uri.toString() }
        val counts = linkedMapOf<String, Int>()
        var validEvents = 0
        var latestPlayedAt = 0L
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            val uri = item.optString("uri")
            if (uri.isBlank()) continue
            counts[uri] = (counts[uri] ?: 0) + 1
            validEvents++
            latestPlayedAt = maxOf(latestPlayedAt, item.optLong("playedAt", 0L))
        }
        body.addView(label("Общая статистика", 20f, COLOR_DARK).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, dp(12))
        })
        fun statCard(caption: String, value: String, detail: String) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = roundedBackground(COLOR_TOOLBAR, 18)
            }
            card.addView(label(caption, 13f, COLOR_MUTED))
            card.addView(label(value, 27f, COLOR_DARK).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, dp(3), 0, dp(2))
            })
            card.addView(label(detail, 12f, COLOR_MUTED))
            val lp = matchWidth() as LinearLayout.LayoutParams
            lp.bottomMargin = dp(10)
            body.addView(card, lp)
        }
        statCard("Всего прослушиваний в сохранённой истории", validEvents.toString(), "Хранятся последние 500 запусков песен")
        statCard("Уникальных треков", counts.size.toString(), "По URI музыкальных файлов")
        statCard("Треков в библиотеке", tracks.size.toString(), "Сейчас доступно в медиатеке")
        val genreGroups = tracks.groupBy { track ->
            track.genre.split(",").firstOrNull()?.trim().orEmpty().ifBlank { "Без жанра" }
        }
        val namedGenreCount = genreGroups.keys.count { it != "Без жанра" }
        statCard("Музыкальных жанров", namedGenreCount.toString(), "По жанровым данным, доступным в MediaStore")
        statCard("Треков без жанра", (genreGroups["Без жанра"]?.size ?: 0).toString(), "Файлы без доступной жанровой метки")
        statCard("Последнее прослушивание", if (latestPlayedAt > 0L) android.text.format.DateFormat.format("dd.MM.yyyy HH:mm", latestPlayedAt).toString() else "—", "По времени последнего запуска")
        body.addView(label("Жанры библиотеки", 18f, COLOR_DARK).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(12), 0, dp(8))
        })
        genreGroups.entries.sortedByDescending { it.value.size }.take(8).forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(7), dp(4), dp(7))
            }
            row.addView(label(entry.key, 14f, COLOR_DARK), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(label(entry.value.size.toString(), 14f, COLOR_MUTED))
            body.addView(row, matchWidth())
        }
        body.addView(label("Чаще всего запускались", 18f, COLOR_DARK).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(12), 0, dp(8))
        })
        val top = counts.entries.sortedByDescending { it.value }.take(10)
        if (top.isEmpty()) {
            body.addView(label("Статистика появится после прослушивания музыки.", 14f, COLOR_MUTED))
        } else {
            top.forEachIndexed { index, entry ->
                val track = byUri[entry.key]
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                }
                row.addView(label("${index + 1}. ${track?.title ?: "Недоступный трек"}", 15f, COLOR_DARK))
                row.addView(label("${track?.artist ?: "Файл отсутствует в библиотеке"} · ${entry.value} запуск(ов)", 12f, COLOR_MUTED))
                body.addView(row, matchWidth())
                body.addView(View(this).apply { setBackgroundColor(COLOR_DIVIDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            }
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun toggleBlacklist(track: Track) {
        val uri = track.uri.toString()
        if (!blacklistedUris.add(uri)) blacklistedUris.remove(uri)
        getSharedPreferences("playback_rules", MODE_PRIVATE).edit()
            .putStringSet("blacklisted_uris", blacklistedUris.toSet()).apply()
        if (controller?.currentMediaItem?.localConfiguration?.uri == track.uri && blacklistedUris.contains(uri)) {
            controller?.stop()
            status.text = "Трек добавлен в чёрный список. Воспроизведение остановлено."
        } else {
            status.text = if (blacklistedUris.contains(uri)) "Трек добавлен в чёрный список." else "Трек возвращён в библиотеку."
        }
        if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
    }

    private fun showBlacklist() {
        setActiveDrawerItem(16)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Чёрный список песен")
        contentHost.removeAllViews()
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(20))
        }
        body.addView(label("Песни из этого списка не показываются в библиотечных списках и не запускаются при обычном воспроизведении.", 13f, COLOR_MUTED).apply {
            setPadding(dp(4), dp(4), dp(4), dp(14))
        })
        val byUri = tracks.associateBy { it.uri.toString() }
        val blocked = blacklistedUris.toList()
        if (blocked.isEmpty()) {
            body.addView(label("Чёрный список пуст. Добавляй песни через меню ⋮ у трека.", 15f, COLOR_MUTED).apply {
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
        } else {
            blocked.forEach { uri ->
                val track = byUri[uri]
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                }
                val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                info.addView(label(track?.title ?: "Недоступный файл", 15f, COLOR_DARK))
                info.addView(label(track?.artist ?: uri, 12f, COLOR_MUTED))
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(Button(this).apply {
                    text = "Вернуть"
                    isAllCaps = false
                    setOnClickListener {
                        blacklistedUris.remove(uri)
                        getSharedPreferences("playback_rules", MODE_PRIVATE).edit().putStringSet("blacklisted_uris", blacklistedUris.toSet()).apply()
                        showBlacklist()
                    }
                })
                body.addView(row, matchWidth())
                body.addView(View(this).apply { setBackgroundColor(COLOR_DIVIDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            }
            body.addView(Button(this).apply {
                text = "Очистить чёрный список"
                isAllCaps = false
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setMessage(goydaText("Убрать все песни из чёрного списка?"))
                        .setNegativeButton(goydaText("Отмена"), null)
                        .setPositiveButton(goydaText("Очистить")) { _, _ ->
                            blacklistedUris.clear()
                            getSharedPreferences("playback_rules", MODE_PRIVATE).edit().remove("blacklisted_uris").apply()
                            showBlacklist()
                        }.show()
                }
            }, matchWidth())
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun showMusicTools() {
        setActiveDrawerItem(17)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Музыкальные инструменты")
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        body.addView(label("МУЗЫКАЛЬНЫЕ РЕЖИМЫ  •  ВЫБИРАЙ ПО-СВОЕМУ", 12f, COLOR_ORANGE_DARK).apply { typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f })
        body.addView(label("Новые способы находить музыку в своей библиотеке.", 14f, COLOR_MUTED).apply {
            setPadding(0, 0, 0, dp(16))
        })
        fun tool(title: String, description: String, action: () -> Unit) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = goydaPanel(COLOR_TOOLBAR, 20)
                elevation = dp(1).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }
            card.addView(label("✦", 22f, COLOR_ORANGE_DARK).apply {
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(dp(42), dp(48)))
            val textColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textColumn.addView(label(title, 16f, COLOR_DARK).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            textColumn.addView(label(description, 13f, COLOR_MUTED).apply { setPadding(0, dp(4), 0, 0) })
            card.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(label("›", 25f, COLOR_ORANGE_DARK).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(24), dp(48)))
            val lp = matchWidth() as LinearLayout.LayoutParams
            lp.bottomMargin = dp(10)
            body.addView(card, lp)
        }
        tool("Умный микс", "Собирает подборку по избранному, истории и жанрам, чтобы разгон не повторялся однообразно.") {
            val history = readHistoryCounts()
            val pool = tracks.filterNot { blacklistedUris.contains(it.uri.toString()) }
            if (pool.isEmpty()) {
                status.text = "Сначала добавь музыку в библиотеку."
            } else {
                val ranked = pool.map { track ->
                    val uri = track.uri.toString()
                    val score = (history[uri] ?: 0) * 3 + if (favoriteUris.contains(uri)) 12 else 0
                    track to score
                }.sortedWith(compareByDescending<Pair<Track, Int>> { it.second }
                    .thenBy { it.first.title.lowercase(Locale.ROOT) }).map { it.first }
                val chosen = ranked
                val buckets = chosen.groupBy {
                    it.genre.split(",", ";", "/").firstOrNull()?.trim()
                        ?.takeIf { genre -> genre.isNotBlank() } ?: "Без жанра"
                }.toSortedMap(String.CASE_INSENSITIVE_ORDER).values.map { it.toMutableList() }.toMutableList()
                val mix = mutableListOf<Track>()
                while (buckets.any { it.isNotEmpty() } && mix.size < 30) {
                    buckets.forEach { bucket -> if (bucket.isNotEmpty() && mix.size < 30) mix.add(bucket.removeAt(0)) }
                }
                val finalMix = mix.ifEmpty { chosen.take(30) }
                playTrackList(finalMix, finalMix.first())
                status.text = "Умный микс собран: ${finalMix.size} треков · жанровых групп: ${buckets.size}."
            }
        }
        tool("Случайная рулетка", "Плеер сам случайно выбирает трек. Можно включить фильтры по избранному, истории, жанру или исполнителю.") {
            showMusicRouletteFilters()
        }
        tool("Слепой выбор", "Шесть закрытых карточек. Выбери одну — остальные можно открыть после, чтобы узнать, что могло выпасть.") {
            showBlindChoiceCards()
        }
        tool("Умная очередь похожих песен", "Открой подбор похожих треков и собери следующую очередь.") { showSimilarQueueScreen() }
        tool("Музыкальный календарь", "Показывает дни, когда ты запускал музыку, и количество прослушиваний.") { showMusicCalendar() }
        tool("Музыкальный паспорт", "Сводка библиотеки, любимых исполнителей и музыкальной активности.") { showMusicPassport() }
        tool("Резервные копии и M3U", "Экспорт/импорт настроек, истории и плейлистов.") { showBackupAndM3u() }
        tool("Благодарности", "Список участников проекта. Автор может управлять им через защищённый режим GitHub.") { startActivity(Intent(this, CreditsActivity::class.java)) }
        tool("Аудиоконвертер", "Конвертация в WAV, FLAC, M4A (AAC) и OGG Opus: треки из библиотеки или любые аудиофайлы.") { showAudioConverter() }
        body.addView(label("Умный микс учитывает сохранённые прослушивания и избранное. Похожие песни подбираются по данным библиотеки.", 12f, COLOR_MUTED).apply {
            setPadding(dp(2), dp(8), dp(2), 0)
        })
        val scroll = ScrollView(this).apply { addView(body) }
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun showMusicRouletteFilters() {
        val currentUri = controller?.currentMediaItem?.localConfiguration?.uri
        val current = currentUri?.let { uri -> tracks.firstOrNull { it.uri == uri } }
        val labels = arrayOf("Только избранное", "Только ещё не прослушанные", "Жанр текущей песни", "Исполнитель текущей песни")
        val selected = booleanArrayOf(false, false, false, false)
        AlertDialog.Builder(this)
            .setTitle(goydaText("Фильтры музыкальной рулетки"))
            .setMultiChoiceItems(labels, selected) { _, which, checked -> selected[which] = checked }
            .setNeutralButton(goydaText("Без фильтров")) { _, _ -> runMusicRoulette(emptyList()) }
            .setNegativeButton(goydaText("Отмена"), null)
            .setPositiveButton(goydaText("Крутить")) { _, _ -> runMusicRoulette(selected.indices.filter { selected[it] }.toList()) }
            .show()
    }

    private fun runMusicRoulette(filters: List<Int>) {
        val currentUri = controller?.currentMediaItem?.localConfiguration?.uri
        val current = currentUri?.let { uri -> tracks.firstOrNull { it.uri == uri } }
        val history = readHistoryCounts()
        var pool = tracks.filterNot { blacklistedUris.contains(it.uri.toString()) }
        if (0 in filters) pool = pool.filter { favoriteUris.contains(it.uri.toString()) }
        if (1 in filters) pool = pool.filter { (history[it.uri.toString()] ?: 0) == 0 }
        if (2 in filters) {
            val genre = current?.genre.orEmpty().trim()
            if (genre.isNotBlank()) pool = pool.filter { it.genre.equals(genre, true) || it.genre.split(',', ';', '/').any { value -> value.trim().equals(genre, true) } }
            else pool = emptyList()
        }
        if (3 in filters) {
            val artist = current?.artist.orEmpty().trim()
            if (artist.isNotBlank()) pool = pool.filter { it.artist.equals(artist, true) }
            else pool = emptyList()
        }
        val chosen = pool.randomOrNull()
        if (chosen == null) {
            status.text = "По выбранным фильтрам песни не найдены. Попробуй снять часть фильтров."
            AlertDialog.Builder(this).setTitle(goydaText("Рулетка не нашла трек"))
                .setMessage(goydaText("Измени фильтры или запусти случайный выбор без ограничений."))
                .setPositiveButton(goydaText("Без фильтров")) { _, _ -> runMusicRoulette(emptyList()) }
                .setNegativeButton(goydaText("Закрыть"), null).show()
            return
        }
        playTrackList(pool, chosen)
        status.text = "Музыкальная рулетка выбрала: ${chosen.title} — ${chosen.artist}. В пуле: ${pool.size}."
    }

    private fun showBlindChoiceCards() {
        val pool = tracks.filterNot { blacklistedUris.contains(it.uri.toString()) }
        setActiveDrawerItem(17)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = "Судьба решит"
        contentHost.removeAllViews()

        val scroll = ScrollView(this).apply { setBackgroundColor(COLOR_WHITE) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
        }
        scroll.addView(body)
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val intro = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = goydaPanel(COLOR_TOOLBAR, 22)
            elevation = dp(2).toFloat()
        }
        intro.addView(label("✦  ГОЙДА РЕШАЕТ", 12f, COLOR_ORANGE_DARK).apply {
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.12f
        })
        intro.addView(label("Судьба решит", 24f, COLOR_DARK).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, dp(5), 0, dp(4))
        })
        intro.addView(label("Выбери одну карточку вслепую. После этого сможешь открыть остальные и посмотреть, что ещё могло выпасть.", 14f, COLOR_MUTED))
        body.addView(intro, matchWidth())

        if (pool.isEmpty()) {
            body.addView(label("Пока нет доступных треков. Добавь музыку в библиотеку и возвращайся за сюрпризом.", 14f, COLOR_MUTED).apply {
                setPadding(dp(4), dp(20), dp(4), dp(12))
            })
            body.addView(styleGoydaButton(Button(this), true).apply {
                text = "Вернуться к музыке"
                setOnClickListener { showPlayerScreen() }
            }, matchWidth().apply { topMargin = dp(12) })
            return
        }

        val choices = pool.shuffled().take(6)
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(4))
        }
        val play = styleGoydaButton(Button(this), true).apply {
            text = "▶  Включить выбранную гойду"
            isEnabled = false
        }
        var chosen: Track? = null
        var chosenIndex: Int? = null
        val revealed = MutableList(choices.size) { false }
        val cards = mutableListOf<Button>()

        fun refreshCards() {
            cards.forEachIndexed { cardIndex, card ->
                val track = choices[cardIndex]
                val isChosen = chosenIndex == cardIndex
                val isRevealed = revealed[cardIndex]
                card.isEnabled = true
                card.text = when {
                    isChosen -> "★\nВЫБРАНО\n${track.title}\n${track.artist}"
                    isRevealed -> "♫\n${track.title}\n${track.artist}"
                    chosenIndex != null -> "✦\nОТКРЫТЬ КАРТОЧКУ"
                    else -> "✦\nКАРТОЧКА ${cardIndex + 1}"
                }
                card.background = when {
                    isChosen -> goydaPanel(COLOR_ORANGE, 18)
                    isRevealed -> goydaPanel(COLOR_TOOLBAR, 18)
                    else -> goydaPanel(COLOR_WHITE, 18)
                }
                card.setTextColor(if (isChosen) COLOR_ON_ACCENT else COLOR_DARK)
            }
        }

        choices.chunked(2).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowItems.forEachIndexed { columnIndex, track ->
                val index = rowIndex * 2 + columnIndex
                val card = styleGoydaButton(Button(this)).apply {
                    text = "✦\nКАРТОЧКА ${index + 1}"
                    gravity = Gravity.CENTER
                    minHeight = dp(116)
                    setPadding(dp(6), dp(10), dp(6), dp(10))
                    textSize = 14f
                    setOnClickListener {
                        if (chosenIndex == null) {
                            chosenIndex = index
                            chosen = track
                            revealed[index] = true
                            play.isEnabled = true
                        } else {
                            revealed[index] = true
                        }
                        refreshCards()
                    }
                }
                cards.add(card)
                row.addView(card, LinearLayout.LayoutParams(0, dp(124), 1f).apply {
                    if (columnIndex == 0) rightMargin = dp(6) else leftMargin = dp(6)
                    bottomMargin = dp(8)
                })
            }
            grid.addView(row, matchWidth())
        }
        body.addView(grid, matchWidth())
        refreshCards()
        play.setOnClickListener {
            val track = chosen ?: return@setOnClickListener
            playTrackList(pool, track)
            status.text = "Слепой выбор: ${track.title} — ${track.artist}."
        }
        body.addView(play, matchWidth().apply { topMargin = dp(4) })

        body.addView(styleGoydaButton(Button(this)).apply {
            text = "↻  Вытянуть новые карточки"
            setOnClickListener { showBlindChoiceCards() }
        }, matchWidth().apply { topMargin = dp(8) })
        body.addView(label("В колоде: ${pool.size} треков · исключённые из чёрного списка не участвуют.", 12f, COLOR_MUTED).apply {
            setPadding(dp(4), dp(14), dp(4), 0)
        }, matchWidth())
    }

    private fun showAppearanceProfiles() {
        val profilesPrefs = getSharedPreferences("appearance_profiles", MODE_PRIVATE)
        val profiles = try { JSONObject(profilesPrefs.getString("profiles", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        fun snapshot(): JSONObject {
            val root = JSONObject()
            val appearance = JSONObject()
            themePrefs.all.forEach { (key, value) -> if (value is String || value is Boolean || value is Int || value is Long || value is Float) appearance.put(key, value) }
            val home = JSONObject()
            homePrefs.all.forEach { (key, value) -> if (value is String || value is Boolean || value is Int || value is Long || value is Float) home.put(key, value) }
            root.put("appearance", appearance)
            root.put("home_screen", home)
            return root
        }
        fun applySnapshot(snapshot: JSONObject) {
            fun restore(target: android.content.SharedPreferences, json: JSONObject) {
                val editor = target.edit().clear()
                json.keys().forEach { key ->
                    when (val value = json.opt(key)) {
                        is String -> editor.putString(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Double -> editor.putFloat(key, value.toFloat())
                    }
                }
                editor.apply()
            }
            restore(themePrefs, snapshot.optJSONObject("appearance") ?: JSONObject())
            restore(homePrefs, snapshot.optJSONObject("home_screen") ?: JSONObject())
            recreate()
        }
        val names = mutableListOf<String>()
        profiles.keys().forEach { names.add(it) }
        val actions = arrayOf("Сохранить текущий профиль", "Загрузить профиль", "Удалить профиль", "Экспортировать все профили", "Импортировать профили")
        AlertDialog.Builder(this).setTitle(goydaText("Профили оформления"))
            .setItems(actions.map { goydaText(it) }.toTypedArray()) { _, action ->
                when (action) {
                    0 -> {
                        val input = EditText(this).apply { hint = "Например, Ночная фиолетовая"; setSingleLine(true) }
                        AlertDialog.Builder(this).setTitle(goydaText("Сохранить профиль")).setView(input)
                            .setNegativeButton(goydaText("Отмена"), null)
                            .setPositiveButton(goydaText("Сохранить")) { _, _ ->
                                val name = input.text.toString().trim().take(40)
                                if (name.isBlank()) { status.text = "Укажи название профиля."; return@setPositiveButton }
                                profiles.put(name, snapshot())
                                profilesPrefs.edit().putString("profiles", profiles.toString()).apply()
                                status.text = "Профиль «$name» сохранён."
                                showAppearanceSettings()
                            }.show()
                    }
                    1 -> {
                        if (names.isEmpty()) { status.text = "Сохранённых профилей пока нет."; return@setItems }
                        AlertDialog.Builder(this).setTitle(goydaText("Загрузить профиль")).setItems(names.toTypedArray()) { _, which ->
                            applySnapshot(profiles.optJSONObject(names[which]) ?: JSONObject())
                        }.setNegativeButton(goydaText("Отмена"), null).show()
                    }
                    2 -> {
                        if (names.isEmpty()) { status.text = "Удалять пока нечего."; return@setItems }
                        AlertDialog.Builder(this).setTitle(goydaText("Удалить профиль")).setItems(names.toTypedArray()) { _, which ->
                            profiles.remove(names[which])
                            profilesPrefs.edit().putString("profiles", profiles.toString()).apply()
                            status.text = "Профиль удалён."
                            showAppearanceSettings()
                        }.setNegativeButton(goydaText("Отмена"), null).show()
                    }
                    3 -> {
                        val export = JSONObject().put("format", "goyda-appearance-profiles-v1").put("profiles", profiles)
                        pendingAppearanceProfilesJson = export.toString(2)
                        appearanceProfilesExportLauncher.launch("GoydaPlayer_appearance_profiles.json")
                    }
                    4 -> appearanceProfilesImportLauncher.launch(arrayOf("application/json", "text/*"))
                }
            }.setNegativeButton(goydaText("Закрыть"), null).show()
    }

    private fun showSimilarQueueScreen(initialSeed: Track? = controller?.currentMediaItem?.localConfiguration?.uri?.let { uri -> tracks.firstOrNull { it.uri == uri } }) {
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = "Умная очередь"
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(24))
        }
        var selectedSeed: Track? = initialSeed
        var suggestions: List<Track> = emptyList()
        val seedLabel = label("", 15f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD }
        val hintLabel = label("", 13f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(12)) }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun calculate(seed: Track): List<Track> {
            val pool = tracks.filter { it.uri != seed.uri && !blacklistedUris.contains(it.uri.toString()) }
            fun norm(value: String) = value.trim().lowercase(Locale.ROOT).replace('ё', 'е')
            fun genres(track: Track) = track.genre.split(",", ";", "/").map { norm(it) }.filter { it.isNotBlank() }.toSet()
            val artist = norm(seed.artist)
            val album = norm(seed.album)
            val folder = norm(seed.folderName)
            val seedGenres = genres(seed)
            val history = readHistoryCounts()
            return pool.map { candidate ->
                var score = 0
                if (artist.isNotBlank() && norm(candidate.artist) == artist) score += 6
                if (album.isNotBlank() && norm(candidate.album) == album) score += 5
                if (folder.isNotBlank() && norm(candidate.folderName) == folder) score += 2
                score += seedGenres.intersect(genres(candidate)).size * 4
                if (seed.year > 0 && candidate.year > 0 && kotlin.math.abs(seed.year - candidate.year) <= 2) score += 1
                if ((history[candidate.uri.toString()] ?: 0) == 0) score += 1
                candidate to score
            }.filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<Track, Int>> { it.second }
                    .thenBy { history[it.first.uri.toString()] ?: 0 }
                    .thenBy { it.first.title.lowercase(Locale.ROOT) })
                .map { it.first }.take(25)
        }
        fun render() {
            rows.removeAllViews()
            val seed = selectedSeed
            if (seed == null) {
                seedLabel.text = "Выбери отправной трек"
                hintLabel.text = "Можно взять текущую песню или выбрать любую из библиотеки."
                suggestions = emptyList()
                return
            }
            suggestions = calculate(seed)
            seedLabel.text = "Отправная песня: ${seed.title}"
            hintLabel.text = if (suggestions.isEmpty()) "Похожих треков не найдено. Попробуй другую песню или обнови теги жанра/исполнителя."
                else "Найдено похожих треков: ${suggestions.size}. Нажми «Добавить в очередь», чтобы поставить их после текущей песни."
            suggestions.forEachIndexed { index, track ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = goydaPanel(COLOR_TOOLBAR, 18)
                    elevation = dp(1).toFloat()
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { playTrackList(suggestions, track) }
                }
                row.addView(label("${index + 1}. ${track.title}", 14f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
                row.addView(label("${track.artist} · ${track.album}", 12f, COLOR_MUTED))
                rows.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4); bottomMargin = dp(4)
                })
            }
        }
        body.addView(label("ГОЙДА • УМНАЯ ОЧЕРЕДЬ", 11f, COLOR_ORANGE_DARK).apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.16f
        })
        body.addView(seedLabel, matchWidth())
        body.addView(hintLabel, matchWidth())
        body.addView(styleGoydaButton(Button(this), false).apply {
            text = "Выбрать отправную песню"
            setOnClickListener {
                if (tracks.isEmpty()) {
                    hintLabel.text = "Сначала просканируй музыкальную библиотеку."
                } else {
                    val options = tracks.sortedBy { it.title.lowercase(Locale.ROOT) }
                    AlertDialog.Builder(this@MainActivity).setTitle(goydaText("Отправная песня"))
                        .setItems(options.map { "${it.title} — ${it.artist}" }.toTypedArray()) { _, which ->
                            selectedSeed = options[which]
                            render()
                        }.setNegativeButton(goydaText("Отмена"), null).show()
                }
            }
        }, matchWidth())
        body.addView(styleGoydaButton(Button(this), true).apply {
            text = "Добавить в очередь"
            setOnClickListener {
                val player = controller
                val items = suggestions
                if (player == null) {
                    hintLabel.text = "Плеер ещё подключается. Попробуй через секунду."
                } else if (items.isEmpty()) {
                    hintLabel.text = "Сначала выбери песню, для которой нужно подобрать продолжение."
                } else {
                    items.forEach { player.addMediaItem(mediaItemFor(it)) }
                    hintLabel.text = "Готово: добавлено в очередь ${items.size} похожих треков."
                }
            }
        }, matchWidth())
        body.addView(rows, matchWidth())
        render()
        contentHost.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun enqueueSimilarTracks(seed: Track? = controller?.currentMediaItem?.localConfiguration?.uri?.let { uri -> tracks.firstOrNull { it.uri == uri } }) {
        val current = seed
        if (current == null) {
            status.text = "Сначала выбери песню."
            return
        }
        val pool = tracks.filter { it.uri != current.uri && !blacklistedUris.contains(it.uri.toString()) }
        fun norm(value: String) = value.trim().lowercase(Locale.ROOT).replace('ё', 'е')
        fun genres(track: Track) = track.genre.split(",", ";", "/").map { norm(it) }.filter { it.isNotBlank() }.toSet()
        val artist = norm(current.artist)
        val album = norm(current.album)
        val folder = norm(current.folderName)
        val currentGenres = genres(current)
        val history = readHistoryCounts()
        val similar = pool.map { candidate ->
            var score = 0
            if (artist.isNotBlank() && norm(candidate.artist) == artist) score += 6
            if (album.isNotBlank() && norm(candidate.album) == album) score += 5
            if (folder.isNotBlank() && norm(candidate.folderName) == folder) score += 2
            score += currentGenres.intersect(genres(candidate)).size * 4
            if (current.year > 0 && candidate.year > 0 && kotlin.math.abs(current.year - candidate.year) <= 2) score += 1
            if ((history[candidate.uri.toString()] ?: 0) == 0) score += 1
            candidate to score
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Track, Int>> { it.second }
                .thenBy { history[it.first.uri.toString()] ?: 0 }
                .thenBy { it.first.title.lowercase(Locale.ROOT) })
            .map { it.first }.take(25)
        if (similar.isEmpty()) {
            status.text = "Не нашёл похожих песен по исполнителю, альбому, жанру или папке."
            return
        }
        val player = controller
        if (player == null) return
        similar.forEach { player.addMediaItem(mediaItemFor(it)) }
        status.text = "В очередь добавлено похожих песен: ${similar.size}."
    }

    private fun showMusicCalendar() {
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Музыкальный календарь")
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(24)) }
        val history = try { JSONArray(getSharedPreferences("listening_history", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        val dayCounts = java.util.TreeMap<String, Int>(compareByDescending<String> { it })
        val dayEvents = linkedMapOf<String, MutableList<String>>()
        val dayFormat = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val labelFormat = java.text.SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            val stamp = item.optLong("playedAt", 0L)
            val uri = item.optString("uri")
            if (stamp <= 0L) continue
            val day = dayFormat.format(java.util.Date(stamp))
            dayCounts[day] = (dayCounts[day] ?: 0) + 1
            if (uri.isNotBlank()) dayEvents.getOrPut(day) { mutableListOf() }.add(uri)
        }
        body.addView(label("Дни с прослушиваниями", 20f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(12)) })
        body.addView(label("Всего активных дней: ${dayCounts.size} · запусков: ${dayCounts.values.sum()}", 14f, COLOR_MUTED).apply { setPadding(0, 0, 0, dp(10)) })
        if (dayCounts.isEmpty()) body.addView(label("Календарь заполнится после прослушивания музыки.", 14f, COLOR_MUTED))
        dayCounts.forEach { (day, count) ->
            val parsed = try { dayFormat.parse(day) } catch (_: Exception) { null }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(12), dp(4), dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val byUri = tracks.associateBy { it.uri.toString() }
                    val played = dayEvents[day].orEmpty().mapNotNull { byUri[it] }
                    if (played.isEmpty()) {
                        AlertDialog.Builder(this@MainActivity).setTitle(parsed?.let { labelFormat.format(it) } ?: day)
                            .setMessage(goydaText("В этот день были запуски, но соответствующие файлы сейчас отсутствуют в библиотеке."))
                            .setPositiveButton(goydaText("ОК"), null).show()
                    } else {
                        val names = played.map { "${it.title} — ${it.artist}" }.toTypedArray()
                        AlertDialog.Builder(this@MainActivity).setTitle(parsed?.let { labelFormat.format(it) } ?: day)
                            .setItems(names) { _, which -> playTrackList(played, played[which]) }
                            .setNegativeButton(goydaText("Закрыть"), null).show()
                    }
                }
            }
            row.addView(label(parsed?.let { labelFormat.format(it) } ?: day, 15f, COLOR_DARK), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(label("$count запуск(ов)  ›", 13f, COLOR_MUTED))
            body.addView(row, matchWidth())
            body.addView(View(this).apply { setBackgroundColor(COLOR_DIVIDER) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        }
        contentHost.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun showMusicPassport() {
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Музыкальный паспорт")
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(24)) }
        val history = try { JSONArray(getSharedPreferences("listening_history", MODE_PRIVATE).getString("items", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        val counts = readHistoryCounts()
        val artistCounts = tracks.groupingBy { it.artist.trim().ifBlank { "Неизвестный исполнитель" } }.eachCount()
        val topArtist = artistCounts.entries.maxByOrNull { it.value }
        val byUri = tracks.associateBy { it.uri.toString() }
        val listenedArtistCounts = counts.entries.mapNotNull { (uri, plays) -> byUri[uri]?.let { it.artist.trim().ifBlank { "Неизвестный исполнитель" } to plays } }
            .groupingBy { it.first }.fold(0) { acc, item -> acc + item.second }
        val topListenedArtist = listenedArtistCounts.maxByOrNull { it.value }
        val listenedGenreCounts = counts.entries.mapNotNull { (uri, plays) ->
            byUri[uri]?.genre?.split(",")?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let { it to plays }
        }.groupingBy { it.first }.fold(0) { acc, item -> acc + item.second }
        val topListenedGenre = listenedGenreCounts.maxByOrNull { it.value }
        val mostPlayed = counts.entries.maxByOrNull { it.value }?.let { entry -> byUri[entry.key] }
        val totalDuration = tracks.sumOf { it.durationMs.coerceAtLeast(0L) }
        body.addView(label("Твой музыкальный профиль", 21f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(16)) })
        fun passportStat(title: String, value: String, detail: String) {
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(13), dp(16), dp(13)); background = roundedBackground(COLOR_TOOLBAR, 16) }
            card.addView(label(title, 13f, COLOR_MUTED))
            card.addView(label(value, 22f, COLOR_DARK).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); setPadding(0, dp(3), 0, dp(2)) })
            card.addView(label(detail, 12f, COLOR_MUTED))
            val lp = matchWidth() as LinearLayout.LayoutParams; lp.bottomMargin = dp(9); body.addView(card, lp)
        }
        passportStat("Музыкальная библиотека", "${tracks.size} треков", "${artistCounts.size} исполнителей · ${tracks.map { it.album }.filter { it.isNotBlank() }.distinct().size} альбомов")
        passportStat("Общая длительность", formatTime(totalDuration), "Суммарная длительность доступных файлов")
        passportStat("Прослушивания", "${history.length()}", "Записи в сохранённой истории")
        passportStat("Главный исполнитель библиотеки", topArtist?.key ?: "—", "${topArtist?.value ?: 0} треков в медиатеке")
        passportStat("Чаще всего слушаешь", topListenedArtist?.key ?: "—", "${topListenedArtist?.value ?: 0} запусков по истории")
        passportStat("Любимый жанр по прослушиваниям", topListenedGenre?.key ?: "—", "${topListenedGenre?.value ?: 0} запусков · по доступным тегам")
        passportStat("Чаще всего включался трек", mostPlayed?.title ?: "—", mostPlayed?.artist ?: "Нет данных о прослушиваниях")
        contentHost.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun readHistoryCounts(): Map<String, Int> {
        val history = try {
            JSONArray(getSharedPreferences("listening_history", MODE_PRIVATE).getString("items", "[]") ?: "[]")
        } catch (_: Exception) { JSONArray() }
        val counts = mutableMapOf<String, Int>()
        for (i in 0 until history.length()) {
            val uri = history.optJSONObject(i)?.optString("uri").orEmpty()
            if (uri.isNotBlank()) counts[uri] = (counts[uri] ?: 0) + 1
        }
        return counts
    }

    private fun showSimpleSection(title: String, message: String) {
        setActiveDrawerItem(if (title == "Жанры") 4 else 5)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = title
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24)) }
        body.addView(label(message, 15f, COLOR_MUTED).apply { gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER })
        contentHost.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun savePlaybackParameters() {
        getSharedPreferences("playback_audio", MODE_PRIVATE).edit()
            .putFloat("playback_speed", speed.coerceIn(0.5f, 3.0f))
            .putFloat("playback_pitch", pitch.coerceIn(0.5f, 2.0f))
            .apply()
    }

    private fun showSoundEffectsScreen() {
        setActiveDrawerItem(6)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = "Звуковые эффекты"
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(20)) }
        body.addView(label("Скорость воспроизведения", 16f, COLOR_DARK))
        val speedLabel = label("${String.format(Locale.US, "%.2f", speed)}×", 13f, COLOR_MUTED)
        body.addView(speedLabel)
        val speedSeek = SeekBar(this).apply { max = 250; progress = ((speed - 0.5f) * 100).toInt().coerceIn(0, 250); progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE); thumbTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE) }
        body.addView(speedSeek)
        body.addView(label("Тональность", 16f, COLOR_DARK).apply { setPadding(0, dp(18), 0, 0) })
        val pitchLabel = label("${String.format(Locale.US, "%.2f", pitch)}×", 13f, COLOR_MUTED)
        body.addView(pitchLabel)
        val pitchSeek = SeekBar(this).apply { max = 150; progress = ((pitch - 0.5f) * 100).toInt().coerceIn(0, 150); progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE); thumbTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE) }
        body.addView(pitchSeek)
        fun applySound() {
            speed = 0.5f + speedSeek.progress / 100f
            pitch = 0.5f + pitchSeek.progress / 100f
            controller?.playbackParameters = PlaybackParameters(speed, pitch)
            savePlaybackParameters()
            speedLabel.text = "${String.format(Locale.US, "%.2f", speed)}×"
            pitchLabel.text = "${String.format(Locale.US, "%.2f", pitch)}×"
        }
        speedSeek.setOnSeekBarChangeListener(simpleSeek { applySound() })
        pitchSeek.setOnSeekBarChangeListener(simpleSeek { applySound() })
        val resetSpeed = Button(this).apply {
            text = "Сбросить скорость (1,00×)"
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
            setTextColor(COLOR_ON_ACCENT)
            setOnClickListener { speedSeek.progress = 50; speed = 1.0f; applySound() }
        }
        body.addView(resetSpeed, matchWidth())
        val resetPitch = Button(this).apply {
            text = "Сбросить тональность (1,00×)"
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
            setTextColor(COLOR_ON_ACCENT)
            setOnClickListener { pitchSeek.progress = 50; pitch = 1.0f; applySound() }
        }
        body.addView(resetPitch, matchWidth())
        contentHost.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun attachAudioVisualizer() {
        val waveformEnabled = homeOption("waveform", true) && ::waveformView.isInitialized && waveformView.visibility == View.VISIBLE
        val visualizerEnabled = homeOption("visualizer", true) && audioVisualizerView?.visibility == View.VISIBLE
        if (!waveformEnabled && !visualizerEnabled) {
            try { audioVisualizer?.enabled = false; audioVisualizer?.release() } catch (_: Exception) { }
            audioVisualizer = null
            return
        }
        try {
            audioVisualizer?.release()
            val sessionId = PlaybackService.audioSessionId
            if (sessionId <= 0) return
            val visualizer = Visualizer(sessionId)
            visualizer.captureSize = Visualizer.getCaptureSizeRange()[1]
            visualizer.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) { }
                override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (fft == null) return
                    val waveformVisible = ::waveformView.isInitialized && waveformView.visibility == View.VISIBLE
                    val visualizerVisible = audioVisualizerView?.visibility == View.VISIBLE
                    if (!waveformVisible && !visualizerVisible) return
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastVisualizerUiUpdateAt < 50L) return
                    lastVisualizerUiUpdateAt = now
                    val levels = FloatArray(32)
                    for (bar in levels.indices) {
                        val start = 2 + bar * (fft.size - 2) / (levels.size * 2)
                        val end = (2 + (bar + 1) * (fft.size - 2) / (levels.size * 2)).coerceAtMost(fft.size)
                        var peak = 0
                        var i = start
                        while (i + 1 < end) {
                            val real = fft[i].toInt()
                            val imag = fft[i + 1].toInt()
                            peak = maxOf(peak, kotlin.math.sqrt((real * real + imag * imag).toDouble()).toInt())
                            i += 2
                        }
                        levels[bar] = (peak / 90f).coerceIn(0.04f, 1f)
                    }
                    runOnUiThread {
                        if (waveformVisible && ::waveformView.isInitialized) waveformView.updateAudioLevels(levels)
                        if (visualizerVisible) audioVisualizerView?.update(levels)
                    }
                }
            }, maxOf(1, Visualizer.getMaxCaptureRate() / 3), false, true)
            visualizer.enabled = true
            audioVisualizer = visualizer
        } catch (_: Exception) {
            audioVisualizerView?.visibility = View.GONE
        }
    }

    private fun connectPlayback() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture.addListener({
            if (isFinishing || isDestroyed) return@addListener
            try {
                controller = controllerFuture.get()
                controller?.playbackParameters = PlaybackParameters(speed, pitch)
                // Сервис мог получить audioSessionId уже после создания экрана — подключаем FFT повторно.
                attachAudioVisualizer()
                controller?.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        recordListeningHistory(mediaItem?.localConfiguration?.uri?.toString())
                        lastArtworkUri = null
                        updateNowPlaying()
                        if (currentScreen == SCREEN_GROUPS && toolbarTitle.text == "Текст песни") showLyricsScreen()
                    }
                    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                        updateShuffleButton(shuffleModeEnabled)
                    }
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        updateNowPlaying()
                        if (::status.isInitialized && playbackState == Player.STATE_READY && controller?.isPlaying == true) {
                            lastPlaybackError = null
                            status.text = "Гойда играет 🎵"
                        }
                        if (::status.isInitialized && playbackState == Player.STATE_IDLE && controller?.playWhenReady == true) {
                            val debug = getSharedPreferences("playback_debug", MODE_PRIVATE)
                            val serviceError = debug.getString("last_error", null)
                            val serviceEvent = debug.getString("last_event", null)
                            val previous = lastPlaybackError ?: serviceError
                            status.text = buildString {
                                append(if (previous != null) "Ошибка воспроизведения: $previous" else "Плеер перешёл в IDLE без PlaybackException")
                                append("; playWhenReady=${controller?.playWhenReady}")
                                append("; items=${controller?.mediaItemCount}")
                                append("; index=${controller?.currentMediaItemIndex}")
                                append("; uri=${controller?.currentMediaItem?.localConfiguration?.uri}")
                                if (serviceEvent != null) append("; событие сервиса: $serviceEvent")
                            }
                            android.util.Log.e("GoydaPlayback", status.text.toString())
                        }
                    }
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (::status.isInitialized && !playWhenReady) {
                            val reasonText = when (reason) {
                                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "команда паузы"
                                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "потеря аудиофокуса"
                                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "отключение наушников"
                                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "внешнее управление"
                                Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "конец трека"
                                Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "воспроизведение подавлено системой"
                                else -> "причина $reason"
                            }
                            status.text = "Воспроизведение поставлено на паузу: $reasonText."
                        }
                    }
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updateNowPlaying()
                        if (::status.isInitialized && !isPlaying && controller?.playWhenReady == true &&
                            controller?.playbackState == Player.STATE_BUFFERING) {
                            status.text = "Загрузка аудио…"
                        }
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        val chain = generateSequence<Throwable>(error) { it.cause }
                            .take(6)
                            .map { it.javaClass.simpleName + ": " + (it.localizedMessage ?: it.message.orEmpty()) }
                            .joinToString(" <- ")
                        lastPlaybackError = error.errorCodeName + " | " + chain
                        getSharedPreferences("playback_debug", MODE_PRIVATE).edit()
                            .putString("last_error", lastPlaybackError)
                            .putLong("last_error_at", System.currentTimeMillis())
                            .apply()
                        android.util.Log.e("GoydaPlayback", "Media3 playback error: " + lastPlaybackError, error)
                        val detail = buildString {
                            appendLine("Код Media3: ${error.errorCodeName} (${error.errorCode})")
                            appendLine("Тип исключения: ${error.javaClass.name}")
                            appendLine("Сообщение: ${error.localizedMessage ?: error.message ?: "отсутствует"}")
                            appendLine("Время: ${error.timestampMs}")
                            appendLine()
                            appendLine("Цепочка причин:")
                            appendLine(chain.ifBlank { "Media3 не передал cause." })
                            appendLine()
                            appendLine("Полный стек:")
                            append(error.stackTraceToString())
                        }
                        getSharedPreferences("playback_debug", MODE_PRIVATE).edit()
                            .putString("last_error", detail)
                            .putLong("last_error_at", System.currentTimeMillis())
                            .apply()
                        if (::status.isInitialized) {
                            status.text = "Ошибка: ${error.errorCodeName} — нажми для подробностей"
                            status.setOnClickListener {
                                val detailsView = TextView(this@MainActivity).apply {
                                    text = detail
                                    textSize = 12f
                                    setTextIsSelectable(true)
                                    setPadding(dp(16), dp(12), dp(16), dp(12))
                                }
                                val scroll = ScrollView(this@MainActivity).apply {
                                    addView(detailsView)
                                    isFillViewport = true
                                }
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle(goydaText("Диагностика воспроизведения"))
                                    .setView(scroll)
                                    .setPositiveButton(goydaText("Закрыть"), null)
                                    .setNeutralButton(goydaText("Копировать")) { _, _ ->
                                        val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Goyda Player playback error", detail))
                                    }
                                    .show()
                            }
                            status.performClick()
                        }
                    }
                })
                val queuedTap = pendingPlayback
                if (queuedTap != null) {
                    pendingPlayback = null
                    playTrackList(queuedTap.first, queuedTap.second)
                } else if (tracks.isNotEmpty() && controller?.mediaItemCount == 0) {
                    prepareQueue()
                }
                updateNowPlaying()
                updateRepeatButton()
                updateShuffleButton()
                attachAudioVisualizer()
            } catch (_: Exception) {
                if (::status.isInitialized) status.text = "Не удалось подключить аудиоплеер. Музыкальный список доступен после сканирования."
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun requestMusicPermission() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            if (!hasCompletedInitialScan) {
                scanMusic()
            } else {
                if (::status.isInitialized) status.text = "Загружена сохранённая библиотека: ${tracks.size} песен. Новые песни ищутся только вручную."
                if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
                if (controller?.mediaItemCount == 0) prepareQueue()
            }
            requestNotificationPermission()
        } else permissionLauncher.launch(permission)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun loadSavedLibrary() {
        try {
            val prefs = getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE)
            // 0.5.8 gets a fresh marker so the first launch discovers folder names for existing tracks.
            hasCompletedInitialScan = prefs.getBoolean(INITIAL_SCAN_COMPLETE_KEY, false)
            favoriteUris.clear()
            favoriteUris.addAll(prefs.getStringSet(FAVORITES_KEY, emptySet()) ?: emptySet())
            blacklistedUris.clear()
            blacklistedUris.addAll(getSharedPreferences("playback_rules", MODE_PRIVATE).getStringSet("blacklisted_uris", emptySet()) ?: emptySet())
            bookmarkPositions.clear()
            loadCustomPlaylists()
            val bookmarksJson = prefs.getString(BOOKMARKS_KEY, null)
            if (bookmarksJson != null) {
                val bookmarks = JSONObject(bookmarksJson)
                bookmarks.keys().forEach { key -> bookmarkPositions[key] = bookmarks.optLong(key, 0L) }
            }
            bookmarkMarks.clear()
            val multiJson = prefs.getString(BOOKMARKS_MULTI_KEY, null)
            if (multiJson != null) {
                val multi = JSONObject(multiJson)
                multi.keys().forEach { key ->
                    val arr = multi.optJSONArray(key) ?: return@forEach
                    val list = mutableListOf<Long>()
                    for (i in 0 until arr.length()) list.add(arr.optLong(i))
                    if (list.isNotEmpty()) bookmarkMarks[key] = list
                }
            }
            // Закладки старого формата (одна на песню) переносим в новый список.
            bookmarkPositions.forEach { (key, position) ->
                if (!bookmarkMarks.containsKey(key)) bookmarkMarks[key] = mutableListOf(position)
            }
            val json = prefs.getString(LIBRARY_KEY, null) ?: return
            val array = JSONArray(json)
            val restored = mutableListOf<Track>()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                restored.add(Track(
                    Uri.parse(item.getString("uri")),
                    item.getString("title"),
                    item.getString("artist"),
                    item.getLong("size"),
                    item.optString("album", ""),
                    item.optLong("dateModified", 0L),
                    item.optString("fingerprint").takeIf { it.isNotBlank() },
                    item.optString("contentHash").takeIf { it.isNotBlank() },
                    item.optString("folderName", ""),
                    item.optLong("dateAdded", 0L),
                    item.optLong("durationMs", 0L),
                    item.optInt("year", 0),
                    genre = item.optString("genre", "")
                ))
            }
            tracks.clear()
            tracks.addAll(restored)
            loadCueVirtualTracks()
            rebuildAutoPlaylists(restored)
            cachedScanByUri.clear()
            val cacheJson = getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).getString(SCAN_CACHE_KEY, null)
            if (cacheJson != null) {
                val cacheArray = JSONArray(cacheJson)
                for (i in 0 until cacheArray.length()) {
                    val item = cacheArray.getJSONObject(i)
                    val cached = Track(
                        Uri.parse(item.getString("uri")), item.getString("title"), item.getString("artist"),
                        item.getLong("size"), item.optString("album", ""), item.optLong("dateModified", 0L),
                        item.optString("fingerprint").takeIf { it.isNotBlank() },
                        item.optString("contentHash").takeIf { it.isNotBlank() },
                        item.optString("folderName", ""),
                        item.optLong("dateAdded", 0L),
                        item.optLong("durationMs", 0L),
                        item.optInt("year", 0),
                        genre = item.optString("genre", "")
                    )
                    cachedScanByUri[cached.uri.toString()] = cached
                }
            } else {
                restored.forEach { cachedScanByUri[it.uri.toString()] = it }
            }
        } catch (_: Exception) {
            tracks.clear()
            getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit().remove(LIBRARY_KEY).apply()
        }
    }

    private fun saveLibrary(library: List<Track>) {
        val array = JSONArray()
        library.forEach { track ->
            array.put(JSONObject().apply {
                put("uri", track.uri.toString())
                put("title", track.title)
                put("artist", track.artist)
                put("size", track.size)
                put("album", track.album)
                put("dateModified", track.dateModified)
                put("fingerprint", track.fingerprint ?: "")
                put("contentHash", track.contentHash ?: "")
                put("folderName", track.folderName)
                put("dateAdded", track.dateAdded)
                put("durationMs", track.durationMs)
                put("year", track.year)
                put("genre", track.genre)
            })
        }
        getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit()
            .putString(LIBRARY_KEY, array.toString())
            .apply()
    }

    private fun saveScanCache(library: List<Track>) {
        val array = JSONArray()
        library.forEach { track ->
            array.put(JSONObject().apply {
                put("uri", track.uri.toString()); put("title", track.title); put("artist", track.artist)
                put("size", track.size); put("album", track.album); put("dateModified", track.dateModified)
                put("fingerprint", track.fingerprint ?: ""); put("contentHash", track.contentHash ?: "")
                put("folderName", track.folderName)
                put("dateAdded", track.dateAdded)
                put("durationMs", track.durationMs)
                put("year", track.year)
                put("genre", track.genre)
            })
        }
        getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit().putString(SCAN_CACHE_KEY, array.toString()).apply()
        cachedScanByUri.clear()
        library.forEach { cachedScanByUri[it.uri.toString()] = it }
    }

    private fun canonicalArtistName(rawArtist: String): String {
        val artist = rawArtist.trim()
        if (artist.isBlank() || artist.equals("<unknown>", true) || artist.equals("unknown", true) ||
            artist.equals("Неизвестный исполнитель", true)) return "Другое"

        // MediaStore can expose the same band under different case, punctuation,
        // spacing, or common abbreviated spellings. Merge only clear aliases.
        val compact = artist.lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .filter { it.isLetterOrDigit() }
        if (compact.contains("гражданскаяоборона") || compact == "гроб" ||
            compact == "civildefense" || compact == "civildéfense") {
            return "Гражданская Оборона"
        }
        return artist.replace(Regex("\\s+"), " ").trim()
    }

    private fun rebuildAutoPlaylists(library: List<Track>) {
        autoPlaylists.clear()
        // Group by normalized embedded artist metadata, independent of folders.
        val tracksByArtist = library.groupBy { canonicalArtistName(it.artist) }
        val otherTracks = mutableListOf<Track>()

        tracksByArtist.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (artistName, artistTracks) ->
            if (artistName.equals("Другое", ignoreCase = true) || artistTracks.size < 5) {
                otherTracks.addAll(artistTracks)
            } else {
                autoPlaylists[artistName] = artistTracks.map { it.uri.toString() }.toMutableList()
            }
        }

        if (otherTracks.isNotEmpty()) {
            autoPlaylists["Другое"] = otherTracks.map { it.uri.toString() }.toMutableList()
        }
    }

    private fun saveFavorites() {
        getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit()
            .putStringSet(FAVORITES_KEY, favoriteUris.toSet()).apply()
    }

    private fun saveBookmarks() {
        val json = JSONObject()
        bookmarkPositions.forEach { (uri, position) -> json.put(uri, position) }
        val multi = JSONObject()
        bookmarkMarks.forEach { (uri, list) -> multi.put(uri, JSONArray(list)) }
        getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit()
            .putString(BOOKMARKS_KEY, json.toString())
            .putString(BOOKMARKS_MULTI_KEY, multi.toString())
            .apply()
    }

    private fun showFavorites() {
        requestedDrawerIndex = 8
        setActiveDrawerItem(8)
        requestedPlaylistTitle = "Избранное"
        activeCustomPlaylistName = null
        activeAutoPlaylistName = null
        showingBookmarks = false
        displayedTracksOverride = tracks.filter { favoriteUris.contains(it.uri.toString()) }
        activeArtistFilter = null
        openPlaylistScreen(false)
        toolbarTitle.text = "Избранное"
    }

    private fun showBookmarks() {
        requestedDrawerIndex = 7
        setActiveDrawerItem(7)
        requestedPlaylistTitle = "Закладки"
        activeCustomPlaylistName = null
        activeAutoPlaylistName = null
        showingBookmarks = true
        displayedTracksOverride = tracks.filter { bookmarkPositions.containsKey(it.uri.toString()) }
        activeArtistFilter = null
        openPlaylistScreen(false)
        toolbarTitle.text = "Закладки"
    }

    private fun toggleFavorite(track: Track) {
        val key = track.uri.toString()
        val wasAdded = favoriteUris.add(key)
        if (!wasAdded) favoriteUris.remove(key)
        else if (favoriteUris.size == 1) unlockGoydaAchievement("first_favorite", "В золотом фонде", "Ты сохранил первую любимую гойду.")
        saveFavorites()
        if (currentScreen == SCREEN_PLAYLIST && displayedTracksOverride != null && toolbarTitle.text == "Избранное") showFavorites()
        else if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
        if (::status.isInitialized) status.text = if (favoriteUris.contains(key)) "Гойда добавлена в избранное" else "Гойда убрана из избранного"
    }

    private fun addBookmark(track: Track) {
        val player = controller
        val currentUri = player?.currentMediaItem?.localConfiguration?.uri
        val position = (if (currentUri == track.uri) player.currentPosition else 0L).coerceAtLeast(0L)
        val key = track.uri.toString()
        val list = bookmarkMarks.getOrPut(key) { mutableListOf() }
        if (list.none { kotlin.math.abs(it - position) < 1000L }) {
            list.add(position)
            list.sort()
        }
        bookmarkPositions[key] = position
        saveBookmarks()
        if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
        if (::status.isInitialized) status.text = "Музыкальная закладка сохранена: ${track.title} · ${bookmarkTime(position)} (всего ${list.size})"
    }

    private fun bookmarkTime(positionMs: Long): String {
        val total = (positionMs / 1000L).toInt()
        val hours = total / 3600
        val minutes = (total / 60) % 60
        val seconds = total % 60
        return if (hours > 0) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    private fun showTrackBookmarks(track: Track) {
        val key = track.uri.toString()
        val marks = bookmarkMarks[key]?.toList() ?: emptyList()
        if (marks.isEmpty()) {
            status.text = "В этой песне нет закладок."
            return
        }
        val labels = marks.map { "▶  ${bookmarkTime(it)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(goydaText("Закладки: ${track.title}"))
            .setItems(labels) { _, which ->
                val position = marks[which]
                AlertDialog.Builder(this)
                    .setTitle(bookmarkTime(position))
                    .setItems(arrayOf("Перейти", "Удалить")) { _, action ->
                        if (action == 0) jumpToBookmark(track, position) else removeBookmark(track, position)
                    }
                    .show()
            }
            .setNegativeButton(goydaText("Закрыть"), null)
            .setNeutralButton(goydaText("Удалить все")) { _, _ -> removeAllBookmarks(track) }
            .show()
    }

    private fun jumpToBookmark(track: Track, position: Long) {
        val currentUri = controller?.currentMediaItem?.localConfiguration?.uri
        if (currentUri != track.uri) playTrackList(displayedTracksOverride ?: tracks, track)
        controller?.seekTo(position)
    }

    private fun removeBookmark(track: Track, position: Long) {
        val key = track.uri.toString()
        val list = bookmarkMarks[key]
        list?.remove(position)
        if (list == null || list.isEmpty()) {
            bookmarkMarks.remove(key)
            bookmarkPositions.remove(key)
        } else {
            bookmarkPositions[key] = list.last()
        }
        saveBookmarks()
        status.text = "Закладка удалена."
        if (showingBookmarks && currentScreen == SCREEN_PLAYLIST) showBookmarks()
    }

    private fun removeAllBookmarks(track: Track) {
        val key = track.uri.toString()
        bookmarkMarks.remove(key)
        bookmarkPositions.remove(key)
        saveBookmarks()
        status.text = "Все закладки песни удалены."
        if (showingBookmarks && currentScreen == SCREEN_PLAYLIST) showBookmarks()
    }

    private fun scanMusic() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(permission)
            return
        }
        if (scanInProgress) {
            if (::status.isInitialized) status.text = "Гойду уже ищу…"
            return
        }
        scanInProgress = true
        scanStartedAt = SystemClock.elapsedRealtime()
        ContextCompat.startForegroundService(this, Intent(this, ScanKeepAliveService::class.java))
        if (::scanButton.isInitialized) scanButton.isEnabled = false
        val isInitialFullScan = !hasCompletedInitialScan
        scanStatusBase = if (isInitialFullScan) "Ищу гойду по всей библиотеке…" else "Ищу новую гойду среди добавленных и изменённых песен…"
        if (::status.isInitialized) status.text = "$scanStatusBase · 00:00"
        uiHandler.removeCallbacks(scanTimerUpdater)
        uiHandler.postDelayed(scanTimerUpdater, 1000L)
        scanExecutor.execute {
            try {
                val oldByUri = cachedScanByUri.toMap()
                val queryStartedAt = SystemClock.elapsedRealtime()
                val candidates = queryMusicFiles()
                val queryMillis = SystemClock.elapsedRealtime() - queryStartedAt
                val prepareStartedAt = SystemClock.elapsedRealtime()
                var reusedCount = 0
                val prepared = ArrayList<Track>(candidates.size)
                for (fresh in candidates) {
                    val old = oldByUri[fresh.uri.toString()]
                    if (old != null && old.size == fresh.size && old.dateModified == fresh.dateModified) {
                        reusedCount++
                        prepared.add(fresh.copy(fingerprint = old.fingerprint, contentHash = old.contentHash))
                    } else {
                        prepared.add(fresh)
                    }
                }
                val prepareMillis = SystemClock.elapsedRealtime() - prepareStartedAt
                val dedupStartedAt = SystemClock.elapsedRealtime()
                val unique = removeExactDuplicates(prepared)
                val dedupMillis = SystemClock.elapsedRealtime() - dedupStartedAt
                val sorted = unique.sortedBy { it.title.lowercase(Locale.getDefault()) }
                val saveStartedAt = SystemClock.elapsedRealtime()
                saveLibrary(sorted)
                saveScanCache(lastScanCache)
                val saveMillis = SystemClock.elapsedRealtime() - saveStartedAt
                val scanElapsedSeconds = ((SystemClock.elapsedRealtime() - scanStartedAt) / 1000L).coerceAtLeast(0L)
                getSharedPreferences(LIBRARY_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(INITIAL_SCAN_COMPLETE_KEY, true).apply()
                scanRevision++
                stopService(Intent(this, ScanKeepAliveService::class.java))
                runOnUiThread {
                    scanInProgress = false
                    uiHandler.removeCallbacks(scanTimerUpdater)
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tracks.clear()
                    tracks.addAll(sorted)
                    rebuildAutoPlaylists(sorted)
                    // Remove MediaStore entries that no longer exist from saved
                    // user playlists as well; otherwise stale URI counts remain.
                    loadCueVirtualTracks()
                    val availableUris = sorted.mapTo(HashSet()) { it.uri.toString() }
                    var customPlaylistsChanged = false
                    customPlaylists.forEach { (playlistName, playlist) ->
                        if (playlistName !in cueVirtualTracks && playlist.removeAll { it !in availableUris }) customPlaylistsChanged = true
                    }
                    if (customPlaylistsChanged) saveCustomPlaylists()
                    hasCompletedInitialScan = true
                    if (::scanButton.isInitialized) scanButton.isEnabled = true
                    val removed = candidates.size - tracks.size
                    val civilDefenseCount = sorted.count { canonicalArtistName(it.artist) == "Гражданская Оборона" }
                    val elapsedLabel = formatElapsed(scanElapsedSeconds)
                    val stageLabel = "MediaStore ${formatElapsed(queryMillis / 1000L)} · подготовка ${formatElapsed(prepareMillis / 1000L)} · дубликаты ${formatElapsed(dedupMillis / 1000L)} · запись ${formatElapsed(saveMillis / 1000L)}"
                    val base = "Найдено песен: ${tracks.size}"
                    if (tracks.size >= 500) unlockGoydaAchievement("library_500", "Библиотечный магнат", "В твоей коллекции уже 500 треков.")
                    val scanQuip = listOf("Операция завершена. Пыль с пластинок сдута.", "Музыкальная разведка докладывает: всё найдено.", "Сканер выжил. Библиотека тоже.", "Гойда пересчитана, можно слушать.").random()
                    if (::status.isInitialized) status.text = if (candidates.isEmpty()) "Музыка не найдена. Нажми кнопку, когда добавишь песни. · $elapsedLabel" else "$base · Гражданская Оборона: $civilDefenseCount · ${if (removed > 0) "скрыто копий: $removed · " else ""}кэш: $reusedCount · время: $elapsedLabel · $stageLabel · $scanQuip"
                    if (currentScreen == SCREEN_PLAYLIST) renderTrackList()
                    prepareQueue()
                }
            } catch (e: Exception) {
                scanRevision++
                stopService(Intent(this, ScanKeepAliveService::class.java))
                runOnUiThread {
                    scanInProgress = false
                    uiHandler.removeCallbacks(scanTimerUpdater)
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (::scanButton.isInitialized) scanButton.isEnabled = true
                    if (::status.isInitialized) status.text = "Не удалось обновить библиотеку: ${e.localizedMessage ?: e.javaClass.simpleName}. Сохранённая библиотека не изменена."
                }
            }
        }
    }

    private fun queryMusicFiles(): MutableList<Track> {
        val candidates = mutableListOf<Track>()
        val folderColumn = if (Build.VERSION.SDK_INT >= 29) MediaStore.Audio.Media.RELATIVE_PATH else MediaStore.Audio.Media.DATA
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.YEAR,
            folderColumn,
            MediaStore.Audio.Media.DISPLAY_NAME
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val collections = if (Build.VERSION.SDK_INT >= 29) MediaStore.getExternalVolumeNames(this).map { MediaStore.Audio.Media.getContentUri(it) }
            else listOf(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
        for (collection in collections) {
            val cursor: Cursor? = contentResolver.query(collection, projection, selection, null, null)
            cursor?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val modifiedCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val addedCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val durationCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val yearCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
                val folderCol = c.getColumnIndexOrThrow(folderColumn)
                val displayNameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val uri = Uri.withAppendedPath(collection, c.getLong(idCol).toString())
                    val title = c.getString(titleCol)?.takeIf { it.isNotBlank() } ?: "Без названия"
                    val artist = c.getString(artistCol)?.takeIf { it.isNotBlank() } ?: "Неизвестный исполнитель"
                    val album = c.getString(albumCol)?.takeIf { it.isNotBlank() } ?: ""
                    val folderValue = c.getString(folderCol).orEmpty()
                    val displayName = c.getString(displayNameCol)?.takeIf { it.isNotBlank() } ?: title
                    val fullPath = if (Build.VERSION.SDK_INT >= 29) {
                        "${folderValue.trimEnd('/')}/$displayName"
                    } else {
                        folderValue
                    }
                    val folderName = if (Build.VERSION.SDK_INT >= 29) {
                        val relative = folderValue.trimEnd('/')
                        if (relative.contains('/')) relative.substringAfterLast('/').trim() else ""
                    } else {
                        File(folderValue).parentFile?.name?.trim().orEmpty()
                    }
                    candidates.add(Track(
                        uri, title, artist, c.getLong(sizeCol), album, c.getLong(modifiedCol),
                        folderName = folderName,
                        dateAdded = c.getLong(addedCol),
                        durationMs = c.getLong(durationCol),
                        year = if (c.isNull(yearCol)) 0 else c.getInt(yearCol),
                        filePath = fullPath
                    ))
                }
            }
        }
        return attachGenres(candidates)
    }

    private fun attachGenres(candidates: List<Track>): MutableList<Track> {
        if (candidates.isEmpty()) return candidates.toMutableList()
        val genreByUri = mutableMapOf<String, MutableSet<String>>()
        val volumes = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.getExternalVolumeNames(this).toList()
        } else {
            listOf("external")
        }

        for (volume in volumes) {
            val genresUri = MediaStore.Audio.Genres.getContentUri(volume)
            try {
                contentResolver.query(
                    genresUri,
                    arrayOf(MediaStore.Audio.Genres._ID, MediaStore.Audio.Genres.NAME),
                    null, null, null
                )?.use { genres ->
                    val idColumn = genres.getColumnIndexOrThrow(MediaStore.Audio.Genres._ID)
                    val nameColumn = genres.getColumnIndexOrThrow(MediaStore.Audio.Genres.NAME)
                    while (genres.moveToNext()) {
                        val genreId = genres.getLong(idColumn)
                        val genreName = genres.getString(nameColumn)?.trim().orEmpty()
                        if (genreName.isBlank()) continue
                        val membersUri = MediaStore.Audio.Genres.Members.getContentUri(volume, genreId)
                        val mediaUri = MediaStore.Audio.Media.getContentUri(volume)
                        contentResolver.query(
                            membersUri,
                            arrayOf(MediaStore.Audio.Media._ID),
                            null, null, null
                        )?.use { members ->
                            val memberIdColumn = members.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                            while (members.moveToNext()) {
                                val trackUri = Uri.withAppendedPath(mediaUri, members.getLong(memberIdColumn).toString()).toString()
                                genreByUri.getOrPut(trackUri) { linkedSetOf() }.add(genreName)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Providers without genre membership keep tracks under "Без жанра".
            }
        }

        return candidates.map { track ->
            val names = genreByUri[track.uri.toString()].orEmpty()
            track.copy(genre = names.sorted().joinToString(", "))
        }.toMutableList()
    }

    private fun removeExactDuplicates(candidates: List<Track>): List<Track> {
        // Compare file content independently of MediaStore metadata. The same audio
        // bytes can be indexed with different album/artist tags or through different
        // external-volume URIs; metadata must not split those candidates into groups.
        val unique = mutableListOf<Track>()
        val processed = LinkedHashMap<String, Track>()

        for (sizeGroup in candidates.groupBy { it.size }.values) {
            val sampled = sizeGroup.map { original ->
                val track = if (original.fingerprint != null) {
                    original
                } else {
                    original.copy(fingerprint = quickFingerprint(original))
                }
                processed[track.uri.toString()] = track
                track
            }

            for (sampleGroup in sampled.groupBy {
                it.fingerprint ?: "URI:${it.uri}"
            }.values) {
                if (sampleGroup.size == 1) {
                    unique.add(sampleGroup.first())
                    continue
                }

                val seenHashes = HashSet<String>()
                val seenUris = HashSet<String>()

                // Prefer the newest MediaStore row when duplicate rows expose
                // different metadata for the same underlying audio bytes.
                val ordered = sampleGroup.sortedWith(
                    compareByDescending<Track> { it.dateModified }
                        .thenByDescending { it.dateAdded }
                        .thenBy { it.uri.toString() }
                )

                for (track in ordered) {
                    val hash = track.contentHash ?: sha256(track.uri)
                    val updated = if (hash != null && track.contentHash == null) {
                        track.copy(contentHash = hash)
                    } else {
                        track
                    }
                    processed[updated.uri.toString()] = updated

                    if (hash == null) {
                        if (seenUris.add(updated.uri.toString())) unique.add(updated)
                    } else if (seenHashes.add(hash)) {
                        unique.add(updated)
                    }
                }
            }
        }

        lastScanCache = processed.values.toList()
        return unique
    }

    private fun quickFingerprint(track: Track): String? {
        return try {
            val sampleSize = 8 * 1024
            val digest = MessageDigest.getInstance("SHA-256")
            val descriptor = contentResolver.openFileDescriptor(track.uri, "r") ?: return null
            descriptor.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).use { stream ->
                    val channel = stream.channel
                    val first = ByteArray(sampleSize)
                    channel.position(0L)
                    val firstBuffer = java.nio.ByteBuffer.wrap(first)
                    while (firstBuffer.hasRemaining() && channel.read(firstBuffer) > 0) { }
                    digest.update(first, 0, firstBuffer.position())
                    val tailStart = (track.size - sampleSize).coerceAtLeast(0L)
                    channel.position(tailStart)
                    val last = ByteArray(sampleSize)
                    val lastBuffer = java.nio.ByteBuffer.wrap(last)
                    while (lastBuffer.hasRemaining() && channel.read(lastBuffer) > 0) { }
                    digest.update(last, 0, lastBuffer.position())
                }
            }
            digest.update(java.nio.ByteBuffer.allocate(java.lang.Long.BYTES).putLong(track.size).array())
            digest.digest().toHexString()
        } catch (_: Exception) { null }
    }

    private fun sha256(uri: Uri): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            } ?: return null
            digest.digest().toHexString()
        } catch (_: Exception) { null }
    }

    private fun ByteArray.toHexString(): String {
        val digits = "0123456789abcdef"
        val output = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xFF
            output[index * 2] = digits[value ushr 4]
            output[index * 2 + 1] = digits[value and 0x0F]
        }
        return String(output)
    }

    private fun renderTrackList() {
        if (!::list.isInitialized || currentScreen != SCREEN_PLAYLIST) return
        val query = searchField.text?.toString()?.trim()?.lowercase(Locale.getDefault()).orEmpty()
        val sourceTracks = when {
            activeCustomPlaylistName != null -> {
                val name = activeCustomPlaylistName.orEmpty()
                cueVirtualTracks[name]?.toList() ?: run {
                    val uris = customPlaylists[name].orEmpty().toSet()
                    tracks.filter { uris.contains(it.uri.toString()) }
                }
            }
            activeAutoPlaylistName != null -> {
                val uris = activeAutoPlaylistName?.let { autoPlaylists[it] }.orEmpty().toSet()
                tracks.filter { uris.contains(it.uri.toString()) }
            }
            else -> displayedTracksOverride ?: tracks
        }
        currentTrackPlaybackSource = sourceTracks
        visibleTrackItems = sortedTracks(sourceTracks.filter { track ->
            val notBlocked = !blacklistedUris.contains(track.uri.toString())
            val queryMatch = query.isEmpty() || track.title.lowercase(Locale.getDefault()).contains(query) || track.artist.lowercase(Locale.getDefault()).contains(query)
            val groupMatch = when {
                activeArtistFilter == null -> true
                activeArtistFilter!!.startsWith("ALBUM:") -> track.album == activeArtistFilter!!.removePrefix("ALBUM:")
                else -> track.artist == activeArtistFilter
            }
            notBlocked && queryMatch && groupMatch
        })
        emptyTrackListMessage = if (query.isEmpty()) {
            "Пока здесь тихо — добавь музыку в этот сборник."
        } else {
            "По этому запросу гойда не найдена."
        }
        trackListAdapter?.notifyDataSetChanged()
        if (query.isNotEmpty() && ::status.isInitialized) status.text = "Найдено ${visibleTrackItems.size} совпадений"
    }

    /** Android 11+ требует явного разрешения на запись в файл, которым приложение не владеет. */
    private fun startArtworkEmbed(track: Track) {
        if (track.artist.isBlank() || track.album.isBlank()) {
            status.text = "Для поиска обложки нужны исполнитель и альбом."
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingArtworkTrack = track
            try {
                val request = MediaStore.createWriteRequest(contentResolver, listOf(track.uri))
                artworkPermissionLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                pendingArtworkTrack = null
                status.text = "Не удалось запросить доступ к файлу: ${e.localizedMessage ?: e.javaClass.simpleName}"
            }
        } else runArtworkEmbed(track)
    }

    private fun runArtworkEmbed(track: Track) {
        val ext = track.filePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        status.text = "Ищу обложку для ${track.title}…"
        artworkExecutor.execute {
            val cover = try { ArtworkRepository.findBytes(this, track.artist, track.album) } catch (_: Exception) { null }
            val saved = cover != null && try { embedArtworkBytes(track, ext, cover) } catch (_: Exception) { false }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::status.isInitialized) {
                    status.text = when {
                        saved -> "Обложка встроена в ${ext.uppercase(Locale.ROOT)}: ${track.title}"
                        cover == null -> "Обложка для «${track.album}» не найдена в сети."
                        else -> "Не удалось встроить обложку: формат файла нестандартный или запись запрещена. Файл не изменён."
                    }
                    if (saved && controller?.currentMediaItem?.localConfiguration?.uri == track.uri) loadArtwork(track.uri)
                }
            }
        }
    }

    private fun embedArtworkBytes(track: Track, ext: String, cover: ByteArray): Boolean = when (ext) {
        "mp3" -> Mp3ArtworkWriter.write(contentResolver, track.uri, cover)
        "flac" -> FlacArtworkWriter.write(contentResolver, track.uri, cover)
        "m4a", "m4b", "mp4" -> M4aArtworkWriter.write(contentResolver, track.uri, cover)
        "ogg", "oga", "opus" -> OggArtworkWriter.write(contentResolver, track.uri, cover)
        else -> false
    }

    private fun showTrackOptions(track: Track) {
        val favoriteLabel = if (favoriteUris.contains(track.uri.toString())) "Убрать из избранного" else "Добавить в избранное"
        val bookmarkLabel = if (bookmarkPositions.containsKey(track.uri.toString())) "Добавить ещё закладку здесь" else "Добавить закладку"
        val blacklistLabel = if (blacklistedUris.contains(track.uri.toString())) "Убрать из чёрного списка" else "В чёрный список"
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        fun add(title: String, action: () -> Unit) { entries.add(title to action) }
        add("ПОГНАЛИ!") {
            if (activeCustomPlaylistName != null || activeAutoPlaylistName != null) playPlaylistTrack(track) else playTrackList(displayedTracksOverride ?: tracks, track)
        }
        add("Информация о песне") { showTrackDialog(track) }
        val artworkFormat = track.filePath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (artworkFormat in ARTWORK_EMBED_FORMATS) {
            add("Скачать и встроить обложку (${artworkFormat.uppercase(Locale.ROOT)})") { startArtworkEmbed(track) }
        }
        add("Редактировать теги") { showTagEditor(listOf(track), track) }
        add("Переименовать файл") { showRenameDialog(track) }
        add("Конвертировать в другой формат") {
            if (convJobs.none { it.uri == track.uri }) convJobs.add(converterJobFor(track))
            showAudioConverter()
        }
        add("Добавить в очередь") {
            if (blacklistedUris.contains(track.uri.toString())) {
                status.text = "Сначала убери песню из чёрного списка."
            } else {
                val item = MediaItem.Builder().setUri(track.uri).setMediaMetadata(
                    MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album).build()
                ).build()
                controller?.addMediaItem(item)
                if (::status.isInitialized) status.text = "Добавлено в очередь: ${track.title}"
            }
        }
        add("Очередь похожих песен") { enqueueSimilarTracks(track) }
        add(favoriteLabel) { toggleFavorite(track) }
        add(bookmarkLabel) { addBookmark(track) }
        val marksCount = bookmarkMarks[track.uri.toString()]?.size ?: 0
        if (marksCount > 0) add("Закладки в песне ($marksCount)") { showTrackBookmarks(track) }
        add("Добавить в плейлист") { showAddTracksToPlaylist(track) }
        add("Поделиться") { shareTrack(track) }
        add(blacklistLabel) { toggleBlacklist(track) }
        if (activeCustomPlaylistName != null) {
            add("Убрать из этого плейлиста") {
                activeCustomPlaylistName?.let { name ->
                    customPlaylists[name]?.remove(track.uri.toString())
                    saveCustomPlaylists()
                    renderTrackList()
                    status.text = "Песня удалена из «$name»"
                }
            }
        }
        AlertDialog.Builder(this).setItems(entries.map { it.first }.toTypedArray()) { _, which ->
            entries.getOrNull(which)?.second?.invoke()
        }.show()
    }

    private fun showRenameDialog(track: Track) {
        val oldName = track.filePath.substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: track.uri.lastPathSegment?.let { Uri.decode(it) } ?: track.title
        val field = EditText(this).apply { setSingleLine(true); setText(oldName); setSelection(text.length) }
        AlertDialog.Builder(this).setTitle(goydaText("Переименовать аудиофайл"))
            .setMessage(goydaText("Расширение файла будет сохранено. Теги песни не изменяются."))
            .setView(field)
            .setNegativeButton(goydaText("Отмена"), null)
            .setPositiveButton(goydaText("Переименовать")) { _, _ -> requestTrackRename(track, field.text.toString()) }
            .show()
    }

    private fun requestTrackRename(track: Track, requestedName: String) {
        val oldName = track.filePath.substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: track.uri.lastPathSegment?.let { Uri.decode(it) }.orEmpty()
        val extension = oldName.substringAfterLast('.', "").takeIf { it.isNotBlank() }
        var base = requestedName.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").trimEnd('.', ' ')
        if (extension != null) {
            if (base.endsWith(".$extension", true)) base = base.dropLast(extension.length + 1)
            base = "$base.$extension"
        }
        if (base.isBlank() || base == oldName) { status.text = "Имя файла не изменено."; return }
        if (base.length > 180) { status.text = "Слишком длинное имя файла (максимум 180 символов)."; return }
        pendingRename = track to base
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val request = MediaStore.createWriteRequest(contentResolver, listOf(track.uri))
                renamePermissionLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                pendingRename = null
                status.text = "Не удалось запросить разрешение на переименование: ${e.localizedMessage}"
            }
        } else applyPendingRename()
    }

    private fun applyPendingRename() {
        val pending = pendingRename ?: return
        pendingRename = null
        val (track, newName) = pending
        try {
            val values = ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME, newName) }
            val changed = contentResolver.update(track.uri, values, null, null)
            if (changed <= 0) error("Хранилище не подтвердило изменение имени")
            val updatedPath = track.filePath.substringBeforeLast('/', "").let { if (it.isBlank()) newName else "$it/$newName" }
            val updated = track.copy(filePath = updatedPath, fingerprint = null, contentHash = null)
            val index = tracks.indexOfFirst { it.uri == track.uri }
            if (index >= 0) tracks[index] = updated
            cachedScanByUri[track.uri.toString()] = updated
            displayedTracksOverride = displayedTracksOverride?.map { if (it.uri == track.uri) updated else it }
            status.text = "Файл переименован: $newName. Обновляю библиотеку…"
            scanMusic()
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT == 29 && e is RecoverableSecurityException) {
                pendingRename = track to newName
                try {
                    renamePermissionLauncher.launch(IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build())
                } catch (requestError: Exception) {
                    pendingRename = null
                    status.text = "Не удалось запросить разрешение: ${requestError.localizedMessage}"
                }
            } else {
                status.text = "Нет разрешения на переименование: ${e.localizedMessage ?: e.javaClass.simpleName}"
            }
        } catch (e: Exception) {
            status.text = "Не удалось переименовать файл: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun runIntegrityCheck() {
        if (scanInProgress) { status.text = "Дождись завершения сканирования библиотеки."; return }
        status.text = "Проверяю доступность ${tracks.size} аудиофайлов…"
        val snapshot = tracks.toList()
        scanExecutor.execute {
            var readable = 0
            var inaccessible = 0
            var empty = 0
            val failedNames = mutableListOf<String>()
            snapshot.forEach { track ->
                if (track.size <= 0L) { empty++; if (failedNames.size < 12) failedNames.add("${track.artist} — ${track.title} (нулевой размер)"); return@forEach }
                try {
                    contentResolver.openFileDescriptor(track.uri, "r")?.use { readable++ } ?: run {
                        inaccessible++
                        if (failedNames.size < 12) failedNames.add("${track.artist} — ${track.title}")
                    }
                } catch (_: Exception) {
                    inaccessible++
                    if (failedNames.size < 12) failedNames.add("${track.artist} — ${track.title}")
                }
            }
            val knownUris = snapshot.mapTo(HashSet()) { it.uri.toString() }
            val stalePlaylistEntries = customPlaylists.values.sumOf { entries -> entries.count { it !in knownUris } }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val details = if (failedNames.isEmpty()) "\nВсе проверенные файлы доступны." else "\n\nПервые проблемы:\n" + failedNames.joinToString("\n")
                AlertDialog.Builder(this)
                    .setTitle(goydaText("Проверка целостности завершена"))
                    .setMessage(goydaText("Всего записей: ${snapshot.size}\nДоступны: $readable\nНедоступны: $inaccessible\nС нулевым размером: $empty\nУстаревшие записи плейлистов: $stalePlaylistEntries$details\n\nНичего не удалялось и не изменялось."))
                    .setPositiveButton(goydaText("Понятно"), null).show()
                status.text = "Проверка завершена: доступно $readable, проблем ${inaccessible + empty}."
            }
        }
    }

    private var convScanDone = false

    private fun converterJobFor(track: Track): ConversionManager.Job {
        val fileName = track.filePath.substringAfterLast('/').takeIf { it.isNotBlank() } ?: "${track.artist} - ${track.title}"
        return ConversionManager.Job(track.uri, fileName, track.title, track.artist, track.album)
    }

    private fun convButton(textValue: String, enabled: Boolean = true, action: () -> Unit): Button = Button(this).apply {
        text = textValue
        isAllCaps = false
        backgroundTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
        setTextColor(COLOR_ON_ACCENT)
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
        setOnClickListener { action() }
    }

    private fun convChips(options: List<Triple<String, Int, Boolean>>, selected: Int, onPick: (Int) -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        options.forEach { (text, value, enabled) ->
            val isSelected = value == selected
            val chip = label(text, 13f, if (isSelected) COLOR_ON_ACCENT else COLOR_DARK).apply {
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = roundedBackground(if (isSelected) COLOR_ORANGE else COLOR_TOOLBAR, 50)
                alpha = if (enabled) 1f else 0.4f
                isClickable = enabled
                if (enabled) setOnClickListener { onPick(value) }
            }
            row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
        }
        return android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
    }

    private fun showAudioConverter() {
        setActiveDrawerItem(20)
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = goydaText("Аудиоконвертер")
        contentHost.removeAllViews()
        val manager = ConversionManager
        val running = manager.running
        val format = ConvertFormat.fromKey(convPrefs.getString("format", ConvertFormat.M4A.key))
        val bitrate = convPrefs.getInt("bitrate", 192)
        val rate = convPrefs.getInt("rate", 0)
        val channels = convPrefs.getInt("channels", 0)

        manager.listener = ConversionManager.Listener { structural ->
            if (isFinishing || isDestroyed) return@Listener
            if (structural && !manager.running && manager.finished && !convScanDone) {
                convScanDone = true
                if (manager.results.any { it.success }) scanMusic()
            }
            if (convRoot?.isAttachedToWindow != true) return@Listener
            if (structural) showAudioConverter() else updateConverterProgress()
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        fun section(title: String) = body.addView(label(title, 12f, COLOR_ORANGE).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(18), 0, dp(8))
        })

        body.addView(label("Конвертация без сторонних библиотек: используются кодеки самой Android. Исходные файлы не изменяются, результат сохраняется в «Музыка/${AudioConverter.OUTPUT_FOLDER}».", 13f, COLOR_MUTED))

        section("ФАЙЛЫ")
        body.addView(label(if (convJobs.isEmpty()) "Файлы не выбраны." else "Выбрано файлов: ${convJobs.size}", 15f, COLOR_DARK))
        convJobs.take(25).forEach { job ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(label(job.displayName, 13f, COLOR_MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (!running) row.addView(label("✕", 16f, COLOR_DARK).apply {
                setPadding(dp(14), dp(8), dp(4), dp(8))
                setOnClickListener { convJobs.remove(job); showAudioConverter() }
            })
            body.addView(row, matchWidth())
        }
        if (convJobs.size > 25) body.addView(label("…и ещё ${convJobs.size - 25}", 12f, COLOR_MUTED))
        val sourceRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        sourceRow.addView(convButton("Выбрать из библиотеки", !running) { showConverterTrackPicker() }, matchWidth())
        sourceRow.addView(convButton("Выбрать аудиофайлы на устройстве", !running) { convFilesLauncher.launch(arrayOf("audio/*", "application/ogg")) }, matchWidth())
        if (convJobs.isNotEmpty() && !running) sourceRow.addView(convButton("Очистить список") { convJobs.clear(); showAudioConverter() }, matchWidth())
        body.addView(sourceRow, matchWidth())

        section("ФОРМАТ")
        body.addView(convChips(ConvertFormat.values().map {
            Triple(if (it.isAvailable) it.label else "${it.label} · Android 10+", it.ordinal, it.isAvailable && !running)
        }, format.ordinal) { ordinal ->
            convPrefs.edit().putString("format", ConvertFormat.values()[ordinal].key).apply()
            showAudioConverter()
        })
        body.addView(label(when (format) {
            ConvertFormat.WAV -> "Без сжатия: файлы получаются большими, качество равно декодированному исходнику."
            ConvertFormat.FLAC -> "Сжатие без потерь: качество исходного PCM сохраняется, размер примерно вдвое меньше WAV. Нужен Android 8.1+; в заголовке нет общей длительности."
            ConvertFormat.M4A -> "AAC-LC в контейнере M4A: хорошая совместимость, подходит для телефонов и плееров."
            ConvertFormat.OPUS -> "Opus в OGG: высокое качество при малом размере. Частота всегда 48 кГц. Нужен Android 10+."
        }, 12f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, 0) })

        if (format.lossy) {
            section("БИТРЕЙТ")
            body.addView(convChips(listOf(64, 96, 128, 160, 192, 256, 320).map { Triple("$it кбит/с", it, !running) }, bitrate) {
                convPrefs.edit().putInt("bitrate", it).apply()
                showAudioConverter()
            })
        }
        if (format != ConvertFormat.OPUS) {
            section("ЧАСТОТА ДИСКРЕТИЗАЦИИ")
            body.addView(convChips(listOf(
                Triple("Как в оригинале", 0, !running), Triple("22,05 кГц", 22050, !running),
                Triple("44,1 кГц", 44100, !running), Triple("48 кГц", 48000, !running)
            ), rate) {
                convPrefs.edit().putInt("rate", it).apply()
                showAudioConverter()
            })
        }
        section("КАНАЛЫ")
        body.addView(convChips(listOf(
            Triple("Как в оригинале", 0, !running), Triple("Моно", 1, !running), Triple("Стерео", 2, !running)
        ), channels) {
            convPrefs.edit().putInt("channels", it).apply()
            showAudioConverter()
        })

        section("ЗАПУСК")
        if (running) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
            val text = label("", 13f, COLOR_DARK).apply { setPadding(0, dp(6), 0, dp(6)) }
            convProgressBar = bar
            convProgressText = text
            body.addView(text, matchWidth())
            body.addView(bar, matchWidth())
            body.addView(convButton(if (manager.cancelRequested) "Отмена запрошена…" else "Отменить", !manager.cancelRequested) {
                manager.cancel()
                showAudioConverter()
            }, matchWidth())
            updateConverterProgress()
        } else {
            convProgressBar = null
            convProgressText = null
            body.addView(convButton("Начать конвертацию", convJobs.isNotEmpty()) {
                convScanDone = false
                if (manager.start(this, convJobs.toList(), ConvertOptions(format, bitrate, rate, channels))) {
                    convJobs.clear()
                    showAudioConverter()
                }
            }, matchWidth())
            if (format.lossy) body.addView(label("Если исходник уже сжат (MP3, AAC), повторное сжатие немного ухудшит звук, а «большее» качество не вернёт потерянное.", 12f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, 0) })
        }

        val results = manager.results
        if (results.isNotEmpty()) {
            section(if (manager.finished) "РЕЗУЛЬТАТ: ${results.count { it.success }} из ${results.size}" else "УЖЕ СДЕЛАНО")
            results.forEach { r ->
                body.addView(label((if (r.success) "✓  " else "✕  ") + r.name + "\n      " + r.message, 12f, if (r.success) COLOR_DARK else COLOR_MUTED).apply { setPadding(0, dp(4), 0, dp(4)) }, matchWidth())
            }
            if (!running) body.addView(convButton("Очистить результаты") { manager.clearFinished(); showAudioConverter() }, matchWidth())
        }

        body.addView(label("Не поддерживается: MP3 (в Android нет встроенного кодировщика), перенос тегов и обложки в новый файл. Название и исполнитель записываются только в медиатеку устройства. Частота меняется простой линейной интерполяцией.", 11f, COLOR_MUTED).apply { setPadding(0, dp(18), 0, 0) })

        val scroll = ScrollView(this).apply { addView(body) }
        convRoot = scroll
        contentHost.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun updateConverterProgress() {
        val bar = convProgressBar ?: return
        val text = convProgressText ?: return
        val manager = ConversionManager
        val fraction = manager.fraction
        val percent = if (fraction >= 0f) " · ${(fraction * 100).toInt()}%" else ""
        text.text = "Файл ${manager.index + 1} из ${manager.total}: ${manager.currentName}$percent"
        bar.isIndeterminate = fraction < 0f
        if (fraction >= 0f) bar.progress = (fraction * 1000).toInt()
    }

    private fun showConverterTrackPicker() {
        if (tracks.isEmpty()) { status.text = "Библиотека пуста — сначала просканируй музыку."; return }
        val selected = linkedSetOf<String>()
        var visible: List<Track> = tracks.toList()
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val search = EditText(this).apply { hint = "Поиск: название, исполнитель, альбом"; setSingleLine(true) }
        val listView = ListView(this)
        val adapter = object : BaseAdapter() {
            override fun getCount() = visible.size
            override fun getItem(position: Int) = visible[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val t = visible[position]
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    setPadding(dp(6), dp(10), dp(6), dp(10))
                    textSize = 14f
                    maxLines = 2
                }
                tv.setTextColor(COLOR_DARK)
                tv.text = (if (selected.contains(t.uri.toString())) "☑  " else "☐  ") + "${t.artist} — ${t.title}"
                return tv
            }
        }
        listView.adapter = adapter
        container.addView(search, matchWidth())
        container.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))
        val dialog = AlertDialog.Builder(this)
            .setTitle(goydaText("Выбери треки"))
            .setView(container)
            .setNegativeButton(goydaText("Отмена"), null)
            .setNeutralButton(goydaText("Все найденные"), null)
            .setPositiveButton(goydaText("Добавить")) { _, _ ->
                tracks.filter { selected.contains(it.uri.toString()) }.forEach { t ->
                    if (convJobs.none { it.uri == t.uri }) convJobs.add(converterJobFor(t))
                }
                showAudioConverter()
            }
            .create()
        dialog.show()
        fun refreshButton() { dialog.getButton(AlertDialog.BUTTON_POSITIVE).text = "Добавить (${selected.size})" }
        refreshButton()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            visible.forEach { selected.add(it.uri.toString()) }
            adapter.notifyDataSetChanged()
            refreshButton()
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            val key = visible[position].uri.toString()
            if (!selected.remove(key)) selected.add(key)
            adapter.notifyDataSetChanged()
            refreshButton()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty().trim().lowercase(Locale.ROOT)
                visible = if (q.isEmpty()) tracks.toList() else tracks.filter {
                    it.title.lowercase(Locale.ROOT).contains(q) || it.artist.lowercase(Locale.ROOT).contains(q) ||
                        it.album.lowercase(Locale.ROOT).contains(q)
                }
                adapter.notifyDataSetChanged()
            }
        })
    }

    private fun shareTrack(track: Track) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = contentResolver.getType(track.uri) ?: "audio/*"
                putExtra(Intent.EXTRA_STREAM, track.uri)
                putExtra(Intent.EXTRA_SUBJECT, track.title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Поделиться песней"))
        } catch (e: Exception) {
            status.text = "Не удалось поделиться файлом: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun buildPlayerEqualizerPanel(): View {
        val prefs = getSharedPreferences("equalizer_presets", MODE_PRIVATE)
        val bands = GainAudioProcessor.EQ_BAND_COUNT
        val frequencies = GainAudioProcessor.BAND_FREQUENCIES_HZ
        val values = FloatArray(bands)
        runCatching {
            val raw = prefs.getString("software_bands", null)
            if (!raw.isNullOrBlank()) {
                val array = JSONArray(raw)
                for (i in 0 until minOf(bands, array.length())) values[i] = array.getDouble(i).toFloat().coerceIn(-15f, 15f)
            }
        }
        var enabled = prefs.getBoolean("software_enabled", false)
        var preampDb = (prefs.getInt("software_preamp", 150) - 150) / 10f
        fun sync() {
            val array = JSONArray()
            values.forEach { array.put(it.toDouble()) }
            val preampProgress = ((preampDb * 10f) + 150f).toInt().coerceIn(0, 300)
            prefs.edit()
                .putString("software_bands", array.toString())
                .putInt("software_preamp", preampProgress)
                .putBoolean("software_enabled", enabled)
                .putString("software_preset", if (values.all { kotlin.math.abs(it) < 0.05f } && kotlin.math.abs(preampDb) < 0.05f) "Ровный" else "Пользовательская настройка")
                .apply()
            GainAudioProcessor.setEqualizer(enabled, values, preampDb)
        }
        GainAudioProcessor.setEqualizer(enabled, values, preampDb)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = goydaPanel(COLOR_TOOLBAR, 24)
            elevation = dp(2).toFloat()
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("20-ПОЛОСНЫЙ ЭКВАЛАЙЗЕР", 16f, COLOR_DARK).apply {
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, dp(42), 1f))
        val toggle = Switch(this).apply {
            isChecked = enabled
            setOnCheckedChangeListener { _, checked ->
                enabled = checked
                prefs.edit().putBoolean("software_enabled", checked).apply()
                GainAudioProcessor.setEqualizer(enabled, values, preampDb)
            }
        }
        header.addView(toggle)
        card.addView(header)

        val presetName = label(prefs.getString("software_preset", "Пользовательская настройка") ?: "Пользовательская настройка", 14f, COLOR_DARK)
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        presetRow.addView(presetName, LinearLayout.LayoutParams(0, dp(42), 1f))
        var graph: EqualizerCurveView? = null
        var preampSeek: SeekBar? = null
        presetRow.addView(Button(this).apply {
            text = "Пресеты ▾"
            isAllCaps = false
            setOnClickListener {
                showAimpStylePresetMenu(this, values, presetName, graph, prefs, preampSeek, toggle, { next ->
                    preampDb = next
                    GainAudioProcessor.setEqualizer(enabled, values, preampDb)
                })
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)))
        card.addView(presetRow)

        val curve = EqualizerCurveView(this).apply {
            accentColor = COLOR_ORANGE
            textColor = COLOR_MUTED
            gridColor = COLOR_DIVIDER
            setBands(frequencies, values, -15f, 15f)
            onBandChanged = { index, db ->
                values[index] = db.coerceIn(-15f, 15f)
                presetName.text = "Пользовательская настройка"
                prefs.edit().putString("software_preset", "Пользовательская настройка").apply()
                if (!toggle.isChecked) toggle.isChecked = true
                sync()
            }
        }
        graph = curve
        card.addView(curve, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(250)).apply {
            topMargin = dp(5); bottomMargin = dp(6)
        })

        val preampLabel = label("Предусиление", 13f, COLOR_DARK)
        val preampValue = label(String.format(Locale.US, "%+.1f dB", preampDb), 12f, COLOR_ORANGE_DARK).apply { gravity = Gravity.END }
        val preampRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        preampRow.addView(preampLabel, LinearLayout.LayoutParams(0, dp(28), 1f))
        preampRow.addView(preampValue, LinearLayout.LayoutParams(dp(80), dp(28)))
        card.addView(preampRow)
        val seek = SeekBar(this).apply {
            max = 300
            progress = (preampDb * 10f + 150f).toInt().coerceIn(0, 300)
            progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
            thumbTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    preampDb = (value - 150) / 10f
                    preampValue.text = String.format(Locale.US, "%+.1f dB", preampDb)
                    if (fromUser) {
                        sync()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        preampSeek = seek
        card.addView(seek, matchWidth())

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        actions.addView(Button(this).apply {
            text = "Сохранить пресет"
            isAllCaps = false
            setOnClickListener {
                val input = EditText(this@MainActivity).apply { hint = "Название пресета"; isSingleLine = true }
                AlertDialog.Builder(this@MainActivity).setTitle("Сохранить пресет").setView(input)
                    .setPositiveButton("Сохранить") { _, _ ->
                        val name = input.text.toString().trim()
                        if (name.isNotEmpty()) {
                            val obj = JSONObject()
                            val array = JSONArray()
                            values.forEach { array.put(it.toDouble()) }
                            obj.put("bandsDb", array)
                            obj.put("preampDb", preampDb.toDouble())
                            prefs.edit().putString("custom20_$name", obj.toString()).putString("software_preset", name).apply()
                            presetName.text = name
                        }
                    }.setNegativeButton("Отмена", null).show()
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        actions.addView(Button(this).apply {
            text = "Сброс"
            isAllCaps = false
            setOnClickListener {
                values.fill(0f)
                for (i in values.indices) curve.updateBand(i, 0f)
                preampDb = 0f
                seek.progress = 150
                presetName.text = "Ровный"
                if (!toggle.isChecked) toggle.isChecked = true
                prefs.edit().putInt("software_preamp", 150).putBoolean("software_enabled", true).putString("software_preset", "Ровный").apply()
                sync()
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(8) })
        card.addView(actions)
        card.addView(label("20 независимых полос • изменения применяются прямо во время воспроизведения.", 11f, COLOR_MUTED).apply {
            setPadding(0, dp(6), 0, 0)
        })
        return card
    }

    private fun showAimpStylePresetMenu(
        anchor: View,
        values: FloatArray,
        title: TextView,
        graph: EqualizerCurveView?,
        prefs: android.content.SharedPreferences,
        preamp: SeekBar?,
        toggle: Switch,
        onPreampChanged: (Float) -> Unit
    ) {
        val presets = listOf(
            "Ровный" to floatArrayOf(0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f),
            "Бас" to floatArrayOf(8f,8f,7f,6f,5f,4f,3f,2f,1f,0f,0f,0f,-1f,-1f,-1f,-1f,0f,1f,1f,1f),
            "Глубокий бас" to floatArrayOf(10f,10f,9f,8f,7f,6f,4f,2f,1f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f,0f),
            "Бас + высокие" to floatArrayOf(7f,7f,6f,5f,4f,3f,2f,1f,0f,-1f,-1f,0f,1f,2f,3f,4f,5f,6f,6f,6f),
            "Рок" to floatArrayOf(5f,5f,4f,3f,1f,0f,-1f,-2f,-2f,-1f,1f,2f,3f,4f,4f,4f,4f,4f,4f,3f),
            "Поп" to floatArrayOf(-2f,-1f,0f,2f,3f,4f,4f,3f,2f,1f,0f,-1f,-1f,0f,1f,2f,3f,3f,2f,1f),
            "Джаз" to floatArrayOf(4f,3f,2f,1f,0f,-1f,-1f,0f,1f,2f,2f,1f,0f,0f,1f,2f,3f,4f,4f,5f),
            "Классика" to floatArrayOf(4f,3f,2f,1f,0f,-1f,-1f,0f,1f,2f,2f,1f,0f,0f,1f,2f,3f,4f,4f,4f),
            "Вокал" to floatArrayOf(-4f,-3f,-2f,-1f,0f,1f,2f,3f,4f,5f,5f,4f,3f,2f,1f,0f,-1f,-2f,-2f,-3f),
            "Электроника" to floatArrayOf(6f,6f,5f,4f,2f,0f,-1f,-2f,-2f,-1f,1f,2f,3f,4f,4f,3f,4f,5f,6f,6f),
            "Хип-хоп" to floatArrayOf(7f,7f,6f,5f,3f,2f,1f,0f,-1f,0f,1f,2f,1f,0f,1f,2f,3f,4f,4f,4f)
        )
        fun applyPreset(levels: FloatArray, name: String, preampDb: Float = 0f) {
            for (i in values.indices) {
                values[i] = levels.getOrElse(i) { 0f }.coerceIn(-15f, 15f)
                graph?.updateBand(i, values[i])
            }
            val seekValue = ((preampDb * 10f) + 150f).toInt().coerceIn(0, 300)
            preamp?.progress = seekValue
            prefs.edit().putInt("software_preamp", seekValue).apply()
            onPreampChanged(preampDb)
            if (!toggle.isChecked) toggle.isChecked = true
            val array = JSONArray()
            values.forEach { array.put(it.toDouble()) }
            prefs.edit().putString("software_bands", array.toString()).apply()
            GainAudioProcessor.setEqualizer(true, values, preampDb)
            title.text = name
        }
        PopupMenu(this, anchor).apply {
            presets.forEach { (name, levels) ->
                menu.add(name).setOnMenuItemClickListener { applyPreset(levels, name); true }
            }
            val custom = prefs.all.filterKeys { it.startsWith("custom20_") }.toSortedMap()
            custom.forEach { (key, raw) ->
                menu.add(key.removePrefix("custom20_")).setOnMenuItemClickListener {
                    runCatching {
                        val obj = JSONObject(raw as String)
                        val arr = obj.optJSONArray("bandsDb") ?: JSONArray()
                        val levels = FloatArray(values.size) { i -> arr.optDouble(i, 0.0).toFloat() }
                        applyPreset(levels, key.removePrefix("custom20_"), obj.optDouble("preampDb", 0.0).toFloat())
                    }
                    true
                }
            }
            show()
        }
    }

    private fun showEqualizer() {
        setActiveDrawerItem(6)
        val sessionId = PlaybackService.audioSessionId
        if (sessionId <= 0) {
            AlertDialog.Builder(this).setMessage(goydaText("Сначала запусти воспроизведение песни, затем открой эквалайзер."))
                .setPositiveButton(goydaText("Понятно"), null).show()
            return
        }
        try {
            val eq = AudioEqualizer.get(sessionId)
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val minDb = range[0] / 100f
            val maxDb = range[1] / 100f
            val frequencies = IntArray(bands) { eq.getCenterFreq(it.toShort()).coerceAtLeast(1) / 1000 }
            val values = FloatArray(bands) { eq.getBandLevel(it.toShort()) / 100f }
            val prefs = getSharedPreferences("equalizer_presets", MODE_PRIVATE)
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(8), dp(18), dp(14))
                setBackgroundColor(COLOR_WHITE)
            }
            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            header.addView(label("Эквалайзер", 22f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(52), 1f))
            val enabledSwitch = Switch(this).apply { isChecked = eq.enabled; setOnCheckedChangeListener { _, checked -> eq.enabled = checked } }
            header.addView(enabledSwitch)
            root.addView(header)
            var eqGraph: EqualizerCurveView? = null
            val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val presetName = label("Пользовательская настройка", 15f, COLOR_DARK).apply { setPadding(0, dp(8), 0, dp(8)) }
            presetRow.addView(presetName, LinearLayout.LayoutParams(0, dp(48), 1f))
            val presetMenu = TextView(this).apply {
                text = "▾"
                textSize = 25f
                gravity = Gravity.CENTER
                setTextColor(COLOR_DARK)
                setOnClickListener { showEqPresetMenu(this, eq, bands, range, presetName, eqGraph) }
            }
            presetRow.addView(presetMenu, LinearLayout.LayoutParams(dp(48), dp(48)))
            root.addView(presetRow)
            val graph = EqualizerCurveView(this).apply {
                accentColor = COLOR_ORANGE
                textColor = COLOR_MUTED
                gridColor = COLOR_DIVIDER
                setBands(frequencies, values, minDb, maxDb)
                onBandChanged = { index, db ->
                    val level = (db * 100f).toInt().coerceIn(range[0].toInt(), range[1].toInt()).toShort()
                    eq.setBandLevel(index.toShort(), level)
                    values[index] = level / 100f
                    presetName.text = "Пользовательская настройка"
                }
            }
            eqGraph = graph
            root.addView(graph, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))
            root.addView(label("Баланс каналов пока не поддерживается текущим аудиодвижком", 12f, COLOR_MUTED).apply { setPadding(0, dp(10), 0, dp(2)) })
            val loudness = AudioEqualizer.loudnessEnhancer(sessionId)
            val preampTitle = label("Предусиление", 14f, COLOR_DARK).apply { setPadding(0, dp(8), 0, dp(2)) }
            root.addView(preampTitle)
            val preamp = SeekBar(this).apply {
                max = 300
                progress = prefs.getInt("preamp", 150).coerceIn(0, 300)
                loudness.setTargetGain((progress - 150) * 10)
                loudness.enabled = progress != 150
                progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                thumbTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) {
                            prefs.edit().putInt("preamp", progress).apply()
                            loudness.setTargetGain((progress - 150) * 10)
                            loudness.enabled = progress != 150
                        }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            root.addView(preamp, matchWidth())
            val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
            val offButton = Button(this).apply {
                text = "OFF"
                isAllCaps = false
                setOnClickListener { eq.enabled = false; AudioEqualizer.disableSystemEffects(); enabledSwitch.isChecked = false }
            }
            bottom.addView(offButton, LinearLayout.LayoutParams(0, dp(48), 1f))
            val autoButton = Button(this).apply {
                text = "AUTO"
                isAllCaps = false
                setOnClickListener {
                    for (i in 0 until bands) {
                        eq.setBandLevel(i.toShort(), 0)
                        graph.updateBand(i, 0f)
                    }
                    presetName.text = "Ровный"
                    eq.enabled = true
                    enabledSwitch.isChecked = true
                }
            }
            bottom.addView(autoButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(6) })
            val effectsButton = Button(this).apply {
                text = "FX"
                isAllCaps = false
                setOnClickListener { showSystemAudioEffects(sessionId) }
            }
            bottom.addView(effectsButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(6) })
            root.addView(bottom)
            AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(root) })
                .setPositiveButton(goydaText("Готово"), null)
                .setNeutralButton(goydaText("⋮"), null)
                .show().also { dialog ->
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                        PopupMenu(this, it).apply {
                            menu.add("Сохранить преднастройку").setOnMenuItemClickListener {
                                val input = EditText(this@MainActivity).apply { hint = "Название преднастройки" }
                                AlertDialog.Builder(this@MainActivity).setTitle(goydaText("Сохранить эквалайзер"))
                                    .setView(input).setPositiveButton(goydaText("Сохранить")) { _, _ ->
                                        val name = input.text.toString().trim()
                                        if (name.isNotEmpty()) {
                                            val json = JSONArray()
                                            for (i in 0 until bands) json.put(eq.getBandLevel(i.toShort()).toInt())
                                            prefs.edit().putString("custom_$name", json.toString()).apply()
                                            presetName.text = name
                                        }
                                    }.setNegativeButton(goydaText("Отмена"), null).show()
                                true
                            }
                            menu.add("Сбросить эквалайзер").setOnMenuItemClickListener {
                                for (i in 0 until bands) { eq.setBandLevel(i.toShort(), 0); graph.updateBand(i, 0f) }
                                presetName.text = "Ровный"
                                true
                            }
                            show()
                        }
                    }
                    eq.enabled = true
                    enabledSwitch.isChecked = true
                }
        } catch (e: Exception) {
            AlertDialog.Builder(this).setMessage(goydaText("Эквалайзер недоступен: ${e.localizedMessage ?: e.javaClass.simpleName}"))
                .setPositiveButton(goydaText("ОК"), null).show()
        }
    }

    private fun showEqPresetMenu(anchor: View, eq: android.media.audiofx.Equalizer, bands: Int, range: ShortArray, title: TextView, graph: EqualizerCurveView?) {
        val presets = listOf(
            "Ровный" to intArrayOf(0, 0, 0, 0, 0), "Full Bass" to intArrayOf(9, 7, 2, 0, 0),
            "Deep Bass" to intArrayOf(8, 6, 1, 0, 0), "Bass Boost" to intArrayOf(7, 5, 0, 0, 1),
            "Jazz" to intArrayOf(4, 2, -2, 3, 5), "Rock" to intArrayOf(5, 3, -1, 3, 5),
            "Metal" to intArrayOf(7, 4, 0, 4, 7), "Pop" to intArrayOf(-1, 2, 5, 3, 0),
            "Hip-Hop" to intArrayOf(8, 5, 1, 3, 4), "Classical" to intArrayOf(4, 2, -2, 2, 4),
            "Vocal" to intArrayOf(-3, 0, 5, 6, 3), "Electronic" to intArrayOf(7, 4, 0, 3, 7)
        )
        PopupMenu(this, anchor).apply {
            presets.forEach { (name, values) -> menu.add(name).setOnMenuItemClickListener {
                for (i in 0 until bands) {
                    val point = if (bands <= 1) 2f else i.toFloat() * 4f / (bands - 1)
                    val left = point.toInt().coerceIn(0, 4)
                    val right = (left + 1).coerceAtMost(4)
                    val db = values[left] + (values[right] - values[left]) * (point - left)
                    val level = (db * 100).toInt().coerceIn(range[0].toInt(), range[1].toInt()).toShort()
                    eq.setBandLevel(i.toShort(), level)
                }
                for (i in 0 until bands) graph?.updateBand(i, eq.getBandLevel(i.toShort()) / 100f)
                title.text = name
                true
            } }
            val customPrefs = getSharedPreferences("equalizer_presets", MODE_PRIVATE)
            customPrefs.all.filterKeys { it.startsWith("custom_") }.forEach { (key, raw) ->
                menu.add(key.removePrefix("custom_")).setOnMenuItemClickListener {
                    try {
                        val saved = JSONArray(raw as String)
                        for (i in 0 until minOf(bands, saved.length())) {
                            val level = saved.getInt(i).coerceIn(range[0].toInt(), range[1].toInt()).toShort()
                            eq.setBandLevel(i.toShort(), level)
                            graph?.updateBand(i, level / 100f)
                        }
                        title.text = key.removePrefix("custom_")
                    } catch (_: Exception) { }
                    true
                }
            }
            show()
        }
    }

    private fun showSystemAudioEffects(sessionId: Int) {
        try {
            val bass = AudioEqualizer.bassBoost(sessionId)
            val virtualizer = AudioEqualizer.virtualizer(sessionId)
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8)) }
            body.addView(label("Усиление низких частот", 15f, COLOR_DARK))
            val bassSeek = SeekBar(this).apply {
                max = 1000
                progress = bass.roundedStrength.toInt().coerceIn(0, 1000)
                progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                thumbTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { if (fromUser) { bass.setStrength(progress.toShort()); bass.enabled = progress > 0 } }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            body.addView(bassSeek, matchWidth())
            body.addView(label("Объёмный звук", 15f, COLOR_DARK).apply { setPadding(0, dp(12), 0, 0) })
            val virtualSeek = SeekBar(this).apply {
                max = 1000
                progress = virtualizer.roundedStrength.toInt().coerceIn(0, 1000)
                progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                thumbTintList = android.content.res.ColorStateList.valueOf(COLOR_ORANGE)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { if (fromUser) { virtualizer.setStrength(progress.toShort()); virtualizer.enabled = progress > 0 } }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            body.addView(virtualSeek, matchWidth())
            AlertDialog.Builder(this).setTitle(goydaText("Системные эффекты"))
                .setView(body).setPositiveButton(goydaText("Готово"), null).show()
        } catch (e: Exception) {
            AlertDialog.Builder(this).setMessage(goydaText("Системные эффекты недоступны на этом устройстве: ${e.localizedMessage ?: e.javaClass.simpleName}"))
                .setPositiveButton(goydaText("ОК"), null).show()
        }
    }

    private fun showLyricsScreen() {
        val player = controller
        val item = player?.currentMediaItem
        val uri = item?.localConfiguration?.uri?.toString()
        val title = item?.mediaMetadata?.title?.toString().orEmpty()
        val artist = item?.mediaMetadata?.artist?.toString().orEmpty()
        val album = item?.mediaMetadata?.albumTitle?.toString().orEmpty()
        if (player == null || uri.isNullOrBlank() || title.isBlank() || artist.isBlank()) {
            AlertDialog.Builder(this).setMessage(goydaText("Сначала включи песню с заполненными названием и исполнителем."))
                .setPositiveButton(goydaText("ОК"), null).show()
            return
        }
        currentScreen = SCREEN_GROUPS
        toolbarTitle.text = "Текст песни"
        contentHost.removeAllViews()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setBackgroundColor(COLOR_WHITE)
        }
        body.addView(label(title, 19f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD }, matchWidth())
        body.addView(label(artist, 14f, COLOR_MUTED).apply { setPadding(0, dp(4), 0, dp(10)) }, matchWidth())
        val lyricsSettings = Button(this).apply {
            text = "КЛЮЧ MUSIXMATCH (НЕОБЯЗАТЕЛЬНО)"
            setOnClickListener {
                val field = EditText(this@MainActivity).apply {
                    hint = "API key Musixmatch"
                    // Обычное текстовое поле — сохраняем полную панель Gboard с буфером обмена,
                    // как в поле GitHub-токена редактора благодарностей.
                    inputType = android.text.InputType.TYPE_CLASS_TEXT
                    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    isLongClickable = true
                    importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                    setSingleLine(true)
                    setText(getSharedPreferences("lyrics_cache_v1", MODE_PRIVATE).getString("musixmatch_api_key", ""))
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Musixmatch API")
                    .setMessage("Официальный API требует личный ключ. Без него плеер продолжит искать в остальных базах.")
                    .setView(field)
                    .setPositiveButton("СОХРАНИТЬ") { _, _ ->
                        LyricsRepository.saveMusixmatchApiKey(this@MainActivity, field.text?.toString().orEmpty())
                        lyricsForUri = null
                        loadLyrics(uri, title, artist, album, (player.duration.coerceAtLeast(0L) / 1000L).toInt(), true)
                    }
                    .setNegativeButton("ОТМЕНА", null)
                    .show()
            }
        }
        body.addView(lyricsSettings, matchWidth())
        val geniusSettings = Button(this).apply {
            text = "КЛЮЧ GENIUS (НЕОБЯЗАТЕЛЬНО)"
            setOnClickListener {
                val field = EditText(this@MainActivity).apply {
                    hint = "Genius access token"
                    // Обычное текстовое поле — полная панель Gboard и вставка из буфера,
                    // по тому же шаблону, что и поле токена в списке благодарностей.
                    inputType = android.text.InputType.TYPE_CLASS_TEXT
                    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                    isLongClickable = true
                    importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                    setSingleLine(true)
                    setText(getSharedPreferences("lyrics_cache_v1", MODE_PRIVATE).getString("genius_access_token", ""))
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Genius API")
                    .setMessage("Нужен личный access token. Плеер ищет совпадающую песню через API Genius, затем пытается получить текст с публичной страницы. Это может не работать, если Genius ограничит автоматический доступ.")
                    .setView(field)
                    .setPositiveButton("СОХРАНИТЬ") { _, _ ->
                        LyricsRepository.saveGeniusAccessToken(this@MainActivity, field.text?.toString().orEmpty())
                        lyricsForUri = null
                        loadLyrics(uri, title, artist, album, (player.duration.coerceAtLeast(0L) / 1000L).toInt(), true)
                    }
                    .setNegativeButton("ОТМЕНА", null)
                    .show()
            }
        }
        body.addView(geniusSettings, matchWidth())
        lyricsStatusView = label("Ищу текст песни…", 13f, COLOR_MUTED)
        body.addView(lyricsStatusView, matchWidth())
        lyricsScroll = ScrollView(this).apply { isFillViewport = true }
        lyricsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(12), 0, dp(24)) }
        lyricsScroll?.addView(lyricsContainer)
        body.addView(lyricsScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottom.addView(navButton("НАЗАД", false) { showPlayerScreen() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bottom.addView(navButton("ОБНОВИТЬ", false) {
            lyricsForUri = null
            loadLyrics(uri, title, artist, album, (player.duration.coerceAtLeast(0L) / 1000L).toInt(), true)
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        bottom.addView(navButton("РЕДАКТОР LRC", false) { showLrcEditor(title, artist) }, LinearLayout.LayoutParams(0, dp(48), 1f))
        body.addView(bottom, matchWidth())
        contentHost.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (lyricsForUri == uri && lyricsRows.isNotEmpty()) renderLyrics(lyricsRows, "Текст загружен из кэша")
        else loadLyrics(uri, title, artist, album, (player.duration.coerceAtLeast(0L) / 1000L).toInt())
    }

    private fun showLrcEditor(title: String, artist: String) {
        val editor = EditText(this).apply {
            setText(if (lyricsRows.isNotEmpty()) lyricsRows.joinToString("\n") { (time, line) ->
                val minutes = time / 60000L
                val seconds = (time % 60000L) / 1000L
                val hundredths = (time % 1000L) / 10L
                String.format(Locale.US, "[%02d:%02d.%02d]%s", minutes, seconds, hundredths, line)
            } else "")
            minLines = 12
            gravity = Gravity.TOP
            textSize = 14f
            hint = "[00:12.30]Текст строки"
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val wrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(4)) }
        wrapper.addView(label("$title · $artist", 13f, COLOR_MUTED))
        val importButton = Button(this).apply {
            text = "Импортировать LRC-файл"
            isAllCaps = false
            setOnClickListener { importLrcLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*")) }
        }
        wrapper.addView(importButton, matchWidth())
        wrapper.addView(editor, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)))
        AlertDialog.Builder(this).setTitle(goydaText("Редактор LRC")).setView(wrapper)
            .setNegativeButton(goydaText("Отмена"), null)
            .setNeutralButton(goydaText("Сохранить LRC")) { _, _ ->
                val raw = editor.text.toString()
                if (parseLrc(raw).isEmpty()) {
                    status.text = "Не найдено строк с временными метками [мм:сс.сс]."
                } else {
                    pendingLrcText = raw
                    val safeName = (title + " - " + artist).replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    exportLrcLauncher.launch("$safeName.lrc")
                }
            }
            .setPositiveButton(goydaText("Применить в плеере")) { _, _ ->
                val parsed = parseLrc(editor.text.toString())
                if (parsed.isEmpty()) status.text = "Не найдено корректных временных меток."
                else {
                    lyricsForUri = controller?.currentMediaItem?.localConfiguration?.uri?.toString()
                    renderLyrics(parsed, "Пользовательский LRC")
                    status.text = "Текст применён в текущем сеансе. Для сохранения выбери «Сохранить LRC»."
                }
            }.show()
    }

    private fun loadLyrics(uri: String, title: String, artist: String, album: String, duration: Int, forceRefresh: Boolean = false) {
        val requestToken = ++lyricsRequestToken
        lyricsStatusView?.text = "Ищу текст в LRCLIB и других базах…"
        lyricsContainer?.removeAllViews()
        lyricsRows = emptyList()
        activeLyricsIndex = -1
        lyricsExecutor.execute {
            val result = try { LyricsRepository.get(this, title, artist, album, duration, forceRefresh, Uri.parse(uri)) } catch (_: Exception) { null }
            runOnUiThread {
                if (isFinishing || isDestroyed || requestToken != lyricsRequestToken || currentScreen != SCREEN_GROUPS || toolbarTitle.text != "Текст песни") return@runOnUiThread
                if (result == null) {
                    lyricsStatusView?.text = "Текст не найден. Проверь название и исполнителя или попробуй позже."
                    lyricsContainer?.addView(label("Для этой записи пока нет доступного текста.", 15f, COLOR_MUTED).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(12), dp(28), dp(12), dp(28))
                    }, matchWidth())
                    return@runOnUiThread
                }
                val parsed = parseLrc(result.syncedLyrics.orEmpty())
                if (parsed.isNotEmpty()) {
                    lyricsForUri = uri
                    renderLyrics(parsed, "Синхронизированный текст · ${result.sourceName}")
                } else {
                    lyricsForUri = uri
                    renderPlainLyrics(result.plainLyrics ?: result.syncedLyrics.orEmpty(), result.sourceName)
                }
            }
        }
    }

    private fun parseLrc(raw: String): List<Pair<Long, String>> {
        val output = mutableListOf<Pair<Long, String>>()
        val pattern = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\]")
        raw.lineSequence().forEach { line ->
            val matches = pattern.findAll(line).toList()
            if (matches.isEmpty()) return@forEach
            val text = line.substring(matches.last().range.last + 1).trim()
            matches.forEach { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: return@forEach
                val seconds = match.groupValues[2].toLongOrNull() ?: return@forEach
                if (seconds !in 0..59) return@forEach
                val fraction = match.groupValues[3]
                val millis = when (fraction.length) {
                    1 -> (fraction.toLongOrNull() ?: 0L) * 100L
                    2 -> (fraction.toLongOrNull() ?: 0L) * 10L
                    3 -> fraction.toLongOrNull() ?: 0L
                    else -> 0L
                }
                output.add((minutes * 60000L + seconds * 1000L + millis) to text)
            }
        }
        return output.sortedBy { it.first }
    }

    private fun renderLyrics(rows: List<Pair<Long, String>>, message: String) {
        lyricsRows = rows
        lyricsStatusView?.text = message
        val container = lyricsContainer ?: return
        container.removeAllViews()
        rows.forEach { (_, line) ->
            container.addView(label(line.ifBlank { "♪" }, 16f, COLOR_MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(9), dp(8), dp(9))
            }, matchWidth())
        }
        updateLyricsHighlight()
    }

    private fun renderPlainLyrics(text: String, sourceName: String) {
        lyricsRows = emptyList()
        lyricsStatusView?.text = "Обычный текст · $sourceName"
        val container = lyricsContainer ?: return
        container.removeAllViews()
        container.addView(label(text, 16f, COLOR_DARK).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(12), dp(8), dp(24))
        }, matchWidth())
    }

    private fun updateLyricsHighlight() {
        if (lyricsRows.isEmpty() || currentScreen != SCREEN_GROUPS || toolbarTitle.text != "Текст песни") return
        val position = controller?.currentPosition ?: return
        val newIndex = lyricsRows.indexOfLast { it.first <= position }
        if (newIndex == activeLyricsIndex) return
        activeLyricsIndex = newIndex
        val container = lyricsContainer ?: return
        for (index in 0 until container.childCount) {
            val row = container.getChildAt(index) as? TextView ?: continue
            row.setTextColor(if (index == newIndex) COLOR_ORANGE_DARK else COLOR_MUTED)
            row.textSize = if (index == newIndex) 18f else 16f
            row.typeface = if (index == newIndex) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        if (newIndex >= 0) {
            val target = container.getChildAt(newIndex)
            lyricsScroll?.post { lyricsScroll?.smoothScrollTo(0, (target.top - dp(120)).coerceAtLeast(0)) }
        }
    }

    private fun prepareQueue() {
        val player = controller ?: return
        if (tracks.isEmpty()) return
        try {
            val items = tracks.map { track ->
                MediaItem.Builder().setMediaId(track.uri.toString()).setUri(track.uri).setMediaMetadata(
                    MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album).build()
                ).build()
            }
            val repeatMode = player.repeatMode
            val shuffle = player.shuffleModeEnabled
            player.setMediaItems(items)
            player.repeatMode = repeatMode
            player.shuffleModeEnabled = shuffle
            player.prepare()
            updateRepeatButton()
        } catch (e: Exception) {
            if (::status.isInitialized) status.text = "Не удалось подготовить воспроизведение: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun toggleShuffleMode() {
        val activePlayer = controller ?: return
        val requestedState = !activePlayer.shuffleModeEnabled
        activePlayer.shuffleModeEnabled = requestedState

        // Read the state back from Media3 instead of assuming the requested change succeeded.
        val actualState = activePlayer.shuffleModeEnabled
        updateShuffleButton(actualState)
        if (::status.isInitialized) {
            status.text = if (actualState) "Перемешивание включено" else "Перемешивание выключено"
        }
    }

    private fun updateShuffleButton(enabled: Boolean = controller?.shuffleModeEnabled == true) {
        if (!::shuffleButton.isInitialized) return
        shuffleButton.setTextColor(if (enabled) COLOR_ORANGE_DARK else COLOR_DARK)
        shuffleButton.background = roundedBackground(if (enabled) COLOR_ORANGE_PALE else COLOR_TOOLBAR, 24)
        shuffleButton.contentDescription = if (enabled) "Перемешивание включено" else "Перемешивание выключено"
        shuffleButton.isSelected = enabled
        shuffleButton.refreshDrawableState()
    }

    private fun updateRepeatButton() {
        if (!::repeatButton.isInitialized) return
        repeatButton.text = when (controller?.repeatMode ?: Player.REPEAT_MODE_OFF) {
            Player.REPEAT_MODE_ALL -> "↻"
            Player.REPEAT_MODE_ONE -> "↻¹"
            else -> "↻̸"
        }
    }

    private fun showTrackDialog(track: Track? = null) {
        val player = controller
        val current = track ?: tracks.getOrNull(player?.currentMediaItemIndex ?: -1)
        val title = current?.title ?: player?.currentMediaItem?.mediaMetadata?.title?.toString() ?: "Ничего не воспроизводится"
        val artist = current?.artist ?: player?.currentMediaItem?.mediaMetadata?.artist?.toString().orEmpty()
        val duration = player?.duration?.takeIf { it > 0 }?.let { formatTime(it) } ?: "—"
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(8)) }
        content.addView(label(title, 19f, COLOR_DARK).apply { typeface = Typeface.DEFAULT_BOLD })
        content.addView(label("$artist\nДлительность: $duration", 14f, COLOR_MUTED).apply { setPadding(0, dp(6), 0, dp(14)) })
        addDialogButton(content, "Предыдущий трек") { controller?.seekToPreviousMediaItem(); updateNowPlaying() }
        addDialogButton(content, "Воспроизведение / пауза") { controller?.let { if (it.isPlaying) it.pause() else it.play(); updateNowPlaying() } }
        addDialogButton(content, "Следующий трек") { controller?.seekToNextMediaItem(); updateNowPlaying() }
        content.addView(label("Скорость: ${String.format(Locale.US, "%.2f", speed)}×", 13f, COLOR_DARK).apply { setPadding(0, dp(14), 0, 0) })
        val speedBar = SeekBar(this).apply { max = 250; progress = ((speed - 0.5f) * 100).toInt().coerceIn(0, 250) }
        content.addView(speedBar)
        content.addView(label("Тональность: ${String.format(Locale.US, "%.2f", pitch)}×", 13f, COLOR_DARK).apply { setPadding(0, dp(8), 0, 0) })
        val pitchBar = SeekBar(this).apply { max = 150; progress = ((pitch - 0.5f) * 100).toInt().coerceIn(0, 150) }
        content.addView(pitchBar)
        fun applyParams() {
            speed = 0.5f + speedBar.progress / 100f
            pitch = 0.5f + pitchBar.progress / 100f
            controller?.playbackParameters = PlaybackParameters(speed, pitch)
            savePlaybackParameters()
        }
        speedBar.setOnSeekBarChangeListener(simpleSeek { applyParams() })
        pitchBar.setOnSeekBarChangeListener(simpleSeek { applyParams() })
        addDialogButton(content, "Сбросить скорость") { speedBar.progress = 50; speed = 1.0f; applyParams() }
        addDialogButton(content, "Сбросить тональность") { pitchBar.progress = 50; pitch = 1.0f; applyParams() }
        AlertDialog.Builder(this).setTitle(goydaText("О песне")).setView(ScrollView(this).apply { addView(content) }).setPositiveButton(goydaText("Готово"), null).show()
    }

    private fun addDialogButton(parent: LinearLayout, textValue: String, action: () -> Unit) {
        val button = styleGoydaButton(Button(this), true).apply {
            text = goydaText(textValue)
            setOnClickListener { action() }
        }
        parent.addView(button, matchWidth())
    }

    private fun simpleSeek(change: () -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { if (fromUser) change() }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    private fun updateNowPlaying() {
        if (!::nowPlaying.isInitialized) return
        val player = controller
        val item = player?.currentMediaItem
        val title = item?.mediaMetadata?.title?.toString() ?: "Ничего не воспроизводится"
        val artist = item?.mediaMetadata?.artist?.toString().orEmpty()
        nowPlaying.text = title
        if (::artistPlaying.isInitialized) artistPlaying.text = artist.ifBlank { goydaText("Выбери песню из плейлиста") }
        if (::trackSubline.isInitialized) trackSubline.text = item?.mediaMetadata?.albumTitle?.toString().orEmpty()
        if (::playPauseButton.isInitialized) playPauseButton.text = if (player?.isPlaying == true) "Ⅱ" else "▶"
        val uri = item?.localConfiguration?.uri
        if (uri != null && lastArtworkUri != uri.toString() && ::coverImage.isInitialized) {
            lastArtworkUri = uri.toString()
            loadArtwork(uri)
        }
        updatePlaybackProgress()
        if (currentScreen == SCREEN_PLAYLIST && ::list.isInitialized) renderTrackList()
    }

    private fun loadArtwork(uri: Uri) {
        val item = controller?.currentMediaItem
        val title = item?.mediaMetadata?.title?.toString().orEmpty()
        val artist = item?.mediaMetadata?.artist?.toString().orEmpty()
        val album = item?.mediaMetadata?.albumTitle?.toString().orEmpty()

        // Keep disk/network access and image decoding off the main thread.
        coverImage.setImageResource(android.R.drawable.ic_media_play)
        coverImage.setPadding(dp(72), dp(72), dp(72), dp(72))

        artworkExecutor.execute {
            val embeddedBitmap = try {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(this, uri)
                    val bytes = retriever.embeddedPicture
                    if (bytes == null || bytes.isEmpty()) {
                        null
                    } else {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
                            bounds.outWidth > 16000 || bounds.outHeight > 16000
                        ) {
                            null
                        } else {
                            var sample = 1
                            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1200) sample *= 2
                            BitmapFactory.decodeByteArray(
                                bytes, 0, bytes.size,
                                BitmapFactory.Options().apply { inSampleSize = sample }
                            )
                        }
                    }
                } finally {
                    retriever.release()
                }
            } catch (_: Exception) {
                null
            }

            val bitmap = embeddedBitmap ?: if (title.isNotBlank() && artist.isNotBlank()) {
                try { ArtworkRepository.find(this, artist, album) } catch (_: Exception) { null }
            } else {
                null
            }

            runOnUiThread {
                if (isFinishing || isDestroyed || !::coverImage.isInitialized) return@runOnUiThread
                val currentUri = controller?.currentMediaItem?.localConfiguration?.uri
                if (currentUri != uri) return@runOnUiThread
                if (bitmap != null) {
                    coverImage.setPadding(0, 0, 0, 0)
                    coverImage.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun updatePlaybackProgress() {
        if (!::waveformView.isInitialized || !::currentTime.isInitialized || !::totalTime.isInitialized) return
        val player = controller ?: return
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        val position = player.currentPosition.coerceAtLeast(0L)
        waveformView.progress = if (duration > 0) position.toFloat() / duration.toFloat() else 0f
        currentTime.text = formatTime(position)
        totalTime.text = formatTime(duration)
        if (::playPauseButton.isInitialized) playPauseButton.text = if (player.isPlaying) "Ⅱ" else "▶"
        updateLyricsHighlight()
    }

    private fun showStartupError(error: Exception) {
        val message = "Не удалось запустить Goyda Player: ${error.localizedMessage ?: error.javaClass.simpleName}"
        if (::status.isInitialized) status.text = goydaText(message) else setContentView(TextView(this).apply {
            text = goydaText("$message\n\nЗакрой приложение и попробуй открыть его снова. Если ошибка повторится, сообщи этот текст разработчику.")
            textSize = 16f
            setPadding(dp(24), dp(32), dp(24), dp(24))
        })
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds / 60L) % 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
        }
    }

    private fun formatElapsed(totalSeconds: Long): String {
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return if (minutes > 0) String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
        else String.format(Locale.getDefault(), "00:%02d", seconds)
    }

    override fun onDestroy() {
        try { audioVisualizer?.enabled = false; audioVisualizer?.release() } catch (_: Exception) { }
        audioVisualizer = null
        uiHandler.removeCallbacks(scanTimerUpdater)
        uiHandler.removeCallbacks(dlnaPoller)
        try { castCallbackClient?.unregisterCallback(castCallback) } catch (_: Exception) { }
        lyricsExecutor.shutdownNow()
        artworkExecutor.shutdownNow()
        uiHandler.removeCallbacks(progressUpdater)
        if (::controllerFuture.isInitialized) MediaController.releaseFuture(controllerFuture)
        controller = null
        ConversionManager.listener = null
        super.onDestroy()
    }

    companion object {
        private val ARTWORK_EMBED_FORMATS = setOf("mp3", "flac", "m4a", "m4b", "mp4", "ogg", "oga", "opus")
        @Volatile private var scanRevision: Int = 0
        @Volatile private var scanInProgress: Boolean = false
        private val scanExecutor: ExecutorService = Executors.newSingleThreadExecutor()
        private const val LIBRARY_PREFS = "goyda_library"
        private const val LIBRARY_KEY = "saved_tracks_v1"
        private const val SCAN_CACHE_KEY = "scan_cache_v1"
        private const val INITIAL_SCAN_COMPLETE_KEY = "initial_scan_complete_v2"
        private const val FAVORITES_KEY = "favorite_track_uris_v1"
        private const val BOOKMARKS_KEY = "track_bookmarks_v1"
        private const val BOOKMARKS_MULTI_KEY = "track_bookmarks_multi_v1"
        private const val CUSTOM_PLAYLISTS_KEY = "custom_playlists_v1"
        private const val SCREEN_PLAYER = "player"
        private const val SCREEN_PLAYLIST = "playlist"
        private const val SCREEN_GROUPS = "groups"
    }
}
