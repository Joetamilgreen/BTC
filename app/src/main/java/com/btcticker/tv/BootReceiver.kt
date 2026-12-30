package com.btcticker.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.os.UserManagerCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val settings = TickerPrefs.load(context)
        if (!settings.autoStart) {
            Log.d(TAG, "Auto-start on boot disabled; skipping ($action)")
            return
        }

        // During LOCKED_BOOT_COMPLETED before credential unlock, defer service launch
        // until BOOT_COMPLETED / USER_UNLOCKED so we never touch locked user resources.
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            !UserManagerCompat.isUserUnlocked(context)
        ) {
            Log.i(TAG, "Device locked on LOCKED_BOOT_COMPLETED; deferring overlay until unlock")
            return
        }

        if (!TickerPrefs.canDrawOverlays(context)) {
            Log.w(TAG, "Overlay permission missing on boot; cannot auto-start service")
            return
        }

        if (!settings.enabled) {
            TickerPrefs.update(context) { it.copy(enabled = true) }
        }

        Log.i(TAG, "Auto-starting TickerOverlayService on $action")
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TickerOverlayService::class.java)
            )
        }.onFailure {
            Log.e(TAG, "Failed to start TickerOverlayService on boot", it)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
