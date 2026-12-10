package io.github.korenkrita.simulsub

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Gemini Live transcription adapter for SimulSub's existing segment-based Asr contract.
 *
 * Each existing VAD/Segmenter job is sent as one bounded Live session. This intentionally does not
 * own audio capture, segmentation, translation, caption state, or history.
 */
internal class GeminiLiveAsr(
    private val apiKey: String,
    private val model: String = "models/gemini-3.5-transcribe-live",
) : Closeable {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun recognize(samples: FloatArray): String {
        if (apiKey.isBlank()) error("Gemini API Key is empty")
        if (samples.isEmpty() || samples.maxOf { kotlin.math.abs(it) } < 0.002f) return ""
        val setup = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val transcript = AtomicReference("")
        val interimTranscript = AtomicReference("")
        val failure = AtomicReference<Throwable?>(null)
        val requestUrl = WS_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey.trim()).build()
        val socket = client.newWebSocket(Request.Builder().url(requestUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                try {
                    val instruction = JSONObject().put("parts", JSONArray().put(JSONObject().put(
                        "text",
                        "Transcribe only natural spoken words from the live host. Ignore background music, instrumental audio, sung vocals, song lyrics, jingles, sound effects, and other non-host audio. Do not invent words when no host speech is audible. Preserve the actual spoken wording."
                    )))
                    val config = JSONObject()
                        .put("model", model)
                        .put("systemInstruction", instruction)
                        .put("inputAudioTranscription", JSONObject().put("mode", "VERBATIM"))
                        .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT")))
                        .put("realtimeInputConfig", JSONObject().put(
                            "automaticActivityDetection",
                            JSONObject()
                                .put("disabled", false)
                                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                                .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                                .put("prefixPaddingMs", 40)
                                .put("silenceDurationMs", 500)
                        ))
                    webSocket.send(JSONObject().put("setup", config).toString())
                } catch (t: Throwable) {
                    failure.set(t); setup.countDown(); complete.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val root = JSONObject(text)
                    root.optJSONObject("error")?.let {
                        failure.compareAndSet(null, IllegalStateException(it.optString("message", "Gemini API error")))
                        setup.countDown(); complete.countDown(); return
                    }
                    if (root.has("setupComplete")) {
                        setup.countDown()
                        return
                    }
                    val content = root.optJSONObject("serverContent")
                    if (content != null) {
                        val interim = content.optJSONObject("interimInputTranscription")
                            ?.optString("text", "").orEmpty().trim()
                        if (interim.isNotEmpty()) interimTranscript.set(interim)

                        val finalEvent = content.optJSONObject("inputTranscription")
                        val finalText = finalEvent?.optString("text", "").orEmpty().trim()
                        if (finalText.isNotEmpty()) transcript.set(appendFinal(transcript.get(), finalText))
                        if (finalEvent?.optBoolean("finished", false) == true ||
                            content.optBoolean("turnComplete", false)) complete.countDown()
                    }
                    if (root.has("goAway")) {
                        failure.compareAndSet(null, IllegalStateException("Gemini Live session ended early"))
                        complete.countDown()
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t); setup.countDown(); complete.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failure.compareAndSet(null, t)
                setup.countDown(); complete.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (complete.count > 0) failure.compareAndSet(null, IllegalStateException("Gemini socket closed: $code $reason"))
                setup.countDown(); complete.countDown()
            }
        })

        try {
            if (!setup.await(12, TimeUnit.SECONDS)) error("Gemini ASR setup timed out")
            failure.get()?.let { throw it }
            val pcm = toPcm16(samples)
            var offset = 0
            // 100 ms of mono 16 kHz PCM16 per frame (3,200 bytes).
            val chunkBytes = 3_200
            while (offset < pcm.size) {
                val length = minOf(chunkBytes, pcm.size - offset)
                val encoded = Base64.encodeToString(pcm, offset, length, Base64.NO_WRAP)
                val audio = JSONObject().put("data", encoded).put("mimeType", "audio/pcm;rate=16000")
                val message = JSONObject().put("realtimeInput", JSONObject().put("audio", audio))
                check(socket.send(message.toString())) { "Gemini rejected an audio frame" }
                offset += length
            }
            check(socket.send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString())) {
                "Gemini rejected audioStreamEnd"
            }
            if (!complete.await(25, TimeUnit.SECONDS)) error("Gemini ASR transcription timed out")
            failure.get()?.let { throw it }
            return transcript.get().ifBlank { interimTranscript.get() }.trim()
        } finally {
            socket.close(1000, "ASR segment complete")
        }
    }

    private fun toPcm16(samples: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { sample ->
            val scaled = (sample.coerceIn(-1f, 1f) * if (sample < 0f) 32768f else 32767f).toInt()
            buffer.putShort(scaled.toShort())
        }
        return buffer.array()
    }

    /**
     * Final transcription events can be either a growing snapshot or successive finalized
     * utterances. Keep only the new suffix when snapshots grow; otherwise join distinct chunks
     * while trimming a small overlap at the boundary.
     */
    private fun appendFinal(previous: String, current: String): String {
        if (previous.isBlank()) return current
        if (current == previous || previous.startsWith(current)) return previous
        if (current.startsWith(previous)) return current
        val maxOverlap = minOf(previous.length, current.length, 160)
        for (overlap in maxOverlap downTo 1) {
            if (previous.regionMatches(previous.length - overlap, current, 0, overlap, ignoreCase = false)) {
                return previous + current.substring(overlap)
            }
        }
        return "$previous $current"
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    companion object {
        private const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }
}
