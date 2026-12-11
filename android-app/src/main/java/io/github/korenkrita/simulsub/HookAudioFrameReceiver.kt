package io.github.korenkrita.simulsub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicReference

/** Receives small PCM frames forwarded by the LSPosed target-process adapter. */
class HookAudioFrameReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!HookBroadcastSecurity.isTikTokSender(this, context)) return
        val pcm = intent.getByteArrayExtra(EXTRA_PCM) ?: return
        val timestamp = intent.getLongExtra(EXTRA_CAPTURE_TIMESTAMP_MS, -1L)
        if (timestamp < 0) return
        submitter.get()?.invoke(pcm, timestamp)
    }

    companion object {
        const val ACTION = "io.github.korenkrita.simulsub.action.HOOK_AUDIO_FRAME"
        const val EXTRA_PCM = "pcm16k_mono"
        const val EXTRA_CAPTURE_TIMESTAMP_MS = "capture_timestamp_ms"
        private val submitter = AtomicReference<((ByteArray, Long) -> Unit)?>(null)

        fun setSubmitter(value: ((ByteArray, Long) -> Unit)?) {
            submitter.set(value)
        }
    }
}
