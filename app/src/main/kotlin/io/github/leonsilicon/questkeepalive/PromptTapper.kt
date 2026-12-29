package io.github.leonsilicon.questkeepalive

import android.accessibilityservice.AccessibilityService
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Optional, off by default: presses **Allow** on Horizon OS's "Allow wireless debugging on this network?" prompt,
 * which Horizon shows after every restart because it forgets allowed networks.
 *
 * Horizon does not expose that prompt's contents to accessibility (its window has no root node), so this service
 * cannot read it. It moves the prompt's focus to Allow with arrow keys and presses it, only when all of these hold:
 * - a run is waiting for wireless debugging ([armed]), which it turned on itself;
 * - the last activity `com.oculus.os.vrusb` resumed is `WifiDebuggingAlertActivity`, read from usage stats (never
 *   "Allow USB debugging?", which lives in the same app). Horizon sends no accessibility events for these prompts,
 *   so usage stats are the only place that names the activity; the GET_USAGE_STATS app op is allowed at setup;
 * - that app's window has the focus, so the keys go to it.
 *
 * It must never use gestures. A service that can perform them makes Android send all input through its accessibility
 * input filter while the service is on, and Horizon OS's clicks (such as the volume button's) then stop working
 * everywhere. Key presses through [performGlobalAction] need no such capability.
 *
 * It presses Allow (this network, this time), not "Always allow": Horizon forgets that anyway.
 *
 * The trade-off: wireless debugging then turns on in whatever Wi-Fi network the headset joins, public ones included.
 * adbd still accepts only keys the wearer allowed before, over TLS.
 */
class PromptTapper : AccessibilityService() {
    override fun onServiceConnected() {
        initLog(this)
        // Android keeps the list of windows until a "windows changed" event, which names no package, so this service's
        // package filter drops it: the prompt would keep the focus, or lack it, as when the list was first read.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setCacheEnabled(false)
        instance = this
        logInfo("prompt tapper: on")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Press Allow if the wireless debugging prompt has the focus; true if the keys were sent. */
    fun pressAllow(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (!promptReady()) return false
        // The buttons are stacked: Allow, Cancel, Always allow on this network. The first arrow key gives a button the
        // focus, and going up further than there are buttons ends on Allow wherever it was.
        repeat(BUTTONS) {
            if (!performGlobalAction(GLOBAL_ACTION_DPAD_UP)) {
                logWarn("prompt tapper: Horizon OS refused an arrow key")
                return false
            }
            Thread.sleep(KEY_MS)
        }
        // The prompt may have been answered meanwhile, and the key would press something else.
        if (!promptReady()) return false
        val sent = performGlobalAction(GLOBAL_ACTION_DPAD_CENTER)
        logInfo("prompt tapper: pressing Allow: $sent")
        return sent
    }

    private fun promptReady() = wifiPromptShowing() && promptWindow()?.isFocused == true

    /** Whether the prompt is on screen while something else has the focus, so that no key would reach it. */
    private fun lacksFocus() = wifiPromptShowing() && promptWindow()?.isFocused == false

    /** Whether the prompt app's latest activity event is the wireless debugging prompt resuming. */
    private fun wifiPromptShowing(): Boolean {
        val usage = getSystemService(UsageStatsManager::class.java) ?: return false
        val now = System.currentTimeMillis()
        val events = runCatching { usage.queryEvents(now - USAGE_WINDOW_MS, now) }.getOrNull() ?: return false
        val event = UsageEvents.Event()
        var latest: Pair<Int, String?>? = null
        while (events.getNextEvent(event)) {
            if (event.packageName == PROMPT_PACKAGE && event.eventType in ACTIVITY_EVENTS) {
                latest = event.eventType to event.className
            }
        }
        return latest == (UsageEvents.Event.ACTIVITY_RESUMED to PROMPT_ACTIVITY)
    }

    /** The prompt app's window, if accessibility lists it on any display. */
    private fun promptWindow(): AccessibilityWindowInfo? {
        val all = runCatching { windowsOnAllDisplays }.getOrNull() ?: return null
        val label = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(PROMPT_PACKAGE, 0)).toString()
        }.getOrDefault(PROMPT_LABEL)
        return (0 until all.size()).flatMap { all.valueAt(it) }
            .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.title?.toString() == label }
    }

    companion object {
        private const val PROMPT_PACKAGE = "com.oculus.os.vrusb"
        private const val PROMPT_ACTIVITY = "com.oculus.os.vrusb.WifiDebuggingAlertActivity"
        private const val PROMPT_LABEL = "VrUsb"
        private const val BUTTONS = 3
        private const val KEY_MS = 100L
        private const val USAGE_WINDOW_MS = 6 * 60 * 60_000L
        private val ACTIVITY_EVENTS = setOf(
            UsageEvents.Event.ACTIVITY_RESUMED,
            UsageEvents.Event.ACTIVITY_PAUSED,
            UsageEvents.Event.ACTIVITY_STOPPED,
        )

        @Volatile private var instance: PromptTapper? = null

        /** Press Allow if the service is on and the prompt is showing; false otherwise. Not for the main thread. */
        fun pressAllow(): Boolean = instance?.pressAllow() ?: false

        /** Whether the service is on and the prompt is showing without the focus. */
        fun lacksFocus(): Boolean = instance?.lacksFocus() ?: false

        private fun component(context: Context) = ComponentName(context, PromptTapper::class.java).flattenToString()

        private fun enabledServices(context: Context) =
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').filter { it.isNotBlank() }

        /** Whether the service is switched on in the accessibility settings. */
        fun isEnabled(context: Context) = component(context) in enabledServices(context)

        /** Switch the service on or off (WRITE_SECURE_SETTINGS), leaving other accessibility services as they are. */
        fun setEnabled(context: Context, enabled: Boolean): Boolean = runCatching {
            val me = component(context)
            val next = enabledServices(context).filter { it != me } + listOfNotNull(me.takeIf { enabled })
            val resolver = context.contentResolver
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":"))
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, if (next.isEmpty()) 0 else 1)
            logInfo("prompt tapper: switched ${if (enabled) "on" else "off"}")
            true
        }.getOrElse {
            logWarn("prompt tapper: could not switch it ${if (enabled) "on" else "off"}: $it")
            false
        }
    }
}
