package com.kaicreator.location.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.kaicreator.location.core.AppUpdate
import com.kaicreator.location.core.L
import com.kaicreator.location.ui.MainActivity

/**
 * 更新安装的结果回调。静默安装被系统准许时只会收到成功或失败;
 * 需要用户确认时,系统先回一条“待用户操作”,并把它自己的确认界面放在 EXTRA_INTENT 里。
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // 系统在 EXTRA_INTENT 里放它自己的确认界面(Android 13 起类型是 Intent)
                // PackageInstaller.EXTRA_INTENT 在 API 36 的 SDK 里已移除,但广播里仍用旧名字传 Intent
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>("android.content.pm.extra.INTENT")
                if (confirm == null) {
                    L.w("install: system asked for user action but gave no intent")
                    return
                }
                if (MainActivity.isResumed) {
                    // 界面在前台:直接把系统的确认框弹出来
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    AppUpdate.notifyConfirm(context, confirm)
                }
                L.i("install: waiting for user confirmation")
            }

            PackageInstaller.STATUS_SUCCESS -> {
                L.i("update installed successfully")
                AppUpdate.cancelNotifications(context)
            }

            else -> {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                L.w("install failed: status=$status message=$message")
                AppUpdate.cancelNotifications(context)
            }
        }
    }

    companion object {
        const val ACTION = "com.kaicreator.location.INSTALL_RESULT"
    }
}
