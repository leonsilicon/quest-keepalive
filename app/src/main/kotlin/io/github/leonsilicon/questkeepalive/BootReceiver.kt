package io.github.leonsilicon.questkeepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts a run when the headset has started, and after the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        initLog(context)
        logInfo("received ${intent.action}")
        if (!Prefs(context).runAtBoot) {
            logInfo("run at boot is off")
            return
        }
        val reason = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> Keeper.REASON_BOOT
            Intent.ACTION_MY_PACKAGE_REPLACED -> "updated"
            else -> return
        }
        KeepaliveService.start(context, reason, authorizeSeconds = 0)
    }
}
