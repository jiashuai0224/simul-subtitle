package io.github.korenkrita.simulsub.audiocapture

import io.github.korenkrita.simulsub.domain.PcmAudioFrame
import org.junit.Assert.*
import org.junit.Test

class HookAudioCaptureAdapterTest {
    private class Listener : PlaybackCaptureListener {
        val frames = mutableListOf<PcmAudioFrame>()
        val errors = mutableListOf<String>()
        override fun onFrame(frame: PcmAudioFrame) { frames += frame }
        override fun onCaptureError(message: String, cause: Throwable?) { errors += message }
    }

    @Test fun doesNotDeliverAudioUntilAValidMediaSessionAcceptsIt() {
        val source = HookAudioCaptureAdapter()
        val listener = Listener()
        source.start(listener)
        assertFalse(source.submitFrame(byteArrayOf(1, 2), 100))
        assertTrue(listener.frames.isEmpty())
        source.setAcceptingAudio(true)
        assertTrue(source.submitFrame(byteArrayOf(3, 4), 200))
        assertEquals(1, listener.frames.size)
        assertEquals(200L, source.latestCaptureTimestampMs())
        source.close()
    }

    @Test fun invalidPcmFrameIsRejectedAndReported() {
        val source = HookAudioCaptureAdapter()
        val listener = Listener()
        source.start(listener)
        source.setAcceptingAudio(true)
        assertFalse(source.submitFrame(byteArrayOf(1), 100))
        assertEquals(1, listener.errors.size)
        assertTrue(listener.frames.isEmpty())
        source.close()
    }

    @Test fun closeStopsFurtherFrameDelivery() {
        val source = HookAudioCaptureAdapter()
        val listener = Listener()
        source.start(listener)
        source.setAcceptingAudio(true)
        source.close()
        assertFalse(source.submitFrame(byteArrayOf(1, 2), 200))
        assertTrue(listener.frames.isEmpty())
    }
}
