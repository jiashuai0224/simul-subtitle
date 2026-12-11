package io.github.korenkrita.simulsub

/**
 * Reassembles Gemini Live's rolling interim snapshots and append-only final deltas.
 * Only exact normalized prefixes/overlaps are removed; fuzzy matching could erase
 * a correction or a genuinely repeated phrase.
 */
object LiveTranscriptText {
    fun merge(previous: String, next: String): String {
        val left = previous.trim()
        val right = next.trim()
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left

        val a = normalize(left)
        val b = normalize(right)
        if (a.isEmpty()) return join(left, right)
        if (b.isEmpty()) return left

        // The new value is a newer rolling snapshot, or an older snapshot arriving late.
        if (b.startsWith(a)) return right
        if (a.startsWith(b)) return left

        // Remove only a substantial exact suffix/prefix overlap.
        val limit = minOf(a.length, b.length)
        for (count in limit downTo MIN_OVERLAP_CHARS) {
            if (a.regionMatches(a.length - count, b, 0, count)) {
                val offset = offsetAfterNormalizedChars(right, count)
                val suffix = right.substring(offset).trimStart()
                return if (suffix.isEmpty()) left else join(left, suffix)
            }
        }
        return join(left, right)
    }

    fun isSentenceComplete(text: String): Boolean {
        val value = text.trimEnd().trimEnd('”', '’', '"', '\'', ')', ']', '}', '」', '』')
        return value.lastOrNull() in SENTENCE_ENDINGS
    }

    fun shouldFlush(text: String, maxChars: Int = MAX_PENDING_CHARS): Boolean =
        isSentenceComplete(text) || normalize(text).length >= maxChars

    private fun normalize(text: String): String =
        text.lowercase().filter { it.isLetterOrDigit() }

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

    private fun join(left: String, right: String): String {
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left
        val a = left.last()
        val b = right.first()
        if (a.isWhitespace() || b.isWhitespace()) return left + right
        val aScript = Character.UnicodeScript.of(a.code)
        val bScript = Character.UnicodeScript.of(b.code)
        val betweenWords = a.isLetterOrDigit() && b.isLetterOrDigit() &&
            (aScript in SPACED_SCRIPTS || bScript in SPACED_SCRIPTS)
        val afterLatinPunctuation = a in LATIN_TRAILING_PUNCTUATION &&
            b.isLetterOrDigit() && bScript in SPACED_SCRIPTS
        return left + (if (betweenWords || afterLatinPunctuation) " " else "") + right
    }

    private val SPACED_SCRIPTS = setOf(
        Character.UnicodeScript.LATIN,
        Character.UnicodeScript.CYRILLIC,
        Character.UnicodeScript.GREEK,
    )
    private val SENTENCE_ENDINGS = setOf('.', '?', '!', '。', '？', '！', '…')
    private val LATIN_TRAILING_PUNCTUATION = setOf(',', ';', ':', '.', '?', '!', '…')
    private const val MIN_OVERLAP_CHARS = 4
    const val MAX_PENDING_CHARS = 72
}
