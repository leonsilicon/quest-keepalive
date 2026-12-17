package io.github.leonsilicon.questkeepalive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Optional, off by default: presses **Allow** on Horizon OS's "Allow wireless debugging on this network?" prompt,
 * which Horizon shows after every restart because it forgets allowed networks.
 *
 * Horizon does not expose that prompt's contents to accessibility (its window has no root node), so this service
 * cannot read it. It taps the Allow button by position instead, and only when all of these hold:
 * - a run is waiting for wireless debugging ([armed]), which it turned on itself;
 * - the last activity `com.oculus.os.vrusb` resumed is `WifiDebuggingAlertActivity`, read from usage stats (never
 *   "Allow USB debugging?", which lives in the same app). Horizon sends no accessibility events for these prompts,
 *   so usage stats are the only place that names the activity; the GET_USAGE_STATS app op is allowed at setup;
 * - that app's window is on screen; its bounds place the button.
 *
 * It presses Allow (this network, this time), not "Always allow": Horizon forgets that anyway.
 *
 * The trade-off: wireless debugging then turns on in whatever Wi-Fi network the headset joins, public ones included.
 * adbd still accepts only keys the wearer allowed before, over TLS.
 */
class PromptTapper : AccessibilityService() {
    override fun onServiceConnected() {
        initLog(this)
        instance = this
        logInfo("prompt tapper: on")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Tap Allow if the wireless debugging prompt is the window on screen; true if a tap was sent. */
    fun tapAllow(): Boolean {
        if (!wifiPromptShowing()) return false
        val window = promptWindow() ?: return false
        val bounds = Rect().also { window.getBoundsInScreen(it) }
        if (bounds.isEmpty) return false
        // The prompt is an AlertDialog laid out in an 800x560 window, buttons stacked: Allow, Don't allow,
        // Always allow on this network. Allow's centre is at (400, 362) in that layout; scale to the actual bounds.
        val x = bounds.left + bounds.width() * ALLOW_X / LAYOUT_WIDTH
        val y = bounds.top + bounds.height() * ALLOW_Y / LAYOUT_HEIGHT
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, TAP_MS))
            .setDisplayId(window.displayId)
            .build()
        val sent = dispatchGesture(gesture, null, null)
        logInfo("prompt tapper: tapping Allow at (${x.toInt()}, ${y.toInt()}) on display ${window.displayId}: $sent")
        return sent
    }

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
        private const val LAYOUT_WIDTH = 800f
        private const val LAYOUT_HEIGHT = 560f
        private const val ALLOW_X = 400f
        private const val ALLOW_Y = 362f
        private const val TAP_MS = 60L
        private const val USAGE_WINDOW_MS = 6 * 60 * 60_000L
        private val ACTIVITY_EVENTS = setOf(
            UsageEvents.Event.ACTIVITY_RESUMED,
            UsageEvents.Event.ACTIVITY_PAUSED,
            UsageEvents.Event.ACTIVITY_STOPPED,
        )

        @Volatile private var instance: PromptTapper? = null

        /** Tap Allow if the service is on and the prompt is showing; false otherwise. */
        fun tapAllow(): Boolean = instance?.tapAllow() ?: false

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
