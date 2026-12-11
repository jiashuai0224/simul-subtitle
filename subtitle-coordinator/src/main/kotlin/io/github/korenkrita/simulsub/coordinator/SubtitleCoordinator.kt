package io.github.korenkrita.simulsub.coordinator

import io.github.korenkrita.simulsub.domain.CoordinatorEffect
import io.github.korenkrita.simulsub.domain.CoordinatorSnapshot
import io.github.korenkrita.simulsub.domain.LiveTranslationEvent
import io.github.korenkrita.simulsub.domain.RejectReason
import io.github.korenkrita.simulsub.domain.SegmentStatus
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.domain.SubtitleSegment

/**
 * Owns transcript revisions and commit decisions. It has no Android, network, or database dependency.
 * Callers execute Persist effects before publishing the corresponding durable UI state.
 */
class SubtitleCoordinator {
    private var activeToken: SessionToken? = null
    private val live = linkedMapOf<String, SubtitleSegment>()
    private val committed = linkedMapOf<String, SubtitleSegment>()

    @Synchronized
    fun activate(
        token: SessionToken,
        restoredSegments: List<SubtitleSegment> = emptyList(),
    ): List<CoordinatorEffect> {
        val current = activeToken
        if (current == token) return emptyList()
        if (current != null && token.epoch <= current.epoch) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        activeToken = token
        live.clear()
        committed.clear()
        restoredSegments
            .asSequence()
            .filter { it.status == SegmentStatus.COMMITTED && it.token.mediaKey == token.mediaKey }
            .forEach { segment -> committed[segment.id.value] = segment.copy(token = token) }
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    @Synchronized
    fun accept(event: LiveTranslationEvent): List<CoordinatorEffect> {
        val token = activeToken
            ?: return listOf(CoordinatorEffect.Rejected(RejectReason.NO_ACTIVE_SESSION))
        if (event.token != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        val key = event.segmentId.value
        val old = live[key] ?: committed[key]

        return when (event) {
            is LiveTranslationEvent.PairUpdate -> acceptPair(event, old, key)
            is LiveTranslationEvent.Commit -> commit(event, old, key)
        }
    }

    private fun acceptPair(
        event: LiveTranslationEvent.PairUpdate,
        old: SubtitleSegment?,
        key: String,
    ): List<CoordinatorEffect> {
        if (event.sourceText.isBlank() || event.translatedText.isBlank()) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.EMPTY_PAIR))
        }
        if (old != null && old.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
        }
        if (old != null && event.revision <= old.revision) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_REVISION))
        }
        if (old != null && event.sequence != old.sequence) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.IDENTITY_MISMATCH))
        }
        val segment = SubtitleSegment(
            id = event.segmentId,
            token = event.token,
            sequence = event.sequence,
            revision = event.revision,
            sourceText = event.sourceText.trim(),
            translatedText = event.translatedText.trim(),
            status = if (event.stable || old?.status == SegmentStatus.STABLE) SegmentStatus.STABLE else SegmentStatus.DRAFT,
            firstAudioTimestampMs = old?.firstAudioTimestampMs ?: event.audioTimestampMs,
            lastAudioTimestampMs = maxOf(old?.lastAudioTimestampMs ?: event.audioTimestampMs, event.audioTimestampMs),
        )
        live[key] = segment
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    private fun commit(
        event: LiveTranslationEvent.Commit,
        old: SubtitleSegment?,
        key: String,
    ): List<CoordinatorEffect> {
        if (old == null) return listOf(CoordinatorEffect.Rejected(RejectReason.EMPTY_PAIR))
        if (old.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
        }
        if (event.sequence != old.sequence || event.revision < old.revision) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_REVISION))
        }
        val finalSegment = old.copy(
            revision = event.revision,
            status = SegmentStatus.COMMITTED,
            lastAudioTimestampMs = maxOf(old.lastAudioTimestampMs, event.audioTimestampMs),
        )
        live.remove(key)
        committed[key] = finalSegment
        return listOf(
            CoordinatorEffect.Persist(finalSegment),
            CoordinatorEffect.Render(snapshot()),
        )
    }

    @Synchronized
    fun discardDraft(token: SessionToken, segmentId: io.github.korenkrita.simulsub.domain.SegmentId): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        val existing = live[segmentId.value] ?: return emptyList()
        if (existing.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
        }
        live.remove(segmentId.value)
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    @Synchronized
    fun snapshot(): CoordinatorSnapshot = CoordinatorSnapshot(
        activeToken = activeToken,
        liveSegments = live.values.toList(),
        committedSegments = committed.values.toList(),
    )
}
