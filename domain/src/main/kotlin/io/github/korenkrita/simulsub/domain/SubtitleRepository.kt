package io.github.korenkrita.simulsub.domain

enum class CommitOutcome {
    INSERTED,
    UPDATED,
    ALREADY_CURRENT,
}

/**
 * Durable history boundary. Implementations must make commit idempotent by
 * (sessionId, segmentId), and must never persist drafts.
 */
interface SubtitleRepository {
    fun commit(segment: SubtitleSegment): CommitOutcome
    fun loadCommitted(sessionId: SessionId): List<SubtitleSegment>
    fun loadMediaHistory(mediaKey: MediaKey): List<SubtitleSegment>
    fun clearMediaHistory(mediaKey: MediaKey)
    fun clearAllHistory()
}
