package io.github.korenkrita.simulsub

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Audio-native Gemini Live translation. The model returns synchronized input and translated
 * transcriptions; captions bypass the separate text-MT queue.
 */
class GeminiLiveTranslate(
    private val apiKey: String,
    private val targetLanguageCode: String = "zh",
    private val listener: LiveAsr.Listener,
) : LiveAsr {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "simulsub-gemini4-translate") }
    private val running = AtomicBoolean(false)
    private val audioLock = Any()
    private val pendingAudio = ArrayDeque<ByteArray>()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var connectedAt = 0L
    private var reconnectAttempts = 0
    @Volatile private var setupTimeout: ScheduledFuture<*>? = null
    private var inputText = ""
    private var outputText = ""

    override fun start() {
        require(apiKey.isNotBlank()) { "请先填写 Gemini API Key" }
        if (running.compareAndSet(false, true)) {
            listener.onStatus("正在连接 Gemini 4 Live Translate…")
            connect()
        }
    }

    override fun sendAudio(frame: FloatArray) {
        if (!running.get() || frame.isEmpty()) return
        val pcm = ByteArray(frame.size * 2)
        frame.forEachIndexed { index, sample ->
            val value = (sample.coerceIn(-1f, 1f) * 32767f).toInt()
            pcm[index * 2] = value.toByte()
            pcm[index * 2 + 1] = (value shr 8).toByte()
        }
        synchronized(audioLock) {
            val ws = socket
            if (!ready || ws == null) {
                if (pendingAudio.size >= MAX_BUFFERED_CHUNKS) pendingAudio.removeFirst()
                pendingAudio.addLast(pcm)
                return
            }
            if (!sendPcm(ws, pcm)) {
                if (pendingAudio.size >= MAX_BUFFERED_CHUNKS) pendingAudio.removeFirst()
                pendingAudio.addLast(pcm)
                reconnect("audio send rejected")
            }
        }
        if (ready && connectedAt > 0L && System.currentTimeMillis() - connectedAt >= MAX_SESSION_MS) {
            reconnect("session refresh")
        }
    }

    private fun sendPcm(ws: WebSocket, pcm: ByteArray): Boolean {
        val audio = JSONObject()
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000")
        return ws.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
    }

    private fun connect() {
        if (!running.get()) return
        ready = false
        val request = Request.Builder().url(ENDPOINT + apiKey.trim()).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!running.get()) { webSocket.close(1000, "stopped"); return }
                socket = webSocket
                connectedAt = System.currentTimeMillis()
                setupTimeout?.cancel(false)
                setupTimeout = scheduler.schedule({
                    if (running.get() && socket === webSocket && !ready) {
                        diagnostic("setup_timeout")
                        reconnect("setup timeout")
                    }
                }, SETUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", MODEL)
                    .put("inputAudioTranscription", JSONObject())
                    .put("outputAudioTranscription", JSONObject())
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("translationConfig", JSONObject()
                            .put("targetLanguageCode", targetLanguageCode)
                            .put("echoTargetLanguage", false))))
                if (!webSocket.send(setup.toString())) {
                    diagnostic("setup_send_rejected")
                    reconnect("setup send rejected")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handleMessage(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handleMessage(webSocket, bytes.utf8())

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket && running.get()) {
                    ready = false
                    setupTimeout?.cancel(false)
                    setupTimeout = null
                    socket = null
                    flushAsFinal()
                    scheduleReconnect("socket closed: $code")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket && running.get()) {
                    ready = false
                    setupTimeout?.cancel(false)
                    setupTimeout = null
                    socket = null
                    val httpCode = response?.code ?: -1
                    diagnostic("socket_failure code=$httpCode type=${t.javaClass.simpleName}")
                    flushAsFinal()
                    if (httpCode in 400..499 && httpCode != 429) {
                        listener.onError("Gemini Live Translate 连接错误 $httpCode")
                    } else {
                        scheduleReconnect("network failure")
                    }
                }
            }
        })
        if (socket == null) socket = ws
    }

    @Synchronized private fun handleMessage(source: WebSocket, raw: String) {
        if (!running.get() || socket !== source) return
        try {
            val root = JSONObject(raw)
            root.optJSONObject("error")?.let { error ->
                val code = error.optInt("code", -1)
                setupTimeout?.cancel(false)
                setupTimeout = null
                diagnostic("api_error code=$code")
                if (code in 400..499 && code != 429) {
                    socket = null
                    source.close(1008, "API error")
                    listener.onError("Gemini Live Translate API 错误 $code")
                } else {
                    listener.onStatus("Gemini 4 翻译连接暂时中断，正在重连…")
                    reconnect("api error")
                }
                return
            }
            if (root.has("setupComplete")) {
                setupTimeout?.cancel(false)
                setupTimeout = null
                reconnectAttempts = 0
                synchronized(audioLock) {
                    ready = true
                    while (pendingAudio.isNotEmpty()) {
                        val next = pendingAudio.first()
                        if (!sendPcm(source, next)) {
                            ready = false
                            reconnect("buffer flush failed")
                            return
                        }
                        pendingAudio.removeFirst()
                    }
                }
                listener.onStatus("Gemini 4 Live Translate 已就绪")
                return
            }
            if (root.has("goAway")) {
                flushAsFinal()
                reconnect("server goAway")
                return
            }
            // Transcription payloads are normally nested in serverContent; accept the dedicated
            // top-level transcription message shape too, so a protocol variant cannot silently drop text.
            val content = root.optJSONObject("serverContent")
            val inputPayload = content?.optJSONObject("inputTranscription")
                ?: root.optJSONObject("inputTranscription")
            val outputPayload = content?.optJSONObject("outputTranscription")
                ?: root.optJSONObject("outputTranscription")
            val input = inputPayload?.optString("text").orEmpty()
            val output = outputPayload?.optString("text").orEmpty()
            if (input.isNotBlank()) inputText = mergeTranscript(inputText, input)
            if (output.isNotBlank()) outputText = mergeTranscript(outputText, output)
            val turnComplete = content?.optBoolean("turnComplete", false)
                ?: root.optBoolean("turnComplete", false)
            if (inputText.isNotBlank() && outputText.isNotBlank()) {
                listener.onTranslated(inputText, outputText, turnComplete)
            }
            if (turnComplete) {
                inputText = ""
                outputText = ""
                listener.onTurnComplete()
            }
        } catch (t: Throwable) {
            diagnostic("message_parse_error type=${t.javaClass.simpleName}")
        }
    }

    /** Handles both incremental chunks and cumulative snapshots without appending a repeated prefix. */
    private fun mergeTranscript(current: String, incoming: String): String {
        val next = incoming.trim()
        if (current.isEmpty()) return next
        if (next.isEmpty() || current == next || current.endsWith(next)) return current
        if (next.startsWith(current)) return next
        if (current.startsWith(next)) return current
        val max = minOf(current.length, next.length, 256)
        for (overlap in max downTo 1) {
            if (current.regionMatches(current.length - overlap, next, 0, overlap, ignoreCase = false)) {
                return current + next.substring(overlap)
            }
        }
        val needsSpace = current.lastOrNull()?.isLetterOrDigit() == true &&
            next.firstOrNull()?.isLetterOrDigit() == true &&
            current.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            next.any { it in 'A'..'Z' || it in 'a'..'z' }
        return current + (if (needsSpace) " " else "") + next
    }

    @Synchronized private fun flushAsFinal() {
        val source = inputText.trim()
        val target = outputText.trim()
        if (source.isNotEmpty() && target.isNotEmpty()) listener.onTranslated(source, target, true)
        inputText = ""
        outputText = ""
        listener.onTurnComplete()
    }

    @Synchronized private fun reconnect(reason: String) {
        if (!running.get()) return
        ready = false
        setupTimeout?.cancel(false)
        setupTimeout = null
        // Preserve the last paired text before replacing a connection. The next socket starts
        // with a clean turn so old-language fragments cannot leak into the new stream.
        flushAsFinal()
        val old = socket
        socket = null
        old?.close(1011, reason.take(100))
        scheduleReconnect(reason)
    }

    private fun scheduleReconnect(reason: String) {
        if (!running.get()) return
        val delay = (500L shl reconnectAttempts.coerceAtMost(4)).coerceAtMost(8_000L)
        reconnectAttempts++
        listener.onStatus("Gemini 4 Live Translate 正在重连…")
        scheduler.schedule({ if (running.get() && socket == null) connect() }, delay, TimeUnit.MILLISECONDS)
    }

    @Synchronized override fun finish() {
        if (!running.get()) return
        flushAsFinal()
        close()
    }

    @Synchronized override fun close() {
        if (!running.compareAndSet(true, false)) return
        ready = false
        setupTimeout?.cancel(false)
        setupTimeout = null
        val old = socket
        socket = null
        old?.close(1000, "client stopped")
        scheduler.shutdownNow()
        synchronized(audioLock) { pendingAudio.clear() }
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    private fun diagnostic(message: String) {
        // Never log the API key, URL, audio, or transcript text.
        Log.i(TAG, "LIVE_TRANSLATE $message")
    }

    companion object {
        const val MODEL = "models/gemini-4-live-translate"
        private const val TAG = "SimulSubGemini4Translate"
        private const val MAX_SESSION_MS = 8 * 60_000L
        private const val MAX_BUFFERED_CHUNKS = 180
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
    }
}
