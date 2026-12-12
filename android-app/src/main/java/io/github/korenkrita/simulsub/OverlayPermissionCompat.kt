package io.github.korenkrita.simulsub

import android.content.Context
import android.provider.Settings
import android.app.AppOpsManager
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * Single source of truth for overlay permission checks.
 * Some MIUI builds report Settings.canDrawOverlays inconsistently while AppOps already grants it.
 */
object OverlayPermissionCompat {
    private const val TAG = "SimulSubOverlay"

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Log.i(TAG, "Overlay permission check: pre-M platform, allowed=true sdk=${Build.VERSION.SDK_INT}")
            return true
        }
        val settingsAllowed = runCatching { Settings.canDrawOverlays(context) }
            .onFailure { Log.w(TAG, "Settings.canDrawOverlays threw", it) }
            .getOrDefault(false)
        Log.i(TAG, "Overlay permission check package=${context.packageName} uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} settingsCanDrawOverlays=$settingsAllowed")
        if (settingsAllowed) return true
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                Process.myUid(),
                context.packageName,
            )
            val allowed = mode == AppOpsManager.MODE_ALLOWED
            val modeName = when (mode) {
                AppOpsManager.MODE_ALLOWED -> "allowed"
                AppOpsManager.MODE_IGNORED -> "ignored"
                AppOpsManager.MODE_ERRORED -> "errored"
                AppOpsManager.MODE_DEFAULT -> "default"
                else -> "unknown"
            }
            Log.i(TAG, "Overlay AppOp result package=${context.packageName} uid=${Process.myUid()} op=SYSTEM_ALERT_WINDOW mode=$mode($modeName) allowed=$allowed")
            allowed
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to verify overlay AppOp", error)
            false
        }
    }
}
