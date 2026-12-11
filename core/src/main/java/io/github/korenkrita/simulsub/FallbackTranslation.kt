package io.github.korenkrita.simulsub

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray

/**
 * Keyless Google Translate web endpoint. It receives only the recognized sentence, never the BYOK prompt,
 * scene notes, context, headers, or API key. Unsupported custom target names fail closed.
 */
class GoogleTranslateMt(
    private val source: Lang?,
    private val target: Target,
    private val request: ((String, String, String) -> MtResult?)? = null,
) : Mt {
    private val http = GoogleTranslateHttp()

    override fun translate(prompt: String): MtResult? {
        val current = CURRENT.find(prompt)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (current.isEmpty()) return MtResult("", 'f', null, null, http = 422,
            error = "backup source sentence missing", engine = ENGINE)
        val targetCode = when (target.lang) {
            Lang.ZH -> "zh-CN"
            Lang.EN -> "en"
            Lang.JA -> "ja"
            Lang.KO -> "ko"
            null -> return MtResult("", 'f', null, null, http = 501,
                error = "backup target language unsupported", engine = ENGINE)
        }
        val sourceCode = source?.code ?: "auto"
        val injectedRequest = request
        val result = (if (injectedRequest != null) runCatching { injectedRequest.invoke(current, sourceCode, targetCode) }.getOrNull()
            else http.translate(current, sourceCode, targetCode)) ?: MtResult("", 'f', null, null, http = 502, error = "backup request failed", engine = ENGINE)
        return result.withEngine(ENGINE)
    }

    override fun cancel() = http.cancel()

    companion object {
        const val ENGINE = "google_translate"
        private val CURRENT = Regex("【当前句】\\s*\\n([\\s\\S]*?)(?=\\n\\n【注意】|$)")
    }
}

/** Synchronous adapter with strict timeouts and cancellation; no credentials are sent. */
private class GoogleTranslateHttp {
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private val active = ConcurrentHashMap.newKeySet<Call>()
    private val cancelled = AtomicBoolean(false)

    fun translate(text: String, source: String, target: String): MtResult {
        val started = monoMs()
        val url = "https://translate.googleapis.com/translate_a/single".toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", source)
            .addQueryParameter("tl", target)
            .addQueryParameter("dt", "t")
            .addQueryParameter("q", text)
            .build()
        val call = client.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").get().build())
        active.add(call)
        if (cancelled.get()) call.cancel()
        return try {
            call.execute().use { response ->
                val elapsed = monoMs() - started
                if (!response.isSuccessful) return MtResult("", 'f', null, null, elapsed,
                    request = "GET translate.googleapis.com/translate_a/single", http = response.code,
                    error = "HTTP ${response.code}", engine = GoogleTranslateMt.ENGINE)
                val body = response.body?.string().orEmpty()
                val translated = runCatching {
                    val root = JSONArray(body)
                    val segments = root.optJSONArray(0) ?: return@runCatching ""
                    buildString {
                        for (i in 0 until segments.length()) {
                            val segment = segments.optJSONArray(i) ?: continue
                            append(segment.opt(0) as? String ?: "")
                        }
                    }.trim()
                }.getOrDefault("")
                if (translated.isEmpty()) MtResult("", 'f', null, null, elapsed,
                    request = "GET translate.googleapis.com/translate_a/single", http = response.code,
                    error = "backup empty response", engine = GoogleTranslateMt.ENGINE)
                else MtResult(translated, 'e', null, null, elapsed,
                    request = "GET translate.googleapis.com/translate_a/single", http = response.code,
                    engine = GoogleTranslateMt.ENGINE)
            }
        } catch (t: Throwable) {
            MtResult("", 'f', null, null, monoMs() - started,
                request = "GET translate.googleapis.com/translate_a/single", http = 0,
                error = if (cancelled.get()) "cancelled" else t.javaClass.simpleName,
                engine = GoogleTranslateMt.ENGINE)
        } finally {
            active.remove(call)
        }
    }

