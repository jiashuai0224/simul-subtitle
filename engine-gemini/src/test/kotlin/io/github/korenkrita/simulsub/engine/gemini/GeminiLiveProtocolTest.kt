package io.github.korenkrita.simulsub.engine.gemini

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GeminiLiveProtocolTest {
    @Test fun setupUsesGemini4TranslateAndSeparateTranscriptionChannels() {
        val root = JSONObject(GeminiLiveProtocol.setup(GeminiLiveConfig(apiKey = "not-serialized")))
        val setup = root.getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate", setup.getString("model"))
        val generation = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", generation.getJSONArray("responseModalities").getString(0))
        assertEquals("zh-Hans", generation.getJSONObject("translationConfig").getString("targetLanguageCode"))
        assertFalse(generation.getJSONObject("translationConfig").getBoolean("echoTargetLanguage"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertTrue(setup.has("sessionResumption"))
        assertFalse(setup.getJSONObject("sessionResumption").has("handle"))
        assertFalse(root.toString().contains("not-serialized"))
    }

    @Test fun reconnectSetupIncludesTheLatestSessionHandle() {
        val root = JSONObject(
            GeminiLiveProtocol.setup(GeminiLiveConfig(apiKey = "key", resumptionHandle = "resume-token-1"))
        )
        assertEquals(
            "resume-token-1",
            root.getJSONObject("setup").getJSONObject("sessionResumption").getString("handle")
        )
    }

    @Test fun audioIsEncodedAsMonoPcmAtSixteenKhz() {
        val pcm = byteArrayOf(0, 1, 2, 3)
        val root = JSONObject(GeminiLiveProtocol.audio(pcm))
        val audio = root.getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio.getString("data")))
    }

    @Test fun parserPreservesBothTranscriptChannelsInOneServerEvent() {
        val parsed = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"Hello"},"outputTranscription":{"text":"你好"},"turnComplete":true}}"""
        ) as ParsedMessage.Content
        assertEquals("Hello", parsed.inputTranscript)
        assertEquals("你好", parsed.outputTranscript)
        assertTrue(parsed.turnComplete)
    }

    @Test fun parserRecognizesSetupGoAwayAndResumeEvents() {
        assertSame(ParsedMessage.SetupComplete, GeminiLiveProtocol.parse("""{"setupComplete":{}}"""))
        assertEquals("1.2s", (GeminiLiveProtocol.parse("""{"goAway":{"timeLeft":"1.2s"}}""") as ParsedMessage.GoAway).timeLeft)
        assertEquals("resume-1", (GeminiLiveProtocol.parse("""{"sessionResumptionUpdate":{"newHandle":"resume-1"}}""") as ParsedMessage.Resumption).handle)
    }

    @Test fun parserIgnoresExpiredOrNonResumableHandles() {
        val parsed = GeminiLiveProtocol.parse(
            """{"sessionResumptionUpdate":{"resumable":false,"newHandle":""}}"""
        ) as ParsedMessage.Resumption
        assertNull(parsed.handle)
    }

    @Test fun parserSurfacesServerErrors() {
        val parsed = GeminiLiveProtocol.parse("""{"error":{"code":1007,"message":"unsupported config"}}""")
        assertTrue(parsed is ParsedMessage.Error)
        assertEquals("1007", (parsed as ParsedMessage.Error).code)
    }

    @Test fun subtitleOutputUsesTranslationTranscriptAndIgnoresGeneratedAudio() {
        val parsed = GeminiLiveProtocol.parse(
            """{"serverContent":{"outputTranscription":{"text":"你好"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AA=="}}]}}}"""
        ) as ParsedMessage.Content
        assertEquals("你好", parsed.outputTranscript)
    }

}
