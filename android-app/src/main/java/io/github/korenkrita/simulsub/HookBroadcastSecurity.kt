package io.github.korenkrita.simulsub

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Build

internal object HookBroadcastSecurity {
    private const val TIKTOK_PACKAGE = "com.zhiliaoapp.musically"

    @Suppress("NewApi")
    fun isTikTokSender(receiver: BroadcastReceiver, context: Context): Boolean {
        // Android 14+ exposes the originating package for ordinary broadcasts.
        // Older releases do not expose sender identity; payload owner/method allowlists still apply.
        if (Build.VERSION.SDK_INT >= 34) {
            return receiver.getSentFromPackage() == TIKTOK_PACKAGE
        }
        return true
    }
}
