package io.github.korenkrita.simulsub

/**
 * Converts Gemini Live final-transcription snapshots into append-only text deltas.
 *
 * Gemini can repeat the confirmed prefix in later messages. Only an exact normalized
 * prefix is treated as cumulative: fuzzy/partial overlap is deliberately not removed,
 * because it can turn a correction into a truncated word or erase a genuinely repeated
 * phrase. Punctuation and case differences do not prevent an exact-prefix match.
 */
class TranscriptDeltaTracker {
    private var lastFinalSnapshot = ""

    @Synchronized
    fun acceptFinal(snapshot: String): String {
        val current = snapshot.trim()
        if (current.isEmpty()) return ""

        val previous = lastFinalSnapshot.trim()
        if (previous.isEmpty()) {
            lastFinalSnapshot = current
            return current
        }

        val previousNormalized = normalize(previous)
        val currentNormalized = normalize(current)
        if (previousNormalized.isEmpty() || currentNormalized.isEmpty()) {
            lastFinalSnapshot = current
            return current
        }

        // A repeated or regressive snapshot contains no new confirmed text.
        if (previousNormalized.startsWith(currentNormalized)) return ""

        // Exact cumulative snapshot: emit only the newly appended tail.
        if (currentNormalized.startsWith(previousNormalized)) {
            val offset = offsetAfterNormalizedChars(current, previousNormalized.length)
            val delta = current.substring(offset).trim().trimStart { !it.isLetterOrDigit() }
            lastFinalSnapshot = current
            return delta
        }

        // Not an exact cumulative prefix. Treat it as a new/corrected final rather than
        // guessing at a fuzzy overlap and accidentally cutting off genuine speech.
        lastFinalSnapshot = current
        return current
    }

    @Synchronized
    fun reset() {
        lastFinalSnapshot = ""
    }

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

    private fun offsetAfterNormalizedChars(text: String, count: Int): Int {
        if (count <= 0) return 0
        var normalizedCount = 0
        for (index in text.indices) {
            if (text[index].isLetterOrDigit()) {
                normalizedCount++
                if (normalizedCount == count) return index + 1
            }
        }
        return text.length
    }
}
