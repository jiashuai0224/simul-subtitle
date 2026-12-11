package io.github.korenkrita.simulsub

/**
 * Coalesces consecutive confirmed transcription deltas within one Gemini speech turn.
 * Gemini may send several small input-transcription deltas before turnComplete. Translating each
 * delta independently loses sentence context. A sentence-ending mark flushes immediately;
 * otherwise the caller flushes at turnComplete.
 */
class LiveFinalBatcher {
    private var pending = ""

    @Synchronized
    fun append(delta: String): String? {
        val value = delta.trim()
        if (value.isEmpty()) return null
        pending = join(pending, value)
        return if (endsSentence(pending)) drain() else null
    }

    @Synchronized
    fun flush(): String? = drain()

    @Synchronized
    fun reset() { pending = "" }

    private fun drain(): String? {
        val value = pending.trim().takeIf { it.isNotEmpty() }
        pending = ""
        return value
    }

    private fun endsSentence(value: String): Boolean {
        val end = value.indexOfLast { !it.isWhitespace() }
        return end >= 0 && value[end] in ".!?。！？"
    }

    private fun join(previous: String, next: String): String {
        if (previous.isEmpty()) return next
        if (next.isEmpty()) return previous
        fun latinOrDigit(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
        val separator = if (latinOrDigit(previous.last()) && latinOrDigit(next.first())) " " else ""
        return previous + separator + next
    }
}
