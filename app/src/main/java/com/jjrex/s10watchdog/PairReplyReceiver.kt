package com.jjrex.s10watchdog

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class PairReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        LogStore.init(context)
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_CODE)?.toString()?.trim()
        if (code.isNullOrEmpty()) {
            LogStore.log("pair", "通知回复到达但配对码为空")
            Notif.pairResult(context, false, "配对码为空，请重试")
            return
        }
        LogStore.log("pair", "收到通知配对码，转前台服务执行配对")
        // Do the work in the foreground service: a broadcast receiver process
        // can be reclaimed during the mDNS discovery + pairing handshake.
        val svc = Intent(context, WatchdogService::class.java).apply {
            action = WatchdogService.ACTION_PAIR
            putExtra(WatchdogService.EXTRA_CODE, code)
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc)
        else context.startService(svc)
    }

    companion object {
        const val KEY_CODE = "pair_code"
        const val NOTIF_ID = 1002
    }
}
