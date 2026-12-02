package com.kaicreator.location.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.kaicreator.location.BuildConfig
import com.kaicreator.location.R
import com.kaicreator.location.service.InstallResultReceiver
import com.kaicreator.location.ui.MainActivity
import org.json.JSONObject
import java.io.File

private val SHA256_RE = Regex("[0-9a-f]{64}")
private val MAX_APK_BYTES = 200L * 1024 * 1024

/** 服务器发布的宿主更新信息(上报响应里的 app 字段) */
internal data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val url: String,
    val sha256: String,
    val size: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("versionCode", versionCode)
        .put("versionName", versionName)
        .put("url", url)
        .put("sha256", sha256)
        .put("size", size)

    companion object {
        fun fromJson(obj: JSONObject?): UpdateInfo? {
            if (obj == null) return null
            val code = clampInt(obj.opt("versionCode"), 0, 0, Int.MAX_VALUE)
            val url = obj.opt("url") as? String
            val sha = (obj.opt("sha256") as? String)?.lowercase()
            if (!isUsable(code, url, sha)) return null
            return UpdateInfo(
                versionCode = code,
                versionName = obj.optString("versionName", "?").take(32),
                url = url!!,
                sha256 = sha!!,
                size = clampInt(obj.opt("size"), -1, -1, MAX_APK_BYTES.toInt()).toLong(),
            )
        }

        /** 版本号、下载地址、校验和三者齐全才认为可用——宁可不去更新,也不能装一个来路不明的东西 */
        fun isUsable(versionCode: Int, url: String?, sha256: String?): Boolean =
            versionCode > 0 && !url.isNullOrBlank() && url.length <= 2048 && sha256 != null && SHA256_RE.matches(sha256.lowercase())
    }
}

/**
 * 宿主自身的自动更新:每次上报成功后,服务器若发布了更新的版本就下载校验,然后安装。
 * 采集逻辑的更新走插件(静默);这里只在宿主本身需要升级时才发生。
 *
 * 安装先申请“不需要用户确认”的会话(静默安装);准不准许由系统决定——普通应用一般不准许,
 * 会抛 SecurityException,此时退回到需要用户点一次确认的方式。
 */
internal object AppUpdate {
    const val EXTRA_INSTALL_UPDATE = "install_update"
    private const val CHANNEL_ID = "update"
    private const val NOTIF_READY_ID = 2
    private const val NOTIF_CONFIRM_ID = 3

    fun pendingApk(context: Context, info: UpdateInfo): File =
        File(File(context.filesDir, "updates"), "update-${info.versionCode}.apk")

    /** 系统是否允许本应用自行安装 APK(“安装未知应用”开关) */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    /** 每次上报成功后调用(工作线程)。 */
    fun onReport(context: Context, info: UpdateInfo?) {
        val prefs = Prefs.get(context)
        val pending = prefs.pendingUpdate
        if (info == null || info.versionCode <= BuildConfig.VERSION_CODE) {
            // 已是最新:清掉过期的安装包
            if (pending != null) {
                pendingApk(context, pending).delete()
                prefs.pendingUpdate = null
                L.i("app is up to date (${BuildConfig.VERSION_NAME}); cleared pending update")
            }
            return
        }
        if (prefs.updateSeenCode == info.versionCode) return // 这个版本已经处理过(下载过、提示过)
        prefs.updateSeenCode = info.versionCode
        L.i("new app version ${info.versionName} (${info.versionCode}) available; downloading ${info.size} bytes")
        val file = Downloader.download(context, prefs.serverUrl, info.url, prefs.token, info.sha256, pendingApk(context, info), MAX_APK_BYTES)
        if (file == null) {
            prefs.updateSeenCode = 0 // 下次上报再试
            L.w("update download failed; will retry on next report")
            return
        }
        prefs.pendingUpdate = info
        notifyReady(context, info)
        if (canInstall(context)) {
            install(context, file)
        } else {
            L.i("install permission not granted; waiting for user (notification shown)")
        }
    }

    /**
     * 安装已下载的更新包。先试静默安装,系统不准许就退回到需要用户确认的方式。
     * @return null=已提交给系统;否则是失败原因
     */
    fun install(context: Context, apk: File): String? {
        if (!apk.isFile) return "安装包不存在"
        val installer = context.packageManager.packageInstaller
        var silent = false
        try {
            var sessionId: Int
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                if (Build.VERSION.SDK_INT >= 31) {
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                sessionId = installer.createSession(params)
                silent = true
                L.i("system PERMITS silent install for this app")
            } catch (e: SecurityException) {
                L.i("system does NOT permit silent install: $e")
                sessionId = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            }
            val session = installer.openSession(sessionId)
            try {
                session.openWrite("update.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out, 256 * 1024) }
                }
                val result = PendingIntent.getBroadcast(
                    context, sessionId,
                    Intent(context, InstallResultReceiver::class.java).setAction(InstallResultReceiver.ACTION),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                session.commit(result.intentSender)
            } catch (e: Exception) {
                try {
                    session.abandon()
                } catch (_: Exception) {
                }
                throw e
            } finally {
                session.close()
            }
            L.i("update submitted to system (${if (silent) "silent" else "user confirmation required"})")
            return null
        } catch (e: Exception) {
            L.w("install failed", e)
            return "${e.javaClass.simpleName}: ${e.message}".take(160)
        }
    }

    /** 下载完成的通知:点开 App 即进入安装 */
    private fun notifyReady(context: Context, info: UpdateInfo) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val pi = PendingIntent.getActivity(
            context, NOTIF_READY_ID,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_INSTALL_UPDATE, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            NOTIF_READY_ID,
            Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_location)
                .setContentTitle(context.getString(R.string.update_notif_title, info.versionName))
                .setContentText(context.getString(R.string.update_notif_text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }

    /**
     * 系统要求用户确认、而本应用又不在前台(后台直接弹界面会被拦):把系统给的确认界面挂到通知上,点通知即弹出。
     * 这是普通应用从后台触发安装确认的可靠路径。
     */
    fun notifyConfirm(context: Context, confirmIntent: Intent) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_HIGH)
        )
        val pi = PendingIntent.getActivity(
            context, NOTIF_CONFIRM_ID, confirmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        nm.notify(
            NOTIF_CONFIRM_ID,
            Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_location)
                .setContentTitle(context.getString(R.string.update_confirm_title))
                .setContentText(context.getString(R.string.update_confirm_text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun cancelNotifications(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_READY_ID)
        nm.cancel(NOTIF_CONFIRM_ID)
    }
}
