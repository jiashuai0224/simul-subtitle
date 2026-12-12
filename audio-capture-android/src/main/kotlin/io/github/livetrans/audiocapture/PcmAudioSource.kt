package io.github.livetrans.audiocapture

import io.github.livetrans.domain.PcmAudioFrame

interface PlaybackCaptureListener {
    fun onFrame(frame: PcmAudioFrame)
    fun onCaptureError(message: String, cause: Throwable?)
}

/** Source adapter port shared by Android playback capture and LSPosed-injected audio capture. */
interface PcmAudioSource : AutoCloseable {
    fun start(listener: PlaybackCaptureListener)
    fun setAcceptingAudio(active: Boolean)
    fun latestCaptureTimestampMs(): Long
}
