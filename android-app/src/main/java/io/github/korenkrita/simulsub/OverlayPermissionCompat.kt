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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        if (Settings.canDrawOverlays(context)) return true
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                Process.myUid(),
                context.packageName,
            )
            val allowed = mode == AppOpsManager.MODE_ALLOWED
            Log.i(TAG, "Overlay AppOp fallback mode=$mode allowed=$allowed")
            allowed
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to verify overlay AppOp", error)
            false
        }
    }
}
