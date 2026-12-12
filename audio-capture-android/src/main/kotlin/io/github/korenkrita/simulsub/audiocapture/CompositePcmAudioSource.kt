package io.github.korenkrita.simulsub.audiocapture

import android.util.Log
import io.github.korenkrita.simulsub.domain.PcmAudioFrame

enum class AudioSourceKind { ANDROID_PLAYBACK, LSPOSED_HOOK }

/**
 * Selects one upstream source for the active media identity, preventing duplicate audio when both
 * Android playback capture and a hook-fed stream are available at the same time.
 */
class CompositePcmAudioSource(
    private val playbackSource: PcmAudioSource,
    private val hookSource: PcmAudioSource,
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
        val previous = selected
        selected = kind
        Log.i(TAG, "Audio source selected previous=$previous current=$kind accepting=$accepting playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${hookSource.latestCaptureTimestampMs()}")
        applyGate()
    }

    override fun setAcceptingAudio(active: Boolean) {
        accepting = active
        Log.i(TAG, "Audio source gate accepting=$active selected=$selected playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${hookSource.latestCaptureTimestampMs()}")
        applyGate()
    }

    private fun applyGate() {
        val playbackEnabled = accepting && selected == AudioSourceKind.ANDROID_PLAYBACK
        val hookEnabled = accepting && selected == AudioSourceKind.LSPOSED_HOOK
        Log.d(TAG, "Audio source gate state playbackEnabled=$playbackEnabled hookEnabled=$hookEnabled selected=$selected")
        playbackSource.setAcceptingAudio(playbackEnabled)
        hookSource.setAcceptingAudio(hookEnabled)
    }

    override fun latestCaptureTimestampMs(): Long = when (selected) {
        AudioSourceKind.ANDROID_PLAYBACK -> playbackSource.latestCaptureTimestampMs()
        AudioSourceKind.LSPOSED_HOOK -> hookSource.latestCaptureTimestampMs()
    }

    override fun onFrame(frame: PcmAudioFrame) {
        downstream?.onFrame(frame)
    }

    override fun onCaptureError(message: String, cause: Throwable?) {
        Log.e(TAG, "Upstream capture error selected=$selected accepting=$accepting message=$message", cause)
        downstream?.onCaptureError(message, cause)
    }

    companion object {
        private const val TAG = "SimulSubAudioSource"
    }

    override fun close() {
        Log.i(TAG, "Closing composite audio source selected=$selected playbackTimestamp=${playbackSource.latestCaptureTimestampMs()} hookTimestamp=${hookSource.latestCaptureTimestampMs()}")
        accepting = false
        applyGate()
        runCatching { playbackSource.close() }
        runCatching { hookSource.close() }
        downstream = null
    }
}
