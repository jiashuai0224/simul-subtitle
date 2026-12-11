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
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live speech-to-text transport. It owns only the cloud recognition socket:
 * audio capture, segmentation, translation and caption history remain in SimulSub.
 */
class GeminiLiveAsr(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val listener: LiveAsr.Listener,
) : LiveAsr {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "simulsub-gemini-reconnect") }
    private val running = AtomicBoolean(false)
    @Volatile private var ready = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var connectedAt = 0L
    @Volatile private var reconnectPending = false
    private var reconnectAttempts = 0
    @Volatile private var setupTimeout: ScheduledFuture<*>? = null
    @Volatile private var startupAt = 0L
    @Volatile private var socketOpenedAt = 0L
    @Volatile private var firstAudioSentAt = 0L
    @Volatile private var firstTranscriptAt = 0L
    @Volatile private var audioChunksSent = 0L
    @Volatile private var audioBytesSent = 0L
    @Volatile private var setupSent = false
    private val finalTracker = TranscriptDeltaTracker()
    private val finalBatcher = LiveFinalBatcher()
    /** Confirmed text already committed during this server turn; interim snapshots may repeat this prefix. */
    private var finalCommittedPrefix = ""
    private var lastInterimSnapshot = ""
    // Buffer a short window while the socket is connecting/reconnecting so the first words are not discarded.
    private val audioLock = Any()
    private val pendingAudio = java.util.ArrayDeque<ByteArray>()

    override fun start() {
        if (apiKey.isBlank()) {
            diagnostic("start_rejected", "reason=api_key_missing")
            throw IllegalArgumentException("请先填写 Gemini API Key")
        }
        if (running.compareAndSet(false, true)) {
            startupAt = System.currentTimeMillis()
            socketOpenedAt = 0L
            firstAudioSentAt = 0L
            firstTranscriptAt = 0L
            audioChunksSent = 0L
            audioBytesSent = 0L
            setupSent = false
            diagnostic("start", "model=$model keyPresent=true")
            connect()
        } else diagnostic("start_ignored", "reason=already_running")
    }

    /** Called by the audio capture thread. Input is 16 kHz mono float PCM in [-1, 1]. */
    override fun sendAudio(frame: FloatArray) {
        if (!running.get() || frame.isEmpty()) return
        val bytes = ByteArray(frame.size * 2)
        for (i in frame.indices) {
            val sample = (frame[i].coerceIn(-1f, 1f) * 32767f).toInt()
            bytes[i * 2] = sample.toByte()
            bytes[i * 2 + 1] = (sample shr 8).toByte()
        }

        // Refresh before sending, but keep this frame: it belongs to the new session.
        if (ready && connectedAt > 0 && System.currentTimeMillis() - connectedAt > MAX_SESSION_MS) {
            reconnect("session refresh")
        }

        var failedSocket: WebSocket? = null
        synchronized(audioLock) {
            val ws = socket
            if (!ready || ws == null) {
                enqueueAudioLocked(bytes)
                return
            }
            if (!sendPcm(ws, bytes)) failedSocket = ws
        }
        // A failed send was not accepted by OkHttp. Reconnect and queue it for the next session.
        if (failedSocket != null) {
            reconnect("audio send failed")
            synchronized(audioLock) { enqueueAudioLocked(bytes) }
            listener.onStatus("Gemini 音频发送暂时失败，正在保留音频并重连…")
        }
    }

    /** Must be called with [audioLock] held. The queue is bounded to avoid unbounded memory use. */
    private fun enqueueAudioLocked(bytes: ByteArray) {
        if (pendingAudio.size >= MAX_BUFFERED_CHUNKS) {
            pendingAudio.removeFirst()
            Log.w(TAG, "Gemini reconnect audio buffer full; oldest audio chunk dropped")
        }
        pendingAudio.addLast(bytes)
    }

    private fun sendPcm(ws: WebSocket, bytes: ByteArray): Boolean {
        val audio = JSONObject()
            .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("mimeType", "audio/pcm;rate=16000")
        val accepted = ws.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
        if (accepted) {
            audioChunksSent++
            audioBytesSent += bytes.size
            if (firstAudioSentAt == 0L) {
                firstAudioSentAt = System.currentTimeMillis()
                diagnostic("first_audio_queued", "startupMs=${elapsed(startupAt)} bytes=${bytes.size}")
            } else if (audioChunksSent % 100L == 0L) diagnostic("audio_progress", "chunks=$audioChunksSent bytes=$audioBytesSent")
        } else diagnostic("audio_send_rejected", "chunks=$audioChunksSent bytes=${bytes.size}")
        return accepted
    }

    private fun connect() {
        if (!running.get()) return
        ready = false
        setupSent = false
        diagnostic("connect_start", "attempt=$reconnectAttempts model=$model")
        listener.onStatus("正在连接 Gemini Live 语音识别…")
        val request = Request.Builder().url(ENDPOINT + apiKey.trim()).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!running.get()) { webSocket.close(1000, "stopped"); return }
                socket = webSocket
                connectedAt = System.currentTimeMillis()
                socketOpenedAt = connectedAt
                diagnostic("websocket_open", "httpCode=${response.code} protocol=${response.protocol} startupMs=${elapsed(startupAt)}")
                setupTimeout?.cancel(false)
                setupTimeout = scheduler.schedule({
                    val timedOut = synchronized(this@GeminiLiveAsr) {
                        running.get() && socket === webSocket && !ready
                    }
                    if (timedOut) {
                        diagnostic("setup_timeout", "timeoutMs=$SETUP_TIMEOUT_MS socketOpenMs=${elapsed(socketOpenedAt)} audioChunks=$audioChunksSent")
                        listener.onStatus("Gemini Live 初始化超时，正在自动重连…")
                        webSocket.close(1011, "setup timeout")
                    }
                }, SETUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                val activity = JSONObject()
                    .put("disabled", false)
                    .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                    .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                    .put("prefixPaddingMs", 40)
                    .put("silenceDurationMs", 1_000)
                val setup = JSONObject()
                    .put("model", model)
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put(
                        "text", "You are a multilingual speech recognizer. Detect the language directly from the audio for each utterance; do not assume Japanese, Chinese, or any language from the app locale, previous utterances, names, or context. Transcribe the foreground speaker verbatim in the exact language actually spoken: if the speaker speaks English, output English words in Latin script; if Japanese, output Japanese; if another language, preserve that language and script. Never translate, transliterate, or convert spoken English into Japanese phonetics. Do not mix languages unless the speaker genuinely code-switches. Ignore background music, singing, lyrics, instrumental audio and sound effects. Do not invent speech."
                    ))))
                    .put("inputAudioTranscription", JSONObject().put("mode", "VERBATIM"))
                    // Match the transcription-only Live setup used by the verified TKLiveTrans reference branch.
                    // Without an explicit TEXT response modality, some Live model configurations reject setup.
                    .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT")))
                    .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", activity))
                setupSent = webSocket.send(JSONObject().put("setup", setup).toString())
                diagnostic("setup_sent", "accepted=$setupSent model=$model socketOpenMs=${elapsed(socketOpenedAt)}")
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handleMessage(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handleMessage(webSocket, bytes.utf8())

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) {
                    ready = false
                    setupTimeout?.cancel(false)
                    setupTimeout = null
                    socket = null
                    // This close is recoverable (the client is still running): preserve the visible
                    // hypothesis as a final before the next socket starts a fresh transcript turn.
                    flushPendingFinal()
                    listener.onTurnComplete()
                    synchronized(this@GeminiLiveAsr) { resetTranscriptState() }
                    diagnostic("websocket_closed", "code=$code reason=${safeDiagnosticText(reason)} setupSent=$setupSent audioChunks=$audioChunksSent")
                    scheduleReconnect("连接关闭：$code $reason")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) {
                    ready = false
                    setupTimeout?.cancel(false)
                    setupTimeout = null
                    socket = null
                    val code = response?.code
                    diagnostic("websocket_failure", "exception=${t.javaClass.simpleName} message=${safeDiagnosticText(t.message)} httpCode=${code ?: "none"} httpMessage=${safeDiagnosticText(response?.message)} setupSent=$setupSent audioChunks=$audioChunksSent")
                    Log.w(TAG, "Gemini Live WebSocket failure: ${safeDiagnosticText(t.message)} (${t.javaClass.simpleName})")
                    if (code == null || isRetryableStatus(code)) {
                        // A transport/server interruption is not a reason to permanently abandon cloud ASR.
                        // Commit the visible hypothesis, retain unsent audio, and retry with backoff.
                        flushPendingFinal()
                        listener.onTurnComplete()
                        synchronized(this@GeminiLiveAsr) { resetTranscriptState() }
                        listener.onStatus("Gemini 网络暂时中断，正在自动重连…")
                        scheduleReconnect("连接失败")
                    } else {
                        // Preserve the last cloud hypothesis before CaptionSession switches to local ASR.
                        // Otherwise a permanent auth/model error can discard a visible draft that has no local
                        // segment left to replay.
                        flushPendingFinal()
                        listener.onTurnComplete()
                        synchronized(this@GeminiLiveAsr) { resetTranscriptState() }
                        val suffix = " HTTP $code"
                        listener.onError("Gemini 连接中断：${safeDiagnosticText(t.message).ifBlank { "网络错误" }}$suffix")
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
            root.optJSONObject("error")?.let {
                ready = false
                val code = it.optInt("code", -1)
                val message = it.optString("message")
                val status = it.optString("status", "")
                diagnostic("api_error", "code=$code status=${safeDiagnosticText(status)} message=${safeDiagnosticText(message)} setupSent=$setupSent")
                Log.e(TAG, "Gemini Live API error code=$code status=${safeDiagnosticText(status)} message=${safeDiagnosticText(message)}")
                if (isRetryableStatus(code)) {
                    reconnect("Gemini API HTTP $code")
                    listener.onStatus("Gemini 服务暂时不可用（$code），正在自动重连…")
                } else {
                    // Flush the last hypothesis before the listener enables local fallback.
                    flushPendingFinal()
                    listener.onTurnComplete()
                    resetTranscriptState()
                    listener.onError("Gemini API 错误 $code：${safeDiagnosticText(message)}")
                }
                return
            }
            if (root.has("setupComplete")) {
                setupTimeout?.cancel(false)
                diagnostic("setup_complete", "startupMs=${elapsed(startupAt)} socketOpenMs=${elapsed(socketOpenedAt)} bufferedChunks=${pendingAudio.size}")
                setupTimeout = null
                reconnectAttempts = 0
                var flushFailed = false
                synchronized(audioLock) {
                    ready = true
                    while (pendingAudio.isNotEmpty()) {
                        val next = pendingAudio.peekFirst() ?: break
                        if (!sendPcm(source, next)) {
                            ready = false
                            flushFailed = true
                            break
                        }
                        pendingAudio.removeFirst()
                    }
                }
                if (flushFailed) {
                    // Keep this on the transient reconnect path; a temporary flush failure
                    // must not switch the whole session to local ASR and discard the queue.
                    listener.onStatus("Gemini 缓存音频发送失败，正在保留缓存并重连…")
                    reconnect("buffer flush failed")
                    return
                }
                diagnostic("asr_ready", "startupMs=${elapsed(startupAt)} audioChunksSent=$audioChunksSent audioBytesSent=$audioBytesSent")
                listener.onStatus("Gemini Live 语音识别已就绪")
                return
            }
            if (root.has("goAway")) {
                reconnect("Gemini session goAway")
                return
            }
            val content = root.optJSONObject("serverContent") ?: return
            val interim = content.optJSONObject("interimInputTranscription")?.optString("text").orEmpty().trim()
            if (interim.isNotEmpty()) {
                lastInterimSnapshot = interim
                if (firstTranscriptAt == 0L) {
                    firstTranscriptAt = System.currentTimeMillis()
                    diagnostic("first_interim_transcript", "startupMs=${elapsed(startupAt)} sinceAudioMs=${elapsed(firstAudioSentAt)} chars=${interim.length}")
                }
            }
            val final = content.optJSONObject("inputTranscription")?.optString("text").orEmpty().trim()
            var deliveredFinal = false
            if (final.isNotEmpty()) {
                val delta = finalTracker.acceptFinal(final)
                if (delta.isNotEmpty()) {
                    if (firstTranscriptAt == 0L) {
                        firstTranscriptAt = System.currentTimeMillis()
                        diagnostic("first_final_transcript", "startupMs=${elapsed(startupAt)} sinceAudioMs=${elapsed(firstAudioSentAt)} chars=${delta.length}")
                    }
                    diagnostic("final_transcript", "chars=${delta.length} totalAudioChunks=$audioChunksSent")
                    finalCommittedPrefix = appendTranscript(finalCommittedPrefix, delta)
                    val completedBatch = finalBatcher.append(delta)
                    if (completedBatch != null) {
                        diagnostic("final_transcript_batch", "chars=${completedBatch.length}")
                        listener.onFinal(completedBatch)
                    }
                    // A single server message can carry both a confirmed prefix and a newer interim tail.
                    // Prefer an interim snapshot from this message. If it has no interim payload, only reuse
                    // the previous snapshot when it demonstrably contains the newly confirmed prefix; otherwise
                    // it is stale and would resurrect already-finalized text as a duplicate draft.
                    val carrySnapshot = if (interim.isNotEmpty()) interim else {
                        lastInterimSnapshot.takeIf {
                            normalize(it).startsWith(normalize(finalCommittedPrefix))
                        }.orEmpty()
                    }
                    val remaining = stripCommittedPrefix(carrySnapshot)
                    // Keep the visible draft while confirmed deltas are being coalesced. Clear it only when
                    // the batch has actually been delivered; turnComplete clears it after flushing the tail.
                    if (remaining.isNotEmpty() || completedBatch != null) listener.onInterim(remaining)
                    deliveredFinal = true
                }
            }
            if (!deliveredFinal) {
                // A repeated final may add no delta but still confirm the currently visible interim snapshot.
                // Send its remaining tail, or an empty hypothesis when the snapshot is fully committed.
                val snapshot = if (interim.isNotEmpty()) interim
                    else if (final.isNotEmpty()) lastInterimSnapshot else ""
                if (snapshot.isNotEmpty()) listener.onInterim(stripCommittedPrefix(snapshot))
                else if (final.isNotEmpty()) listener.onInterim("")
            }
            if (content.optBoolean("turnComplete")) {
                flushPendingFinal()
                listener.onTurnComplete()
                finalTracker.reset()
                finalCommittedPrefix = ""
                lastInterimSnapshot = ""
                listener.onInterim("")
            }
        } catch (t: Throwable) {
            diagnostic("message_parse_error", "exception=${t.javaClass.simpleName} message=${safeDiagnosticText(t.message)}")
            Log.w(TAG, "Invalid Gemini Live message: ${safeDiagnosticText(t.message)} (${t.javaClass.simpleName})")
        }
    }

    private fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun flushPendingFinal() {
        finalBatcher.flush()?.let { completed ->
            diagnostic("final_transcript_batch", "chars=${completed.length} reason=turn_complete")
            listener.onFinal(completed)
        }
    }

    private fun resetTranscriptState() {
        finalTracker.reset()
        finalBatcher.reset()
        finalCommittedPrefix = ""
        lastInterimSnapshot = ""
    }

    private fun appendTranscript(previous: String, next: String): String {
        if (previous.isEmpty()) return next
        if (next.isEmpty()) return previous
        fun latinWord(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
        return previous + (if (latinWord(previous.last()) && latinWord(next.first())) " " else "") + next
    }

    /** Remove text already delivered as confirmed final from a rolling interim snapshot. */
    private fun stripCommittedPrefix(snapshot: String): String {
        if (finalCommittedPrefix.isEmpty() || snapshot.isEmpty()) return snapshot
        val prefix = normalize(finalCommittedPrefix)
        val candidate = normalize(snapshot)
        if (prefix.isEmpty() || candidate.isEmpty()) return snapshot
        // Strip only a fully confirmed prefix. Fuzzy overlap can erase a corrected
        // word or hide a genuinely repeated phrase in a live hypothesis.
        if (!candidate.startsWith(prefix)) return snapshot
        var consumed = 0
        var normalizedCount = 0
        while (consumed < snapshot.length && normalizedCount < prefix.length) {
            if (snapshot[consumed].isLetterOrDigit()) normalizedCount++
            consumed++
        }
        return snapshot.substring(consumed).trim().trimStart { !it.isLetterOrDigit() }
    }

    @Synchronized private fun reconnect(reason: String) {
        if (!running.get()) return
        diagnostic("reconnect_requested", "reason=${safeDiagnosticText(reason)} attempts=$reconnectAttempts ready=$ready audioChunks=$audioChunksSent")
        ready = false
        setupTimeout?.cancel(false)
        setupTimeout = null
        // Commit the last visible hypothesis before rotating the server turn. Audio already sent
        // cannot be replayed, but unsent chunks must survive the reconnect.
        flushPendingFinal()
        listener.onTurnComplete()
        resetTranscriptState()
        val old = socket
        socket = null
        old?.close(1000, reason)
        scheduleReconnect(reason)
    }

    private fun isRetryableStatus(code: Int): Boolean =
        code == 408 || code == 425 || code == 429 || code in 500..599

    @Synchronized private fun scheduleReconnect(reason: String) {
        if (!running.get() || reconnectPending) return
        reconnectPending = true
        diagnostic("reconnect_scheduled", "reason=${safeDiagnosticText(reason)} attempt=$reconnectAttempts")
        val attempt = reconnectAttempts.coerceAtMost(5)
        reconnectAttempts = (attempt + 1).coerceAtMost(5)
        val delayMs = minOf(1_500L * (1L shl attempt), 30_000L)
        Log.i(TAG, "Scheduling Gemini reconnect in ${delayMs}ms ($reason)")
        scheduler.schedule({
            synchronized(this) { reconnectPending = false }
            if (running.get()) {
                listener.onStatus("Gemini 正在重新连接…")
                connect()
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    override fun finish() {
        if (!running.get()) return
        // Stop/overload can happen before the server sends turnComplete. Commit the last visible interim
        // while the listener and pipeline are still active, then close the socket.
        flushPendingFinal()
        listener.onTurnComplete()
        close()
    }

    @Synchronized
    override fun close() {
        if (!running.compareAndSet(true, false)) return
        ready = false
        setupTimeout?.cancel(false)
        setupTimeout = null
        val oldSocket = socket
        socket = null // stale close callbacks must not start a new turn or reconnect after shutdown
        oldSocket?.close(1000, "client stopped")
        scheduler.shutdownNow()
        synchronized(audioLock) { pendingAudio.clear() }
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    private fun elapsed(since: Long): Long =
        if (since <= 0L) -1L else (System.currentTimeMillis() - since).coerceAtLeast(0L)

    /** Structured diagnostics; never records API keys, request URLs or audio contents. */
    private fun diagnostic(event: String, details: String) {
        Log.i(TAG, "ASR_DIAG event=$event $details")
    }

    private fun safeDiagnosticText(value: String?): String {
        var safe = value.orEmpty()
        val secret = apiKey.trim()
        if (secret.isNotEmpty()) safe = safe.replace(secret, "[REDACTED]")
        return safe
            .replace(Regex("(?i)([?&](?:key|api[_-]?key|access[_-]?token|token)=)[^&\\s]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:bearer\\s+)?)[^\\s,;]+"), "$1[REDACTED]")
            .replace(Regex("(?i)(api[_-]?key|access[_-]?token|token|secret|password)\\s*[:=]\\s*[^\\s,;]+"), "$1=[REDACTED]")
            .replace(Regex("AIza[0-9A-Za-z_-]{20,}"), "[API KEY REDACTED]")
            .replace(Regex("https?://[^\\s\\\"']+", RegexOption.IGNORE_CASE), "[URL REDACTED]")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .take(200)
    }

    companion object {
        const val DEFAULT_MODEL = "models/gemini-3.5-transcribe-live"
        private const val TAG = "SimulSubGeminiAsr"
        private const val MAX_SESSION_MS = 170_000L
        private const val MAX_BUFFERED_CHUNKS = 180
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
    }
}
