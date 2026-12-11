package com.jjrex.s10watchdog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class WatchdogService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var lastTsAttempt = 0L
    private var lastAdbAttempt = 0L
    private var lastState = ""

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannel()
        startForeground(NOTIF_ID, buildNotification("看门狗运行中"))
        LogStore.log("watchdog", "服务启动")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (job?.isActive != true) {
            job = scope.launch { loop() }
        }
        if (intent?.action == ACTION_PAIR) {
            val code = intent.getStringExtra(EXTRA_CODE).orEmpty()
            scope.launch {
                LogStore.log("pair", "前台服务开始配对")
                val ok = AdbOps.pair(this@WatchdogService, code, null)
                if (ok) {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.cancel(PairReplyReceiver.NOTIF_ID)
                    val adbOk = AdbOps.enable5555(this@WatchdogService)
                    Notif.pairResult(
                        this@WatchdogService, true,
                        if (adbOk) "配对成功，adb 5555 已开启" else "配对成功，但 5555 未开启，看日志"
                    )
                } else {
                    Notif.pairResult(this@WatchdogService, false, "配对失败，看应用内日志")
                }
            }
        }
        return START_STICKY
    }

    private suspend fun loop() {
        while (scope.isActive) {
            try {
                tick()
            } catch (e: Exception) {
                LogStore.log("watchdog", "巡检异常: ${e.javaClass.simpleName}: ${e.message}")
            }
            delay(30_000)
        }
    }

    private suspend fun tick() {
        val now = System.currentTimeMillis()
        val vpn = Status.vpnActive(this)
        val tsIp = Status.tailscaleIp()
        val adb5555 = Status.portOpen(5555)
        val state = "vpn=$vpn tsIp=$tsIp adb5555=$adb5555 wifiAdb=${Status.wifiAdbEnabled(this)}"
        if (state != lastState) {
            LogStore.log("watchdog", "状态: $state")
            lastState = state
            updateNotification("Tailscale: ${tsIp ?: "未连接"} | adb5555: ${if (adb5555) "开" else "关"}")
        }

        if (Prefs.getBool(this, "keep_tailscale", true) && !vpn &&
            Status.tailscaleInstalled(this) && now - lastTsAttempt > 120_000
        ) {
            lastTsAttempt = now
            TailscaleCtl.connect(this)
        }

        if (adb5555 && !Status.writeSecureGranted(this) && now - lastAdbAttempt > 120_000) {
            lastAdbAttempt = now
            LogStore.log("watchdog", "缺写安全设置权限，补自授")
            AdbOps.selfGrant(this)
        }

        if (Prefs.getBool(this, "keep_adb", true) && !adb5555 &&
            now - lastAdbAttempt > 120_000
        ) {
            lastAdbAttempt = now
            LogStore.log("watchdog", "5555 未开启，尝试恢复")
            AdbOps.enable5555(this)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "远控看门狗", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("S10远控看门狗")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        running = false
        job?.cancel()
        LogStore.log("watchdog", "服务停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_PAIR = "com.jjrex.s10watchdog.ACTION_PAIR"
        const val EXTRA_CODE = "code"
        @Volatile var running = false
        private const val CHANNEL = "watchdog"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, WatchdogService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WatchdogService::class.java))
        }
    }
}
