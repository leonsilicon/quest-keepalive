package io.github.leonsilicon.questkeepalive

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Optional, off by default: answers Horizon OS's "Allow wireless debugging on this network?" prompt, which Horizon
 * shows after every restart because it forgets allowed networks. It ticks "Always allow on this network" and presses
 * Allow, so a restart needs no tap in the headset.
 *
 * Narrow on purpose:
 * - It only receives events from `com.oculus.os.vrusb` (see res/xml/prompt_answerer.xml).
 * - It acts only while [armed], which [Keeper] sets while a run waits for that prompt.
 * - It acts only on a window showing that prompt's exact title, its "Always allow on this network" checkbox and its
 *   Allow button, read from `com.oculus.os.vrusb`'s own strings (`wifi_debugging_*`), so it matches in any language
 *   and never touches "Allow USB debugging?" or any other dialog.
 *
 * The trade-off: it allows wireless debugging on whatever Wi-Fi network the headset joins, public ones included.
 * adbd still accepts only keys the wearer allowed before, over TLS.
 *
 * Turned on and off with [setEnabled], which writes `enabled_accessibility_services` (WRITE_SECURE_SETTINGS), or by
 * the wearer in the headset's accessibility settings.
 */
class PromptAnswerer : AccessibilityService() {
    private lateinit var strings: PromptStrings
    private var warned = false

    override fun onServiceConnected() {
        initLog(this)
        strings = PromptStrings.load(this)
        instance = this
        logInfo("prompt answerer: on")
        scan()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName?.toString() == PROMPT_PACKAGE) scan()
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Look through the windows on every display for the prompt and answer it. */
    @Synchronized
    fun scan() {
        if (!armed) return
        val roots = runCatching {
            val all = windowsOnAllDisplays
            (0 until all.size()).flatMap { all.valueAt(it) }.mapNotNull { it.root }
        }.getOrDefault(emptyList()) + listOfNotNull(rootInActiveWindow)
        for (root in roots) {
            if (root.packageName?.toString() == PROMPT_PACKAGE && answer(root)) return
        }
    }

    /** Answer [root] if it is exactly the wireless debugging network prompt. */
    private fun answer(root: AccessibilityNodeInfo): Boolean {
        val nodes = flatten(root)
        if (nodes.none { label(it) == strings.title }) return false
        val always = nodes.firstOrNull { it.isCheckable && label(it) == strings.always }
        val allow = nodes.firstOrNull { !it.isCheckable && label(it) == strings.allow }
        if (always == null || allow == null) {
            if (!warned) logWarn("prompt answerer: the prompt is open but its checkbox or Allow button was not found")
            warned = true
            return false
        }
        if (!always.isChecked) logInfo("prompt answerer: ticking \"${strings.always}\": ${click(always)}")
        val pressed = click(allow)
        logInfo("prompt answerer: pressing \"${strings.allow}\": $pressed")
        if (pressed) armed = false
        return pressed
    }

    private fun label(node: AccessibilityNodeInfo) = (node.text ?: node.contentDescription)?.toString()?.trim()

    /** Click the node, or its nearest clickable ancestor. */
    private fun click(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            current = current.parent
        }
        return false
    }

    private fun flatten(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        val stack = ArrayDeque(listOf(root))
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            out += node
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        return out
    }

    /** The prompt's own texts, from `com.oculus.os.vrusb`, with the English ones as a fallback. */
    private class PromptStrings(val title: String, val always: String, val allow: String) {
        companion object {
            fun load(context: Context): PromptStrings {
                val res = runCatching { context.packageManager.getResourcesForApplication(PROMPT_PACKAGE) }.getOrNull()
                fun string(name: String, english: String): String {
                    val id = res?.getIdentifier(name, "string", PROMPT_PACKAGE) ?: 0
                    return if (id != 0) runCatching { res!!.getString(id).trim() }.getOrDefault(english) else english
                }
                return PromptStrings(
                    string("wifi_debugging_title", "Allow wireless debugging on this network?"),
                    string("wifi_debugging_always", "Always allow on this network"),
                    string("wifi_debugging_allow", "Allow"),
                )
            }
        }
    }

    companion object {
        private const val PROMPT_PACKAGE = "com.oculus.os.vrusb"
        private const val ENABLED_SERVICES = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES

        /** True while a run waits for the prompt; the service does nothing otherwise. */
        @Volatile private var armed = false
        @Volatile private var instance: PromptAnswerer? = null

        /** Arm the service (if it is on) and look for the prompt now. */
        fun arm() {
            armed = true
            instance?.scan()
        }

        /** Look again (the prompt may open a moment after the setting changes). */
        fun poke() {
            instance?.scan()
        }

        fun disarm() {
            armed = false
        }

        private fun component(context: Context) =
            ComponentName(context, PromptAnswerer::class.java).flattenToString()

        private fun enabledServices(context: Context) =
            Settings.Secure.getString(context.contentResolver, ENABLED_SERVICES).orEmpty()
                .split(':').filter { it.isNotBlank() }

        /** Whether the service is switched on in the accessibility settings. */
        fun isEnabled(context: Context) = component(context) in enabledServices(context)

        /** Switch the service on or off, leaving other accessibility services as they are. */
        fun setEnabled(context: Context, enabled: Boolean): Boolean = runCatching {
            val me = component(context)
            val others = enabledServices(context).filter { it != me }
            val next = if (enabled) others + me else others
            val resolver = context.contentResolver
            Settings.Secure.putString(resolver, ENABLED_SERVICES, next.joinToString(":"))
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, if (next.isEmpty()) 0 else 1)
            logInfo("prompt answerer: switched ${if (enabled) "on" else "off"}")
            true
        }.getOrElse {
            logWarn("prompt answerer: could not switch it ${if (enabled) "on" else "off"}: $it")
            false
        }
    }
}
