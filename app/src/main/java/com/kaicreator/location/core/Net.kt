package com.kaicreator.location.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

internal object Net {
    /**
     * 当前是否有默认网络可用。不要求“已通过联网校验”:内网/代理环境下校验常常不通过,
     * 与其误判离线,不如交给上报请求本身去判成败(失败会退避重试)。
     */
    fun online(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
