package io.github.korenkrita.simulsub.audiocapture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.util.Log
import android.media.projection.MediaProjection
import io.github.korenkrita.simulsub.domain.PcmAudioFrame
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android MediaProjection playback capture adapter. It stays alive across media-session changes;
 * only frame delivery is gated. No audio is queued while acceptance is disabled.
 */
class PlaybackAudioCapture(
    private val projection: MediaProjection,
    private val onDiagnostic: (String) -> Unit = {},
) : PcmAudioSource {
    private val running = AtomicBoolean(false)
    private val accepting = AtomicBoolean(false)
    @Volatile private var listener: PlaybackCaptureListener? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var reader: Thread? = null
    @Volatile private var latestTimestampMs = 0L

    @SuppressLint("MissingPermission")
    override fun start(listener: PlaybackCaptureListener) {
        this.listener = listener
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
            val startedMessage = "Playback AudioRecord started state=${audioRecord.state} recordingState=${audioRecord.recordingState} sampleRate=$SAMPLE_RATE minBuffer=$minBuffer configuredBuffer=${maxOf(minBuffer, FRAME_BYTES * 4)}"
            Log.i(TAG, startedMessage)
            runCatching { onDiagnostic(startedMessage) }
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
            runCatching { listener.onCaptureError(t.message ?: "Unable to start playback capture", t) }
            throw t
        }
    }

    override fun setAcceptingAudio(active: Boolean) {
        accepting.set(active)
        val gateMessage = "Playback capture forwarding gate=$active running=${running.get()} recordingState=${recorder?.recordingState}"
        Log.i(TAG, gateMessage)
        runCatching { onDiagnostic(gateMessage) }
    }

    override fun latestCaptureTimestampMs(): Long = latestTimestampMs

    private fun captureLoop(audioRecord: AudioRecord) {
        val buffer = ByteArray(FRAME_BYTES)
        val timestamp = AudioTimestamp()
        var framesRead = 0L
        var readCount = 0L
        try {
            while (running.get()) {
                val count = audioRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (!running.get()) break
                if (count < 0) throw IllegalStateException("AudioRecord read failed: $count")
                if (count == 0) continue
                val alignedCount = count - (count % BYTES_PER_SAMPLE)
                if (alignedCount == 0) continue
                framesRead += alignedCount / BYTES_PER_SAMPLE
                readCount += 1
                var sumSquares = 0L
                var peak = 0
                var sampleIndex = 0
                while (sampleIndex + 1 < alignedCount) {
                    val sample = ((buffer[sampleIndex + 1].toInt() shl 8) or (buffer[sampleIndex].toInt() and 0xff)).toShort().toInt()
                    val magnitude = kotlin.math.abs(sample)
                    if (magnitude > peak) peak = magnitude
                    sumSquares += sample.toLong() * sample.toLong()
                    sampleIndex += 2
                }
                val rms = if (alignedCount > 0) kotlin.math.sqrt(sumSquares.toDouble() / (alignedCount / 2)).toInt() else 0
                val capturedAtMs = (if (
                    audioRecord.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                ) {
                    (timestamp.nanoTime +
                        (framesRead - timestamp.framePosition) * NANOS_PER_SECOND / SAMPLE_RATE) / NANOS_PER_MILLI
                } else {
                    System.nanoTime() / NANOS_PER_MILLI
                }).coerceAtLeast(0L)
                latestTimestampMs = capturedAtMs
                if (readCount == 1L || readCount % 100L == 0L) {
                    val levelMessage = "Playback capture readCount=$readCount bytes=$alignedCount rms=$rms peak=$peak accepting=${accepting.get()} timestampMs=$capturedAtMs"
                    Log.i(TAG, levelMessage)
                    runCatching { onDiagnostic(levelMessage) }
                }
                if (accepting.get()) {
                    runCatching {
                        listener?.onFrame(
                            PcmAudioFrame(
                                pcm16kMono = buffer.copyOf(alignedCount),
                                captureTimestampMs = capturedAtMs,
                            )
                        )
                    }.onFailure {
                        runCatching { listener?.onCaptureError(it.message ?: "Audio frame consumer failed", it) }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Playback capture loop terminated running=${running.get()} accepting=${accepting.get()} reads=$readCount", t)
            if (running.get()) {
                runCatching { listener?.onCaptureError(t.message ?: "Playback audio capture failed", t) }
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
            listener = null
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
        listener = null
    }

    override fun close() = stop()

    companion object {
        private const val TAG = "SimulSubPlayback"
        const val SAMPLE_RATE = 16_000
        private const val BYTES_PER_SAMPLE = 2
        private const val FRAME_BYTES = 3_200
        private const val NANOS_PER_SECOND = 1_000_000_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val STOP_JOIN_TIMEOUT_MS = 1_000L
    }
}
