package io.github.korenkrita.simulsub.audiocapture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.projection.MediaProjection
import io.github.korenkrita.simulsub.domain.PcmAudioFrame
import java.util.concurrent.atomic.AtomicBoolean

interface PlaybackCaptureListener {
    fun onFrame(frame: PcmAudioFrame)
    fun onCaptureError(message: String, cause: Throwable?)
}

/**
 * One service-owned playback recorder. Media sessions subscribe by toggling acceptance; the recorder itself
 * remains independent of LIVE/video session teardown, allowing immediate handoff between media identities.
 * No audio is queued while acceptance is disabled.
 */
class PlaybackAudioCapture(
    private val projection: MediaProjection,
    private val listener: PlaybackCaptureListener,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val accepting = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var reader: Thread? = null
    @Volatile private var latestTimestampMs = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        check(running.compareAndSet(false, true)) { "Playback capture already started" }
        try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minBuffer > 0) { "AudioRecord returned invalid minimum buffer size: $minBuffer" }
            val audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer, FRAME_BYTES * 4))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
            check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
                "Playback AudioRecord initialization failed"
            }
            recorder = audioRecord
            audioRecord.startRecording()
            check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Playback AudioRecord did not enter recording state"
            }
            reader = Thread({ captureLoop(audioRecord) }, "simulsub-playback-capture").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            running.set(false)
            recorder?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            recorder = null
            listener.onCaptureError(t.message ?: "Unable to start playback capture", t)
            throw t
        }
    }

    /** Disable capture delivery outside an active media identity; no pre-roll is retained. */
    fun setAcceptingAudio(active: Boolean) {
        accepting.set(active)
    }

    fun latestCaptureTimestampMs(): Long = latestTimestampMs

    private fun captureLoop(audioRecord: AudioRecord) {
        val buffer = ByteArray(FRAME_BYTES)
        val timestamp = AudioTimestamp()
        var framesRead = 0L
        try {
            while (running.get()) {
                val count = audioRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (!running.get()) break
                if (count < 0) throw IllegalStateException("AudioRecord read failed: $count")
                if (count == 0) continue
                val alignedCount = count - (count % BYTES_PER_SAMPLE)
                if (alignedCount == 0) continue
                framesRead += alignedCount / BYTES_PER_SAMPLE
                val capturedAtMs = (if (
                    audioRecord.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                ) {
                    (timestamp.nanoTime +
                        (framesRead - timestamp.framePosition) * NANOS_PER_SECOND / SAMPLE_RATE) / NANOS_PER_MILLI
                } else {
                    System.nanoTime() / NANOS_PER_MILLI
                }).coerceAtLeast(0L)
                latestTimestampMs = capturedAtMs
                if (accepting.get()) {
                    runCatching {
                        listener.onFrame(
                            PcmAudioFrame(
                                pcm16kMono = buffer.copyOf(alignedCount),
                                captureTimestampMs = capturedAtMs,
                            )
                        )
                    }.onFailure { listener.onCaptureError(it.message ?: "Audio frame consumer failed", it) }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                listener.onCaptureError(t.message ?: "Playback audio capture failed", t)
            }
        } finally {
            running.set(false)
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
            if (recorder === audioRecord) recorder = null
            reader = null
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            accepting.set(false)
            return
        }
        accepting.set(false)
        runCatching { recorder?.stop() }
        val thread = reader
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(STOP_JOIN_TIMEOUT_MS) }
        } else {
            recorder?.let { runCatching { it.release() } }
            recorder = null
        }
    }

    override fun close() = stop()

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val BYTES_PER_SAMPLE = 2
        private const val FRAME_BYTES = 3_200 // 100 ms at 16 kHz, mono, PCM16
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val STOP_JOIN_TIMEOUT_MS = 1_000L
    }
}
