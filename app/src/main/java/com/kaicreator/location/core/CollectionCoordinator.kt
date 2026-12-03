package com.kaicreator.location.core

import android.content.Context
import com.kaicreator.location.contract.HostApi
import com.kaicreator.location.data.Db
import com.kaicreator.location.data.LocationPoint
import com.kaicreator.location.data.StoredRecord
import com.kaicreator.location.plugin.PluginManager
import com.kaicreator.location.plugin.PluginRecord
import org.json.JSONException
import org.json.JSONObject

/**
 * 采集业务协调器。TrackerService 负责前台服务生命周期；这里负责插件调度、
 * 记录转换/落库和自适应采集状态，不持有 Service 生命周期。
 */
internal class CollectionCoordinator(
    private val context: Context,
    private val prefs: Prefs,
    private val db: Db,
    private val pluginManager: PluginManager,
    private val shouldContinue: () -> Boolean,
    private val acquireWakeLock: (Long) -> Unit,
    private val releaseWakeLock: () -> Unit,
) {
    fun isDue(name: String, cfg: AppConfig, now: Long): Boolean =
        if (name == LOCATION) Plan.shouldTick(prefs.lastTickAt, effectiveIntervalSec(cfg), now)
        else pluginManager.isDue(name, cfg, now)

    fun effectiveIntervalSec(cfg: AppConfig): Int = when {
        !cfg.adaptive.enabled -> cfg.recordIntervalSec
        prefs.highFrequency -> cfg.intervals.moving * 60
        else -> prefs.idleIntervalMin * 60
    }

    fun collect(
        cfg: AppConfig,
        dueOnly: Boolean = true,
        tickStart: Long = System.currentTimeMillis(),
    ) {
        if (!pluginManager.isInitialized || !shouldContinue()) return
        acquireWakeLock(cfg.fixTimeoutSec * 1000L + WAKE_MARGIN_MS)
        try {
            for (plugin in pluginManager.plugins()) {
                if (!shouldContinue()) break
                if (!cfg.pluginEnabled(plugin.name)) continue
                if (dueOnly && !isDue(plugin.name, cfg, tickStart)) continue
                val records = try {
                    pluginManager.collect(plugin, PluginHostApi(plugin.name, cfg))
                } catch (e: Exception) {
                    L.w("plugin ${plugin.name} crashed the host worker", e)
                    emptyList()
                }
                if (!shouldContinue()) break
                store(plugin.name, records)
                if (plugin.name == LOCATION) {
                    if (dueOnly) prefs.lastTickAt = tickStart
                    if (records.isNotEmpty()) {
                        prefs.lastRecordAt = System.currentTimeMillis()
                        prefs.lastFixFailAt = 0
                        updateAdaptive(cfg, records.last())
                    } else {
                        prefs.lastFixFailAt = System.currentTimeMillis()
                    }
                }
            }
        } finally {
            releaseWakeLock()
        }
    }

    fun purgeOld(cfg: AppConfig) {
        if (!shouldContinue()) return
        val before = if (cfg.retentionDays <= 0) Long.MAX_VALUE
            else System.currentTimeMillis() - cfg.retentionDays * 86_400_000L
        val count = db.purgeUploaded(before) + db.purgeSyncedRecords(before)
        if (count > 0) L.i("purged $count uploaded records")
    }

    private fun store(pluginName: String, records: List<PluginRecord>) {
        if (records.isEmpty()) return
        if (pluginName == LOCATION) {
            for (record in records) {
                val point = toLocationPoint(record) ?: continue
                db.insertPoint(point)
            }
        } else {
            db.insertRecords(records.map { StoredRecord(it.plugin, it.ts, it.data) })
        }
    }

    private fun toLocationPoint(record: PluginRecord): LocationPoint? = try {
        val data = JSONObject(record.data)
        LocationPoint(
            ts = record.ts,
            lat = data.getDouble("lat"),
            lon = data.getDouble("lon"),
            acc = data.optDoubleOrNull("acc")?.toFloat(),
            alt = data.optDoubleOrNull("alt"),
            spd = data.optDoubleOrNull("spd")?.toFloat(),
            brg = data.optDoubleOrNull("brg")?.toFloat(),
            provider = if (data.isNull("provider")) null else data.optString("provider"),
        )
    } catch (e: JSONException) {
        L.w("location plugin produced an invalid record: $e")
        null
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (isNull(key)) null else optDouble(key)

    private inner class PluginHostApi(
        private val pluginName: String,
        private val cfg: AppConfig,
    ) : HostApi {
        override val context: Context get() = this@CollectionCoordinator.context.applicationContext

        override fun settings(): JSONObject? = try {
            JSONObject().apply {
                put("recordIntervalSec", cfg.recordIntervalSec)
                put("fixTimeoutSec", cfg.fixTimeoutSec)
                cfg.plugins[pluginName]?.let { put("plugin", it.toJson()) }
                if (pluginName == LOCATION && prefs.lastFixTs > 0) {
                    put(
                        "lastFix",
                        JSONObject()
                            .put("lat", prefs.lastFixLat)
                            .put("lon", prefs.lastFixLon)
                            .put("acc", prefs.lastFixAcc)
                            .put("ts", prefs.lastFixTs)
                    )
                }
                put("coarseGateMeters", cfg.adaptive.coarseGateMeters)
                put("coarseMaxAccMeters", cfg.adaptive.coarseMaxAccMeters)
            }
        } catch (e: JSONException) {
            null
        }

        // Plugin-provided text may contain raw locations or identifiers.
        override fun log(message: String) = Unit
    }

    private fun updateAdaptive(cfg: AppConfig, newest: PluginRecord) {
        if (!cfg.adaptive.enabled) {
            prefs.highFrequency = false
            prefs.idleIntervalMin = (cfg.recordIntervalSec / 60).coerceAtLeast(1)
            return
        }
        val fix = try {
            val data = JSONObject(newest.data)
            Triple(
                data.getDouble("lat"),
                data.getDouble("lon"),
                if (data.isNull("acc")) null else data.optDouble("acc"),
            )
        } catch (e: JSONException) {
            L.w("adaptive: cannot parse location record", e)
            return
        }
        val previous = if (prefs.lastFixLat == 0.0 && prefs.lastFixLon == 0.0) null
            else AdaptiveSnapshot(
                prefs.lastFixLat,
                prefs.lastFixLon,
                prefs.lastFixAcc,
                prefs.stationaryCount,
                prefs.highFrequency,
            )
        val power = PowerSnap.read(context)
        val decision = Adaptive.decide(
            previous,
            fix.first,
            fix.second,
            fix.third,
            PowerSnap.hourOfDay(),
            cfg.adaptive,
            cfg.intervals,
            cfg.fixedLocations,
            PowerSnap.tier(power),
        )
        decision.snapshot?.let {
            prefs.lastFixLat = it.lat
            prefs.lastFixLon = it.lon
            prefs.lastFixAcc = it.acc
            prefs.lastFixTs = newest.ts
            prefs.stationaryCount = it.stationaryCount
            prefs.highFrequency = it.highFrequency
        }
        if (decision.snapshot?.highFrequency != true) prefs.idleIntervalMin = decision.intervalMin
        L.i(
            "adaptive: ${decision.reason} interval=${decision.intervalMin}min " +
                "batt=${power.pct}%${if (power.charging) "/chg" else ""}${if (power.low) "/LOW" else ""}"
        )
    }

    private companion object {
        const val LOCATION = "location"
        const val WAKE_MARGIN_MS = 120_000L
    }
}
