package com.kaicreator.location.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.3.0 v2 协议新键:必须解析、钳制、且能 toJson 往返(落库后再读回) */
class AppConfigV2Test {

    @Test fun parsesServerV2Config() {
        val obj = JSONObject(
            """
            {
              "version": 42, "recordIntervalMinutes": 10, "uploadIntervalMinutes": 60,
              "fixTimeoutSeconds": 45, "retentionDays": 30, "plugins": {},
              "adaptive": {"enabled": true, "movingThresholdMeters": 1000, "stationaryThresholdMeters": 200,
                            "stationaryCountRequired": 3, "accuracyFilterMeters": 200},
              "intervals": {"moving": 1, "fixedLocationDay": 30, "fixedLocationNight": 120, "normal": 15},
              "fixedLocations": [{"name": "home", "lat": 31.23, "lon": 121.47, "radiusMeters": 200},
                                  {"name": "office", "lat": 31.19, "lon": 121.44, "radiusMeters": 250}],
              "logLevel": "info"
            }
            """.trimIndent()
        )
        val c = AppConfig.fromJson(obj)!!
        assertEquals(1, c.intervals.moving)
        assertEquals(120, c.intervals.fixedNight)
        assertEquals(1000.0, c.adaptive.movingThresholdMeters, 0.001)
        assertEquals(2, c.fixedLocations.size)
        assertEquals("home", c.fixedLocations[0].name)
        assertEquals(250.0, c.fixedLocations[1].radiusMeters, 0.001)
        assertEquals("info", c.logLevel)
    }

    @Test fun garbageValuesClampNeverCrash() {
        val obj = JSONObject(
            """
            {
              "recordIntervalMinutes": 10,
              "adaptive": {"enabled": "yes?", "movingThresholdMeters": "NaN", "stationaryThresholdMeters": 99999,
                            "stationaryCountRequired": -5, "accuracyFilterMeters": null},
              "intervals": {"moving": 100500, "fixedLocationDay": "x", "normal": null},
              "fixedLocations": [{"lat": 999, "lon": 0}, {"lat": 0, "lon": 0, "radiusMeters": "bad"}, "junk"],
              "logLevel": "verbose"
            }
            """.trimIndent()
        )
        val c = AppConfig.fromJson(obj)!!
        // 移动阈值 NaN→默认 1000;静止阈值上限被钳到 ≤ moving
        assertTrue(c.adaptive.movingThresholdMeters == 1000.0)  // NaN → 默认
        assertTrue(c.adaptive.stationaryThresholdMeters <= c.adaptive.movingThresholdMeters)
        assertEquals(3, c.adaptive.stationaryCountRequired)     // -5 → 默认 3
        assertTrue(c.adaptive.enabled)                           // "yes?" 非布尔字符串 → 回落默认 true
        assertEquals(1440, c.intervals.moving)                   // 100500 → 钳上限 1440
        assertEquals(1, c.fixedLocations.size)                   // lat 越界丢;"junk" 非对象丢;仅第二项保留
        assertEquals(200.0, c.fixedLocations[0].radiusMeters, 0.001)  // "bad" → 默认 200
        assertEquals("warn", c.logLevel)                          // 非法 → 默认
    }

    @Test fun roundTripThroughStorageKeepsV2Fields() {
        val obj = JSONObject(
            """
            {"version": 9, "recordIntervalMinutes": 5, "uploadIntervalMinutes": 60, "fixTimeoutSeconds": 45,
             "retentionDays": 30, "plugins": {"sensor": {"enabled": false, "intervalMinutes": 30}},
             "adaptive": {"enabled": true, "movingThresholdMeters": 800, "stationaryThresholdMeters": 150,
                          "stationaryCountRequired": 4, "accuracyFilterMeters": 250},
             "intervals": {"moving": 2, "fixedLocationDay": 20, "fixedLocationNight": 90, "normal": 12},
             "fixedLocations": [{"name": "home", "lat": 1.5, "lon": 2.5, "radiusMeters": 300}],
             "logLevel": "error"}
            """.trimIndent()
        )
        val a = AppConfig.fromJson(obj)!!
        val b = AppConfig.parse(a.toJson().toString())!!
        assertEquals(a, b)
    }

    @Test fun v1ServerShapeStillParsesWithDefaults() {
        // v1 响应只有 6 键 → v2 字段全部落默认,不能抛
        val obj = JSONObject("""{"version":1,"recordIntervalMinutes":10,"uploadIntervalMinutes":60,"fixTimeoutSeconds":45,"retentionDays":30,"plugins":{}}""")
        val c = AppConfig.fromJson(obj)!!
        assertEquals(AdaptiveCfg.DEFAULT, c.adaptive)
        assertEquals(IntervalsCfg.DEFAULT, c.intervals)
        assertTrue(c.fixedLocations.isEmpty())
        assertEquals("warn", c.logLevel)
    }
}
