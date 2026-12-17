package io.github.leonsilicon.questkeepalive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/**
 * One keepalive run: the Android side (secure settings, Wi-Fi, mDNS) around the Rust core, which talks to adbd.
 *
 * 1. Ask the core to reach adbd on 127.0.0.1:5555. Right after setup, or after a run since the last restart, adbd
 *    listens there and the core just re-sends the awake commands.
 * 2. After a restart adbd is back in USB-only mode, so the core reports `needsTls`. Then turn wireless debugging on
 *    (`adb_wifi_enabled`, allowed by WRITE_SECURE_SETTINGS), find its TLS port over mDNS, and let the core connect
 *    there with the same key, switch adbd to TCP 5555 (`adb tcpip 5555`) and send the awake commands.
 */
class Keeper(private val context: Context, private val onProgress: (String) -> Unit = {}) {
    init {
        initLog(context)
    }

    private val prefs = Prefs(context)
    private val resolver = context.contentResolver

    fun hasSecureSettings() =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun developerMode() = global(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == "1"
    fun adbEnabled() = global(Settings.Global.ADB_ENABLED) == "1"
    fun wirelessDebugging() = global(ADB_WIFI_ENABLED) == "1"
    fun tcpListening() = Core.listening(TCP_PORT)

    /** Run every enabled action. [authorizeSeconds]: how long to wait for the wearer to allow the app's key. */
    @Synchronized
    fun run(reason: String, authorizeSeconds: Int, forceTls: Boolean = false): JSONObject {
        val startedUptime = android.os.SystemClock.elapsedRealtime() / 1000
        logInfo("run ($reason) starts, ${startedUptime}s after the headset started")
        val steps = JSONArray()
        fun step(name: String, ok: Boolean, detail: String) {
            if (ok) logInfo("$name: ok $detail") else logWarn("$name: FAILED $detail")
            steps.put(JSONObject().put("name", name).put("ok", ok).put("detail", detail))
        }

        if (hasSecureSettings()) {
            step("secure_settings", true, "WRITE_SECURE_SETTINGS granted")
            if (prefs.neverExpire && global(ADB_ALLOWED_CONNECTION_TIME) != "0") {
                // adbd forgets keys unused for 7 days by default; this key may only connect at each restart.
                putGlobal(ADB_ALLOWED_CONNECTION_TIME, "0")
                step("never_expire", true, "$ADB_ALLOWED_CONNECTION_TIME=0")
            }
            if (!adbEnabled() && developerMode()) {
                putGlobal(Settings.Global.ADB_ENABLED, "1")
                step("adb_enabled", true, "turned USB debugging back on")
            }
        } else {
            step("secure_settings", false, "not granted: run adb shell pm grant ${context.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}")
        }

        var report = JSONObject(Core.run(options(null, authorizeSeconds, forceTls)))
        if (report.optBoolean("needsTls")) {
            val port = wirelessDebuggingPort(::step)
            if (port == null && tcpListening()) {
                // Something else turned adb over TCP on while this run waited (adb tcpip over USB): use it.
                step("tcp_opened_elsewhere", true, "port $TCP_PORT opened while waiting")
                report = JSONObject(Core.run(options(null, authorizeSeconds, false)))
            } else if (port != null) {
                val second = JSONObject(Core.run(options(port, authorizeSeconds, forceTls)))
                // Keep the first attempt's steps: they show adbd was not listening on TCP.
                val first = report.getJSONArray("steps")
                val merged = JSONArray()
                for (i in 0 until first.length()) merged.put(first.get(i))
                val later = second.getJSONArray("steps")
                for (i in 0 until later.length()) merged.put(later.get(i))
                report = second.put("steps", merged)
            }
        }

        val all = JSONArray()
        for (i in 0 until steps.length()) all.put(steps.get(i))
        val core = report.getJSONArray("steps")
        for (i in 0 until core.length()) all.put(core.get(i))
        report.put("steps", all)
        report.put("ok", report.optBoolean("ok") && (0 until steps.length()).all { steps.getJSONObject(it).getBoolean("ok") })
        report.put("reason", reason)
        report.put("startedSecondsAfterBoot", startedUptime)
        report.put("finishedSecondsAfterBoot", android.os.SystemClock.elapsedRealtime() / 1000)
        report.put("at", System.currentTimeMillis())
        record(reason, report)
        logInfo("run ($reason) ${if (report.getBoolean("ok")) "succeeded" else "failed"}: ${summary(report)}")
        return report
    }

    /** Turn wireless debugging on and return its TLS port, or null (each failure is a step). */
    private fun wirelessDebuggingPort(step: (String, Boolean, String) -> Unit): Int? {
        if (!hasSecureSettings()) {
            step("wireless_debugging", false, "needs WRITE_SECURE_SETTINGS")
            return null
        }
        if (!waitFor(WIFI_WAIT_MS) { onWifi() }) {
            step("wifi", false, "no Wi-Fi network after ${WIFI_WAIT_MS / 1000} s; wireless debugging needs one")
            return null
        }
        step("wifi", true, "connected")
        if (!wirelessDebugging()) {
            // If the optional PromptAnswerer is on, it answers the prompt below; it does nothing unless armed.
            PromptAnswerer.arm()
            try {
                if (!turnOnWirelessDebugging(step)) return null
            } finally {
                PromptAnswerer.disarm()
            }
        }
        step("wireless_debugging", true, "on")
        val port = TlsPortFinder(context).find(MDNS_WAIT_MS)
        if (port == null) {
            step("mdns", false, "no _adb-tls-connect._tcp service from this headset in ${MDNS_WAIT_MS / 1000} s")
            return null
        }
        step("mdns", true, "wireless debugging port $port")
        return port
    }

    private fun options(tlsPort: Int?, authorizeSeconds: Int, forceTls: Boolean) = JSONObject()
        .put("keyPath", context.filesDir.resolve("adbkey").absolutePath)
        .put("tlsPort", tlsPort ?: JSONObject.NULL)
        .put("tcpPort", TCP_PORT)
        .put("adbTcp", prefs.adbTcp)
        .put("awake", prefs.awake)
        .put("stayOn", prefs.stayOn)
        .put("authorizeSeconds", authorizeSeconds)
        .put("forceTls", forceTls)
        .toString()

    private fun record(reason: String, report: JSONObject) {
        prefs.lastRunAt = System.currentTimeMillis()
        prefs.lastRunReason = reason
        prefs.lastReport = report.toString()
        if (reason == REASON_BOOT) {
            prefs.lastBootAt = prefs.lastRunAt
            prefs.lastBootOk = report.getBoolean("ok")
            prefs.lastBootSummary = summary(report)
        }
    }

    private fun onWifi(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun global(name: String): String? = Settings.Global.getString(resolver, name)

    private fun putGlobal(name: String, value: String) {
        Settings.Global.putString(resolver, name, value)
    }

    /** Set `adb_wifi_enabled=1` and wait for Horizon OS to keep it on; false if the wearer never allows it. */
    private fun turnOnWirelessDebugging(step: (String, Boolean, String) -> Unit): Boolean {
        putGlobal(ADB_WIFI_ENABLED, "1")
        // On a network not allowed yet (on Horizon OS: after every restart), Horizon asks "Allow wireless debugging
        // on this network?" and keeps the setting off until it is answered. Give the wearer time; don't ask twice.
        Thread.sleep(2_000)
        PromptAnswerer.poke()
        if (wirelessDebugging()) return true
        logWarn("wireless debugging is waiting for the wearer to allow this Wi-Fi network")
        onProgress("Waiting: answer \"Allow wireless debugging on this network?\" in the headset")
        if (!waitFor(WEARER_WAIT_MS) { PromptAnswerer.poke(); wirelessDebugging() || tcpListening() }) {
            step("wireless_debugging", false, "this Wi-Fi network is not allowed yet: answer \"Allow wireless debugging on this network?\" in the headset, then Run now")
            return false
        }
        onProgress("Turning adb over Wi-Fi on")
        return wirelessDebugging()
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (condition()) return true
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(1_000)
        }
    }

    companion object {
        const val TCP_PORT = 5555
        const val REASON_BOOT = "boot"
        const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        const val ADB_ALLOWED_CONNECTION_TIME = "adb_allowed_connection_time"
        const val WIFI_WAIT_MS = 180_000L
        /** How long a run waits for the wearer to answer the network prompt (the service keeps running meanwhile). */
        const val WEARER_WAIT_MS = 2 * 60 * 60_000L
        const val MDNS_WAIT_MS = 30_000L

        /** One line: the route on success, else the first failed step. */
        fun summary(report: JSONObject): String {
            if (report.optBoolean("ok")) {
                val route = report.optString("route", "?")
                return "ok via $route; adb TCP ${if (report.optBoolean("tcpListening")) "on" else "off"}; awake override ${if (report.optBoolean("awakeOverride")) "on" else "off"}"
            }
            val steps = report.optJSONArray("steps") ?: JSONArray()
            for (i in 0 until steps.length()) {
                val s = steps.getJSONObject(i)
                if (!s.getBoolean("ok")) return "${s.getString("name")}: ${s.getString("detail")}"
            }
            if (report.optBoolean("needsTls")) return "adbd is not in TCP mode and wireless debugging was not reached"
            if (report.opt("keyTrusted") == false) return "the headset has not allowed this app's adb key"
            return "incomplete: adb TCP ${report.optBoolean("tcpListening")}, awake override ${report.opt("awakeOverride")}"
        }
    }
}
