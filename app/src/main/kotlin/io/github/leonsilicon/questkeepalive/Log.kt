package io.github.leonsilicon.questkeepalive

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every line goes to logcat under one tag (`adb logcat -s QuestKeepalive`) and to `files/run.log`, because Horizon
 * OS logs so much that logcat keeps only the last minute or so: the file still shows what the boot run did.
 * Read it with `adb shell run-as io.github.leonsilicon.questkeepalive cat files/run.log` (debug builds) or on the
 * status screen.
 */
const val TAG = "QuestKeepalive"
private const val MAX_BYTES = 128 * 1024

private var logFile: File? = null

fun initLog(context: Context) {
    if (logFile == null) logFile = context.applicationContext.filesDir.resolve("run.log")
}

fun logInfo(message: String) {
    Log.i(TAG, message)
    append("I", message)
}

fun logWarn(message: String) {
    Log.w(TAG, message)
    append("W", message)
}

/** The last [lines] lines of the run log. */
fun readLog(lines: Int): String =
    logFile?.takeIf { it.exists() }?.readLines()?.takeLast(lines)?.joinToString("\n") ?: ""

@Synchronized
private fun append(level: String, message: String) {
    val file = logFile ?: return
    runCatching {
        if (file.length() > MAX_BYTES) {
            val keep = file.readLines().takeLast(400)
            file.writeText(keep.joinToString("\n", postfix = "\n"))
        }
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val uptime = SystemClock.elapsedRealtime() / 1000
        file.appendText("$time (up ${uptime}s) $level $message\n")
    }
}
