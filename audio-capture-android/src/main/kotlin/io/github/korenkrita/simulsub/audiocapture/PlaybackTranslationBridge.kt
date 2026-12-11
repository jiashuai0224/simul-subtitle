package io.github.korenkrita.simulsub.audiocapture

import android.media.projection.MediaProjection
import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveConfig
import io.github.korenkrita.simulsub.mediasession.LiveTranslationEngineFactory
import io.github.korenkrita.simulsub.mediasession.MediaSessionController
import io.github.korenkrita.simulsub.mediasession.MediaSessionListener

/**
 * Shared bridge for TikTok LIVE and ordinary playback.
 * Capture remains running across media changes; only the logical translation session is replaced.
 */
class PlaybackTranslationBridge(
    projection: MediaProjection,
    engineFactory: LiveTranslationEngineFactory,
    private val onCaptureError: (String, Throwable?) -> Unit,
) : PlaybackCaptureListener, AutoCloseable {
    private val sessions = MediaSessionController(engineFactory)
    private val capture = PlaybackAudioCapture(projection, this)

    fun startCapture() = capture.start()

    fun beginMedia(
        mediaKey: MediaKey,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
    ): SessionToken {
        val token = sessions.start(
            mediaKey = mediaKey,
            config = config,
            listener = listener,
            audioTimestampAtMediaSwitchMs = capture.latestCaptureTimestampMs(),
        )
        capture.setAcceptingAudio(true)
        return token
    }

    fun stopMedia(listener: MediaSessionListener? = null) {
        capture.setAcceptingAudio(false)
        sessions.stop(listener)
    }

    override fun onFrame(frame: io.github.korenkrita.simulsub.domain.PcmAudioFrame) {
        sessions.sendAudioFrame(frame)
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        runCatching { onCaptureError.invoke(message, cause) }
    }

    fun activeSession(): SessionToken? = sessions.activeSession()

    fun latestCaptureTimestampMs(): Long = capture.latestCaptureTimestampMs()

    override fun close() {
        capture.setAcceptingAudio(false)
        capture.close()
        sessions.close()
    }
}
