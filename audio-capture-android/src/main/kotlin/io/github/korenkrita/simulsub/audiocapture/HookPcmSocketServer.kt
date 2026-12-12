package io.github.korenkrita.simulsub.audiocapture

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.util.Log
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives normalized 16 kHz mono PCM16 frames from the TikTok process.
 *
 * The abstract-namespace socket is private to this device. Every accepted connection is
 * authenticated against TikTok's Linux UID before any audio is read. Frames are length-bounded
 * and timestamped by the producer; malformed clients are disconnected without affecting capture.
 */
class HookPcmSocketServer(
    private val expectedPeerUid: Int,
    private val receiver: HookAudioCaptureAdapter,
    private val socketName: String = SOCKET_NAME,
    private val onAudioFrame: () -> Unit = {},
) : PcmAudioSource {
    private val running = AtomicBoolean(false)
    @Volatile private var listener: PlaybackCaptureListener? = null
    @Volatile private var server: LocalServerSocket? = null
    private val clients = ConcurrentHashMap.newKeySet<LocalSocket>()
    @Volatile private var worker: Thread? = null

    override fun start(listener: PlaybackCaptureListener) {
        check(running.compareAndSet(false, true)) { "Hook PCM socket already started" }
        this.listener = listener
        receiver.start(listener)
        try {
            server = LocalServerSocket(socketName)
            worker = Thread(::acceptLoop, "SimulSub-HookPcm").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            running.set(false)
            receiver.close()
            this.listener = null
            throw t
        }
    }

    override fun setAcceptingAudio(active: Boolean) {
        receiver.setAcceptingAudio(active)
        if (!active) clients.toList().forEach { socket -> runCatching { socket.close() } }
    }

    override fun latestCaptureTimestampMs(): Long = receiver.latestCaptureTimestampMs()

    private fun acceptLoop() {
        while (running.get()) {
            val accepted = try {
                server?.accept() ?: break
            } catch (t: Throwable) {
                if (running.get()) report("Hook PCM socket accept failed", t)
                break
            }
            try {
                val peerUid = accepted.peerCredentials.uid
                if (peerUid != expectedPeerUid) {
                    accepted.close()
                    report("Rejected Hook PCM peer uid=$peerUid", null)
                    continue
                }
                // Do not let an idle TikTok process monopolize accept(): each authenticated process
                // gets its own reader so the process that actually owns the AudioTrack can deliver PCM.
                clients.add(accepted)
                Log.i(TAG, "Authenticated TikTok PCM client connected uid=$peerUid activeClients=${clients.size}")
                Thread({
                    try {
                        readFrames(accepted)
                    } catch (t: Throwable) {
                        if (running.get() && t !is EOFException) {
                            report("Hook PCM client disconnected", t)
                        }
                    } finally {
                        clients.remove(accepted)
                        runCatching { accepted.close() }
                        Log.i(TAG, "TikTok PCM client disconnected activeClients=${clients.size}")
                    }
                }, "SimulSub-HookPcmClient").apply {
                    isDaemon = true
                    start()
                }
            } catch (t: Throwable) {
                clients.remove(accepted)
                runCatching { accepted.close() }
                if (running.get() && t !is EOFException) report("Hook PCM client setup failed", t)
            }
        }
    }

    private fun readFrames(socket: LocalSocket) {
        val input = DataInputStream(socket.inputStream)
        var firstFrameLogged = false
        var frameCount = 0L
        var acceptedFrameCount = 0L
        while (running.get() && !socket.isClosed) {
            val magic = input.readInt()
            val version = input.readUnsignedShort()
            val payloadSize = input.readInt()
            val timestampMs = input.readLong()
            if (magic != FRAME_MAGIC || version != PROTOCOL_VERSION ||
                payloadSize < MIN_FRAME_BYTES || payloadSize > MAX_FRAME_BYTES ||
                payloadSize % 2 != 0
            ) {
                throw IOException("Invalid Hook PCM frame header")
            }
            val pcm = ByteArray(payloadSize)
            input.readFully(pcm)
            val accepted = receiver.submitFrame(pcm, timestampMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime())
            if (accepted) acceptedFrameCount += 1
            runCatching { onAudioFrame() }
            frameCount += 1
            if (!firstFrameLogged) {
                firstFrameLogged = true
                Log.i(TAG, "First TikTok PCM frame received: bytes=$payloadSize timestamp=$timestampMs accepted=$accepted")
            } else if (frameCount % 500L == 0L) {
                Log.i(TAG, "TikTok PCM frames received=$frameCount accepted=$acceptedFrameCount receiverGateAccepted=$accepted")
            }
        }
    }

    private fun report(message: String, error: Throwable?) {
        runCatching { listener?.onCaptureError(message, error) }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        receiver.close()
        clients.toList().forEach { socket -> runCatching { socket.close() } }
        clients.clear()
        runCatching { server?.close() }
        worker?.interrupt()
        worker = null
        server = null
        listener = null
    }

    companion object {
        private const val TAG = "SimulSubHookPcm"
        const val SOCKET_NAME = "simulsub_hook_pcm_v1"
        const val FRAME_MAGIC = 0x53535043 // "SSPC"
        const val PROTOCOL_VERSION = 1
        const val MIN_FRAME_BYTES = 320 // 10 ms at 16 kHz mono PCM16
        const val MAX_FRAME_BYTES = 32 * 1024
    }
}
