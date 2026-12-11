package com.jjrex.s10watchdog

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        LogStore.init(context)
        LogStore.log("boot", "收到 ${intent.action}")
        if (Prefs.getBool(context, "watchdog_enabled", true)) {
            WatchdogService.start(context)
        } else {
            LogStore.log("boot", "看门狗开关关闭，不启动")
        }
    }
}
