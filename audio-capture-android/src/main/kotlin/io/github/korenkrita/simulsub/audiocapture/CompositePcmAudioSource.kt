package io.github.korenkrita.simulsub.audiocapture

import io.github.korenkrita.simulsub.domain.PcmAudioFrame

enum class AudioSourceKind { ANDROID_PLAYBACK, LSPOSED_HOOK }

/**
 * Selects one upstream source for the active media identity, preventing duplicate audio when both
 * Android playback capture and a hook-fed stream are available at the same time.
 */
class CompositePcmAudioSource(
    private val playbackSource: PcmAudioSource,
    private val hookSource: HookAudioCaptureAdapter,
) : PcmAudioSource, PlaybackCaptureListener {
    @Volatile private var downstream: PlaybackCaptureListener? = null
    @Volatile private var selected = AudioSourceKind.ANDROID_PLAYBACK
    @Volatile private var accepting = false

    override fun start(listener: PlaybackCaptureListener) {
        downstream = listener
        playbackSource.start(this)
        hookSource.start(this)
        applyGate()
    }

    fun selectSource(kind: AudioSourceKind) {
        selected = kind
        applyGate()
    }

    override fun setAcceptingAudio(active: Boolean) {
        accepting = active
        applyGate()
    }

    private fun applyGate() {
        playbackSource.setAcceptingAudio(accepting && selected == AudioSourceKind.ANDROID_PLAYBACK)
        hookSource.setAcceptingAudio(accepting && selected == AudioSourceKind.LSPOSED_HOOK)
    }

    override fun latestCaptureTimestampMs(): Long = when (selected) {
        AudioSourceKind.ANDROID_PLAYBACK -> playbackSource.latestCaptureTimestampMs()
        AudioSourceKind.LSPOSED_HOOK -> hookSource.latestCaptureTimestampMs()
    }

    override fun onFrame(frame: PcmAudioFrame) {
        downstream?.onFrame(frame)
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        downstream?.onCaptureError(message, cause)
    }

    override fun close() {
        accepting = false
        applyGate()
        runCatching { playbackSource.close() }
        runCatching { hookSource.close() }
        downstream = null
    }
}