    fun cancel() {
        cancelled.set(true)
        active.toList().forEach { it.cancel() }
    }
}

/**
 * Primary-first translator with an automatic 429 circuit breaker. The first 429 is immediately replaced by the
 * keyless backup (not by a sleeping retry). While cooling down, all jobs use the backup. At expiry one request probes
 * the primary; concurrent jobs continue on the backup. A successful probe switches back automatically.
 */
class RateLimitFallbackMt(
    private val primary: Mt,
    private val backup: Mt,
    private val clock: () -> Long = ::monoMs,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val onEvent: (Map<String, Any?>) -> Unit = {},
) : Mt {
    private val lock = Object()
    private var cooldownUntil = 0L
    private var probeInFlight = false
    private var announcedFallback = false
    private val stopped = AtomicBoolean(false)

    override fun translate(prompt: String): MtResult? {
        val now = clock()
        val decision = synchronized(lock) {
            when {
                stopped.get() -> Decision.STOPPED
                now < cooldownUntil -> Decision.BACKUP_COOLDOWN
                probeInFlight -> Decision.BACKUP_PROBE
                else -> {
                    if (cooldownUntil > 0L) {
                        probeInFlight = true
                        Decision.PRIMARY_PROBE
                    } else {
                        // Healthy primary requests may run concurrently. Only the single recovery
                        // probe after a cooldown is exclusive; otherwise every overlapping caption
                        // is needlessly sent to the backup while the first Gemini call is in flight.
                        Decision.PRIMARY
                    }
                }
            }
        }
        when (decision) {
            Decision.STOPPED -> return null
            Decision.BACKUP_COOLDOWN -> return useBackup(prompt, "cooldown")
            Decision.BACKUP_PROBE -> return useBackup(prompt, "primary_probe_in_flight")
            else -> Unit
        }

        val wasCooling = decision == Decision.PRIMARY_PROBE
        val primaryResult = try {
            primary.translate(prompt)
        } catch (t: Throwable) {
            MtResult("", 'f', null, null, http = 0, error = t.javaClass.simpleName, engine = "primary")
        }

        val transientReason = transientFailureReason(primaryResult)
        var recovered = false
        var delayMs = 0L
        synchronized<Unit>(lock) {
            if (wasCooling) probeInFlight = false
            when {
                primaryResult?.http == 429 -> {
                    val seconds = Jev.retrySeconds(primaryResult.retryAfter, wallClock()) ?: DEFAULT_COOLDOWN_MS / 1000
                    val boundedSeconds = seconds.coerceAtLeast(MIN_COOLDOWN_MS / 1000)
                    delayMs = if (boundedSeconds > MAX_COOLDOWN_MS / 1000) MAX_COOLDOWN_MS else boundedSeconds * 1000
                    // A slower concurrent failure must never shorten an existing Retry-After cooldown.
                    cooldownUntil = maxOf(cooldownUntil, clock() + delayMs)
                    announcedFallback = true
                }
                transientReason != null -> {
                    // A first-token timeout is ambiguous: the service may only be briefly slow, not offline.
                    // Still use the backup for this caption, but probe the primary again sooner than for a dead socket.
                    delayMs = if (transientReason == FIRST_CONTENT_TIMEOUT) FIRST_CONTENT_FAILURE_COOLDOWN_MS
                        else NETWORK_FAILURE_COOLDOWN_MS
                    cooldownUntil = maxOf(cooldownUntil, clock() + delayMs)
                    announcedFallback = true
                }
                primaryResult?.usable == true && wasCooling -> {
                    // Only the exclusive recovery probe may clear a cooldown. A healthy request that
                    // started before another request failed must not erase that newer failure state.
                    recovered = announcedFallback || wasCooling
                    cooldownUntil = 0L
                    announcedFallback = false
                }
                primaryResult?.usable == true -> Unit
                wasCooling -> {
                    delayMs = PROBE_FAILURE_COOLDOWN_MS
                    cooldownUntil = maxOf(cooldownUntil, clock() + delayMs)
                    announcedFallback = true
                }
            }
        }
        if (primaryResult?.http == 429) {
            emit("mt_fallback_activated", mapOf("reason" to "http_429", "cooldown_ms" to delayMs,
                "retry_after_present" to (primaryResult.retryAfter != null)))
            return useBackup(prompt, "http_429")
        }
        if (transientReason != null) {
            emit("mt_fallback_activated", mapOf("reason" to transientReason, "cooldown_ms" to delayMs,
                "http" to primaryResult?.http, "error" to primaryResult?.error))
            return useBackup(prompt, transientReason)
        }
        if (primaryResult?.usable == true) {
            if (recovered) emit("mt_fallback_recovered", mapOf("engine" to "primary"))
            return primaryResult.withEngine("primary")
        }
        if (wasCooling) {
            emit("mt_fallback_probe_failed", mapOf("cooldown_ms" to delayMs,
                "http" to primaryResult?.http, "error" to primaryResult?.error))
            return useBackup(prompt, "primary_probe_failed")
        }
        return primaryResult?.withEngine("primary")
    }

    /** Retry only failures that are plausibly transient. Bad URLs, cancellations and auth/validation errors
     * stay visible instead of being hidden by an unrelated backup translation. */
    private fun transientFailureReason(result: MtResult?): String? {
        result ?: return null
        val error = result.error.orEmpty()
        if (error == "cancelled" || error == "bad url") return null
        if (error.startsWith("no content", ignoreCase = true)) return FIRST_CONTENT_TIMEOUT
        if (result.http == 0) {
            return if (error.contains("timeout", ignoreCase = true)) "network_timeout" else "network_error"
        }
        if (result.http == 408 || result.http == 425) return "http_${result.http}"
        if (result.http?.let { it in 500..599 } == true) return "http_5xx"
        if (error.contains("SocketTimeoutException", ignoreCase = true) ||
            error.startsWith("deadline", ignoreCase = true) ||
            error.startsWith("no content", ignoreCase = true)) return "network_timeout"
        return null
    }

    private fun useBackup(prompt: String, reason: String): MtResult {
        if (stopped.get()) return MtResult("", 'f', null, null, http = 0, error = "cancelled",
            engine = GoogleTranslateMt.ENGINE)
        emit("mt_fallback_request", mapOf("engine" to GoogleTranslateMt.ENGINE, "reason" to reason))
        val result = try { backup.translate(prompt) } catch (t: Throwable) {
            MtResult("", 'f', null, null, http = 502, error = t.javaClass.simpleName)
        }
        return result?.withEngine(GoogleTranslateMt.ENGINE)
            ?: MtResult("", 'f', null, null, http = 502, error = "backup translation unavailable",
                engine = GoogleTranslateMt.ENGINE)
    }

    private fun emit(event: String, fields: Map<String, Any?>) {
        runCatching { onEvent(mapOf("ev" to event) + fields) }
    }

    override fun cancel() {
        if (stopped.compareAndSet(false, true)) {
            primary.cancel()
            backup.cancel()
        }
    }

    private enum class Decision { STOPPED, PRIMARY, PRIMARY_PROBE, BACKUP_COOLDOWN, BACKUP_PROBE }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 60_000L
        /** Keep a transiently failing primary off the final worker's critical path for a short window. */
        const val NETWORK_FAILURE_COOLDOWN_MS = 15_000L
        /** A missing first token may be a brief provider stall; retry the primary after 5 s, not 15 s. */
        const val FIRST_CONTENT_FAILURE_COOLDOWN_MS = 5_000L
        private const val FIRST_CONTENT_TIMEOUT = "first_content_timeout"
        const val MIN_COOLDOWN_MS = 5_000L
        const val MAX_COOLDOWN_MS = 5 * 60_000L
        const val PROBE_FAILURE_COOLDOWN_MS = 30_000L
    }
}

private fun MtResult.withEngine(name: String) = MtResult(raw, stop, promptTokens, outputTokens,
    firstContentMs, request, response, http, error, thinking, cachedTokens, retryAfter, name)
