package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTranscriptTextTest {
    @Test fun appendsFinalDeltaToVisibleInterim() {
        assertEquals(
            "He was 12 years old at the time of the attack",
            LiveTranscriptText.merge("He was 12 years old at", "the time of the attack"),
        )
    }

    @Test fun replacesInterimWithNewerCumulativeSnapshot() {
        assertEquals(
            "details are coming to light tonight",
            LiveTranscriptText.merge("details are coming to", "details are coming to light tonight"),
        )
    }

    @Test fun ignoresRegressiveSnapshot() {
        assertEquals("Why he keeps getting up?", LiveTranscriptText.merge("Why he keeps getting up?", "Why he keeps"))
    }

    @Test fun removesOnlyExactSubstantialOverlap() {
        assertEquals(
            "The mayor met with leaders of the Asian community",
            LiveTranscriptText.merge("The mayor met with leaders", "leaders of the Asian community"),
        )
        // A three-letter overlap such as "and" is too short to be treated as proof of duplication.
        assertEquals("The mayor and", LiveTranscriptText.merge("The mayor", "and"))
        assertEquals("The mayor, and", LiveTranscriptText.merge("The mayor,", "and"))
    }

    @Test fun keepsCjkSpacingNatural() {
        assertEquals("梁某已经失去意识", LiveTranscriptText.merge("梁某已经", "失去意识"))
    }

    @Test fun splitsLongTranscriptAtSentenceBoundariesWithoutLosingWords() {
        val source = "The first sentence explains the problem. The second sentence gives more details. The final sentence describes the result."
        val parts = LiveTranscriptText.splitLongFinal(source, 48)
        assertTrue(parts.size > 1)
        assertEquals(source.filter { it.isLetterOrDigit() }.lowercase(),
            parts.joinToString("").filter { it.isLetterOrDigit() }.lowercase())
        assertTrue(parts.all { it.length <= 48 })
    }

    @Test fun splitsUnpunctuatedEnglishAtWordBoundaries() {
        val source = "the youngest suspect was twelve years old at the time of the attack"
        val parts = LiveTranscriptText.splitLongFinal(source, 24)
        assertTrue(parts.size > 1)
        assertEquals(source.replace(" ", ""), parts.joinToString("").replace(" ", ""))
        assertTrue(parts.dropLast(1).all { it.last().isLetterOrDigit() })
    }

    @Test fun recognizesSentenceBoundariesAndLongFallback() {
        assertTrue(LiveTranscriptText.isSentenceComplete("Hadi."))
        assertTrue(LiveTranscriptText.isSentenceComplete("为什么？"))
        assertFalse(LiveTranscriptText.isSentenceComplete("The mayor"))
        assertTrue(LiveTranscriptText.shouldFlush("x".repeat(72)))
    }
}
