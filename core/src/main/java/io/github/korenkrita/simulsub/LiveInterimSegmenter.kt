package io.github.korenkrita.simulsub

/**
 * Turns a rolling Gemini interim hypothesis into small, append-only translation chunks.
 *
 * Only the common prefix of two consecutive hypotheses is considered stable. A complete
 * punctuation boundary can be committed immediately; otherwise a stable prefix is cut after
 * [earlyCutMs], with [maxCutMs] as the hard fallback. The uncommitted tail remains editable.
 */
class LiveInterimSegmenter(
    private val earlyCutMs: Long = 3_000L,
    private val maxCutMs: Long = 5_000L,
    private val targetChars: Int = 25,
    private val maxChars: Int = 45,
    private val unstableTailChars: Int = 6,
) {
    data class Cut(val text: String, val remainder: String, val reason: String)

    private var previousSnapshot = ""
    private var committedPrefix = ""

    @Synchronized
    fun offer(snapshot: String, audioMs: Long): Cut? {
        val current = stripPrefix(snapshot.trim(), committedPrefix)
        if (current.isEmpty()) {
            previousSnapshot = current
            return null
        }

        val previous = previousSnapshot
        val common = commonPrefixLength(previous, current)
        val stable = current.substring(0, common)
        previousSnapshot = current
        // A shorter snapshot that is only a prefix of the previous one is a regression, not a stable cut.
        if (current.length < previous.length && common == current.length) return null
        val safe = if (audioMs >= maxCutMs) stable else safePrefix(stable)
        if (safe.isEmpty()) return null

        val punctuationEnd = sentenceBoundary(safe)
        if (punctuationEnd > 0 && textChars(safe.substring(0, punctuationEnd)) >= 8) {
            return cut(current, punctuationEnd, "sentence_boundary")
        }

        if (audioMs < earlyCutMs) return null
        if (audioMs < maxCutMs && safe.length < targetChars) return null

        val limit = if (audioMs >= maxCutMs) maxChars else targetChars
        val end = chooseBoundary(safe, limit, audioMs >= maxCutMs)
        if (end <= 0) return null
        return cut(current, end, if (audioMs >= maxCutMs) "max_wait" else "continuous_speech")
    }

    /** Call only after the caller has accepted the cut into the translation pipeline. */
    @Synchronized
    fun commit(text: String) {
        val value = text.trim()
        if (value.isEmpty()) return
        committedPrefix = append(committedPrefix, value)
        previousSnapshot = stripPrefix(previousSnapshot, value)
    }

    /** Removes a previously committed prefix when Gemini later repeats a cumulative hypothesis. */
    @Synchronized
    fun stripCommitted(text: String): String = stripPrefix(text.trim(), committedPrefix)

    /** A final delta shorter than the synthetic prefix can be a duplicate confirmation, not new speech. */
    @Synchronized
    fun stripRepeatedFinal(text: String): String {
        val snapshot = text.trim()
        val normalizedPrefix = committedPrefix.lowercase().filter { it.isLetterOrDigit() }
        val normalizedSnapshot = snapshot.lowercase().filter { it.isLetterOrDigit() }
        if (normalizedSnapshot.isNotEmpty() && normalizedPrefix.startsWith(normalizedSnapshot)) return ""
        return stripPrefix(snapshot, committedPrefix)
    }

    @Synchronized
    fun reset() {
        previousSnapshot = ""
        committedPrefix = ""
    }

    private fun safePrefix(stable: String): String {
        if (stable.isEmpty()) return ""
        // A punctuation mark already present in both snapshots is stable even when it is at the end.
        val end = sentenceBoundary(stable)
        if (end > 0 && stable.length - end <= unstableTailChars) return stable.substring(0, end)
        return stable.dropLast(unstableTailChars.coerceAtMost(stable.length))
    }

    private fun sentenceBoundary(text: String): Int {
        val end = text.indexOfLast { it in "。！？!?；;，,、." } + 1
        return if (end > 0) end else 0
    }

    private fun chooseBoundary(text: String, limit: Int, force: Boolean): Int {
        val maxEnd = minOf(text.length, limit)
        if (maxEnd <= 0) return 0

        val punctuation = text.substring(0, maxEnd).indexOfLast { it in "。！？!?；;，,、." } + 1
        if (punctuation >= 8) return punctuation

        // Do not split an English word when a nearby whitespace boundary is available.
        val latin = text.any { it in 'a'..'z' || it in 'A'..'Z' }
        if (latin) {
            val before = text.lastIndexOf(' ', maxEnd - 1)
            if (before >= 8) return before
            val after = text.indexOf(' ', maxEnd)
            if (after in maxEnd until minOf(text.length, maxEnd + 12)) return after
        }
        return if (force) maxEnd else if (text.length >= limit) maxEnd else 0
    }

    private fun cut(current: String, end: Int, reason: String): Cut {
        val boundary = end.coerceIn(0, current.length)
        val head = current.substring(0, boundary).trim()
        val tail = current.substring(boundary).trimStart()
        return if (head.isEmpty()) Cut("", current, reason) else Cut(head, tail, reason)
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }

    private fun textChars(text: String) = text.count { it.isLetterOrDigit() }

    private fun append(previous: String, next: String): String {
        if (previous.isEmpty()) return next
        if (next.isEmpty()) return previous
        fun latin(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
        return previous + (if (latin(previous.last()) && latin(next.first())) " " else "") + next
    }

    private fun stripPrefix(snapshot: String, prefix: String): String {
        if (snapshot.isEmpty() || prefix.isEmpty()) return snapshot

        fun normalizedEnds(value: String): Pair<String, List<Int>> {
            val normalized = StringBuilder()
            val ends = ArrayList<Int>()
            var offset = 0
            while (offset < value.length) {
                val cp = value.codePointAt(offset)
                val end = offset + Character.charCount(cp)
                if (Character.isLetterOrDigit(cp)) {
                    normalized.appendCodePoint(Character.toLowerCase(cp))
                    ends += end
                }
                offset = end
            }
            return normalized.toString() to ends
        }

        val (normalizedPrefix, _) = normalizedEnds(prefix)
        val (normalizedSnapshot, snapshotEnds) = normalizedEnds(snapshot)
        if (normalizedPrefix.isEmpty() || normalizedSnapshot.isEmpty()) return snapshot

        // A final transcription may be a cumulative snapshot of the entire turn, while
        // committedPrefix contains several chunks already sent to translation. Strip the
        // complete prefix first; suffix-overlap matching below is only for delta-style finals.
        if (normalizedSnapshot.startsWith(normalizedPrefix)) {
            val consumed = snapshotEnds[normalizedPrefix.length - 1]
            return snapshot.substring(consumed).trim().trimStart { !it.isLetterOrDigit() }
        }

        // Gemini may switch from a cumulative interim to a final delta that starts with only
        // the tail of the already committed text. Remove that overlap too, not just the whole
        // committed prefix. Require six letters/digits to avoid eating ordinary short repeats.
        val maxOverlap = minOf(normalizedPrefix.length, normalizedSnapshot.length)
        var overlap = maxOverlap
        while (overlap >= MIN_OVERLAP_CHARS &&
            normalizedPrefix.regionMatches(normalizedPrefix.length - overlap, normalizedSnapshot, 0, overlap).not()) {
            overlap--
        }
        if (overlap < MIN_OVERLAP_CHARS) return snapshot

        val consumed = snapshotEnds[overlap - 1]
        return snapshot.substring(consumed).trim().trimStart { !it.isLetterOrDigit() }
    }

    companion object {
        private const val MIN_OVERLAP_CHARS = 6
    }
}
