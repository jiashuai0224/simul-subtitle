package io.github.korenkrita.simulsub

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import java.io.File

/**
 * Foreground service: playback capture → [CaptionSession] (Silero VAD → [Segmenter] → [Pipeline]) → overlay.
 * Everything heavy happens on its own threads; the main thread only renders the overlay.
 */
class CaptionService : Service(), SessionHost {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var overlay: CaptionOverlayView? = null
    override val prefs by lazy { Prefs(this) }
    @Volatile private var session: CaptionSession? = null
    private val activeSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<CaptionSession>()
    private val modelLock = Any()
    @Volatile private var sharedModels: SharedSpeechModels? = null
    private var roomActive = true
    /** Shared source-independent lifecycle state; adapters identify content, this service owns session resets. */
    private val contentSessions = ContentSessionCoordinator()
    private var pendingRoomLeave: Runnable? = null
    private var lastForcedRoomResetAt = 0L
    /**
     * The screen came on: a pause's timer does not count deep sleep, so a pause that ended while the phone slept
     * is shown as over now.
     */
    private val screenOn = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { session?.refresh() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_AUTO_MODE_CHANGED) { handleAutoModeChanged(); return START_NOT_STICKY }
        if (intent?.action == ACTION_MANUAL_VIDEO) { startManualVideoSession(); return START_NOT_STICKY }
        if (intent?.action == ACTION_MEDIA_SESSION) {
            handleMediaSessionEvent(intent)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_ROOM_EVENT) {
            handleRoomEvent(intent.getBooleanExtra(EXTRA_ROOM_ACTIVE, true),
                intent.getBooleanExtra(EXTRA_FORCE_NEW_ROOM, false))
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        // the home screen's and the notification's 暂停/继续; a service started only for it has nothing to pause
        if (intent?.action == ACTION_PAUSE) { if (projection != null) togglePause() else stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY

        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        registerReceiver(screenOn, android.content.IntentFilter(Intent.ACTION_SCREEN_ON))
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data) ?: run { stopSelf(); return START_NOT_STICKY }
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() } // user revoked sharing
        }, main)
        projection = p
        // A manual Start captures immediately. In global-auto mode, keep the recorder idle until an
        // eligible media session actually enters PLAYING; a previously observed TikTok LIVE takes priority.
        val liveAlreadyVisible = getSharedPreferences("jpsub", Context.MODE_PRIVATE)
            .getBoolean("hookLiveActive", false)
        val waitingForAutomaticVideo = prefs.autoVideoCapture && !liveAlreadyVisible
        roomActive = !waitingForAutomaticVideo
        runCatching { ensureAudioCapture(p) }
            .onFailure { Log.w(TAG, "early playback capture start failed; will retry with the session", it) }
        running = true
        showOverlay()
        if (liveAlreadyVisible) {
            contentSessions.activate(ContentMode.LIVE, ContentIdentity("com.ss.android.ugc.aweme", "live-room"))
        } else if (prefs.autoVideoCapture) {
            // NONE is intentional: no transcript or audio is buffered before media playback starts.
            audioCapture?.resetForRoomChange(active = false)
        } else {
            contentSessions.activate(ContentMode.VIDEO_MANUAL, ContentIdentity("manual", "manual-start"))
            startCaptionSession()
        }
        MediaSessionListenerService.refreshIfConnected()
        return START_NOT_STICKY
    }

    override fun post(r: () -> Unit) { main.post(r) }
    override fun postDelayed(r: () -> Unit, ms: Long): AutoCloseable {
        val run = Runnable(r)
        main.postDelayed(run, ms)
        return AutoCloseable { main.removeCallbacks(run) }
    }
    // counts deep sleep: a 429's pause ends on time while the phone sleeps
    override fun clock() = android.os.SystemClock.elapsedRealtime()
    override fun logInfo(m: String) { Log.i(TAG, m) }
    override fun logWarn(m: String, e: Throwable?) { Log.w(TAG, m, e) }
    override val logRoot: File get() = getExternalFilesDir(null)!!
    override val appVersion: String get() = BuildConfig.VERSION_NAME
    override fun deviceInfo(byokUrl: String?): Map<String, Any?> =
        mapOf("device" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
    override val deviceWord = "手机"
    override val endHint = "点字幕再点 ✕ 结束"

    override fun loadModels(asrThreads: Int): SpeechModels = synchronized(modelLock) {
        sharedModels ?: SharedSpeechModels(asrThreads).also { sharedModels = it }
    }

    /**
     * Native local models belong to the foreground service, not to a room. Session leases have a no-op release;
     * the service releases the single model pair only after every room session has stopped.
     * Sherpa/VAD entry points are serialized because a room handover may briefly overlap teardown and warm-up.
     */
    private inner class SharedSpeechModels(asrThreads: Int) : SpeechModels {
        private val nativeAsr = SherpaAsr(assets, asrThreads)
        private val vad = try { SileroProb(assets) } catch (t: Throwable) {
            nativeAsr.release()
            throw t
        }
        private val asrLock = Any()
        private val vadLock = Any()
        override val asr: Asr = object : Asr {
            override fun recognize(samples: FloatArray): String = synchronized(asrLock) {
                nativeAsr.recognize(samples)
            }
            override fun recognizeTimed(samples: FloatArray): Recognition = synchronized(asrLock) {
                nativeAsr.recognizeTimed(samples)
            }
        }
        override fun vadProb(frame: FloatArray): Float = synchronized(vadLock) { vad.prob(frame) }
        override fun createLiveAsr(listener: LiveAsr.Listener): LiveAsr? =
            prefs.geminiAsrKey?.takeIf { it.isNotBlank() }?.let {
                GeminiLiveAsr(it, prefs.geminiAsrModel, listener)
            }
        override fun release() { /* service-owned; a room session only releases its lease */ }
        fun destroy() {
            nativeAsr.release()
            vad.release()
        }
    }

    @SuppressLint("MissingPermission") // checked in MainActivity
    override fun openAudio(log: SessionLog?): AudioSource {
        val p = projection ?: error("屏幕共享已结束")
        return ensureAudioCapture(p).subscribe()
    }

    private fun ensureAudioCapture(p: MediaProjection): PersistentAudioCapture =
        synchronized(audioCaptureLock) {
            audioCapture ?: PersistentAudioCapture(p).also {
                audioCapture = it
                it.start()
            }
        }

    /**
     * One service-owned AudioRecord and one reader thread for the entire screen-capture lifetime.
     * Room sessions subscribe/unsubscribe; they never start, stop, or release the recorder themselves.
     * Each subscriber has a small bounded queue so a slow/tearing-down room cannot grow memory without limit.
     */
    private val audioCaptureLock = Any()
    @Volatile private var audioCapture: PersistentAudioCapture? = null

    private data class AudioPacket(val samples: FloatArray, val capturedAtMs: Long, val estimated: Boolean)

    private inner class PersistentAudioCapture(p: MediaProjection) {
        private val subscribers = java.util.concurrent.CopyOnWriteArraySet<Subscriber>()
        private val historyLock = Any()
        private val history = ArrayDeque<AudioPacket>()
        private val historyCapacity = 256 // 8.2 s of bounded room-start audio
        @Volatile private var acceptingAudio = roomActive
        @Volatile private var running = true
        @Volatile private var failure: String? = null
        private val recorder: AudioRecord
        @Volatile private var reader: Thread? = null

        init {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(p)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(16_000)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            recorder = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, 16_000 * 4 * 2))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            try {
                check(recorder.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord 初始化失败" }
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "无法开始录音（可能被其他 App 占用）"
                }
            } catch (e: Throwable) {
                recorder.release()
                running = false
                throw e
            }
        }

        fun start() {
            check(running) { failure ?: "系统音频采集已停止" }
            reader = Thread({ captureLoop() }, "simulsub-audio-capture").also { it.start() }
        }

        fun subscribe(): AudioSource {
            check(running) { failure ?: "系统音频采集已停止" }
            val source = Subscriber()
            synchronized(historyLock) {
                check(running) { failure ?: "系统音频采集已停止" }
                check(acceptingAudio) { "当前不在直播间，暂不接收音频" }
                history.forEach { source.offer(it) }
                subscribers += source
            }
            return source
        }

        /** A new room must never inherit the previous room's buffered audio. */
        fun resetForRoomChange(active: Boolean) {
            synchronized(historyLock) {
                // Never buffer TikTok feed / other app audio while outside a live room.
                acceptingAudio = active
                history.clear()
                subscribers.toList().forEach { it.cancel() }
            }
        }

        fun stop() {
            running = false
            subscribers.forEach { it.cancel() }
            // The reader owns AudioRecord.stop()/release(); its blocking read is only one 512-sample frame.
        }

        private fun captureLoop() {
            val ts = AudioTimestamp()
            val samples = FloatArray(512) // Silero VAD's 32 ms frame at 16 kHz
            var framesRead = 0L
            try {
                while (running) {
                    val n = recorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    if (!running) break
                    check(n >= 0) { "读取音频失败 ($n)" }
                    if (n == 0) continue
                    framesRead += n
                    val hal = recorder.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                    val capturedAt = if (hal) {
                        (ts.nanoTime + (framesRead - ts.framePosition) * 1_000_000_000L / 16_000L) / 1_000_000L
                    } else monoMs()
                    val packet = AudioPacket(samples.copyOf(n), capturedAt, !hal)
                    synchronized(historyLock) {
                        if (acceptingAudio) {
                            history.addLast(packet)
                            while (history.size > historyCapacity) history.removeFirst()
                            subscribers.forEach { it.offer(packet) }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running) {
                    failure = "系统音频采集失败：${t.message ?: t.javaClass.simpleName}"
                    Log.w(TAG, failure, t)
                }
            } finally {
                running = false
                subscribers.forEach { it.markEnded() }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                synchronized(audioCaptureLock) {
                    if (audioCapture === this@PersistentAudioCapture) audioCapture = null
                }
            }
        }

        private inner class Subscriber : AudioSource {
            private val queue = java.util.concurrent.ArrayBlockingQueue<AudioPacket>(256) // bounded 8.2 s live buffer
            @Volatile private var cancelled = false
            @Volatile private var ended = false
            @Volatile private var estimatedValue = true
            private var current: AudioPacket? = null
            private var offset = 0
            override val estimated: Boolean get() = estimatedValue

            fun offer(packet: AudioPacket) {
                if (cancelled || ended) return
                if (!queue.offer(packet)) {
                    queue.poll()
                    queue.offer(packet) // prefer live audio over stale backlog
                }
            }

            fun markEnded() { ended = true }

            override fun read(frame: FloatArray): Long {
                if (cancelled) return -1L
                var written = 0
                var capturedAt = 0L
                while (written < frame.size) {
                    if (cancelled) return -1L
                    var packet = current
                    if (packet == null || offset >= packet.samples.size) {
                        packet = queue.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS)
                        if (packet == null) {
                            if (ended || !running) return -1L
                            continue
                        }
                        current = packet
                        offset = 0
                    }
                    val count = minOf(frame.size - written, packet.samples.size - offset)
                    System.arraycopy(packet.samples, offset, frame, written, count)
                    written += count
                    offset += count
                    capturedAt = packet.capturedAtMs
                    estimatedValue = packet.estimated
                }
                return capturedAt
            }

            override fun endReason(): String? = failure
            override fun close() {
                cancel()
                subscribers -= this
            }
            override fun cancel() {
                cancelled = true
                queue.clear()
                subscribers -= this
            }
        }
    }

    override fun show(lines: List<CaptionLine>, diag: String?, mtLight: ServiceStatus.Light, jevLight: ServiceStatus.Light,
                      mtReason: String?, jevReason: String?) {
        val v = overlay ?: return
        v.setLines(lines.map { CaptionOverlayView.Line(it.zh, it.ja, it.isFinal, it.id) }, diag)
        relayoutCaptions()
        v.setServices(mtLight, jevLight, mtReason, jevReason)
    }
    // the captions and the message stay on the overlay until the user ends them (✕ or the notification)
    override fun ended() {
        main.post {
            if (!running) return@post // stopped meanwhile: no notification to bring back
            // nothing runs to pause any more: the pause buttons go, the stop ones stay
            ended = true; paused = false
            overlay?.setPaused(false); overlay?.setPauseShown(false)
            getSystemService(NotificationManager::class.java).notify(1, notification())
        }
    }
    override fun finished() { stopSelf() }

    private fun showOverlay() {
        val wm = getSystemService(WindowManager::class.java)
        val dm = resources.displayMetrics
        val v = CaptionOverlayView(this, interactive = true)
        v.setColors(CaptionOverlayView.palette(prefs.palette))
        v.applyStyle(prefs.textSp.coerceIn(CaptionOverlayView.MIN_SP, CaptionOverlayView.MAX_SP), prefs.bgAlpha)
        // usable area: current window bounds (follows rotation) minus status / navigation bars. Only its size is
        // used: the overlay's x/y are already relative to that area (its parent frame excludes the bars).
        fun area(): android.graphics.Rect {
            if (android.os.Build.VERSION.SDK_INT < 30) return android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels)
            val m = wm.currentWindowMetrics
            val i = m.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            return android.graphics.Rect(m.bounds.left + i.left, m.bounds.top + i.top, m.bounds.right - i.right, m.bounds.bottom - i.bottom)
        }
        var cardW = (area().width() * prefs.widthFrac).toInt()
        var toolbarShown = false
        val lp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.overlayX.takeIf { it >= 0 } ?: ((area().width() - cardW) / 2)
            y = prefs.overlayY.takeIf { it >= 0 } ?: (area().height() * 2 / 3)
            // no system move animation: otherwise a card that grows upward first shows a frame grown downward and
            // then glides back for ~200 ms, and a drag lags behind the finger. Hidden API (allowed as "unsupported",
            // test-api); if a later Android refuses it, windows just animate their moves again.
            runCatching { WindowManager.LayoutParams::class.java.getField("privateFlags").let { f -> f.setInt(this, f.getInt(this) or PRIVATE_FLAG_NO_MOVE_ANIMATION) } }
        }
        // Where the user put the card (its top-left in the usable area). The window is derived from it on every
        // layout: closed, the window is exactly the card, so no invisible area blocks touches to the app underneath;
        // open, it also covers the toolbar, which is centred under the card but shifted to stay on screen (and put
        // above the card when there is no room below). The card itself never moves when the toolbar opens.
        var cardX = lp.x; var cardY = lp.y
        var shownX = cardX; var shownY = cardY // where layout() last put the card (cardX / cardY clamped to the screen)
        // ≥ 0: the card keeps this bottom edge (px in the usable area) and grows upward; -1: it keeps its top edge
        var bottomY = -1
        fun layout() {
            val a = area(); val sw = a.width(); val sh = a.height()
            cardW = cardW.coerceIn((sw * Prefs.MIN_WIDTH).toInt(), sw)
            v.setCardWidth(cardW)
            // captions ≤ 40 %, status ≤ 20 % of the usable height: card + toolbar always fit on screen
            v.setMaxContentHeight((a.height() * MAX_CAPTION_FRAC).toInt(), (a.height() * 0.2f).toInt())
            // measured now at this width (a resize just changed width or caption height; the last layout is stale)
            val cardH = v.measureCardHeight(cardW).coerceAtLeast(1)
            if (bottomY >= 0) cardY = bottomY - cardH
            // cardX / cardY stay what the user chose; only the shown position is clamped (a rotation or a taller card
            // must not overwrite the placement, so rotating back puts the card where it was)
            shownX = cardX.coerceIn(0, sw - cardW)
            shownY = cardY.coerceIn(0, (sh - cardH).coerceAtLeast(0))
            val tbW = if (toolbarShown) v.toolbarWidthPx().coerceAtMost(sw) else 0
            val tbH = if (toolbarShown) v.toolbarHeightPx() else 0
            val tbX = (shownX + (cardW - tbW) / 2).coerceIn(0, sw - tbW)
            // below if it fits, else above if that fits; on a short screen with room on neither side, the roomier
            // side, the toolbar overlapping the card's edge by what is missing (it draws over the card)
            val below = sh - (shownY + cardH); val aboveRoom = shownY
            val above = toolbarShown && tbH > below && (tbH <= aboveRoom || aboveRoom > below)
            val overlap = if (!toolbarShown) 0 else (tbH - if (above) aboveRoom else below).coerceAtLeast(0)
            val left = if (toolbarShown) minOf(shownX, tbX) else shownX
            val right = if (toolbarShown) maxOf(shownX + cardW, tbX + tbW) else shownX + cardW
            v.placeCard(shownX - left, tbX - left, above, overlap)
            lp.x = left; lp.width = right - left
            lp.y = if (above) shownY - (tbH - overlap) else shownY
            if (v.isAttachedToWindow) wm.updateViewLayout(v, lp)
        }
        // rotation / resize: the caption height may not change, so re-fit explicitly from the saved width fraction
        // caption height from the saved fraction (0 = fit the text); kept within the 40 % cap by the view
        fun applyHeight() = v.setCaptionHeight((area().height() * prefs.heightFrac).toInt())
        // Once placed, a card that fits its text and sits in the lower half keeps its bottom edge: new text pushes
        // the lines above it up, and the line being read stays where it is. Higher up it keeps its top edge, so it
        // does not grow off the top of the screen; a fixed height does not grow at all.
        fun anchor() {
            val h = v.measureCardHeight(cardW)
            bottomY = if (prefs.heightFrac == 0f && shownY + h / 2 > area().height() / 2) shownY + h else -1
            layout()
        }
        // where the card is now becomes the saved placement (its bottom edge too, for a card that keeps it)
        fun savePlace() {
            prefs.overlayX = shownX; prefs.overlayY = shownY; prefs.overlayBottom = shownY + v.measureCardHeight(cardW)
        }
        // New text: a card that keeps its bottom edge moves its window in the same layout pass as the text grows.
        // (Placed from the top as always: a window placed from the bottom is measured against a parent frame that
        // loses the navigation bar when a full-screen video hides it, and would then sit lower than chosen.)
        relayoutCaptions = { if (bottomY >= 0) layout() }
        var captionH = 0 // px while a resize drag runs
        onDisplayChanged = { cardW = (area().width() * prefs.widthFrac).toInt(); applyHeight(); layout() }
        // gestures start from where the card is shown, and what they end on is the new placement
        v.onMove = { dx, dy -> bottomY = -1; cardX = shownX + dx; cardY = shownY + dy; layout() }
        // a corner drag moves that corner; the opposite edges stay where they are. The whole card rectangle is
        // derived from the fixed edges: the caption height is frozen at what is shown, and a width change that
        // rewraps the status line is measured at the new width, then the caption height absorbs the difference.
        v.onResize = { dx, dy, left, top ->
            bottomY = -1
            val a = area(); val sh = a.height(); val oldW = cardW
            val minW = (a.width() * Prefs.MIN_WIDTH).toInt()
            val oldH = v.measureCardHeight(oldW)
            val fixedTop = shownY; val fixedBottom = shownY + oldH
            val roomW = if (left) shownX + oldW else a.width() - shownX
            cardW = (cardW + if (left) -dx else dx).coerceIn(minW, roomW.coerceAtLeast(minW))
            cardX = if (left) shownX + oldW - cardW else shownX
            if (captionH == 0) captionH = v.captionHeightPx() // start from what is on screen (also when auto)
            val maxCap = (sh * MAX_CAPTION_FRAC).toInt()
            var want = (captionH + if (top) -dy else dy).coerceIn(v.minCaptionPx(), maxCap.coerceAtLeast(v.minCaptionPx()))
            v.setCaptionHeight(want)
            // the card may not grow past the screen edge it is growing toward
            val newH = v.measureCardHeight(cardW)
            val limit = if (top) fixedBottom else sh - fixedTop
            if (newH > limit) { want = (want - (newH - limit)).coerceAtLeast(v.minCaptionPx()); v.setCaptionHeight(want) }
            captionH = want
            cardY = if (top) fixedBottom - v.measureCardHeight(cardW) else fixedTop
            layout()
        }
        v.onMoveEnd = {
            cardX = shownX; cardY = shownY
            prefs.widthFrac = cardW.toFloat() / area().width()
            if (captionH > 0) { prefs.heightFrac = captionH.toFloat() / area().height(); captionH = 0 }
            anchor()
            savePlace()
        }
        v.onStyleChanged = { prefs.setStyle(v.textSp, v.bgAlpha) }
        v.onToolbarShown = { toolbarShown = it; layout() }
        v.onStop = { stopSelf() }
        v.onTogglePause = { togglePause() }
        v.setFinalOnly(prefs.finalOnly)
        v.onToggleMode = { prefs.finalOnly = !prefs.finalOnly } // the listener below updates the button and captions
        v.setShown(prefs.showJa, prefs.showStats)
        v.onToggleJa = { prefs.showJa = !prefs.showJa }
        v.onToggleStats = { prefs.showStats = !prefs.showStats }
        // taller text / toolbar / rotation: pull the window back on screen once the new height is known
        v.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) v.post { layout() }
        }
        // settings changed on the home screen while subtitles run
        prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                "textSp", "bgAlpha" -> if (prefs.textSp != v.textSp || prefs.bgAlpha != v.bgAlpha)
                    v.applyStyle(prefs.textSp.coerceIn(CaptionOverlayView.MIN_SP, CaptionOverlayView.MAX_SP), prefs.bgAlpha)
                "widthFrac" -> (area().width() * prefs.widthFrac).toInt().let { if (it != cardW) { cardW = it; layout() } }
                "heightFrac" -> if (captionH == 0) { applyHeight(); layout(); anchor(); savePlace() }
                "showJa", "showStats" -> { v.setShown(prefs.showJa, prefs.showStats); session?.prefChanged(key) }
                "palette" -> v.setColors(CaptionOverlayView.palette(prefs.palette))
                "finalOnly" -> { v.setFinalOnly(prefs.finalOnly); session?.prefChanged(key) }
                // the captions and the translation settings are the session's
                else -> key?.let { session?.prefChanged(it) }
            }
        }.also { prefs.listen(it) }
        v.setCardWidth(cardW)
        applyHeight()
        wm.addView(v, lp)
        overlay = v
        // a card saved in the lower half comes back with its bottom edge where it was, whatever its text is now
        val savedTop = prefs.overlayY; val savedBottom = prefs.overlayBottom
        val saved = savedTop >= 0 && savedBottom >= 0
        if (saved && prefs.heightFrac == 0f && (savedTop + savedBottom) / 2 > area().height() / 2) bottomY = savedBottom
        layout()
        if (!saved) anchor()
    }

    private var onDisplayChanged: (() -> Unit)? = null
    /** After new captions are set: re-places a card that keeps its bottom edge (see showOverlay). */
    private var relayoutCaptions: () -> Unit = {}

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post { onDisplayChanged?.invoke() } // after the new window bounds are in effect
    }

    private var lastMediaIdentity: ContentIdentity? = null
    private var lastMediaTitle: String = ""

    private fun handleMediaSessionEvent(intent: Intent) {
        if (!running) return
        if (contentSessions.current().mode == ContentMode.LIVE) return // TikTok LIVE Hook always wins.
        val playing = intent.getBooleanExtra(EXTRA_MEDIA_PLAYING, false)
        // Paused/buffering sessions are not content changes. Keep the same generation and history.
        if (!playing) return
        val pkg = intent.getStringExtra(EXTRA_MEDIA_PACKAGE).orEmpty()
        val mediaId = intent.getStringExtra(EXTRA_MEDIA_ID).orEmpty()
        if (pkg.isBlank() || mediaId.isBlank()) return
        val identity = ContentIdentity(pkg, mediaId)
        lastMediaIdentity = identity
        lastMediaTitle = intent.getStringExtra(EXTRA_MEDIA_TITLE).orEmpty()
        if (prefs.autoVideoCapture) {
            activateVideoContent(identity, automatic = true)
        } else if (contentSessions.current().mode == ContentMode.VIDEO_MANUAL ||
            contentSessions.current().mode == ContentMode.VIDEO_AUTO) {
            // Even in manual mode, media metadata lets us detect A → B and clear the old video's captions.
            activateVideoContent(identity, automatic = false)
        }
        getSystemService(NotificationManager::class.java).notify(1, notification())
    }

    private fun handleAutoModeChanged() {
        if (!running || contentSessions.current().mode == ContentMode.LIVE) return
        if (prefs.autoVideoCapture) {
            if (contentSessions.current().mode == ContentMode.VIDEO_MANUAL)
                deactivateContent(ContentMode.VIDEO_MANUAL)
            MediaSessionListenerService.refreshIfConnected()
        } else {
            if (contentSessions.current().mode == ContentMode.VIDEO_AUTO) {
                activateVideoContent(lastMediaIdentity ?: ContentIdentity("manual", "manual-start"), automatic = false)
            } else if (!contentSessions.current().active) {
                roomActive = true
                contentSessions.activate(ContentMode.VIDEO_MANUAL, ContentIdentity("manual", "manual-start"))
                audioCapture?.resetForRoomChange(active = true)
                restartCaptionSession()
            }
        }
    }

    private fun startManualVideoSession() {
        if (!running || projection == null) return
        val identity = lastMediaIdentity
        if (identity == null) {
            Log.w(TAG, "Manual video start requested without a known active media session")
            return
        }
        if (contentSessions.current().mode == ContentMode.LIVE) return
        activateVideoContent(identity, automatic = false)
    }

    private fun handleRoomEvent(active: Boolean, forceNewRoom: Boolean) {
        pendingRoomLeave?.let(main::removeCallbacks)
        pendingRoomLeave = null
        if (!active) {
            val leave = Runnable {
                pendingRoomLeave = null
                if (contentSessions.deactivate(ContentMode.LIVE) != null) {
                    roomActive = false
                    audioCapture?.resetForRoomChange(active = false)
                    restartCaptionSession()
                }
            }
            pendingRoomLeave = leave
            main.postDelayed(leave, ROOM_LEAVE_DEBOUNCE_MS)
            return
        }
        if (forceNewRoom) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastForcedRoomResetAt < FORCE_ROOM_DEDUPE_MS) return
            lastForcedRoomResetAt = now
        }
        val changed = contentSessions.activate(
            ContentMode.LIVE,
            ContentIdentity("com.ss.android.ugc.aweme", "live-room"),
            forceNew = forceNewRoom
        )
        if (changed != null) {
            roomActive = true
            audioCapture?.resetForRoomChange(active = true)
            restartCaptionSession()
        }
    }

    /**
     * Entry point for future manual/automatic media-session adapters. Both modes use exactly the
     * same reset path as TikTok LIVE; identity changes distinguish videos, while pause/resume does not.
     */
    private fun activateVideoContent(identity: ContentIdentity, automatic: Boolean) {
        pendingRoomLeave?.let(main::removeCallbacks)
        pendingRoomLeave = null
        val mode = if (automatic) ContentMode.VIDEO_AUTO else ContentMode.VIDEO_MANUAL
        if (contentSessions.activate(mode, identity) != null) {
            roomActive = true
            audioCapture?.resetForRoomChange(active = true)
            restartCaptionSession()
        }
    }

    private fun deactivateContent(mode: ContentMode) {
        if (contentSessions.deactivate(mode) != null) {
            roomActive = false
            audioCapture?.resetForRoomChange(active = false)
            restartCaptionSession()
        }
    }

    private fun startCaptionSession() {
        if (projection == null || !roomActive || session != null) return
        lateinit var created: CaptionSession
        // A stopped session can still have already-posted UI callbacks. Gate every terminal/render callback
        // by instance identity so an old video's late result can never overwrite the new video's overlay.
        val guardedHost = object : SessionHost by this@CaptionService {
            override fun show(lines: List<CaptionLine>, diag: String?, mtLight: ServiceStatus.Light,
                              jevLight: ServiceStatus.Light, mtReason: String?, jevReason: String?) {
                if (session === created) this@CaptionService.show(lines, diag, mtLight, jevLight, mtReason, jevReason)
            }
            override fun ended() {
                if (session === created) this@CaptionService.ended()
            }
            override fun finished() {
                if (session === created) this@CaptionService.finished()
            }
        }
        created = CaptionSession(guardedHost)
        session = created
        activeSessions += created
        created.start()
    }

    /**
     * Detach the old room immediately and start the new room without waiting for old network cancellation.
     * Native ASR/VAD are service-owned and serialized, so this does not load a second copy of the local models.
     */
    private fun restartCaptionSession() {
        overlay?.setLines(listOf(CaptionOverlayView.Line(
            if (roomActive) "正在切换内容…" else "等待播放内容…", null, false, -1L)), null)
        val old = session
        if (old != null) {
            old.stopForRoomSwitch()
            session = null
            Thread({
                old.awaitStopped()
                activeSessions.remove(old)
            }, "simulsub-room-cleanup").start()
        }
        if (projection != null && roomActive) startCaptionSession()
    }

    /** Strong reference: SharedPreferences only keeps listeners weakly. */
    private var prefListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onDestroy() {
        // Never blocks the main thread and never frees native objects: the session thread notices the stop,
        // finishes, waits for the pipeline workers and releases everything itself.
        pendingRoomLeave?.let(main::removeCallbacks)
        pendingRoomLeave = null
        val stoppingSessions = activeSessions.toList()
        stoppingSessions.forEach { it.stop() }
        session = null
        synchronized(audioCaptureLock) { audioCapture?.stop(); audioCapture = null }
        Thread({
            stoppingSessions.forEach { runCatching { it.awaitStopped() } }
            activeSessions.clear()
            synchronized(modelLock) {
                sharedModels?.destroy()
                sharedModels = null
            }
        }, "simulsub-service-cleanup").start()
        runCatching { unregisterReceiver(screenOn) }
        running = false; paused = false; ended = false
        projection?.stop()
        projection = null
        prefListener?.let { prefs.unlisten(it) }; prefListener = null
        onDisplayChanged = null
        overlay?.let { getSystemService(WindowManager::class.java).removeView(it) }
        overlay = null
        super.onDestroy()
    }

    /** Main thread. */
    private fun togglePause() {
        if (ended) return
        val activeSession = session ?: return
        val p = !activeSession.paused
        activeSession.setPaused(p); paused = p
        overlay?.setPaused(p)
        getSystemService(NotificationManager::class.java).notify(1, notification())
    }
    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "字幕", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val pause = PendingIntent.getService(
            this, 2, Intent(this, CaptionService::class.java).setAction(ACTION_PAUSE), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, "cap")
            .setSmallIcon(R.drawable.ic_stat_caption)
            .setColor(getColor(R.color.brand))
            .setContentTitle(if (paused) "同传字幕已暂停" else "同传字幕运行中")
            .setContentText(if (paused) "声音不再识别；点「继续」接着出字幕" else "点字幕可调整样式；点这里的「停止」结束")
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .apply { if (!ended) addAction(Notification.Action.Builder(null, if (paused) "继续" else "暂停", pause).build()) }
            .apply {
                if (lastMediaIdentity != null && contentSessions.current().mode != ContentMode.LIVE) {
                    val manual = PendingIntent.getService(
                        this@CaptionService, 3,
                        Intent(this@CaptionService, CaptionService::class.java).setAction(ACTION_MANUAL_VIDEO),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    addAction(Notification.Action.Builder(null, "手动视频字幕", manual).build())
                }
            }
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "jpsub"
        const val EXTRA_CODE = "code"
        /** WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION (hidden) */
        private const val PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x40

        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        /** flips the running session's pause */
        const val ACTION_PAUSE = "pause"
        private const val FORCE_ROOM_DEDUPE_MS = 350L
        const val ACTION_AUTO_MODE_CHANGED = "auto_mode_changed"
        const val ACTION_MANUAL_VIDEO = "manual_video"
        const val ACTION_MEDIA_SESSION = "io.github.korenkrita.simulsub.action.MEDIA_SESSION"
        const val EXTRA_MEDIA_PACKAGE = "media_package"
        const val EXTRA_MEDIA_ID = "media_id"
        const val EXTRA_MEDIA_TITLE = "media_title"
        const val EXTRA_MEDIA_PLAYING = "media_playing"
        const val ACTION_ROOM_EVENT = "io.github.korenkrita.simulsub.action.ROOM_EVENT"
        const val EXTRA_ROOM_ACTIVE = "room_active"
        const val EXTRA_FORCE_NEW_ROOM = "force_new_room"
        private const val ROOM_LEAVE_DEBOUNCE_MS = 1_200L
        /** captions never take more than this part of the usable height, so the toolbar always fits */
        const val MAX_CAPTION_FRAC = 0.4f

        /** true from start until onDestroy (main thread); the home screen uses it to show 开始/停止. */
        @Volatile var running = false
            private set
        /** the running session is paused (main thread); false when none runs */
        @Volatile var paused = false
            private set
        /** the running session ended by itself (its message still shown): nothing to pause (main thread) */
        @Volatile var ended = false
            private set

        fun start(ctx: Context, code: Int, data: Intent) {
            ctx.startForegroundService(
                Intent(ctx, CaptionService::class.java).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data),
            )
        }

        fun togglePause(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, CaptionService::class.java).setAction(ACTION_PAUSE))
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, CaptionService::class.java).setAction(ACTION_STOP))
        }
    }
}
