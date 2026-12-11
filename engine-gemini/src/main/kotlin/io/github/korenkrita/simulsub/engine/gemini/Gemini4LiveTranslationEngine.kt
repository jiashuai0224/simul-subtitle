package io.github.korenkrita.simulsub.engine.gemini

import io.github.korenkrita.simulsub.domain.SessionToken
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * Raw WebSocket transport for Gemini 4 Live Translate.
 * Reconnect and semantic finalization are intentionally owned by higher layers.
 */
class Gemini4LiveTranslationEngine : LiveTranslationEngine {
    private enum class State { IDLE, CONNECTING, AWAITING_SETUP, READY, CLOSED }

    @Volatile private var state = State.IDLE
    @Volatile private var socket: WebSocket? = null
    @Volatile private var activeToken: SessionToken? = null
    @Volatile private var activeConfig: GeminiLiveConfig? = null
    @Volatile private var eventListener: GeminiLiveListener? = null
    @Volatile private var client: OkHttpClient? = null
    private val audioLock = Any()
    private val pendingAudio = ArrayDeque<ByteArray>()

    @Synchronized
    override fun connect(token: SessionToken, config: GeminiLiveConfig, listener: GeminiLiveListener) {
        close()
        activeToken = token
        activeConfig = config
        eventListener = listener
        state = State.CONNECTING
        val http = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        client = http
        val request = Request.Builder()
            .url(GeminiLiveProtocol.ENDPOINT)
            .header("x-goog-api-key", config.apiKey)
            .build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== socket || state == State.CLOSED) {
                    webSocket.cancel()
                    return
                }
                state = State.AWAITING_SETUP
                if (!webSocket.send(GeminiLiveProtocol.setup(config))) {
                    emit(GeminiLiveEvent.Failed("SEND_SETUP", "Unable to send Gemini setup message", token))
                    close()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket || activeToken != token) return
                handleMessage(text, token)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== socket || activeToken != token) return
                handleMessage(bytes.utf8(), token)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket || activeToken != token) return
                state = State.CLOSED
                emit(GeminiLiveEvent.Failed(
                    response?.code?.let { "HTTP_${it}" } ?: "WEBSOCKET",
                    (t.message ?: "Gemini WebSocket failed").replace(config.apiKey, "[REDACTED]"),
                    token
                ))
                releaseTransport()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== socket || activeToken != token) return
                state = State.CLOSED
                emit(GeminiLiveEvent.Closed(code, reason.replace(config.apiKey, "[REDACTED]"), token))
                releaseTransport()
            }
        })
    }

    override fun sendPcm16kMono(pcm: ByteArray): Boolean {
        if (pcm.isEmpty()) return false
        synchronized(audioLock) {
            return when (state) {
                State.READY -> sendNow(socket, pcm)
                State.CONNECTING, State.AWAITING_SETUP -> {
                    if (pendingAudio.size >= MAX_PENDING_AUDIO_CHUNKS) false
                    else {
                        pendingAudio.addLast(pcm.copyOf())
                        true
                    }
                }
                State.IDLE, State.CLOSED -> false
            }
        }
    }

    private fun sendNow(ws: WebSocket?, pcm: ByteArray): Boolean {
        if (ws == null) return false
        return try {
            ws.send(GeminiLiveProtocol.audio(pcm))
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun flushPendingAudio(ws: WebSocket, token: SessionToken) {
        synchronized(audioLock) {
            while (pendingAudio.isNotEmpty()) {
                if (!sendNow(ws, pendingAudio.first())) {
                    pendingAudio.clear()
                    state = State.CLOSED
                    emit(GeminiLiveEvent.Failed("AUDIO_SEND", "Unable to flush buffered PCM audio", token))
                    ws.close(1011, "audio buffer flush failed")
                    return
                }
                pendingAudio.removeFirst()
            }
        }
    }

    private fun handleMessage(text: String, token: SessionToken) {
        val parsed = try {
            GeminiLiveProtocol.parse(text)
        } catch (t: Throwable) {
            emit(GeminiLiveEvent.Failed("PROTOCOL_PARSE", t.message ?: "Invalid Gemini message", token))
            return
        }
        when (parsed) {
            ParsedMessage.SetupComplete -> {
                state = State.READY
                flushPendingAudio(socket ?: return, token)
                if (state == State.READY) emit(GeminiLiveEvent.Ready(token))
            }
            is ParsedMessage.Content -> {
                parsed.inputTranscript?.let { emit(GeminiLiveEvent.InputTranscript(it, token)) }
                parsed.outputTranscript?.let { emit(GeminiLiveEvent.OutputTranscript(it, token)) }
                if (parsed.turnComplete) emit(GeminiLiveEvent.TurnCompleted(token))
            }
            is ParsedMessage.GoAway -> emit(GeminiLiveEvent.GoAway(parsed.timeLeft, token))
            is ParsedMessage.Resumption -> emit(GeminiLiveEvent.ResumptionHandle(parsed.handle, token))
            is ParsedMessage.Error -> {
                state = State.CLOSED
                emit(GeminiLiveEvent.Failed(parsed.code, parsed.message, token))
                synchronized(audioLock) { pendingAudio.clear() }
            }
            ParsedMessage.Ignored -> Unit
        }
    }

    private fun emit(event: GeminiLiveEvent) {
        try {
            eventListener?.onEvent(event)
        } catch (_: Throwable) {
            // Consumer failures must not escape OkHttp's callback thread.
        }
    }

    @Synchronized
    override fun close() {
        state = State.CLOSED
        socket?.close(1000, "client close")
        socket = null
        synchronized(audioLock) { pendingAudio.clear() }
        releaseTransport()
        activeToken = null
        activeConfig = null
        eventListener = null
        state = State.IDLE
    }

    private fun releaseTransport() {
        synchronized(audioLock) { pendingAudio.clear() }
        socket = null
        client?.dispatcher?.executorService?.shutdown()
        client?.connectionPool?.evictAll()
        client = null
    }

    companion object {
        private const val MAX_PENDING_AUDIO_CHUNKS = 50
    }
}
