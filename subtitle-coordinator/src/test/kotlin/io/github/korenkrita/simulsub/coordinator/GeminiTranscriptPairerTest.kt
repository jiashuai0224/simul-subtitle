package io.github.korenkrita.simulsub.coordinator

import io.github.korenkrita.simulsub.domain.MediaKey
import io.github.korenkrita.simulsub.domain.SegmentId
import io.github.korenkrita.simulsub.domain.SegmentStatus
import io.github.korenkrita.simulsub.domain.SessionId
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveEvent
import org.junit.Assert.*
import org.junit.Test

class GeminiTranscriptPairerTest {
    private fun token(epoch: Long = 1) =
        SessionToken(SessionId("session-$epoch"), epoch, MediaKey("media-$epoch"))

    @Test fun waitsForBothTranscriptChannelsBeforePublishingDraft() {
        val coordinator = SubtitleCoordinator()
        var clock = 100L
        val pairer = GeminiTranscriptPairer(coordinator) { clock++ }
        val active = token()
        pairer.activate(active)

        assertTrue(pairer.accept(GeminiLiveEvent.InputTranscript("Hello", active)).isEmpty())
        assertEquals(1, pairer.accept(GeminiLiveEvent.OutputTranscript("你好", active)).size)
        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello", draft.sourceText)
        assertEquals("你好", draft.translatedText)
        assertEquals(SegmentStatus.DRAFT, draft.status)
    }

    @Test fun cumulativeRevisionsUpdateTheSamePairedSegment() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 500L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好", active))
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello everyone", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好，大家好", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("Hello everyone", state.liveSegments.single().sourceText)
        assertEquals("你好，大家好", state.liveSegments.single().translatedText)
        assertEquals(3L, state.liveSegments.single().revision)
    }

    @Test fun turnCompleteCommitsThePairedTranscriptExactlyOnce() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 700L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Good morning", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("早上好", active))
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))

        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertEquals(1, coordinator.snapshot().committedSegments.size)
        assertEquals("早上好", coordinator.snapshot().committedSegments.single().translatedText)
        pairer.accept(GeminiLiveEvent.TurnCompleted(active))
        assertEquals(1, coordinator.snapshot().committedSegments.size)
    }

    @Test fun transportLossPreservesTheUncommittedDraftForReconnect() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 900L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("draft", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("草稿", active))
        pairer.accept(GeminiLiveEvent.GoAway("1s", active))
        pairer.accept(GeminiLiveEvent.Closed(1006, "network lost", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.liveSegments.size)
        assertEquals("draft", state.liveSegments.single().sourceText)
        assertEquals("草稿", state.liveSegments.single().translatedText)
        assertTrue(state.committedSegments.isEmpty())
    }

    @Test fun staleSessionTranscriptIsRejected() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1000L }
        val active = token(2)
        pairer.activate(active)
        val effects = pairer.accept(GeminiLiveEvent.InputTranscript("old", token(1)))
        assertTrue(effects.single() is io.github.korenkrita.simulsub.domain.CoordinatorEffect.Rejected)
    }

    @Test fun stableSentencePairIsCommittedBeforeModelTurnCompletes() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1200L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello. Next sentence", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好。下一句", active))

        val state = coordinator.snapshot()
        assertEquals(1, state.committedSegments.size)
        assertEquals("Hello.", state.committedSegments.single().sourceText)
        assertEquals("你好。", state.committedSegments.single().translatedText)
        assertEquals(1, state.liveSegments.size)
        assertEquals("Next sentence", state.liveSegments.single().sourceText)
        assertEquals("下一句", state.liveSegments.single().translatedText)
    }

    @Test fun translationCanContinueUpdatingWhileSourceTranscriptIsStable() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 650L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello everyone", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("大家好", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("大家好，欢迎来到直播间", active))

        val draft = coordinator.snapshot().liveSegments.single()
        assertEquals("Hello everyone", draft.sourceText)
        assertEquals("大家好，欢迎来到直播间", draft.translatedText)
        assertEquals(2L, draft.revision)
    }


    @Test fun stoppingSessionDiscardsDraftWithoutWritingHistory() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1400L }
        val active = token()
        pairer.activate(active)
        pairer.accept(GeminiLiveEvent.InputTranscript("unfinished", active))
        pairer.accept(GeminiLiveEvent.OutputTranscript("未完成", active))
        pairer.stopSession(active)

        assertTrue(coordinator.snapshot().liveSegments.isEmpty())
        assertTrue(coordinator.snapshot().committedSegments.isEmpty())
        assertTrue(pairer.accept(GeminiLiveEvent.InputTranscript("late", active)).single()
            is io.github.korenkrita.simulsub.domain.CoordinatorEffect.Rejected)
    }


    @Test fun restoredHistoryContinuesWithTheNextSequenceNumber() {
        val coordinator = SubtitleCoordinator()
        val pairer = GeminiTranscriptPairer(coordinator) { 1800L }
        val previous = token()
        val current = io.github.korenkrita.simulsub.domain.SessionToken(
            io.github.korenkrita.simulsub.domain.SessionId("new-session"),
            2,
            previous.mediaKey,
        )
        val history = io.github.korenkrita.simulsub.domain.SubtitleSegment(
            id = SegmentId("segment-8"),
            token = previous,
            sequence = 8,
            revision = 1,
            sourceText = "Earlier",
            translatedText = "之前",
            status = io.github.korenkrita.simulsub.domain.SegmentStatus.COMMITTED,
            firstAudioTimestampMs = 100,
            lastAudioTimestampMs = 400,
        )
        pairer.activate(current, listOf(history))
        pairer.accept(GeminiLiveEvent.InputTranscript("Hello. Next", current))
        pairer.accept(GeminiLiveEvent.OutputTranscript("你好。下一句", current))

        val state = coordinator.snapshot()
        assertEquals(listOf("segment-8", "segment-9"), state.committedSegments.map { it.id.value })
        assertEquals("segment-10", state.liveSegments.single().id.value)
        assertEquals(10L, state.liveSegments.single().sequence)
    }

}
