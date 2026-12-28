package com.nuanke.focus.monitor

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit

/** Special access is granted by the user in Settings. It is independent of the guard switch. */
internal data class GuardAccess(val usage: Boolean, val overlay: Boolean) {
    val granted get() = usage && overlay

    companion object {
        @Suppress("DEPRECATION")
        fun read(context: Context): GuardAccess {
            val usage = runCatching {
                val manager = context.getSystemService(AppOpsManager::class.java)
                val uid = context.applicationInfo.uid
                val op = AppOpsManager.OPSTR_GET_USAGE_STATS
                val mode = if (Build.VERSION.SDK_INT >= 29) {
                    manager.unsafeCheckOpNoThrow(op, uid, context.packageName)
                } else {
                    manager.checkOpNoThrow(op, uid, context.packageName)
                }
                mode == AppOpsManager.MODE_ALLOWED
            }.getOrDefault(false)
            return GuardAccess(usage, runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false))
        }

        private fun settings(context: Context) =
            context.getSharedPreferences("nuanke_guard", Context.MODE_PRIVATE)

        fun requested(context: Context) = settings(context).getBoolean("enabled", false)

        fun showTimer(context: Context) = settings(context).getBoolean("show_timer", false)

        fun setShowTimer(context: Context, enabled: Boolean) {
            settings(context).edit { putBoolean("show_timer", enabled) }
        }

        fun remember(context: Context, enabled: Boolean) {
            settings(context).edit { putBoolean("enabled", enabled) }
        }
    }
}
