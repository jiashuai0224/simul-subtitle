package io.github.korenkrita.simulsub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Validates TikTok lifecycle hook events and forwards room identity to the new session controller. */
class TikTokRoomEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION) return
        if (!HookBroadcastSecurity.isTikTokSender(this)) {
            Log.w(TAG, "Rejected TikTok lifecycle broadcast: sender package mismatch")
            return
        }
        val owner = intent.getStringExtra("owner").orEmpty()
        val method = intent.getStringExtra("method").orEmpty()
        val type = intent.getStringExtra("type").orEmpty()
        if (owner !in ALLOWED_OWNERS || method !in ALLOWED_METHODS) {
            Log.w(TAG, "Ignored lifecycle hook owner=$owner method=$method")
            return
        }
        val active = when (type) {
            "LIVE_FRAGMENT_VISIBLE" -> true
            "LIVE_FRAGMENT_HIDDEN" -> false
            else -> return
        }

        val prefs = context.getSharedPreferences("media_identity", Context.MODE_PRIVATE)
        val now = intent.getLongExtra("time", System.currentTimeMillis())
        val forceNewRoom = active && intent.getBooleanExtra("force_new_room", false)
        var epoch = prefs.getLong(PREF_HOOK_ROOM_EPOCH, 0L)
        val lastForcedAt = prefs.getLong(PREF_HOOK_FORCE_TIME, 0L)
        val wasActive = prefs.getBoolean(PREF_HOOK_ACTIVE, false)
        if (epoch == 0L) epoch = 1L
        if (forceNewRoom && (!wasActive || now - lastForcedAt > FORCE_EVENT_DEDUP_MS)) {
            epoch += 1L
        }
        val roomId = "room-$epoch"
        prefs.edit()
            .putLong(PREF_HOOK_ROOM_EPOCH, epoch)
            .putLong(PREF_HOOK_FORCE_TIME, if (forceNewRoom) now else lastForcedAt)
            .putBoolean(PREF_HOOK_ACTIVE, active)
            .putString(PREF_HOOK_ROOM_ID, roomId)
            .putLong(PREF_HOOK_EVENT_TIME, now)
            .apply()

        // Persist state even if SimulSub is not running. The service reads it when started later.
        Log.i(TAG, "Accepted TikTok lifecycle event type=$type owner=$owner method=$method room=$roomId")
        if (!SubtitleForegroundService.running) {
            Log.i(TAG, "Persisted TikTok lifecycle state; service is not running")
            return
        }
        val service = Intent(context, SubtitleForegroundService::class.java)
            .setAction(SubtitleForegroundService.ACTION_HOOK_MEDIA_CHANGED)
            .putExtra(EXTRA_PACKAGE_NAME, TIKTOK_PACKAGE)
            .putExtra(EXTRA_ROOM_ID, roomId)
            .putExtra(EXTRA_ACTIVE, active)
        runCatching { context.startService(service) }
    }

    companion object {
        private const val TAG = "SimulSubRoomEvent"
        private const val ACTION = "io.github.korenkrita.simulsub.action.TIKTOK_ROOM_EVENT"
        const val EXTRA_PACKAGE_NAME = "hook_package_name"
        const val EXTRA_ROOM_ID = "hook_room_id"
        const val EXTRA_ACTIVE = "hook_media_active"
        private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"
        private const val PREF_HOOK_ACTIVE = "hookLiveActive"
        private const val PREF_HOOK_ROOM_ID = "hookRoomId"
        private const val PREF_HOOK_ROOM_EPOCH = "hookRoomEpoch"
        private const val PREF_HOOK_FORCE_TIME = "hookLastForceAt"
        private const val PREF_HOOK_EVENT_TIME = "hookLiveEventAt"
        private const val FORCE_EVENT_DEDUP_MS = 2_000L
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
