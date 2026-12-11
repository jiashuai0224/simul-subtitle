package io.github.korenkrita.simulsub.domain

@JvmInline
value class SessionId(val value: String)

@JvmInline
value class SegmentId(val value: String)

@JvmInline
value class MediaKey(val value: String)

data class SessionToken(
    val sessionId: SessionId,
    val epoch: Long,
    val mediaKey: MediaKey,
) {
    init { require(epoch >= 0) }
}

enum class SegmentStatus { DRAFT, STABLE, COMMITTED }

data class SubtitleSegment(
    val id: SegmentId,
    val token: SessionToken,
    val sequence: Long,
    val revision: Long,
    val sourceText: String,
    val translatedText: String,
    val status: SegmentStatus,
    val firstAudioTimestampMs: Long,
    val lastAudioTimestampMs: Long,
) {
    init {
        require(sequence >= 0)
        require(revision >= 0)
        require(firstAudioTimestampMs >= 0)
        require(lastAudioTimestampMs >= firstAudioTimestampMs)
    }
}

sealed interface LiveTranslationEvent {
    val token: SessionToken
    val segmentId: SegmentId
    val sequence: Long
    val revision: Long

    data class PairUpdate(
        override val token: SessionToken,
        override val segmentId: SegmentId,
        override val sequence: Long,
        override val revision: Long,
        val sourceText: String,
        val translatedText: String,
        val stable: Boolean,
        val audioTimestampMs: Long,
    ) : LiveTranslationEvent

    data class Commit(
        override val token: SessionToken,
        override val segmentId: SegmentId,
        override val sequence: Long,
        override val revision: Long,
        val audioTimestampMs: Long,
    ) : LiveTranslationEvent
}

data class CoordinatorSnapshot(
    val activeToken: SessionToken?,
    val liveSegments: List<SubtitleSegment>,
    val committedSegments: List<SubtitleSegment>,
)

sealed interface CoordinatorEffect {
    data class Persist(val segment: SubtitleSegment) : CoordinatorEffect
    data class Render(val snapshot: CoordinatorSnapshot) : CoordinatorEffect
    data class Rejected(val reason: RejectReason) : CoordinatorEffect
}

enum class RejectReason {
    NO_ACTIVE_SESSION,
    STALE_SESSION,
    EMPTY_PAIR,
    STALE_REVISION,
    COMMITTED_SEGMENT_IMMUTABLE,
    IDENTITY_MISMATCH,
}
