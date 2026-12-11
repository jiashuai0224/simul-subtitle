package io.github.korenkrita.simulsub.mediasession

import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.SessionId
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveConfig
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveEvent
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveListener
import io.github.korenkrita.simulsub.engine.gemini.LiveTranslationEngine
import java.util.UUID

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
 * Unifies LIVE-room and ordinary-video lifecycle. Media adapters only need to provide a stable MediaKey.
 * The active token is invalidated synchronously before old transport teardown starts.
 */
class MediaSessionController(
    private val engineFactory: LiveTranslationEngineFactory,
) {
    private val lock = Any()
    private var epoch = 0L
    private var activeToken: SessionToken? = null
    private var activeEngine: LiveTranslationEngine? = null

    fun start(mediaKey: MediaKey, config: GeminiLiveConfig, listener: MediaSessionListener): SessionToken {
        val previous: SessionToken?
        val token: SessionToken
        val oldEngine: LiveTranslationEngine?
        val newEngine: LiveTranslationEngine
        synchronized(lock) {
            val current = activeToken
            if (current != null && current.mediaKey == mediaKey) return current
            previous = current
            oldEngine = activeEngine
            epoch += 1
            token = SessionToken(
                sessionId = SessionId(UUID.randomUUID().toString()),
                epoch = epoch,
                mediaKey = mediaKey,
            )
            // Invalidate old callbacks before touching the old socket.
            activeToken = token
            newEngine = engineFactory.create()
            activeEngine = newEngine
        }

        oldEngine?.close()
        listener.onMediaChanged(previous, token)
        newEngine.connect(token, config, GeminiLiveListener { event ->
            synchronized(lock) {
                if (activeToken == event.token) listener.onEngineEvent(event)
            }
        })
        return token
    }

    fun sendPcm16kMono(pcm: ByteArray): Boolean = synchronized(lock) {
        if (activeToken == null) false else activeEngine?.sendPcm16kMono(pcm) == true
    }

    fun stop(listener: MediaSessionListener? = null) {
        val previous: SessionToken?
        val oldEngine: LiveTranslationEngine?
        synchronized(lock) {
            previous = activeToken
            if (previous == null) return
            activeToken = null
            epoch += 1
            oldEngine = activeEngine
            activeEngine = null
        }
        oldEngine?.close()
        listener?.onSessionStopped(previous)
    }

    fun activeSession(): SessionToken? = synchronized(lock) { activeToken }
}
