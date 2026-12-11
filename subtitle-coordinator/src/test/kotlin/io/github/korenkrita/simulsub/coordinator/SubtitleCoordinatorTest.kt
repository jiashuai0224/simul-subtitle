package io.github.korenkrita.simulsub.coordinator

import io.github.korenkrita.simulsub.domain.CoordinatorEffect
import io.github.korenkrita.simulsub.domain.LiveTranslationEvent
import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.RejectReason
import io.github.korenkrita.simulsub.domain.SegmentId
import io.github.korenkrita.simulsub.domain.SegmentStatus
import io.github.korenkrita.simulsub.domain.SessionId
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.domain.SubtitleSegment
import org.junit.Assert.*
import org.junit.Test

class SubtitleCoordinatorTest {
    private fun token(epoch: Long = 1) =
        SessionToken(SessionId("s$epoch"), epoch, MediaKey("media-$epoch"))

    private fun update(token: SessionToken, revision: Long, stable: Boolean = false, text: String = "Hello") =
        LiveTranslationEvent.PairUpdate(
            token, SegmentId("seg-1"), 1, revision, text, "你好", stable, revision * 100
        )

    @Test fun partialsReviseOneSegmentInsteadOfAppending() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 1))
        c.accept(update(token(), 2, text = "Hello everyone"))
        val state = c.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("Hello everyone", state.liveSegments.single().sourceText)
        assertEquals(2L, state.liveSegments.single().revision)
    }

    @Test fun staleRevisionCannotOverwriteNewerDraft() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 3, text = "new"))
        val result = c.accept(update(token(), 2, text = "old"))
        assertEquals(RejectReason.STALE_REVISION,
            (result.single() as CoordinatorEffect.Rejected).reason)
        assertEquals("new", c.snapshot().liveSegments.single().sourceText)
    }

    @Test fun committedSegmentCannotBeChangedByLaterPartial() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 1, stable = true))
        val commit = LiveTranslationEvent.Commit(token(), SegmentId("seg-1"), 1, 1, 200)
        val effects = c.accept(commit)
        assertTrue(effects.first() is CoordinatorEffect.Persist)
        assertEquals(SegmentStatus.COMMITTED, c.snapshot().committedSegments.single().status)
        val late = c.accept(update(token(), 2, text = "late overwrite"))
        assertEquals(RejectReason.COMMITTED_SEGMENT_IMMUTABLE,
            (late.single() as CoordinatorEffect.Rejected).reason)
    }

    @Test fun oldSessionEventsAreRejectedAfterMediaSwitch() {
        val c = SubtitleCoordinator()
        val old = token(1)
        val next = token(2)
        c.activate(old)
        c.accept(update(old, 1))
        c.activate(next)
        val result = c.accept(update(old, 2))
        assertEquals(RejectReason.STALE_SESSION,
            (result.single() as CoordinatorEffect.Rejected).reason)
        assertTrue(c.snapshot().liveSegments.isEmpty())
        assertTrue(c.snapshot().committedSegments.isEmpty())
    }

    @Test fun reconnectDoesNotImplicitlyCommitDraft() {
        val c = SubtitleCoordinator()
        c.activate(token())
        c.accept(update(token(), 1))
        assertTrue(c.snapshot().committedSegments.isEmpty())
        assertEquals(SegmentStatus.DRAFT, c.snapshot().liveSegments.single().status)
    }

    @Test fun activateRestoresCommittedHistoryWithTheNewSessionToken() {
        val c = SubtitleCoordinator()
        val previous = token(1)
        val current = SessionToken(SessionId("s2"), 2, MediaKey("media-1"))
        val historical = SubtitleSegment(
            id = SegmentId("segment-4"),
            token = previous,
            sequence = 4,
            revision = 2,
            sourceText = "Previously heard",
            translatedText = "之前听到的内容",
            status = SegmentStatus.COMMITTED,
            firstAudioTimestampMs = 100,
            lastAudioTimestampMs = 500,
        )
        c.activate(current, listOf(historical))
        val restored = c.snapshot().committedSegments.single()
        assertEquals("之前听到的内容", restored.translatedText)
        assertEquals(current, restored.token)
        assertTrue(c.snapshot().liveSegments.isEmpty())
    }

}
