package com.kaicreator.location.plugin.apps

import android.content.pm.ApplicationInfo
import android.os.Build
import android.provider.Settings
import com.kaicreator.location.contract.CollectRecord
import com.kaicreator.location.contract.Collector
import com.kaicreator.location.contract.HostApi
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 应用与系统信息采集,每次一条:已安装应用列表(包名、版本、系统应用、安装与更新时间)
 * 以及系统版本、型号、安全补丁、ANDROID_ID、屏幕尺寸等。
 * 应用列表需要在清单里声明 QUERY_ALL_PACKAGES;一条记录约几十 KB,适合低频(默认每天)。
 */
class AppsCollector : Collector {

    override fun collect(host: HostApi): List<CollectRecord> {
        val ctx = host.context
        val apps = JSONArray()
        var count = 0
        try {
            val packages = ctx.packageManager.getInstalledPackages(0)
            count = packages.size
            for (p in packages) {
                val info = p.applicationInfo
                apps.put(
                    JSONObject().apply {
                        put("p", p.packageName)
                        p.versionName?.let { put("v", it) }
                        put("c", if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong())
                        put("sys", info != null && (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                        put("installed", p.firstInstallTime)
                        put("updated", p.lastUpdateTime)
                    }
                )
            }
        } catch (e: Exception) {
            return listOf(CollectRecord(System.currentTimeMillis(), JSONObject().put("err_apps", e.toString().take(120))))
        }

        val sys = JSONObject().apply {
            put("release", Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            put("securityPatch", Build.VERSION.SECURITY_PATCH)
            put("manufacturer", Build.MANUFACTURER)
            put("brand", Build.BRAND)
            put("model", Build.MODEL)
            put("product", Build.PRODUCT)
            put("device", Build.DEVICE)
            put("fingerprint", Build.FINGERPRINT)
            put("androidId", Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID))
            put("locale", Locale.getDefault().toString())
            ctx.resources?.displayMetrics?.let { put("screen", "${it.widthPixels}x${it.heightPixels}@${it.density}") }
        }
        host.log("apps: $count installed")
        return listOf(CollectRecord(System.currentTimeMillis(), JSONObject().apply {
            put("count", count)
            put("apps", apps)
            put("sysInfo", sys)
        }))
    }
}
