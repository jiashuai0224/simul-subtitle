package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptDeltaTrackerTest {
    @Test fun firstSnapshotIsDeliveredWhole() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("Hello there.", tracker.acceptFinal("Hello there."))
    }

    @Test fun cumulativeSnapshotEmitsOnlyTheNewTail() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("Hello there", tracker.acceptFinal("Hello there"))
        assertEquals(" friend", tracker.acceptFinal("Hello there friend"))
    }

    @Test fun punctuationAndCaseDoNotBreakCumulativeMatching() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("Hello, world!", tracker.acceptFinal("Hello, world!"))
        assertEquals(" again.", tracker.acceptFinal("hello world! again."))
    }

    @Test fun duplicateAndRegressiveSnapshotsAreIgnored() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("Good morning everyone", tracker.acceptFinal("Good morning everyone"))
        assertEquals("", tracker.acceptFinal("Good morning everyone"))
        assertEquals("", tracker.acceptFinal("Good morning"))
        assertEquals(" today", tracker.acceptFinal("Good morning everyone today"))
    }

    @Test fun correctionWithPartialPrefixIsNotTruncated() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("We are going to the store", tracker.acceptFinal("We are going to the store"))
        assertEquals("We are going through the door", tracker.acceptFinal("We are going through the door"))
    }

    @Test fun genuinelyRepeatedPhraseIsPreserved() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("yes", tracker.acceptFinal("yes"))
        assertEquals(" yes", tracker.acceptFinal("yes yes"))
    }

    @Test fun independentSentenceIsNotFuzzyDeduplicated() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("I really like it", tracker.acceptFinal("I really like it"))
        assertEquals("I really liked it", tracker.acceptFinal("I really liked it"))
    }

    @Test fun resetStartsANewServerTurn() {
        val tracker = TranscriptDeltaTracker()
        assertEquals("Thank you", tracker.acceptFinal("Thank you"))
        tracker.reset()
        assertEquals("Thank you", tracker.acceptFinal("Thank you"))
    }
}
