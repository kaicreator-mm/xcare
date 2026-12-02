package com.kaicreator.location.core

import android.util.Log

/** 统一日志出口:`adb logcat -s LocTracker` */
internal object L {
    private const val TAG = "LocTracker"

    fun i(msg: String) {
        Log.i(TAG, msg)
    }

    fun w(msg: String, tr: Throwable? = null) {
        Log.w(TAG, msg, tr)
    }

    fun d(msg: String) {
        Log.d(TAG, msg)
    }
}
