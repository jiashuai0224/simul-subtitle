package io.github.korenkrita.simulsub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Validates explicit lifecycle events from the companion LSPosed module before forwarding them. */
class TikTokRoomEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        val owner = intent.getStringExtra("owner").orEmpty()
        val method = intent.getStringExtra("method").orEmpty()
        val type = intent.getStringExtra("type").orEmpty()
        if (owner !in ALLOWED_OWNERS || method !in ALLOWED_METHODS) return
        val active = when (type) {
            "LIVE_FRAGMENT_VISIBLE" -> true
            "LIVE_FRAGMENT_HIDDEN" -> false
            else -> return
        }
        // Remember the last observed TikTok state so starting SimulSub while already inside a LIVE
        // room still selects the LIVE source; the receiver never starts capture or requests projection.
        context.getSharedPreferences("jpsub", Context.MODE_PRIVATE).edit()
            .putBoolean("hookLiveActive", active)
            .putLong("hookLiveEventAt", System.currentTimeMillis())
            .apply()
        // Do not start a non-foreground capture service when SimulSub is not active.
        if (!CaptionService.running) return
        val service = Intent(context, CaptionService::class.java)
            .setAction(CaptionService.ACTION_ROOM_EVENT)
            .putExtra(CaptionService.EXTRA_ROOM_ACTIVE, active)
            .putExtra(CaptionService.EXTRA_FORCE_NEW_ROOM, active && intent.getBooleanExtra("force_new_room", false))
        runCatching { context.startService(service) }
    }

    companion object {
        private const val ACTION = "io.github.korenkrita.simulsub.action.TIKTOK_ROOM_EVENT"
        private val ALLOWED_OWNERS = setOf(
            "com.ss.android.ugc.aweme.live.LivePlayActivity",
            "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment",
            "com.bytedance.android.livesdk.LiveRoomFragment",
        )
        private val ALLOWED_METHODS = setOf(
            "activityResume", "activityPause", "onResume", "onPause", "onReveal", "onConceal",
            "startRoom", "endRoom", "enterRoom", "onRoomEnter", "onRoomStart", "onRoomChanged",
        )
    }
}
