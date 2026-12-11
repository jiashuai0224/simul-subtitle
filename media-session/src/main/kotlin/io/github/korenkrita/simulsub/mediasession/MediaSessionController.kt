package io.github.korenkrita.simulsub.mediasession

import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.PcmAudioFrame
import io.github.korenkrita.simulsub.domain.SessionId
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveConfig
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveEvent
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveListener
import io.github.korenkrita.simulsub.engine.gemini.LiveTranslationEngine
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

fun interface LiveTranslationEngineFactory {
    fun create(): LiveTranslationEngine
}

interface MediaSessionListener {
    /** Called after the old token is invalidated and before audio is accepted for the new media. */
    fun onMediaChanged(previous: SessionToken?, current: SessionToken)
    fun onEngineEvent(event: GeminiLiveEvent)
    fun onSessionStopped(previous: SessionToken?)
}

/**
 * Unifies LIVE-room and ordinary-video lifecycle. A transport reconnect retains the logical session token,
 * while media changes increment the epoch immediately so callbacks from the previous media are rejected.
 */
class MediaSessionController(
    private val engineFactory: LiveTranslationEngineFactory,
) : AutoCloseable {
    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "simulsub-media-reconnect").apply { isDaemon = true }
    }
    private val pendingAudio = ArrayDeque<ByteArray>()
    private var epoch = 0L
    private var activeToken: SessionToken? = null
    private var activeEngine: LiveTranslationEngine? = null
    private var engineReady = false
    private var terminalFailure = false
    private var activeConfig: GeminiLiveConfig? = null
    private var activeListener: MediaSessionListener? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var reconnectAttempts = 0
    private var droppedAudioFrames = 0L
    private var minimumAudioTimestampMs = Long.MIN_VALUE
    private var latestAudioTimestampMs = 0L

    fun start(
        mediaKey: MediaKey,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
        audioTimestampAtMediaSwitchMs: Long = Long.MIN_VALUE,
    ): SessionToken {
        val previous: SessionToken?
        val token: SessionToken
        val oldEngine: LiveTranslationEngine?
        val newEngine: LiveTranslationEngine
        synchronized(lock) {
            val current = activeToken
            if (current != null && current.mediaKey == mediaKey) return current
            previous = current
            oldEngine = activeEngine
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            reconnectAttempts = 0
            pendingAudio.clear()
            epoch += 1
            token = SessionToken(SessionId(UUID.randomUUID().toString()), epoch, mediaKey)
            newEngine = engineFactory.create()
            activeToken = token
            activeEngine = newEngine
            engineReady = false
            terminalFailure = false
            // A different media identity must never inherit the previous media's Gemini handle.
            activeConfig = config.copy(resumptionHandle = null)
            activeListener = listener
            minimumAudioTimestampMs = audioTimestampAtMediaSwitchMs
        }
        runCatching { oldEngine?.close() }
        synchronized(lock) {
            if (activeToken != token || activeEngine !== newEngine) {
                runCatching { newEngine.close() }
                return token
            }
            runCatching { listener.onMediaChanged(previous, token) }
            connectLocked(token, newEngine, activeConfig ?: config, listener)
        }
        return token
    }

    fun sendAudioFrame(frame: PcmAudioFrame): Boolean = synchronized(lock) {
        if (activeToken == null || !frame.isGeminiReady()) return@synchronized false
        if (frame.captureTimestampMs <= minimumAudioTimestampMs) return@synchronized false
        latestAudioTimestampMs = maxOf(latestAudioTimestampMs, frame.captureTimestampMs)
        sendPcmLocked(frame.pcm16kMono)
    }

    fun sendPcm16kMono(pcm: ByteArray): Boolean = synchronized(lock) {
        if (activeToken == null || pcm.isEmpty()) return@synchronized false
        sendPcmLocked(pcm)
    }

    private fun sendPcmLocked(pcm: ByteArray): Boolean {
        if (terminalFailure) return false
        val engine = activeEngine
        if (engine == null || !engineReady || reconnectFuture != null) return enqueueAudio(pcm)
        val accepted = engine.sendPcm16kMono(pcm)
        return if (!accepted && reconnectFuture != null) enqueueAudio(pcm) else accepted
    }

    fun latestAudioTimestampMs(): Long = synchronized(lock) { latestAudioTimestampMs }

    private fun connectLocked(
        token: SessionToken,
        engine: LiveTranslationEngine,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
    ) {
        try {
            engineReady = false
            // Keep controller-owned audio buffered until Ready. Sending during CONNECTING
            // would transfer ownership to the engine's volatile queue; a failed handshake
            // would then discard those frames before the next reconnect can replay them.
            engine.connect(token, config, GeminiLiveListener { event -> handleEngineEvent(engine, token, event) })
        } catch (t: Throwable) {
            safeNotify(listener, GeminiLiveEvent.Failed(
                "CONNECT",
                (t.message ?: "Unable to connect Gemini Live").replace(config.apiKey, "[REDACTED]"),
                token
            ))
            scheduleReconnectLocked(engine, token)
        }
    }

    private fun handleEngineEvent(
        engine: LiveTranslationEngine,
        token: SessionToken,
        event: GeminiLiveEvent,
    ) {
        synchronized(lock) {
            if (activeToken != token || activeEngine !== engine) return
            val listener = activeListener ?: return
            safeNotify(listener, event)
            when (event) {
                is GeminiLiveEvent.Ready -> {
                    engineReady = true
                    reconnectAttempts = 0
                    drainPendingAudioLocked(engine)
                }
                is GeminiLiveEvent.GoAway -> scheduleReconnectLocked(engine, token)
                is GeminiLiveEvent.Closed -> {
                    if (isRetryableClose(event)) scheduleReconnectLocked(engine, token)
                    else {
                        activeEngine = null
                        engineReady = false
                        terminalFailure = true
                        runCatching { engine.close() }
                        pendingAudio.clear()
                    }
                }
                is GeminiLiveEvent.Failed -> {
                    if (isRetryable(event)) scheduleReconnectLocked(engine, token)
                    else {
                        activeEngine = null
                        engineReady = false
                        terminalFailure = true
                        runCatching { engine.close() }
                        pendingAudio.clear()
                    }
                }
                is GeminiLiveEvent.ResumptionHandle -> {
                    // Gemini periodically rotates resumable handles. Keep only the latest valid one.
                    activeConfig = activeConfig?.copy(resumptionHandle = event.handle)
                }
                is GeminiLiveEvent.InputTranscript,
                is GeminiLiveEvent.OutputTranscript,
                is GeminiLiveEvent.TurnCompleted -> Unit
            }
        }
    }

    private fun isRetryable(event: GeminiLiveEvent.Failed): Boolean {
        val code = event.category.removePrefix("HTTP_").toIntOrNull()
        return event.category in setOf("WEBSOCKET", "AUDIO_SEND", "CONNECT") ||
            code == 429 || (code != null && code in 500..599)
    }

    private fun isRetryableClose(event: GeminiLiveEvent.Closed): Boolean =
        event.code in setOf(1001, 1006, 1011, 1012, 1013)

    private fun scheduleReconnectLocked(engine: LiveTranslationEngine, token: SessionToken) {
        if (activeToken != token || activeEngine !== engine || reconnectFuture != null) return
        activeEngine = null
        engineReady = false
        runCatching { engine.close() }
        val delay = (500L shl reconnectAttempts.coerceAtMost(4)).coerceAtMost(8_000L)
        reconnectAttempts += 1
        reconnectFuture = scheduler.schedule({
            synchronized(lock) {
                reconnectFuture = null
                if (activeToken != token) return@synchronized
                val config = activeConfig ?: return@synchronized
                val listener = activeListener ?: return@synchronized
                val replacement = engineFactory.create()
                activeEngine = replacement
                connectLocked(token, replacement, config, listener)
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun enqueueAudio(pcm: ByteArray): Boolean {
        if (pendingAudio.size >= MAX_PENDING_AUDIO_CHUNKS) {
            pendingAudio.removeFirst()
            droppedAudioFrames += 1
        }
        pendingAudio.addLast(pcm.copyOf())
        return true
    }

    private fun drainPendingAudioLocked(engine: LiveTranslationEngine) {
        while (pendingAudio.isNotEmpty()) {
            if (!engine.sendPcm16kMono(pendingAudio.first())) return
            pendingAudio.removeFirst()
        }
    }

    private fun safeNotify(listener: MediaSessionListener, event: GeminiLiveEvent) {
        runCatching { listener.onEngineEvent(event) }
    }

    fun stop(listener: MediaSessionListener? = null) {
        val previous: SessionToken?
        val oldEngine: LiveTranslationEngine?
        synchronized(lock) {
            previous = activeToken
            if (previous == null) return
            activeToken = null
            epoch += 1
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            reconnectAttempts = 0
            oldEngine = activeEngine
            activeEngine = null
            engineReady = false
            terminalFailure = false
            activeConfig = null
            activeListener = null
            minimumAudioTimestampMs = Long.MIN_VALUE
            pendingAudio.clear()
        }
        runCatching { oldEngine?.close() }
        listener?.let { runCatching { it.onSessionStopped(previous) } }
    }

    fun activeSession(): SessionToken? = synchronized(lock) { activeToken }

    fun droppedAudioFrameCount(): Long = synchronized(lock) { droppedAudioFrames }

    override fun close() {
        stop()
        scheduler.shutdownNow()
    }

    companion object {
        private const val MAX_PENDING_AUDIO_CHUNKS = 50
    }
}
