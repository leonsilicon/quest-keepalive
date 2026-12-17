package io.github.leonsilicon.questkeepalive

import android.content.Context
import android.content.SharedPreferences

/** The toggles and the last run, in the app's private storage. */
class Prefs(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("keepalive", Context.MODE_PRIVATE)

    var runAtBoot by flag("run_at_boot", true)
    var adbTcp by flag("adb_tcp", true)
    var awake by flag("awake", true)
    var stayOn by flag("stay_on", true)
    var neverExpire by flag("never_expire", true)
    var watchWake by flag("watch_wake", true)
    var tailscale by flag("tailscale", true)

    var lastRunAt: Long
        get() = prefs.getLong("last_run_at", 0)
        set(value) = prefs.edit().putLong("last_run_at", value).apply()
    var lastRunReason: String
        get() = prefs.getString("last_run_reason", "") ?: ""
        set(value) = prefs.edit().putString("last_run_reason", value).apply()
    var lastReport: String
        get() = prefs.getString("last_report", "") ?: ""
        set(value) = prefs.edit().putString("last_report", value).apply()
    var lastBootAt: Long
        get() = prefs.getLong("last_boot_at", 0)
        set(value) = prefs.edit().putLong("last_boot_at", value).apply()
    var lastBootOk: Boolean
        get() = prefs.getBoolean("last_boot_ok", false)
        set(value) = prefs.edit().putBoolean("last_boot_ok", value).apply()
    var lastBootSummary: String
        get() = prefs.getString("last_boot_summary", "") ?: ""
        set(value) = prefs.edit().putString("last_boot_summary", value).apply()

    private fun flag(key: String, default: Boolean) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = prefs.getBoolean(key, default)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }
    }
}
