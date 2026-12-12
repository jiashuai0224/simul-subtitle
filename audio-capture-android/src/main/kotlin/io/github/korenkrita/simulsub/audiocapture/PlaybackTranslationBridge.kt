package io.github.korenkrita.simulsub.audiocapture

import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.PcmAudioFrame
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveConfig
import io.github.korenkrita.simulsub.mediasession.LiveTranslationEngineFactory
import io.github.korenkrita.simulsub.mediasession.MediaSessionController
import io.github.korenkrita.simulsub.mediasession.MediaSessionListener

/**
 * Shared bridge for Android playback capture and LSPosed-fed audio.
 * The source remains running across media changes; only the logical translation session is replaced.
 */
class PlaybackTranslationBridge(
    private val audioSource: PcmAudioSource,
    engineFactory: LiveTranslationEngineFactory,
    private val onCaptureError: (String, Throwable?) -> Unit,
) : PlaybackCaptureListener, AutoCloseable {
    private val sessions = MediaSessionController(engineFactory)
    private val receivedFrames = AtomicLong(0L)

    fun startCapture() = audioSource.start(this)

    fun beginMedia(
        mediaKey: MediaKey,
        config: GeminiLiveConfig,
        listener: MediaSessionListener,
    ): SessionToken {
        val token = sessions.start(
            mediaKey = mediaKey,
            config = config,
            listener = listener,
            audioTimestampAtMediaSwitchMs = audioSource.latestCaptureTimestampMs(),
        )
        audioSource.setAcceptingAudio(true)
        return token
    }

    fun stopMedia(listener: MediaSessionListener? = null) {
        audioSource.setAcceptingAudio(false)
        sessions.stop(listener)
    }

    override fun onFrame(frame: PcmAudioFrame) {
        val count = receivedFrames.incrementAndGet()
        if (count == 1L) Log.i(TAG, "First PCM frame reached translation bridge")
        else if (count % 500L == 0L) Log.d(TAG, "PCM frames delivered to bridge=$count")
        sessions.sendAudioFrame(frame)
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        runCatching { onCaptureError.invoke(message, cause) }
    }

    fun activeSession(): SessionToken? = sessions.activeSession()

    fun latestCaptureTimestampMs(): Long = audioSource.latestCaptureTimestampMs()

    override fun close() {
        audioSource.setAcceptingAudio(false)
        audioSource.close()
        sessions.close()
    }
    companion object {
        private const val TAG = "SimulSubAudioBridge"
    }
}
