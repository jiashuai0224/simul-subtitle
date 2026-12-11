package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInterimSegmenterTest {
    @Test
    fun aStableSentenceBoundaryIsCommittedWithoutWaitingForTheTimeLimit() {
        val segmenter = LiveInterimSegmenter()
        val first = "主播这句话已经说完。"
        assertNull(segmenter.offer(first, 1_000L))

        val cut = segmenter.offer(first + "后面还有新的内容", 1_000L)
        assertEquals(first, cut?.text)
        assertEquals("后面还有新的内容", cut?.remainder)

        segmenter.commit(cut!!.text)
        assertEquals("后面还有新的内容继续", segmenter.stripCommitted(first + "后面还有新的内容继续"))
    }

    @Test
    fun continuousSpeechCutsAStablePrefixAfterThreeSeconds() {
        val segmenter = LiveInterimSegmenter()
        val first = "这是一段连续说话的主播内容需要及时切分翻译不要一直等到主播停下来"
        assertNull(segmenter.offer(first, 2_900L))

        val cut = segmenter.offer(first + "后面又继续说了一些新的内容", 3_000L)
        assertTrue(cut?.text.orEmpty().length in 25..30)
        assertTrue(cut?.remainder.orEmpty().isNotEmpty())
    }

    @Test
    fun fiveSecondFallbackCommitsEvenAStableShortTail() {
        val segmenter = LiveInterimSegmenter()
        assertNull(segmenter.offer("短句", 4_900L))

        val cut = segmenter.offer("短句", 5_000L)
        assertEquals("短句", cut?.text)
        assertEquals("", cut?.remainder)
    }

    @Test
    fun changedWordsAreNotCommittedUntilTheyBecomeStable() {
        val segmenter = LiveInterimSegmenter()
        assertNull(segmenter.offer("这是旧的识别结果还没有稳定", 3_500L))
        assertNull(segmenter.offer("这是新的识别结果还没有稳定", 3_500L))
    }

    @Test
    fun aRegressiveShorterHypothesisIsNotCommittedImmediately() {
        val segmenter = LiveInterimSegmenter()
        val full = "主播连续说话时已经识别出的稳定文本后面还有更多内容"
        val shorter = full.take(20)

        assertNull(segmenter.offer(full, 5_000L))
        assertNull(segmenter.offer(shorter, 5_000L))
        assertEquals(shorter, segmenter.offer(shorter, 5_000L)?.text)
    }

    @Test
    fun aShortRepeatedFinalIsDroppedButARepeatedInterimCanBeNewSpeech() {
        val segmenter = LiveInterimSegmenter()
        segmenter.commit("主播已经说过的完整片段")

        assertEquals("", segmenter.stripRepeatedFinal("主播已经"))
        assertEquals("新的内容", segmenter.stripRepeatedFinal("主播已经说过的完整片段新的内容"))
        assertEquals("主播再次说话", segmenter.stripCommitted("主播再次说话"))
    }

    @Test
    fun aCumulativeFinalAfterMultipleInterimCommitsStripsTheEntireCommittedPrefix() {
        val segmenter = LiveInterimSegmenter()
        val first = "All right you guys kicking it off"
        val second = "with some iPad fifth gen"
        val third = "do you have that little sheet"
        segmenter.commit(first)
        segmenter.commit(second)
        segmenter.commit(third)

        assertEquals("never that piece of paper", segmenter.stripRepeatedFinal(
            "$first $second $third never that piece of paper"))
    }

    @Test
    fun aFinalDeltaThatRepeatsOnlyTheCommittedTailDropsTheOverlap() {
        val segmenter = LiveInterimSegmenter()
        segmenter.commit("前面已经确认的内容全然増えてなかった")

        assertEquals("然后继续说", segmenter.stripRepeatedFinal("全然増えてなかった然后继续说"))
        // Short overlaps are retained: a short repeated word can be intentional speech.
        assertEquals("好", segmenter.stripRepeatedFinal("好"))
    }

    @Test
    fun resetStartsANewIndependentTurn() {
        val segmenter = LiveInterimSegmenter()
        val first = "这是一个已经完整识别的句子。"
        segmenter.offer(first, 1_000L)
        val cut = segmenter.offer(first + "更多内容", 1_000L)!!
        segmenter.commit(cut.text)
        segmenter.reset()
        assertEquals("这是一个已经完整识别的句子。", segmenter.stripCommitted(first))
    }
}
