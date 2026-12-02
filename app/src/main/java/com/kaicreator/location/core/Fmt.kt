package com.kaicreator.location.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object Fmt {
    private val df = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
    }

    fun time(ms: Long): String = if (ms <= 0) "—" else df.get()!!.format(Date(ms))

    fun coord(v: Double): String = String.format(Locale.US, "%.5f", v)

    /** 秒数 → 人读的时长,如 600 → “10 分钟”,90 → “90 秒” */
    fun duration(sec: Int): String = if (sec % 60 == 0) "${sec / 60} 分钟" else "$sec 秒"
}
