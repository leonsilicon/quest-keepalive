package io.github.leonsilicon.questkeepalive

import android.util.Log

/** Every line goes to logcat under one tag: `adb logcat -s QuestKeepalive`. */
const val TAG = "QuestKeepalive"

fun logInfo(message: String) {
    Log.i(TAG, message)
}

fun logWarn(message: String) {
    Log.w(TAG, message)
}
