package io.github.korenkrita.simulsub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.korenkrita.simulsub.audiocapture.AudioSourceKind
import io.github.korenkrita.simulsub.audiocapture.CompositePcmAudioSource
import io.github.korenkrita.simulsub.audiocapture.HookAudioCaptureAdapter
import io.github.korenkrita.simulsub.audiocapture.HookPcmSocketServer
import io.github.korenkrita.simulsub.audiocapture.PcmAudioSource
import io.github.korenkrita.simulsub.audiocapture.PlaybackAudioCapture
import io.github.korenkrita.simulsub.audiocapture.PlaybackTranslationBridge
import io.github.korenkrita.simulsub.coordinator.GeminiTranscriptPairer
import io.github.korenkrita.simulsub.coordinator.SubtitleCoordinator
import io.github.korenkrita.simulsub.domain.CoordinatorEffect
import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.Gemini4LiveTranslationEngine
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveConfig
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveEvent
import io.github.korenkrita.simulsub.mediasession.LiveTranslationEngineFactory
import io.github.korenkrita.simulsub.mediasession.MediaSessionListener
import io.github.korenkrita.simulsub.storage.SqliteSubtitleRepository

class SubtitleForegroundService : Service() {
    private var projection: MediaProjection? = null
    private var bridge: PlaybackTranslationBridge? = null
    private var compositeSource: CompositePcmAudioSource? = null
    private var hookAudioSource: PcmAudioSource? = null
    private var hookMediaActive = false
    @Volatile private var lastHookAudioFrameAt = 0L
    private var hookAutoMediaEpoch = 0L
    private var pairer: GeminiTranscriptPairer? = null
    private var monitor: MediaSessionIdentityMonitor? = null
    private var overlay: SubtitleOverlayController? = null
    private var listener: MediaSessionListener? = null
    private var apiKey: String? = null
    private val repository by lazy { SqliteSubtitleRepository(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaPrefs by lazy { getSharedPreferences("media_identity", MODE_PRIVATE) }
    private var lastMediaKey: MediaKey? = null
    private var runtimeStarted = false
    private val diagnosticHandler = Handler(Looper.getMainLooper())
    private val diagnosticHeartbeat = object : Runnable {
        override fun run() {
            if (!runtimeStarted) return
            val session = bridge?.activeSession()
            val playbackAt = compositeSource?.latestCaptureTimestampMs() ?: 0L
            val hookAt = hookAudioSource?.latestCaptureTimestampMs() ?: 0L
            val hookAge = if (lastHookAudioFrameAt > 0L) SystemClock.elapsedRealtime() - lastHookAudioFrameAt else -1L
            DiagnosticLogger.info(this@SubtitleForegroundService, "AudioHealth",
                "Heartbeat runtime=" + runtimeStarted + " sessionActive=" + (session != null) +
                    " media=" + (session?.mediaKey?.value ?: "none") + " playbackTimestamp=" + playbackAt +
                    " hookTimestamp=" + hookAt + " hookFrameAgeMs=" + hookAge)
            diagnosticHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DiagnosticLogger.info(this, "Service", "Stop action received")
                stopRuntime()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (!runtimeStarted) startRuntime(intent)
                return START_STICKY
            }
            ACTION_HOOK_MEDIA_CHANGED -> {
                handleHookMediaEvent(intent)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startRuntime(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION_DATA)
        val key = intent.getStringExtra(EXTRA_API_KEY) ?: ApiKeyVault(this).read()
        if (data == null || key.isNullOrBlank()) {
            DiagnosticLogger.error(this, "Service", "Startup aborted; projection data or API key missing")
            stopSelf()
            return
        }
        apiKey = key
        DiagnosticLogger.info(this, "Service", "Runtime startup sdk=" + Build.VERSION.SDK_INT + " projectionDataPresent=true apiKeyPresent=true overlayAllowed=" + OverlayPermissionCompat.hasPermission(this))
        Log.i(TAG, "Runtime startup sdk=${Build.VERSION.SDK_INT} package=$packageName projectionResultCode=$resultCode projectionDataPresent=${data != null} apiKeyPresent=${!key.isNullOrBlank()} overlaySettings=${OverlayPermissionCompat.hasPermission(this)}")
        createNotificationChannel()
        startAsForeground()
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = runCatching { manager.getMediaProjection(resultCode, data) }.getOrNull()
        val mediaProjection = projection
        if (mediaProjection == null) {
            DiagnosticLogger.error(this, "MediaProjection", "getMediaProjection returned null")
            stopSelf()
            return
        }
        mediaProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        // Subtitle history is intentionally session-scoped, not an archive. A fresh runtime
        // must never restore subtitles from a previous app/service run.
        runCatching { repository.clearAllHistory() }
            .onSuccess { DiagnosticLogger.info(this, "SubtitleHistory", "Cleared persisted history at runtime startup") }
            .onFailure { Log.e(TAG, "Unable to clear persisted subtitle history at startup", it) }
        lastMediaKey = null
        mediaPrefs.edit().remove(PREF_LAST_MEDIA_KEY).apply()
        val hookReceiver = HookAudioCaptureAdapter()
        val hookSource: PcmAudioSource = runCatching {
            val tiktokUid = packageManager.getApplicationInfo(TIKTOK_PACKAGE, 0).uid
            HookPcmSocketServer(tiktokUid, hookReceiver, onAudioFrame = ::onTikTokAudioFrame)
        }.onFailure { Log.w(TAG, "TikTok package unavailable; Hook PCM socket disabled", it) }
            .getOrDefault(hookReceiver)
        val source = CompositePcmAudioSource(PlaybackAudioCapture(mediaProjection) { message ->
            DiagnosticLogger.info(this, "PlaybackPCM", message)
        }, hookSource)
        hookAudioSource = hookSource
        compositeSource = source
        bridge = PlaybackTranslationBridge(
            audioSource = source,
            engineFactory = LiveTranslationEngineFactory { Gemini4LiveTranslationEngine() },
            onCaptureError = { message, error ->
                Log.e(TAG, message, error)
                DiagnosticLogger.error(this, "AudioCapture", message, error)
            },
        )
        val activeBridge = bridge ?: return
        pairer = GeminiTranscriptPairer(SubtitleCoordinator()) {
            activeBridge.latestCaptureTimestampMs()
        }
        overlay = SubtitleOverlayController(this).also { controller ->
            if (OverlayPermissionCompat.hasPermission(this)) {
                runCatching { controller.show() }
                    .onSuccess { Log.i(TAG, "Subtitle overlay attached successfully") }
                    .onFailure { Log.e(TAG, "Subtitle overlay attach failed", it) }
            } else {
                Log.e(TAG, "Overlay permission missing while starting subtitle service; AppOps check also denied")
            }
        }
        listener = createSessionListener()
        runCatching { activeBridge.startCapture() }
            .onSuccess {
                Log.i(TAG, "Audio capture sources started; waiting for media identity")
                DiagnosticLogger.info(this, "AudioCapture", "Capture sources started; waiting for media identity")
            }
            .onFailure {
                Log.e(TAG, "Unable to start audio capture sources", it)
                DiagnosticLogger.error(this, "AudioCapture", "Unable to start audio capture sources", it)
                throw it
            }
        monitor = MediaSessionIdentityMonitor(this) { mediaKey ->
            Log.i(TAG, "Media identity changed media=${mediaKey?.value ?: "none"} hookActive=$hookMediaActive hookLastFrameAt=$lastHookAudioFrameAt playbackTimestamp=${compositeSource?.let { (it as? CompositePcmAudioSource)?.latestCaptureTimestampMs() }}")
            // A non-TikTok MediaSession proves playback has moved away from the LIVE app.
            // Clear a missed/stale LIVE hook state instead of letting it mask the new media.
            if (hookMediaActive && mediaKey != null &&
                !mediaKey.value.startsWith("$TIKTOK_PACKAGE:")
            ) {
                DiagnosticLogger.info(this, "MediaIdentity", "Leaving stale TikTok LIVE session for media=${mediaKey.value}")
                hookMediaActive = false
                activeBridge.stopMedia(listener)
            }
            if (!hookMediaActive) {
                val recentHookAudio = lastHookAudioFrameAt > 0L &&
                    SystemClock.elapsedRealtime() - lastHookAudioFrameAt <= AUTO_HOOK_IDLE_GAP_MS
                val isTikTokMedia = mediaKey?.value?.startsWith("$TIKTOK_PACKAGE:") == true
                when {
                    isTikTokMedia -> {
                        // Prefer Android Playback Capture for TikTok media sessions. The Hook
                        // transport is optional and may be unavailable even while TikTok plays.
                        // Selecting it unconditionally would gate off the working playback source.
                        compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
                        Log.i(TAG, "TikTok media session detected; selecting Android playback PCM source: ${mediaKey.value}; hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
                        val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!)
                        Log.i(TAG, "TikTok media session started token=$token")
                    }
                    mediaKey == null && recentHookAudio -> {
                        // A TikTok feed can play without publishing a MediaSession. Keep the
                        // session inferred from its authenticated AudioTrack PCM stream.
                        Log.d(TAG, "No Android MediaSession; retaining active TikTok Hook PCM session")
                    }
                    mediaKey == null -> {
                        activeBridge.stopMedia(listener)
                    }
                    else -> {
                        compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
                        Log.i(TAG, "Starting Android playback translation session: ${mediaKey.value}; playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
                        val token = activeBridge.beginMedia(mediaKey, GeminiLiveConfig(key), listener!!)
                        Log.i(TAG, "Android playback media session started token=$token")
                    }
                }
            }
        }
        try {
            monitor?.start()
            runtimeStarted = true
            running = true
            DiagnosticLogger.info(this, "Service", "Runtime started; 15-second health heartbeat enabled")
            diagnosticHandler.removeCallbacks(diagnosticHeartbeat)
            diagnosticHandler.post(diagnosticHeartbeat)
            // TikTok may already be playing while the service/socket is being initialized.
            // The first PCM callback can arrive before runtimeStarted; promote that recent stream now.
            if (!mediaPrefs.getBoolean(PREF_HOOK_ACTIVE, false)) {
                val recentHookFrame = lastHookAudioFrameAt
                if (recentHookFrame > 0L &&
                    SystemClock.elapsedRealtime() - recentHookFrame <= AUTO_HOOK_IDLE_GAP_MS
                ) {
                    beginAutoHookVideoSession(recentHookFrame)
                }
            }
            val hookEventAt = mediaPrefs.getLong(PREF_HOOK_EVENT_TIME, 0L)
            val hookStateFresh = hookEventAt > 0L &&
                System.currentTimeMillis() - hookEventAt in 0L..HOOK_EVENT_MAX_AGE_MS
            if (mediaPrefs.getBoolean(PREF_HOOK_ACTIVE, false) && hookStateFresh) {
                handleHookMediaEvent(
                    Intent(ACTION_HOOK_MEDIA_CHANGED)
                        .putExtra(TikTokRoomEventReceiver.EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
                        .putExtra(TikTokRoomEventReceiver.EXTRA_ROOM_ID, mediaPrefs.getString(PREF_HOOK_ROOM_ID, "room-1"))
                        .putExtra(TikTokRoomEventReceiver.EXTRA_ACTIVE, true)
                )
            } else if (mediaPrefs.getBoolean(PREF_HOOK_ACTIVE, false)) {
                // Do not resurrect a stale LIVE room from SharedPreferences after the user has
                // left it or restarted the app much later. Let current MediaSession identity win.
                mediaPrefs.edit().putBoolean(PREF_HOOK_ACTIVE, false).apply()
                DiagnosticLogger.info(this, "MediaIdentity", "Ignored stale persisted TikTok LIVE state ageMs=" +
                    (if (hookEventAt > 0L) System.currentTimeMillis() - hookEventAt else -1L))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to monitor Android media sessions", t)
            stopRuntime()
            stopSelf()
        }
    }

    /**
     * TikTok feed videos do not always publish a MediaSession or trigger LIVE lifecycle hooks.
     * The authenticated PCM stream itself is therefore the fallback signal that playback began.
     * A long audio-write gap starts a fresh epoch, covering pause/resume and most video changes.
     */
    private fun onTikTokAudioFrame() {
        val now = SystemClock.elapsedRealtime()
        val previous = lastHookAudioFrameAt
        lastHookAudioFrameAt = now
        if (previous == 0L || now - previous > AUTO_HOOK_IDLE_GAP_MS) {
            DiagnosticLogger.info(this, "HookPCM", "TikTok Hook PCM frame received; timestamp=" + (hookAudioSource?.latestCaptureTimestampMs() ?: 0L))
        }
        if (hookMediaActive) return
        if (previous == 0L || now - previous > AUTO_HOOK_IDLE_GAP_MS) {
            mainHandler.post { beginAutoHookVideoSession(now) }
        }
    }

    private fun beginAutoHookVideoSession(frameAt: Long) {
        if (!runtimeStarted || hookMediaActive) return
        // Ignore delayed callbacks if another audio epoch has already superseded this one.
        if (lastHookAudioFrameAt - frameAt > AUTO_HOOK_IDLE_GAP_MS) return
        val activeBridge = bridge ?: return
        val activeListener = listener ?: return
        hookAutoMediaEpoch += 1L
        val key = MediaKey("hook-video:$TIKTOK_PACKAGE:$hookAutoMediaEpoch")
        Log.i(TAG, "TikTok feed audio detected; starting automatic video session epoch=$hookAutoMediaEpoch hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
        compositeSource?.selectSource(AudioSourceKind.LSPOSED_HOOK)
        activeBridge.stopMedia(activeListener)
        activeBridge.beginMedia(key, GeminiLiveConfig(apiKey ?: return), activeListener)
    }

    private fun handleHookMediaEvent(intent: Intent) {
        if (!runtimeStarted) return
        val packageName = intent.getStringExtra(TikTokRoomEventReceiver.EXTRA_PACKAGE_NAME).orEmpty()
        val roomId = intent.getStringExtra(TikTokRoomEventReceiver.EXTRA_ROOM_ID).orEmpty()
        val active = intent.getBooleanExtra(TikTokRoomEventReceiver.EXTRA_ACTIVE, true)
        val activeBridge = bridge ?: return
        val activeListener = listener ?: return
        if (active && packageName.isNotBlank()) {
            hookMediaActive = true
            // Keep Android Playback Capture as the primary source for LIVE as well. The
            // authenticated Hook socket remains available for diagnosis/future failover, but
            // must not disable playback capture merely because the LIVE hook event arrived.
            compositeSource?.selectSource(AudioSourceKind.ANDROID_PLAYBACK)
            val key = MediaKey("hook:$packageName:${roomId.ifBlank { "live" }}")
            Log.i(TAG, "TikTok LIVE event active room=$roomId; selecting Android playback PCM source; hookTimestamp=${hookAudioSource?.latestCaptureTimestampMs()} playbackTimestamp=${compositeSource?.latestCaptureTimestampMs()}")
            // Close the previous transport epoch before accepting the new room's PCM. This also
            // forces the TikTok sender to reconnect and discard any queued frames from the old room.
            if (activeBridge.activeSession()?.mediaKey != key) {
                activeBridge.stopMedia(activeListener)
                activeBridge.beginMedia(key, GeminiLiveConfig(apiKey ?: return), activeListener)
            }
        } else {
            Log.i(TAG, "TikTok LIVE event inactive; stopping hook media session")
            hookMediaActive = false
            activeBridge.stopMedia(activeListener)
            monitor?.refresh(force = true)
        }
    }

    private fun createSessionListener() = object : MediaSessionListener {
        override fun onMediaChanged(previous: SessionToken?, current: SessionToken) {
            val oldKey = previous?.mediaKey ?: lastMediaKey
            // A new media epoch starts with a blank overlay and blank history. Do not reload
            // rows previously stored for the same media key (TikTok may reuse a session token).
            runCatching { repository.clearAllHistory() }
                .onFailure { Log.e(TAG, "Unable to clear subtitle history on media switch", it) }
            DiagnosticLogger.info(this@SubtitleForegroundService, "SubtitleHistory",
                "Media changed old=${oldKey?.value ?: "none"} new=${current.mediaKey.value}; persisted history cleared")
            lastMediaKey = current.mediaKey
            mediaPrefs.edit().putString(PREF_LAST_MEDIA_KEY, current.mediaKey.value).apply()
            applyEffects(pairer?.activate(current, emptyList()).orEmpty())
        }

        override fun onEngineEvent(event: GeminiLiveEvent) {
            DiagnosticLogger.info(this@SubtitleForegroundService, "GeminiEvent", "Engine event type=" + event.javaClass.simpleName)
            applyEffects(pairer?.accept(event).orEmpty())
        }

        override fun onSessionStopped(previous: SessionToken?) {
            if (previous != null) applyEffects(pairer?.stopSession(previous).orEmpty())
        }
    }

    private fun applyEffects(effects: List<CoordinatorEffect>) {
        effects.forEach { effect ->
            when (effect) {
                is CoordinatorEffect.Persist -> {
                    runCatching { repository.commit(effect.segment) }
                        .onFailure { Log.e(TAG, "Unable to persist committed subtitle", it) }
                }
                is CoordinatorEffect.Render -> overlay?.render(effect.snapshot)
                is CoordinatorEffect.Rejected -> Log.w(TAG, "Subtitle event rejected: ${effect.reason}")
            }
        }
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "SimulSub 实时翻译", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SubtitleForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("SimulSub 正在运行")
            .setContentText("等待活动媒体会话并翻译音频")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopIntent)
            .build()
    }

    private fun stopRuntime() {
        if (!runtimeStarted && bridge == null && projection == null) return
        running = false
        diagnosticHandler.removeCallbacks(diagnosticHeartbeat)
        DiagnosticLogger.info(this, "Service", "Runtime stopping")
        monitor?.stop()
        monitor = null
        hookMediaActive = false
        bridge?.stopMedia(listener)
        bridge?.close()
        bridge = null
        compositeSource = null
        hookAudioSource = null
        pairer = null
        overlay?.close()
        overlay = null
        projection?.stop()
        projection = null
        listener = null
        runtimeStarted = false
        DiagnosticLogger.info(this, "Service", "Runtime stopped")
    }

    override fun onDestroy() {
        stopRuntime()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile var running: Boolean = false
            private set

        const val ACTION_START = "io.github.korenkrita.simulsub.action.START"
        const val ACTION_STOP = "io.github.korenkrita.simulsub.action.STOP"
        const val ACTION_HOOK_MEDIA_CHANGED = "io.github.korenkrita.simulsub.action.HOOK_MEDIA_CHANGED_INTERNAL"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val EXTRA_API_KEY = "gemini_api_key"
        private const val TAG = "SimulSub"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        private const val CHANNEL_ID = "simulsub_translation"
        private const val NOTIFICATION_ID = 4107
        private const val AUTO_HOOK_IDLE_GAP_MS = 7_000L
        private const val HOOK_EVENT_MAX_AGE_MS = 15_000L
        private const val PREF_LAST_MEDIA_KEY = "last_media_key"
        private const val PREF_HOOK_ACTIVE = "hookLiveActive"
        private const val PREF_HOOK_ROOM_ID = "hookRoomId"
    }
}
