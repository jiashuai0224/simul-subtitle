package io.github.korenkrita.simulsub.engine.gemini

import org.json.JSONObject
import java.util.Base64

internal object GeminiLiveProtocol {
    const val MODEL = "models/gemini-4-live-translate"
    const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    fun setup(config: GeminiLiveConfig): String {
        val translation = JSONObject()
            .put("targetLanguageCode", config.targetLanguageCode)
            .put("echoTargetLanguage", false)
        val generation = JSONObject()
            .put("responseModalities", org.json.JSONArray().put("AUDIO"))
            .put("translationConfig", translation)
        val transcription = JSONObject()
        val setup = JSONObject()
            .put("model", MODEL)
            .put("generationConfig", generation)
            .put("inputAudioTranscription", transcription)
            .put("outputAudioTranscription", JSONObject())
            .put("systemInstruction", JSONObject().put(
                "parts",
                org.json.JSONArray().put(JSONObject().put("text", config.systemInstruction))
            ))
            // Enable resumability on the initial session and pass the latest handle on reconnect.
            .put("sessionResumption", JSONObject().apply {
                config.resumptionHandle?.takeIf { it.isNotBlank() }?.let { put("handle", it) }
            })
        return JSONObject().put("setup", setup).toString()
    }

    fun audio(pcm: ByteArray): String {
        require(pcm.isNotEmpty()) { "PCM chunk must not be empty" }
        val blob = JSONObject()
            .put("data", Base64.getEncoder().encodeToString(pcm))
            .put("mimeType", "audio/pcm;rate=16000")
        return JSONObject()
            .put("realtimeInput", JSONObject().put("audio", blob))
            .toString()
    }

    fun parse(message: String): ParsedMessage {
        val root = JSONObject(message)
        if (root.has("setupComplete")) return ParsedMessage.SetupComplete
        if (root.has("error")) {
            val error = root.optJSONObject("error") ?: JSONObject()
            return ParsedMessage.Error(
                code = error.optString("code", "UNKNOWN"),
                message = error.optString("message", "Gemini Live API error")
            )
        }
        // Subtitles consume the model's translated output transcription. Generated PCM audio is intentionally ignored.
        val server = root.optJSONObject("serverContent")
        if (server != null) {
            val input = server.optJSONObject("inputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }
            val output = server.optJSONObject("outputTranscription")?.optString("text")
                ?.takeIf { it.isNotBlank() }
            return ParsedMessage.Content(
                inputTranscript = input,
                outputTranscript = output,
                turnComplete = server.optBoolean("turnComplete", false)
            )
        }
        val goAway = root.optJSONObject("goAway")
        if (goAway != null) return ParsedMessage.GoAway(goAway.optString("timeLeft").takeIf { it.isNotBlank() })
        val resume = root.optJSONObject("sessionResumptionUpdate")
        if (resume != null) {
            val resumable = resume.optBoolean("resumable", true)
            val handle = resume.optString("newHandle").takeIf { it.isNotBlank() }
            return ParsedMessage.Resumption(if (resumable) handle else null)
        }
        return ParsedMessage.Ignored
    }
}

internal sealed interface ParsedMessage {
    data object SetupComplete : ParsedMessage
    data class Content(
        val inputTranscript: String?,
        val outputTranscript: String?,
        val turnComplete: Boolean,
    ) : ParsedMessage
    data class GoAway(val timeLeft: String?) : ParsedMessage
    data class Resumption(val handle: String?) : ParsedMessage
    data class Error(val code: String, val message: String) : ParsedMessage
    data object Ignored : ParsedMessage
}
