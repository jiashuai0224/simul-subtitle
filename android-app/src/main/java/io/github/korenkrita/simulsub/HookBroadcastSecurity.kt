package io.github.korenkrita.simulsub

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Build

internal object HookBroadcastSecurity {
    private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"

    fun isTikTokSender(receiver: BroadcastReceiver, context: Context): Boolean {
        val uid = if (Build.VERSION.SDK_INT >= 34) receiver.sentFromUid else receiver.sendingUid
        if (uid < 0) return false
        return context.packageManager.getPackagesForUid(uid)?.contains(TIKTOK_PACKAGE) == true
    }
}
