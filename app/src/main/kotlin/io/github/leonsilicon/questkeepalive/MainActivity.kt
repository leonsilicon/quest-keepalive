package io.github.leonsilicon.questkeepalive

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.reflect.KMutableProperty0

/**
 * The status screen: what is on, what the last runs did, a toggle per action and "Run now".
 *
 * `adb shell am start -n io.github.leonsilicon.questkeepalive/.MainActivity --ez run true` runs like "Run now"
 * (extras: `--ei authorize_seconds 120`, `--ez force_tls true` to go through wireless debugging even when adbd
 * listens on TCP). `adb shell am start-foreground-service -n .../.KeepaliveService` does the same without the screen.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val background = Executors.newSingleThreadExecutor()
    private lateinit var prefs: Prefs
    private lateinit var keeper: Keeper
    private lateinit var status: TextView
    private lateinit var report: TextView
    private lateinit var log: TextView
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 2_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initLog(this)
        prefs = Prefs(this)
        keeper = Keeper(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun heading(text: String) = column.addView(TextView(this).apply {
            this.text = text
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, pad, 0, pad / 2)
        })

        heading("Status")
        status = TextView(this).apply { textSize = 16f; setLineSpacing(0f, 1.3f) }
        column.addView(status)

        column.addView(Button(this).apply {
            text = "Run now (also asks the headset to allow this app once)"
            setOnClickListener {
                KeepaliveService.start(this@MainActivity, "manual", authorizeSeconds = 120)
                report.text = "Running… If the headset asks \"Allow USB debugging?\", tick \"Always allow\" and allow."
            }
        })

        heading("Actions")
        fun toggle(label: String, property: KMutableProperty0<Boolean>) = column.addView(Switch(this).apply {
            text = label
            textSize = 16f
            isChecked = property.get()
            setPadding(0, pad / 2, 0, pad / 2)
            setOnCheckedChangeListener { _, checked -> property.set(checked) }
        })
        toggle("Run when the headset starts", prefs::runAtBoot)
        toggle("Turn on adb over Wi-Fi (port ${Keeper.TCP_PORT})", prefs::adbTcp)
        toggle("Keep awake: act as worn (proximity override)", prefs::awake)
        toggle("Stay on while charging, longest screen timeout", prefs::stayOn)
        toggle("Never expire adb authorizations", prefs::neverExpire)
        toggle("Re-apply when the headset wakes (keeps a notification)", prefs::watchWake)
        toggle("Start Tailscale (if installed)", prefs::tailscale)

        column.addView(Switch(this).apply {
            text = "Press Allow on the wireless debugging prompt after a restart (accessibility service)"
            textSize = 16f
            isChecked = PromptTapper.isEnabled(this@MainActivity)
            setPadding(0, pad / 2, 0, 0)
            setOnCheckedChangeListener { button, checked ->
                if (!PromptTapper.setEnabled(this@MainActivity, checked)) button.isChecked = !checked
            }
        })
        column.addView(TextView(this).apply {
            text = "Horizon OS forgets allowed Wi-Fi networks on every restart and asks \"Allow wireless debugging " +
                "on this network?\" again. With this on, the app presses Allow itself while it waits for that " +
                "prompt, so a restart needs nobody. It never answers any other prompt. Trade-off: wireless " +
                "debugging then turns on in every Wi-Fi network the headset joins, public ones included; adb still " +
                "accepts only keys you allowed before."
            textSize = 13f
            setPadding(0, 0, 0, pad / 2)
        })

        heading("Log")
        log = TextView(this).apply { textSize = 12f; typeface = Typeface.MONOSPACE }
        column.addView(log)

        heading("Last run")
        report = TextView(this).apply { textSize = 13f; typeface = Typeface.MONOSPACE }
        column.addView(report)

        setContentView(ScrollView(this).apply { addView(column) })
        runFromIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        runFromIntent(intent)
    }

    private fun runFromIntent(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra("run", false) != true) return
        intent.removeExtra("run")
        KeepaliveService.start(
            this,
            reason = "adb",
            authorizeSeconds = intent.getIntExtra("authorize_seconds", 120),
            forceTls = intent.getBooleanExtra("force_tls", false),
        )
    }

    override fun onResume() {
        super.onResume()
        main.post(refresher)
    }

    override fun onPause() {
        main.removeCallbacks(refresher)
        super.onPause()
    }

    private fun refresh() {
        background.execute {
            val tcp = keeper.tcpListening()
            main.post { render(tcp) }
        }
    }

    private fun render(tcpListening: Boolean) {
        val last = prefs.lastReport.takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
        val trusted = when (last?.opt("keyTrusted")) {
            true -> "allowed"
            false -> "not allowed yet: Run now and allow it in the headset"
            else -> "unknown: Run now"
        }
        val awake = when (last?.opt("awakeOverride")) {
            true -> "on (at the last run)"
            false -> "off (at the last run)"
            else -> "unknown"
        }
        fun ago(at: Long) = if (at == 0L) "never" else DateUtils.getRelativeTimeSpanString(at).toString()
        val boot = if (prefs.lastBootAt == 0L) "never" else
            "${ago(prefs.lastBootAt)}: ${if (prefs.lastBootOk) "succeeded" else "failed"} (${prefs.lastBootSummary})"
        status.text = listOf(
            "Developer mode" to yesNo(keeper.developerMode()),
            "USB debugging" to yesNo(keeper.adbEnabled()),
            "WRITE_SECURE_SETTINGS" to if (keeper.hasSecureSettings()) "granted" else "not granted (see the README)",
            "This app's adb key" to trusted,
            "Wireless debugging" to yesNo(keeper.wirelessDebugging()),
            "adb over Wi-Fi (port ${Keeper.TCP_PORT})" to if (tcpListening) "listening" else "off",
            "Awake override" to awake,
            "Last boot run" to boot,
            "Last run" to if (last == null) "never" else "${ago(prefs.lastRunAt)} (${prefs.lastRunReason}): ${Keeper.summary(last)}",
        ).joinToString("\n") { (k, v) -> "$k: $v" }
        log.text = readLog(40)
        report.visibility = if (last == null) View.GONE else View.VISIBLE
        if (last != null && !report.text.startsWith("Running") || last != null && prefs.lastRunAt > startedAt) {
            report.text = last.toString(2)
        }
    }

    private val startedAt = System.currentTimeMillis()

    private fun yesNo(on: Boolean) = if (on) "on" else "off"
}
