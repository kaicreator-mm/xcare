package com.kaicreator.location.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager

/** 各采集插件依赖的运行时权限:插件自己不申请,全由宿主在首次设置里一次授齐 */
internal object Perms {
    /** 定位插件:只要“使用期间”权限即可在前台服务里取位 */
    fun hasLocation(context: Context): Boolean =
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION) || granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)

    /**
     * 「始终允许」定位。Android 10 起才有这个概念(29 以下有定位权限即可在后台取位)。
     * 没有它时,开机 / 升级 / 闹钟拉起的定位前台服务在 Android 15+ 上无法转前台。
     */
    fun hasBackgroundLocation(context: Context): Boolean =
        Build.VERSION.SDK_INT < 29 || granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    fun hasNotifications(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.POST_NOTIFICATIONS)

    /** 基站与 Wi-Fi 插件:Android 13 起读周围 Wi-Fi 需要“附近设备” */
    fun hasNearbyDevices(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || granted(context, Manifest.permission.NEARBY_WIFI_DEVICES)

    /** 传感器插件:Android 10 起计步需要“身体活动” */
    fun hasActivityRecognition(context: Context): Boolean =
        Build.VERSION.SDK_INT < 29 || granted(context, Manifest.permission.ACTIVITY_RECOGNITION)

    /** 基站、设备状态里的电话相关字段需要读电话状态 */
    fun hasPhoneState(context: Context): Boolean = granted(context, Manifest.permission.READ_PHONE_STATE)

    fun ignoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    /** 首次设置里要向系统申请的运行时权限(“始终允许”定位必须单独申请,不在此列) */
    fun runtimePermissions(): Array<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
