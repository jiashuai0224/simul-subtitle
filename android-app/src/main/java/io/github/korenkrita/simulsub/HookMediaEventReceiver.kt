package io.github.korenkrita.simulsub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives LIVE room identity changes from the target-process LSPosed adapter. */
class HookMediaEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        val roomId = intent.getStringExtra(EXTRA_ROOM_ID).orEmpty()
        val active = intent.getBooleanExtra(EXTRA_ACTIVE, true)
        if (packageName.isBlank()) return
        val serviceIntent = Intent(context, SubtitleForegroundService::class.java)
            .setAction(SubtitleForegroundService.ACTION_HOOK_MEDIA_CHANGED)
            .putExtra(EXTRA_PACKAGE_NAME, packageName)
            .putExtra(EXTRA_ROOM_ID, roomId)
            .putExtra(EXTRA_ACTIVE, active)
        runCatching { context.startService(serviceIntent) }
    }

    companion object {
        const val ACTION = "io.github.korenkrita.simulsub.action.HOOK_MEDIA_CHANGED"
        const val EXTRA_PACKAGE_NAME = "hook_package_name"
        const val EXTRA_ROOM_ID = "hook_room_id"
        const val EXTRA_ACTIVE = "hook_media_active"
    }
}
