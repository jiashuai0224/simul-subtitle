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

    /**
     * Split a long confirmed transcript into readable translation units. Prefer sentence
     * boundaries, then clause punctuation, then whitespace; never fuzzy-delete text.
     */
    fun splitLongFinal(text: String, maxChars: Int = MAX_PENDING_CHARS): List<String> {
        val value = text.trim()
        if (value.isEmpty()) return emptyList()
        if (normalize(value).length <= maxChars) return listOf(value)

        val result = ArrayList<String>()
        var start = 0
        val minPart = maxOf(12, maxChars / 3)
        while (start < value.length) {
            if (value.length - start <= maxChars) {
                value.substring(start).trim().takeIf { it.isNotEmpty() }?.let(result::add)
                break
            }
            val limit = minOf(value.length, start + maxChars)
            var cut = lastBoundary(value, start, limit, SENTENCE_ENDINGS, start + minPart)
            if (cut < 0) cut = lastBoundary(value, start, limit, CLAUSE_ENDINGS, start + minPart)
            if (cut < 0) {
                var whitespace = limit
                while (whitespace > start && !value[whitespace - 1].isWhitespace()) whitespace--
                cut = if (whitespace >= start + minPart) whitespace else limit
            }
            if (cut <= start) cut = limit
            value.substring(start, cut).trim().takeIf { it.isNotEmpty() }?.let(result::add)
            start = cut
            while (start < value.length && value[start].isWhitespace()) start++
        }
        return result
    }

    private fun lastBoundary(text: String, start: Int, limit: Int, endings: Set<Char>, minCut: Int): Int {
        var found = -1
        for (i in start until limit) {
            if (text[i] !in endings) continue
            var cut = i + 1
            while (cut < text.length && text[cut] in CLOSING_CHARS) cut++
            if (cut >= minCut) found = cut
        }
        return found
    }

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
    private val CLAUSE_ENDINGS = setOf(',', ';', ':', '，', '；', '：')
    private val CLOSING_CHARS = setOf('”', '’', '"', '\'', ')', ']', '}', '」', '』')
    private const val MIN_OVERLAP_CHARS = 4
    const val MAX_PENDING_CHARS = 72
}
