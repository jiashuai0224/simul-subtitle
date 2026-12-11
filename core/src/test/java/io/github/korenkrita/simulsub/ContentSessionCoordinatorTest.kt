package io.github.korenkrita.simulsub

import org.junit.Assert.*
import org.junit.Test

class ContentSessionCoordinatorTest {
    private val live = ContentIdentity("com.ss.android.ugc.aweme", "live")
    private val videoA = ContentIdentity("com.google.android.youtube", "video-A")
    private val videoB = ContentIdentity("com.google.android.youtube", "video-B")

    @Test fun sameContentPauseResumeDoesNotCreateNewGeneration() {
        val c = ContentSessionCoordinator()
        val first = c.activate(ContentMode.VIDEO_MANUAL, videoA)!!
        assertNull(c.activate(ContentMode.VIDEO_MANUAL, videoA))
        assertEquals(first.current.generation, c.current().generation)
        assertTrue(c.isCurrent(first.current.generation))
    }

    @Test fun switchingVideoClearsGenerationAndInvalidatesOldWork() {
        val c = ContentSessionCoordinator()
        val a = c.activate(ContentMode.VIDEO_AUTO, videoA)!!
        val b = c.activate(ContentMode.VIDEO_AUTO, videoB)!!
        assertEquals(a.current.generation + 1L, b.current.generation)
        assertFalse(c.isCurrent(a.current.generation))
        assertTrue(c.isCurrent(b.current.generation))
    }

    @Test fun switchingBetweenSourcesAlwaysCreatesFreshSession() {
        val c = ContentSessionCoordinator()
        val a = c.activate(ContentMode.LIVE, live)!!
        val b = c.activate(ContentMode.VIDEO_MANUAL, videoA)!!
        val d = c.activate(ContentMode.VIDEO_AUTO, videoA)!!
        assertEquals(a.current.generation + 1L, b.current.generation)
        assertEquals(b.current.generation + 1L, d.current.generation)
    }

    @Test fun explicitRestartOfSameContentCreatesFreshSession() {
        val c = ContentSessionCoordinator()
        val a = c.activate(ContentMode.LIVE, live)!!
        val b = c.activate(ContentMode.LIVE, live, forceNew = true)!!
        assertEquals(a.current.generation + 1L, b.current.generation)
    }

    @Test fun deactivateOnlyAffectsExpectedSource() {
        val c = ContentSessionCoordinator()
        val a = c.activate(ContentMode.LIVE, live)!!
        assertNull(c.deactivate(ContentMode.VIDEO_AUTO))
        val end = c.deactivate(ContentMode.LIVE)!!
        assertEquals(a.current.generation + 1L, end.current.generation)
        assertFalse(c.isCurrent(a.current.generation))
        assertNull(c.deactivate())
    }
}
