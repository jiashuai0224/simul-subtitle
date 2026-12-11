package io.github.korenkrita.simulsub.coordinator

import io.github.korenkrita.simulsub.domain.CoordinatorEffect
import io.github.korenkrita.simulsub.domain.LiveTranslationEvent
import io.github.korenkrita.simulsub.domain.RejectReason
import io.github.korenkrita.simulsub.domain.SegmentId
import io.github.korenkrita.simulsub.domain.SessionToken
import io.github.korenkrita.simulsub.engine.gemini.GeminiLiveEvent

/**
 * Joins Gemini's independent input/output transcription side channels into a single paired draft.
 * The model does not expose a shared segment ID, so this adapter scopes pairing to one model turn
 * and uses overlap-aware merging for incremental or cumulative transcript updates.
 */
class GeminiTranscriptPairer(
    private val coordinator: SubtitleCoordinator,
    private val timestampProvider: () -> Long,
) {
    private var activeToken: SessionToken? = null
    private var turnSequence = 0L
    private var revision = 0L
    private var source = ""
    private var translation = ""
    private var sourceDirty = false
    private var translationDirty = false
    private var lastEmittedSource = ""
    private var lastEmittedTranslation = ""
    private var firstObservedAtMs = 0L
    private var segmentId = SegmentId("turn-0")

    @Synchronized
    fun activate(token: SessionToken): List<CoordinatorEffect> {
        activeToken = token
        turnSequence = 0
        resetTurn()
        return coordinator.activate(token)
    }

    @Synchronized
    fun accept(event: GeminiLiveEvent): List<CoordinatorEffect> {
        if (activeToken != event.token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        return when (event) {
            is GeminiLiveEvent.InputTranscript -> {
                val merged = merge(source, event.text)
                if (merged != source) {
                    if (source.isEmpty()) firstObservedAtMs = timestampProvider().coerceAtLeast(0)
                    source = merged
                    sourceDirty = true
                }
                emitDraftIfPaired()
            }
            is GeminiLiveEvent.OutputTranscript -> {
                val merged = merge(translation, event.text)
                if (merged != translation) {
                    if (firstObservedAtMs == 0L) firstObservedAtMs = timestampProvider().coerceAtLeast(0)
                    translation = merged
                    translationDirty = true
                }
                emitDraftIfPaired()
            }
            is GeminiLiveEvent.TurnCompleted -> finishTurn()
            is GeminiLiveEvent.GoAway,
            is GeminiLiveEvent.Closed,
            is GeminiLiveEvent.Failed -> discardIncompleteTurn()
            is GeminiLiveEvent.Ready,
            is GeminiLiveEvent.ResumptionHandle -> emptyList()
        }
    }

    private fun emitDraftIfPaired(): List<CoordinatorEffect> {
        if (!sourceDirty || !translationDirty || source.isBlank() || translation.isBlank()) return emptyList()
        sourceDirty = false
        translationDirty = false
        if (source == lastEmittedSource && translation == lastEmittedTranslation) return emptyList()
        revision += 1
        val now = timestampProvider().coerceAtLeast(firstObservedAtMs)
        val event = LiveTranslationEvent.PairUpdate(
            token = activeToken ?: return emptyList(),
            segmentId = segmentId,
            sequence = turnSequence,
            revision = revision,
            sourceText = source,
            translatedText = translation,
            stable = false,
            audioTimestampMs = now,
        )
        lastEmittedSource = source
        lastEmittedTranslation = translation
        return coordinator.accept(event)
    }

    private fun finishTurn(): List<CoordinatorEffect> {
        val token = activeToken ?: return emptyList()
        if (source.isBlank() || translation.isBlank()) return discardIncompleteTurn()
        val now = timestampProvider().coerceAtLeast(firstObservedAtMs)
        revision += 1
        val update = LiveTranslationEvent.PairUpdate(
            token, segmentId, turnSequence, revision,
            source, translation, stable = true, audioTimestampMs = now
        )
        val effects = coordinator.accept(update).toMutableList()
        effects += coordinator.accept(
            LiveTranslationEvent.Commit(token, segmentId, turnSequence, revision, now)
        )
        turnSequence += 1
        resetTurn()
        return effects
    }

    private fun discardIncompleteTurn(): List<CoordinatorEffect> {
        val token = activeToken ?: return emptyList()
        val effects = coordinator.discardDraft(token, segmentId)
        turnSequence += 1
        resetTurn()
        return effects
    }

    private fun resetTurn() {
        revision = 0
        source = ""
        translation = ""
        sourceDirty = false
        translationDirty = false
        lastEmittedSource = ""
        lastEmittedTranslation = ""
        firstObservedAtMs = 0
        segmentId = SegmentId("turn-$turnSequence")
    }

    private fun merge(current: String, incoming: String): String {
        val next = incoming.trim()
        if (next.isEmpty() || current == next || current.endsWith(next)) return current
        if (current.isEmpty() || next.startsWith(current)) return next
        if (current.startsWith(next)) return current
        val overlapLimit = minOf(current.length, next.length, 256)
        for (overlap in overlapLimit downTo 1) {
            if (current.regionMatches(current.length - overlap, next, 0, overlap, ignoreCase = false)) {
                return current + next.substring(overlap)
            }
        }
        val needsSpace = current.lastOrNull()?.isLetterOrDigit() == true &&
            next.firstOrNull()?.isLetterOrDigit() == true &&
            current.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            next.any { it in 'A'..'Z' || it in 'a'..'z' }
        return current + (if (needsSpace) " " else "") + next
    }
}
