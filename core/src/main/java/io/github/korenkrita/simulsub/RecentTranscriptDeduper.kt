package io.github.korenkrita.simulsub

import java.util.ArrayDeque

/**
 * Suppresses exact cross-turn repeats from a rolling cloud transcript.
 * Only long, exact normalized matches are removed; no fuzzy overlap is guessed.
 */
class RecentTranscriptDeduper(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val text: String, val normalized: String, val at: Long)
    private val recent = ArrayDeque<Entry>()

    @Synchronized
    fun accept(text: String): String {
        val current = text.trim()
        if (current.isEmpty()) return ""
        val normalized = normalize(current)
        val now = clock()
        while (recent.isNotEmpty() && now - recent.first().at > windowMs) recent.removeFirst()
        if (normalized.length < MIN_REPEAT_CHARS) {
            remember(current, normalized, now)
            return current
        }

        val active = recent.filter { now - it.at in 0..windowMs }
        // A repeated full chunk, or a new cumulative snapshot that starts with a
        // sequence of recently committed sentences, is safe to de-duplicate.
        for (start in active.indices) {
            val sequence = active.drop(start)
            val prefix = sequence.joinToString("") { it.normalized }
            if (prefix.length < MIN_REPEAT_CHARS || !normalized.startsWith(prefix)) continue
            val prefixText = sequence.joinToString(" ") { it.text }
            if (normalized == prefix) return ""
            if (LiveTranscriptText.isSentenceComplete(prefixText) && normalized.length > prefix.length) {
                val offset = offsetAfterNormalizedChars(current, prefix.length)
                val suffix = current.substring(offset).trimStart { !it.isLetterOrDigit() }
                if (suffix.isNotEmpty()) {
                    remember(suffix, normalize(suffix), now)
                    return suffix
                }
            }
        }

        if (active.any { it.normalized == normalized }) return ""
        remember(current, normalized, now)
        return current
    }

    @Synchronized
    fun reset() = recent.clear()

    private fun remember(text: String, normalized: String, now: Long) {
        if (normalized.isEmpty()) return
        recent.addLast(Entry(text, normalized, now))
        var size = recent.sumOf { it.normalized.length }
        while (recent.isNotEmpty() && (recent.size > MAX_ENTRIES || size > maxChars)) {
            size -= recent.removeFirst().normalized.length
        }
    }

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    private fun offsetAfterNormalizedChars(text: String, count: Int): Int {
        if (count <= 0) return 0
        var seen = 0
        for (i in text.indices) {
            if (text[i].isLetterOrDigit()) {
                seen++
                if (seen == count) return i + 1
            }
        }
        return text.length
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 12_000L
        const val DEFAULT_MAX_CHARS = 1_600
        private const val MIN_REPEAT_CHARS = 24
        private const val MAX_ENTRIES = 12
    }
}
