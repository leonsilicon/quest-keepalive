package io.github.leonsilicon.questkeepalive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the keepalive off the main thread as a foreground service, so it may run at boot and keep running. With
 * "Re-apply when the headset wakes" on, it stays and re-sends the awake commands whenever the display turns on.
 */
class KeepaliveService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val wakeRunQueued = AtomicBoolean(false)
    private var screenOn: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        initLog(this)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Keepalive", NotificationManager.IMPORTANCE_LOW),
        )
        startForeground(NOTIFICATION, notification("Starting"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val reason = intent?.getStringExtra(EXTRA_REASON) ?: "restarted"
        val authorizeSeconds = intent?.getIntExtra(EXTRA_AUTHORIZE_SECONDS, 0) ?: 0
        val forceTls = intent?.getBooleanExtra(EXTRA_FORCE_TLS, false) ?: false
        val prefs = Prefs(this)
        if (intent?.getBooleanExtra(EXTRA_WITHOUT_ADB, false) == true) {
            // Only what the app can do itself (from a computer: --ez without_adb true), e.g. to test it.
            executor.execute { runCatching { Keeper(this).applyWithoutAdb(reason) } }
            return START_NOT_STICKY
        }
        executor.execute {
            val report = runCatching { Keeper(this, ::notify).run(reason, authorizeSeconds, forceTls) }
                .onFailure { logWarn("run ($reason) crashed: $it") }
                .getOrNull()
            val text = report?.let { Keeper.summary(it) } ?: "failed"
            notify(text)
            if (!prefs.watchWake) stopSelf()
        }
        if (prefs.watchWake) watchScreenOn() else unwatchScreenOn()
        return if (prefs.watchWake) START_STICKY else START_NOT_STICKY
    }

    /** Horizon OS clears the proximity override in some cases; re-send it when the display turns back on. */
    private fun watchScreenOn() {
        if (screenOn != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val prefs = Prefs(context)
                if (!prefs.awake && !prefs.adbTcp) return
                if (!wakeRunQueued.compareAndSet(false, true)) return
                logInfo("display turned on: re-applying")
                executor.execute {
                    wakeRunQueued.set(false)
                    runCatching { notify(Keeper.summary(Keeper(context, ::notify).run("wake", 0))) }
                }
            }
        }
        registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON))
        screenOn = receiver
    }

    private fun unwatchScreenOn() {
        screenOn?.let { unregisterReceiver(it) }
        screenOn = null
    }

    override fun onDestroy() {
        unwatchScreenOn()
        executor.shutdown()
        super.onDestroy()
    }

    private fun notify(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(text))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "keepalive"
        private const val NOTIFICATION = 1
        private const val EXTRA_REASON = "reason"
        private const val EXTRA_AUTHORIZE_SECONDS = "authorize_seconds"
        private const val EXTRA_FORCE_TLS = "force_tls"
        private const val EXTRA_WITHOUT_ADB = "without_adb"

        /** Returns false when Android refuses to start the service (logged). */
        fun start(context: Context, reason: String, authorizeSeconds: Int, forceTls: Boolean = false): Boolean {
            val intent = Intent(context, KeepaliveService::class.java)
                .putExtra(EXTRA_REASON, reason)
                .putExtra(EXTRA_AUTHORIZE_SECONDS, authorizeSeconds)
                .putExtra(EXTRA_FORCE_TLS, forceTls)
            return runCatching { context.startForegroundService(intent) }
                .onFailure { logWarn("cannot start the service ($reason): $it") }
                .isSuccess
        }
    }
}
