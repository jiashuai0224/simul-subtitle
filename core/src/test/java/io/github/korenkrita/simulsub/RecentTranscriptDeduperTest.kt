package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Test

class RecentTranscriptDeduperTest {
    @Test fun suppressesLongExactRepeatWithinWindow() {
        var now = 1_000L
        val deduper = RecentTranscriptDeduper(clock = { now })
        val sentence = "The mayor met with leaders of the Asian community."
        assertEquals(sentence, deduper.accept(sentence))
        now += 1_000
        assertEquals("", deduper.accept(sentence))
    }

    @Test fun stripsPreviouslyCommittedCompletePrefixFromCumulativeTurn() {
        var now = 1_000L
        val deduper = RecentTranscriptDeduper(clock = { now })
        val first = "Liang was unconscious after the attack."
        assertEquals(first, deduper.accept(first))
        now += 500
        assertEquals("Police are investigating tonight.", deduper.accept(
            "$first Police are investigating tonight."))
    }

    @Test fun doesNotStripAnIncompletePrefix() {
        val deduper = RecentTranscriptDeduper(clock = { 1_000L })
        val first = "He was 12 years old at"
        assertEquals(first, deduper.accept(first))
        assertEquals("He was 12 years old at the time of the attack",
            deduper.accept("He was 12 years old at the time of the attack"))
    }

    @Test fun letsARepeatThroughAfterTheWindowExpires() {
        var now = 1_000L
        val deduper = RecentTranscriptDeduper(windowMs = 1_000L, clock = { now })
        val sentence = "This is a sufficiently long repeated sentence."
        assertEquals(sentence, deduper.accept(sentence))
        now += 1_001
        assertEquals(sentence, deduper.accept(sentence))
    }
}
