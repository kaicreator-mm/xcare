package com.kaicreator.location.plugin.cellwifi

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import com.kaicreator.location.contract.CollectRecord
import com.kaicreator.location.contract.Collector
import com.kaicreator.location.contract.HostApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * 基站与 Wi-Fi 采集,每次一条:周围基站(最多 12 个)与 Wi-Fi 扫描结果(最多 30 个)。
 * 需要定位权限(基站位置信息与 Wi-Fi 列表都依赖它);未授权时对应字段缺失,不影响其它部分。
 */
class CellWifiCollector : Collector {

    @Suppress("DEPRECATION")
    override fun collect(host: HostApi): List<CollectRecord> {
        val ctx = host.context
        val data = JSONObject()
        try {
            data.put("cells", cells(ctx))
        } catch (e: Exception) {
            data.put("err_cells", e.toString().take(120))
        }
        try {
            val (found, list) = wifi(ctx)
            data.put("wifiCount", found)
            data.put("wifi", list)
        } catch (e: Exception) {
            data.put("err_wifi", e.toString().take(120))
        }
        return listOf(CollectRecord(System.currentTimeMillis(), data))
    }

    private fun cells(ctx: Context): JSONArray {
        val out = JSONArray()
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return out
        // 各字段的未知值是 Int.MAX_VALUE,统一不输出
        val infos: List<CellInfo> = try {
            tm.allCellInfo
        } catch (e: SecurityException) {
            return out
        }
        for (info in infos.take(MAX_CELLS)) {
            val c = JSONObject().apply { put("registered", info.isRegistered) }
            // NR 的类是 Android 10 才有的:先用系统版本挡住,再做类型判断,旧系统上不会去碰不存在的类
            if (Build.VERSION.SDK_INT >= 29 && info is CellInfoNr) {
                val id = info.cellIdentity as? android.telephony.CellIdentityNr
                val s = info.cellSignalStrength as? android.telephony.CellSignalStrengthNr
                c.put("type", "nr")
                putIfKnown(c, "nci", id?.nci)
                putIfKnown(c, "tac", id?.tac)
                putIfKnown(c, "pci", id?.pci)
                putIfKnown(c, "rsrp", s?.dbm)   // Nr 的 getDbm() 即 SS-RSRP
                putIfKnown(c, "asu", s?.asuLevel)
                out.put(c)
                continue
            }
            when (info) {
                is CellInfoLte -> {
                    val id = info.cellIdentity
                    c.put("type", "lte")
                    putMccMnc(c, id.mcc, id.mnc)
                    putIfKnown(c, "tac", id.tac)
                    putIfKnown(c, "cid", id.ci)
                    putIfKnown(c, "earfcn", id.earfcn)
                    val s = info.cellSignalStrength
                    putIfKnown(c, "rsrp", if (Build.VERSION.SDK_INT >= 29) s.rsrp else s.dbm)
                    putIfKnown(c, "rssi", if (Build.VERSION.SDK_INT >= 29) s.rssi else s.dbm)
                    putIfKnown(c, "asu", s.asuLevel)
                }
                is CellInfoGsm -> {
                    val id = info.cellIdentity
                    c.put("type", "gsm")
                    putMccMnc(c, id.mcc, id.mnc)
                    putIfKnown(c, "lac", id.lac)
                    putIfKnown(c, "cid", id.cid)
                    putIfKnown(c, "dbm", info.cellSignalStrength.dbm)
                }
                is CellInfoWcdma -> {
                    val id = info.cellIdentity
                    c.put("type", "wcdma")
                    putMccMnc(c, id.mcc, id.mnc)
                    putIfKnown(c, "lac", id.lac)
                    putIfKnown(c, "cid", id.cid)
                    putIfKnown(c, "psc", id.psc)
                    putIfKnown(c, "dbm", info.cellSignalStrength.dbm)
                }
                is CellInfoCdma -> {
                    c.put("type", "cdma")
                    putIfKnown(c, "sid", info.cellIdentity.systemId)
                    putIfKnown(c, "nid", info.cellIdentity.networkId)
                    putIfKnown(c, "bid", info.cellIdentity.basestationId)
                }
                else -> c.put("type", "unknown")
            }
            out.put(c)
        }
        return out
    }

    private fun putMccMnc(c: JSONObject, mcc: Int, mnc: Int) {
        putIfKnown(c, "mcc", mcc)
        putIfKnown(c, "mnc", mnc)
    }

    private fun putIfKnown(c: JSONObject, key: String, value: Int?) {
        if (value != null && value != Int.MAX_VALUE) c.put(key, value)
    }

    /** LTE / 5G 的小区号是长整型,未知值为 Long.MAX_VALUE */
    private fun putIfKnown(c: JSONObject, key: String, value: Long?) {
        if (value != null && value != Long.MAX_VALUE) c.put(key, value)
    }

    /** 发起一次扫描并读取扫描结果。系统对扫描有频次限制,读到的多数时候是最近一次的缓存 */
    private fun wifi(ctx: Context): Pair<Int, JSONArray> {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        try {
            wm.startScan()
        } catch (e: SecurityException) {
            // 没有权限时 scanResults 也会抛,由调用方记录
        }
        val results = wm.scanResults   // 没有权限时在这里抛 SecurityException
        val list = JSONArray()
        for (r in results.take(MAX_WIFI)) {
            list.put(
                JSONObject().apply {
                    put("ssid", r.SSID)
                    put("bssid", r.BSSID)
                    put("level", r.level)
                    put("freq", r.frequency)
                }
            )
        }
        return results.size to list
    }

    private companion object {
        const val MAX_CELLS = 12
        const val MAX_WIFI = 30
    }
}
