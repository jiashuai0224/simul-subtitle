package io.github.korenkrita.simulsub.audiocapture

import io.github.korenkrita.simulsub.domain.PcmAudioFrame
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process receiver port for an LSPosed/system-audio hook adapter.
 * The hook side must normalize frames to 16 kHz mono PCM16 before calling submitFrame.
 * Cross-process delivery (Binder or a local socket) belongs to the LSPosed companion adapter.
 */
class HookAudioCaptureAdapter : PcmAudioSource {
    private val running = AtomicBoolean(false)
    private val accepting = AtomicBoolean(false)
    @Volatile private var listener: PlaybackCaptureListener? = null
    @Volatile private var latestTimestampMs = 0L

    override fun start(listener: PlaybackCaptureListener) {
        check(running.compareAndSet(false, true)) { "Hook audio receiver already started" }
        this.listener = listener
    }

    override fun setAcceptingAudio(active: Boolean) {
        accepting.set(active)
    }

    override fun latestCaptureTimestampMs(): Long = latestTimestampMs

    fun submitFrame(pcm16kMono: ByteArray, captureTimestampMs: Long): Boolean {
        if (!running.get() || !accepting.get()) return false
        val frame = try {
            PcmAudioFrame(
                pcm16kMono = pcm16kMono.copyOf(),
                captureTimestampMs = captureTimestampMs,
            )
        } catch (t: IllegalArgumentException) {
            listener?.onCaptureError(t.message ?: "Invalid hooked PCM frame", t)
            return false
        }
        latestTimestampMs = maxOf(latestTimestampMs, captureTimestampMs)
        return try {
            listener?.onFrame(frame)
            true
        } catch (t: Throwable) {
            listener?.onCaptureError(t.message ?: "Hook frame delivery failed", t)
            false
        }
    }

    override fun close() {
        accepting.set(false)
        running.set(false)
        listener = null
    }
}
