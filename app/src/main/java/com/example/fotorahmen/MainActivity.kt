package com.example.fotorahmen

import android.content.Intent
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.widget.TextViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Digitaler Bilderrahmen: Vollbild-Diashow der Fotos und Videos aus den gewählten Ordnern.
 * Antippen blendet Minigalerie und Steuerleiste ein, Wischen blättert vor/zurück.
 * Neue Dateien werden automatisch erkannt (Änderungsmeldung der Mediendatenbank + stündliche Prüfung).
 */
@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val decodeExecutor = Executors.newSingleThreadExecutor()

    private lateinit var imageLayer: FrameLayout
    private lateinit var front: ImageView
    private lateinit var back: ImageView
    private lateinit var playerView: PlayerView
    private lateinit var player: ExoPlayer
    private lateinit var dateText: TextView
    private lateinit var clock: TextClock
    private lateinit var message: TextView
    private lateinit var panel: LinearLayout
    private lateinit var gallery: RecyclerView
    private lateinit var galleryAdapter: GalleryAdapter
    private lateinit var pauseButton: MaterialButton
    private lateinit var nightCover: View
    private lateinit var gestures: GestureDetector

    private lateinit var settings: FrameSettings

    private var allItems: List<FrameItem> = emptyList()
    private var scannedFolders: List<Uri>? = null
    private var lastScan = 0L
    private var scanning = false
    /** Mediendatenbank hat Änderungen gemeldet, die noch nicht eingelesen sind. */
    private var mediaDirty = false

    private var playlist: List<FrameItem> = emptyList()
    private var playlistSignature: String? = null
    private var current = -1
    private var currentItem: FrameItem? = null
    /** Erhöht sich bei jedem Bildwechsel; verwirft Ergebnisse überholter Anfragen. */
    private var requestToken = 0
    /** Token des Videos, das gerade im Player liegt (0 = keins). */
    private var videoToken = 0

    private var running = false
    private var paused = false
    /** Bildschirm ist dunkel (Nachtruhe oder per Geste ausgeschaltet). */
    private var night = false
    /** Per Geste ausgeschaltet (bleibt dunkel, bis wieder eingeschaltet wird). */
    private var manualOff = false
    private val lightWave by lazy { LightWaveDetector(this, onWave = { onLightWave() }) }
    private var wakeUntil = 0L

    private val nextRunnable = Runnable { show(+1) }
    private val hidePanelRunnable = Runnable { setPanelVisible(false) }
    private val nightCheckRunnable = object : Runnable {
        override fun run() {
            updateDarkState()
            handler.postDelayed(this, NIGHT_CHECK_MS)
        }
    }
    private val rescanRunnable = Runnable { rescanIfPossible() }
    private val periodicRescanRunnable = object : Runnable {
        override fun run() {
            rescanIfPossible()
            handler.postDelayed(this, RESCAN_MS)
        }
    }

    /** Wird von Android benachrichtigt, sobald Fotos/Videos hinzukommen oder gelöscht werden. */
    private val mediaObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            mediaDirty = true
            if (!running) return
            // Entprellen: Kamera & Sync melden oft mehrfach hintereinander.
            handler.removeCallbacks(rescanRunnable)
            handler.postDelayed(rescanRunnable, MEDIA_CHANGE_DEBOUNCE_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildUi())
        player = ExoPlayer.Builder(this).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            addListener(playerListener)
        }
        playerView.player = player
        hideSystemBars()
        for (uri in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            runCatching { contentResolver.registerContentObserver(uri, true, mediaObserver) }
        }
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        imageLayer = FrameLayout(this).apply { layoutParams = FrameLayout.LayoutParams(MATCH, MATCH) }
        back = ImageView(this).apply { layoutParams = FrameLayout.LayoutParams(MATCH, MATCH) }
        front = ImageView(this).apply { layoutParams = FrameLayout.LayoutParams(MATCH, MATCH) }
        playerView = layoutInflater.inflate(R.layout.video_view, imageLayer, false) as PlayerView
        imageLayer.addView(playerView)
        imageLayer.addView(back)
        imageLayer.addView(front)
        root.addView(imageLayer)

        dateText = overlayText(20f).apply {
            layoutParams = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START)
                .apply { setMargins(40, 0, 0, 32) }
        }
        root.addView(dateText)

        clock = TextClock(this).apply {
            format24Hour = "HH:mm"
            format12Hour = "h:mm a"
            textSize = 44f
            setTextColor(Color.WHITE)
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END)
                .apply { setMargins(0, 24, 40, 0) }
        }
        root.addView(clock)

        message = overlayText(22f).apply {
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
        }
        root.addView(message)

        root.addView(buildPanel())

        nightCover = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
        }
        root.addView(nightCover)

        gestures = GestureDetector(this, gestureListener)
        root.setOnTouchListener { _, event -> gestures.onTouchEvent(event); true }
        return root
    }

    /** Untere Leiste: Minigalerie + Buttons. */
    private fun buildPanel(): View {
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Weicher Verlauf nach oben statt harter Kante
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xF0000000.toInt(), 0xB3000000.toInt(), 0x00000000),
            )
            setPadding(0, dp(40f).toInt(), 0, dp(24f).toInt())
            visibility = View.GONE
            isClickable = true // Tippen auf die Leiste soll sie nicht schließen
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM)
        }

        galleryAdapter = GalleryAdapter(this) { index ->
            showAt(index)
            restartPanelTimeout()
        }
        gallery = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = galleryAdapter
            itemAnimator = null
            setPadding(16, 0, 16, 0)
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(MATCH, galleryAdapter.itemSizePx)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = restartPanelTimeout()
            })
        }
        panel.addView(gallery)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(20f).toInt() }
        }
        buttons.addView(controlButton("Zurück", R.drawable.ic_ctrl_prev) { show(-1) })
        pauseButton = controlButton("Pause", R.drawable.ic_ctrl_pause) { togglePause() }
        buttons.addView(pauseButton)
        buttons.addView(controlButton("Weiter", R.drawable.ic_ctrl_next, iconAtEnd = true) { show(+1) })
        buttons.addView(controlButton("Einstellungen", R.drawable.ic_ctrl_settings) {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        panel.addView(buttons)
        return panel
    }

    private fun overlayText(size: Float) = TextView(this).apply {
        setTextColor(Color.WHITE)
        textSize = size
        setShadowLayer(8f, 0f, 0f, Color.BLACK)
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density

    /**
     * Einheitlicher „Glas“-Button: halbtransparent, abgerundet, feiner heller Rand, Symbol + Text.
     * Alle Buttons sind gleich groß; auf schmalen Bildschirmen (Hochformat) schrumpfen sie gemeinsam.
     */
    private fun controlButton(
        label: String,
        @DrawableRes icon: Int,
        iconAtEnd: Boolean = false,
        action: () -> Unit,
    ) = MaterialButton(this).apply {
        text = label
        isAllCaps = false
        maxLines = 1
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.02f

        setIconResource(icon)
        iconTint = ColorStateList.valueOf(Color.WHITE)
        iconSize = dp(28f).toInt()
        iconPadding = dp(10f).toInt()
        iconGravity = if (iconAtEnd) MaterialButton.ICON_GRAVITY_TEXT_END else MaterialButton.ICON_GRAVITY_TEXT_START

        backgroundTintList = ColorStateList.valueOf(BUTTON_FILL)
        strokeColor = ColorStateList.valueOf(BUTTON_STROKE)
        strokeWidth = dp(1.5f).toInt()
        cornerRadius = dp(BUTTON_HEIGHT_DP / 2).toInt()
        rippleColor = ColorStateList.valueOf(BUTTON_RIPPLE)
        insetTop = 0
        insetBottom = 0
        stateListAnimator = null // kein Schatten unter dem transparenten Button
        elevation = 0f
        val horizontalPad = dp(16f).toInt()
        setPadding(horizontalPad, 0, horizontalPad, 0)

        // Gleiche Breite für alle: höchstens BUTTON_WIDTH_DP, auf schmalen Displays passend verkleinert.
        val margin = dp(10f).toInt()
        val available = resources.displayMetrics.widthPixels - dp(32f).toInt() - 4 * 2 * margin
        val width = minOf(dp(BUTTON_WIDTH_DP).toInt(), available / 4)
        layoutParams = LinearLayout.LayoutParams(width, dp(BUTTON_HEIGHT_DP).toInt()).apply {
            setMargins(margin, 0, margin, 0)
        }
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 12, 20, 1, TypedValue.COMPLEX_UNIT_SP)

        setOnClickListener {
            action()
            restartPanelTimeout()
        }
    }

    private val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onScreenTapped()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            when {
                night -> wakeUp() // jedes Antippen weckt, auch doppelt
                settings.tapGestureEnabled -> turnScreenOff()
                else -> return false
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val start = e1 ?: return false
            val dx = e2.x - start.x
            val dy = e2.y - start.y
            if (abs(dx) < abs(dy) || abs(dx) < SWIPE_MIN_DISTANCE_PX || abs(velocityX) < SWIPE_MIN_VELOCITY) return false
            if (night) {
                wakeUp()
                return true
            }
            show(if (dx < 0) +1 else -1) // nach links wischen = nächstes Bild
            if (panel.visibility == View.VISIBLE) restartPanelTimeout()
            return true
        }
    }

    private fun onScreenTapped() {
        if (night) {
            wakeUp()
            return
        }
        if (panel.visibility == View.VISIBLE) {
            setPanelVisible(false)
        } else {
            setPanelVisible(true)
            restartPanelTimeout()
        }
        hideSystemBars()
    }

    private fun setPanelVisible(visible: Boolean) {
        if (visible == (panel.visibility == View.VISIBLE)) return
        panel.visibility = if (visible) View.VISIBLE else View.GONE
        dateText.alpha = if (visible) 0f else 1f
        if (visible) {
            scrollGalleryToCurrent()
        } else {
            handler.removeCallbacks(hidePanelRunnable)
        }
    }

    private fun scrollGalleryToCurrent() {
        if (current !in playlist.indices) return
        val lm = gallery.layoutManager as LinearLayoutManager
        val offset = (resources.displayMetrics.widthPixels - galleryAdapter.itemSizePx) / 2
        lm.scrollToPositionWithOffset(current, offset)
    }

    private fun restartPanelTimeout() {
        handler.removeCallbacks(hidePanelRunnable)
        handler.postDelayed(hidePanelRunnable, PANEL_TIMEOUT_MS)
    }

    private fun togglePause() {
        paused = !paused
        pauseButton.text = if (paused) "Abspielen" else "Pause"
        pauseButton.setIconResource(if (paused) R.drawable.ic_ctrl_play else R.drawable.ic_ctrl_pause)
        handler.removeCallbacks(nextRunnable)
        val videoActive = currentItem?.isVideo == true && videoToken == requestToken
        if (videoActive) {
            player.playWhenReady = !paused
            when {
                paused -> Unit
                player.playbackState == Player.STATE_ENDED -> show(+1)
                settings.videoMaxMs > 0 -> scheduleNext(settings.videoMaxMs)
            }
        } else if (!paused) {
            scheduleNext(settings.intervalMs)
        }
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun showMessage(text: String?) {
        message.text = text
        message.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun applyDisplaySettings() {
        val scale = if (settings.fill) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
        front.scaleType = scale
        back.scaleType = scale
        playerView.resizeMode =
            if (settings.fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        player.volume = if (settings.videoSound) 1f else 0f
        clock.visibility = if (settings.showClock) View.VISIBLE else View.GONE
        updateDateText()
    }

    private fun updateDateText() {
        val item = currentItem
        if (!settings.showDate || item == null || item.takenAt <= 0) {
            dateText.visibility = View.GONE
        } else {
            dateText.text = DateFormat.getDateInstance(DateFormat.LONG).format(Date(item.takenAt))
            dateText.visibility = View.VISIBLE
        }
    }

    // ---------------------------------------------------------- Lifecycle

    override fun onResume() {
        super.onResume()
        running = true
        hideSystemBars()
        settings = FrameSettings.load(this)
        applyDisplaySettings()
        handler.removeCallbacks(nightCheckRunnable)
        nightCheckRunnable.run()
        lightWave.setSensitivity(settings.lightSensitivity)
        if (settings.lightGestureEnabled) lightWave.start() else lightWave.stop()

        val folders = activeFolders()
        when {
            folders.isEmpty() -> {
                allItems = emptyList()
                scannedFolders = null
                buildPlaylist()
                showMessage("Kein Ordner gewählt.\nTippe auf den Bildschirm und öffne die Einstellungen.")
            }
            folders != scannedFolders -> scan(folders, restart = true)
            playlistSignature != settings.playlistSignature -> {
                buildPlaylist()
                show(+1)
            }
            else -> {
                if (mediaDirty || System.currentTimeMillis() - lastScan > RESCAN_MS) scan(folders, restart = false)
                resumeSlideshow()
            }
        }
        handler.removeCallbacks(periodicRescanRunnable)
        handler.postDelayed(periodicRescanRunnable, RESCAN_MS)
    }

    override fun onPause() {
        super.onPause()
        running = false
        handler.removeCallbacks(nextRunnable)
        handler.removeCallbacks(nightCheckRunnable)
        handler.removeCallbacks(rescanRunnable)
        handler.removeCallbacks(periodicRescanRunnable)
        player.stop()
        setPanelVisible(false)
        lightWave.stop()
        manualOff = false
        night = false
        nightCover.animate().cancel()
        nightCover.visibility = View.GONE
        setNightBrightness(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        contentResolver.unregisterContentObserver(mediaObserver)
        player.release()
        galleryAdapter.shutdown()
        scanExecutor.shutdownNow()
        decodeExecutor.shutdownNow()
    }

    private fun activeFolders(): List<Uri> {
        val granted = contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
        return settings.folders.filter { it in granted }
    }

    // ------------------------------------------------------------ Medien

    private fun rescanIfPossible() {
        if (!running) return
        val folders = activeFolders()
        if (folders.isNotEmpty()) scan(folders, restart = false)
    }

    /**
     * Liest die Ordner neu ein.
     * [restart] = Diashow danach von vorn beginnen, sonst neue/gelöschte Dateien in die laufende Diashow einarbeiten.
     */
    private fun scan(folders: List<Uri>, restart: Boolean) {
        if (scanning) return
        scanning = true
        mediaDirty = false
        if (restart || allItems.isEmpty()) showMessage("Lade Fotos und Videos …")
        scanExecutor.execute {
            val found = runCatching { MediaRepository.scan(this, folders) }.getOrDefault(emptyList())
            runOnUiThread {
                scanning = false
                lastScan = System.currentTimeMillis()
                if (!running || folders != activeFolders()) return@runOnUiThread
                val folderChanged = folders != scannedFolders
                val changed = found.toSet() != allItems.toSet()
                allItems = found
                scannedFolders = folders
                when {
                    restart || folderChanged -> {
                        buildPlaylist()
                        show(+1)
                    }
                    changed -> mergePlaylist()
                    else -> updateStatusMessage()
                }
                // Während des Scans kamen weitere Änderungen rein → gleich nochmal.
                if (mediaDirty) handler.postDelayed(rescanRunnable, MEDIA_CHANGE_DEBOUNCE_MS)
            }
        }
    }

    private fun matchingItems(): List<FrameItem> {
        val now = System.currentTimeMillis()
        return allItems.filter { (settings.videosEnabled || !it.isVideo) && settings.matches(it.takenAt, now) }
    }

    private fun sorted(items: List<FrameItem>): List<FrameItem> = when (settings.order) {
        FrameSettings.ORDER_NEWEST -> items.sortedByDescending { it.takenAt }
        FrameSettings.ORDER_OLDEST -> items.sortedBy { it.takenAt }
        else -> items.shuffled()
    }

    private fun buildPlaylist() {
        playlist = sorted(matchingItems())
        playlistSignature = settings.playlistSignature
        current = -1
        galleryAdapter.setItems(playlist, current)
        updateStatusMessage()
        if (playlist.isEmpty()) {
            requestToken++
            stopVideo()
            front.setImageDrawable(null)
            back.setImageDrawable(null)
            currentItem = null
            updateDateText()
        }
    }

    /**
     * Arbeitet neue und gelöschte Dateien ein, ohne die Diashow neu zu starten.
     * Bei zufälliger Reihenfolge kommen neue Dateien direkt nach dem aktuellen Bild dran.
     */
    private fun mergePlaylist() {
        val wasEmpty = playlist.isEmpty()
        val candidates = matchingItems()
        val candidateSet = candidates.toHashSet()
        val cur = currentItem

        if (settings.order == FrameSettings.ORDER_RANDOM) {
            val kept = playlist.filter { it in candidateSet }
            val keptSet = kept.toHashSet()
            val fresh = candidates.filter { it !in keptSet }.shuffled()
            val pos = kept.indexOf(cur).takeIf { it >= 0 } ?: current.coerceIn(-1, kept.size - 1)
            playlist = kept.take(pos + 1) + fresh + kept.drop(pos + 1)
            current = pos
        } else {
            playlist = sorted(candidates)
            current = playlist.indexOf(cur).takeIf { it >= 0 } ?: current.coerceIn(-1, playlist.size - 1)
        }
        galleryAdapter.setItems(playlist, current)
        updateStatusMessage()
        if (wasEmpty && playlist.isNotEmpty()) show(+1)
    }

    private fun updateStatusMessage() {
        when {
            scannedFolders == null -> Unit
            allItems.isEmpty() -> showMessage("Keine Fotos oder Videos in den gewählten Ordnern gefunden.")
            playlist.isEmpty() -> showMessage(
                "Nichts im gewählten Zeitraum.\n(${allItems.size} Dateien in den Ordnern)\n" +
                    "Tippe auf den Bildschirm, um die Einstellungen zu öffnen."
            )
            else -> showMessage(null)
        }
    }

    private fun resumeSlideshow() {
        val item = currentItem
        when {
            item == null -> show(+1)
            item.isVideo -> show(0) // Video wurde beim Verlassen gestoppt: neu starten
            else -> scheduleNext(settings.intervalMs)
        }
    }

    private fun scheduleNext(delay: Long) {
        handler.removeCallbacks(nextRunnable)
        if (running && !paused && !night && playlist.isNotEmpty()) handler.postDelayed(nextRunnable, delay)
    }

    /** Zeigt das nächste (+1), vorherige (-1) oder aktuelle (0) Element. */
    private fun show(step: Int) {
        if (playlist.isEmpty()) return
        var i = current + step
        if (i >= playlist.size) {
            if (settings.order == FrameSettings.ORDER_RANDOM) {
                playlist = playlist.shuffled()
                galleryAdapter.setItems(playlist, -1)
            }
            i = 0
        }
        if (i < 0) i = playlist.size - 1
        showAt(i)
    }

    private fun showAt(index: Int) {
        handler.removeCallbacks(nextRunnable)
        if (index !in playlist.indices || !running || night) return
        current = index
        galleryAdapter.setCurrent(index)
        val item = playlist[index]
        val token = ++requestToken

        if (item.isVideo) {
            playVideo(item, token)
            return
        }
        val targetPx = resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }
        decodeExecutor.execute {
            val bitmap = runCatching { ImageLoading.decodeSampled(this, item.uri, targetPx) }.getOrNull()
            runOnUiThread {
                if (token != requestToken || !running) return@runOnUiThread
                if (bitmap != null) {
                    crossfadeTo(bitmap, token)
                    currentItem = item
                    updateDateText()
                    scheduleNext(settings.intervalMs)
                } else {
                    scheduleNext(FAILED_RETRY_MS)
                }
            }
        }
    }

    private fun crossfadeTo(bitmap: Bitmap, token: Int) {
        val incoming = back
        val outgoing = front
        val fromVideo = videoToken != 0
        if (fromVideo) player.pause() // letztes Videobild bleibt stehen, während das Foto einblendet
        incoming.animate().cancel()
        incoming.setImageBitmap(bitmap)
        incoming.bringToFront()
        val finish = {
            if (token == requestToken) {
                outgoing.setImageDrawable(null)
                if (fromVideo) stopVideo()
            }
        }
        if (settings.fadeMs <= 0) {
            incoming.alpha = 1f
            finish()
        } else {
            incoming.alpha = 0f
            incoming.animate().alpha(1f).setDuration(settings.fadeMs).withEndAction(finish).start()
        }
        front = incoming
        back = outgoing
    }

    // ------------------------------------------------------------ Videos

    private fun playVideo(item: FrameItem, token: Int) {
        currentItem = item
        updateDateText()
        videoToken = token
        playerView.animate().cancel()
        playerView.bringToFront()
        player.volume = if (settings.videoSound) 1f else 0f
        player.setMediaItem(MediaItem.fromUri(item.uri))
        player.prepare()
        player.playWhenReady = !paused
        // Ende kommt über STATE_ENDED; bei Längenbegrenzung zusätzlich per Timer.
        if (settings.videoMaxMs > 0) scheduleNext(settings.videoMaxMs)
    }

    private fun stopVideo() {
        videoToken = 0
        player.stop()
        player.clearMediaItems()
        playerView.animate().cancel()
        playerView.alpha = 0f
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            val token = videoToken
            if (token == 0 || token != requestToken || playerView.alpha >= 1f) return
            val clearImages = {
                if (token == requestToken) {
                    front.setImageDrawable(null)
                    back.setImageDrawable(null)
                }
            }
            if (settings.fadeMs <= 0) {
                playerView.alpha = 1f
                clearImages()
            } else {
                playerView.animate().alpha(1f).setDuration(settings.fadeMs).withEndAction(clearImages).start()
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED && videoToken != 0 && videoToken == requestToken && !paused) {
                show(+1)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (videoToken != 0 && videoToken == requestToken) scheduleNext(FAILED_RETRY_MS)
        }
    }

    // ------------------------------------------- Bildschirm aus / Nachtruhe

    /** Bildschirm per Geste „ausschalten“ (schwarz + minimale Helligkeit, App bleibt aktiv). */
    private fun turnScreenOff() {
        manualOff = true
        wakeUntil = 0L
        updateDarkState()
    }

    /** Bildschirm wieder einschalten; während der Nachtruhe für [NIGHT_WAKE_MS]. */
    private fun wakeUp() {
        manualOff = false
        wakeUntil = System.currentTimeMillis() + NIGHT_WAKE_MS
        updateDarkState()
    }

    private fun onLightWave() {
        if (!running) return
        if (night) wakeUp() else turnScreenOff()
    }

    private fun updateDarkState() {
        val shouldBeDark = manualOff || (settings.isNight() && System.currentTimeMillis() >= wakeUntil)
        if (shouldBeDark == night) return
        night = shouldBeDark
        nightCover.animate().cancel()
        if (night) {
            setPanelVisible(false)
            handler.removeCallbacks(nextRunnable)
            player.pause()
            nightCover.alpha = 0f
            nightCover.visibility = View.VISIBLE
            nightCover.animate().alpha(1f).setDuration(DARK_FADE_MS).withEndAction {
                if (night) setNightBrightness(true)
            }.start()
        } else {
            setNightBrightness(false)
            nightCover.animate().alpha(0f).setDuration(DARK_FADE_MS).withEndAction {
                if (!night) nightCover.visibility = View.GONE
            }.start()
            show(+1)
        }
    }

    private fun setNightBrightness(dim: Boolean) {
        window.attributes = window.attributes.apply {
            screenBrightness = if (dim) 0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    companion object {
        private const val PANEL_TIMEOUT_MS = 8_000L
        private const val DARK_FADE_MS = 600L
        private const val BUTTON_WIDTH_DP = 230f
        private const val BUTTON_HEIGHT_DP = 76f
        private const val BUTTON_FILL = 0x33FFFFFF          // Weiß, 20 % deckend
        private const val BUTTON_STROKE = 0x80FFFFFF.toInt() // Weiß, 50 % deckend
        private const val BUTTON_RIPPLE = 0x55FFFFFF
        private const val NIGHT_CHECK_MS = 30_000L
        private const val NIGHT_WAKE_MS = 5 * 60_000L
        /** Sicherheitsnetz: einmal pro Stunde prüfen, falls keine Änderungsmeldung kam (z. B. SD-Karte). */
        private const val RESCAN_MS = 60 * 60_000L
        private const val MEDIA_CHANGE_DEBOUNCE_MS = 5_000L
        private const val FAILED_RETRY_MS = 500L
        private const val SWIPE_MIN_DISTANCE_PX = 120
        private const val SWIPE_MIN_VELOCITY = 400
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT
    }
}
