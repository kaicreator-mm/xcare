package com.kaicreator.location.plugin.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.kaicreator.location.contract.CollectRecord
import com.kaicreator.location.contract.Collector
import com.kaicreator.location.contract.HostApi
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 传感器采集,每次一条:加速度计读数、计步器累计步数(开机以来)。
 * 加速度计不需要权限;计步器在 Android 10 及以上需要“身体活动”权限,未授权时只缺这一个字段。
 */
class SensorCollector : Collector {

    private class Reading : SensorEventListener {
        val latch = CountDownLatch(1)
        var values: FloatArray? = null

        override fun onSensorChanged(event: SensorEvent) {
            if (values == null) values = event.values.clone()
            latch.countDown()
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    override fun collect(host: HostApi): List<CollectRecord> {
        val ctx = host.context
        val sm = ctx.getSystemService(SensorManager::class.java) ?: return emptyList()
        val data = JSONObject()

        read(sm, Sensor.TYPE_ACCELEROMETER)?.let { v ->
            data.put("accX", v[0].toDouble())
            data.put("accY", v[1].toDouble())
            data.put("accZ", v[2].toDouble())
            data.put("accMag", Math.sqrt((v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble()))
        }

        try {
            read(sm, Sensor.TYPE_STEP_COUNTER)?.let { data.put("steps", v0(it).toLong()) }
        } catch (e: SecurityException) {
            data.put("err_steps", "需要身体活动权限")
        }

        return listOf(CollectRecord(System.currentTimeMillis(), data))
    }

    private fun v0(v: FloatArray): Int = v[0].toInt()

    /** 注册监听读一次(最多等 [WAIT_MS]),没有该传感器或一直没等到返回 null */
    private fun read(sm: SensorManager, type: Int): FloatArray? {
        val sensor = sm.getDefaultSensor(type) ?: return null
        val reading = Reading()
        if (!sm.registerListener(reading, sensor, SensorManager.SENSOR_DELAY_NORMAL)) return null
        try {
            reading.latch.await(WAIT_MS, TimeUnit.MILLISECONDS)
        } finally {
            sm.unregisterListener(reading)
        }
        return reading.values
    }

    private companion object {
        const val WAIT_MS = 1500L
    }
}
