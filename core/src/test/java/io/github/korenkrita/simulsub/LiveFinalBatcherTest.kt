package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveFinalBatcherTest {
    @Test
    fun consecutiveEnglishDeltasAreCombinedUntilSentenceEnd() {
        val batcher = LiveFinalBatcher()
        assertNull(batcher.append("China president lands"))
        assertNull(batcher.append("in New York"))
        assertEquals("China president lands in New York.", batcher.append("."))
        assertNull(batcher.flush())
    }

    @Test
    fun turnEndFlushesAnUnpunctuatedPhrase() {
        val batcher = LiveFinalBatcher()
        assertNull(batcher.append("the three subway"))
        assertNull(batcher.append("suspects be taken"))
        assertEquals("the three subway suspects be taken", batcher.flush())
    }

    @Test
    fun japaneseDeltasDoNotGainArtificialSpaces() {
        val batcher = LiveFinalBatcher()
        assertNull(batcher.append("今日は"))
        assertNull(batcher.append("いい天気です"))
        assertEquals("今日はいい天気です", batcher.flush())
    }

    @Test
    fun resetDiscardsOnlyUnflushedText() {
        val batcher = LiveFinalBatcher()
        assertNull(batcher.append("unfinished phrase"))
        batcher.reset()
        assertNull(batcher.flush())
        assertEquals("new turn", batcher.append("new turn") ?: batcher.flush())
    }
}
