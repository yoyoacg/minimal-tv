package com.minimal.tvlauncher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * 开机/快速开机自启广播接收器
 * 收到系统开机广播后延迟 2500ms 拉起主播放页，避开电视原厂桌面初始化阶段抢占焦点
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isBootAction = action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (!isBootAction) return

        val prefs = context.getSharedPreferences("minimal_tv_v3", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_launch_on_boot", true)) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra("from_boot_or_wake", true)
                }
                appContext.startActivity(launchIntent)
            } finally {
                pendingResult.finish()
            }
        }, 2_500L)
    }
}
