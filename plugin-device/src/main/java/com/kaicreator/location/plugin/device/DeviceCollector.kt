package com.kaicreator.location.plugin.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.TelephonyManager
import com.kaicreator.location.contract.CollectRecord
import com.kaicreator.location.contract.Collector
import com.kaicreator.location.contract.HostApi
import org.json.JSONObject
import java.io.File

/**
 * 设备状态采集,每次一条:电量与充电、内存、存储、亮灭屏、网络、电话网络、开机时长。
 * 不需要额外权限;电话相关字段在未授权时只是缺失(记为 err_xxx),不影响其它字段。
 */
class DeviceCollector : Collector {

    override fun collect(host: HostApi): List<CollectRecord> {
        val ctx = host.context
        val data = JSONObject()
        section(data, "battery") { battery(ctx, data) }
        section(data, "memory") { memory(ctx, data) }
        section(data, "storage") { storage(ctx, data) }
        section(data, "screen") {
            data.put("screenOn", ctx.getSystemService(PowerManager::class.java)?.isInteractive)
        }
        section(data, "network") { network(ctx, data) }
        section(data, "telephony") { telephony(ctx, data) }
        data.put("uptimeSec", SystemClock.uptimeMillis() / 1000)
        data.put("elapsedSec", SystemClock.elapsedRealtime() / 1000)
        return listOf(CollectRecord(System.currentTimeMillis(), data))
    }

    /** 每一段互相独立:一段失败只记下原因,不影响其它字段 */
    private inline fun section(data: JSONObject, name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            data.put("err_$name", e.toString().take(120))
        }
    }

    private fun battery(ctx: Context, data: JSONObject) {
        // ACTION_BATTERY_CHANGED 是粘性广播:传 null receiver 可以直接取到当前状态
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) data.put("batteryPct", level * 100 / scale)
        val plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        data.put("charging", plugged != 0)
        data.put("plugged", plugged)   // 1=交流 2=USB 4=无线
        data.put("status", b.getIntExtra(BatteryManager.EXTRA_STATUS, 0))   // 2=充电中 3=放电 4=未充电 5=已满
        data.put("health", b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0))
        val temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (temp != Int.MIN_VALUE) data.put("batteryTempC", temp / 10.0)
        data.put("voltageMv", b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
    }

    private fun memory(ctx: Context, data: JSONObject) {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        data.put("availMemMB", mi.availMem / MB)
        data.put("totalMemMB", mi.totalMem / MB)
        data.put("lowMemory", mi.lowMemory)
    }

    private fun storage(ctx: Context, data: JSONObject) {
        val st = android.os.StatFs(File(ctx.filesDir, "probe").absolutePath)
        data.put("freeStorageMB", st.availableBytes / MB)
        data.put("totalStorageMB", st.totalBytes / MB)
    }

    private fun network(ctx: Context, data: JSONObject) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        data.put("metered", cm.isActiveNetworkMetered)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return
        val transports = ArrayList<String>(4)
        for ((flag, name) in TRANSPORTS) if (caps.hasTransport(flag)) transports.add(name)
        data.put("network", transports.joinToString("+"))
        data.put("validated", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }

    private fun telephony(ctx: Context, data: JSONObject) {
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return
        data.put("operator", tm.networkOperatorName)
        data.put("simState", tm.simState)
        try {
            data.put("dataNetworkType", tm.dataNetworkType)
        } catch (e: SecurityException) {
            data.put("dataNetworkType", -1) // 需要 READ_PHONE_STATE
        }
        try {
            data.put("signalStrength", tm.signalStrength?.level ?: -1)
        } catch (e: SecurityException) {
            // Android 10+ 取信号强度需要定位权限
        }
    }

    private companion object {
        const val MB = 1024L * 1024
        val TRANSPORTS = listOf(
            NetworkCapabilities.TRANSPORT_WIFI to "wifi",
            NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet",
            NetworkCapabilities.TRANSPORT_VPN to "vpn",
        )
    }
}
