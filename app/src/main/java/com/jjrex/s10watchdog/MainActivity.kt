package com.jjrex.s10watchdog

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private val scope = CoroutineScope(Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
        }
        fun lp() = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 18 }

        root.addView(TextView(this).apply {
            text = "S10远控看门狗 v0.1.8"
            textSize = 22f
        }, lp())

        statusView = TextView(this).apply { textSize = 15f }
        root.addView(statusView, lp())

        fun button(label: String, action: () -> Unit) {
            root.addView(Button(this).apply {
                text = label
                setOnClickListener { action() }
            }, lp())
        }

        button("一键启动看门狗") {
            Prefs.putBool(this, "watchdog_enabled", true)
            WatchdogService.start(this)
            toast("看门狗已启动")
            refresh()
        }
        button("停止看门狗") {
            Prefs.putBool(this, "watchdog_enabled", false)
            WatchdogService.stop(this)
            refresh()
        }
        button("启动 Tailscale 连接") {
            scope.launch(Dispatchers.IO) { TailscaleCtl.connect(this@MainActivity) }
            toast("已发送连接广播")
        }
        button("打开 Tailscale 应用") { TailscaleCtl.openApp(this) }
        button("开启无线调试") {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    if (!Status.writeSecureGranted(this@MainActivity)) {
                        LogStore.log("ui", "无写安全设置权限，先经5555自授")
                        AdbOps.selfGrant(this@MainActivity)
                    }
                    WifiAdbCtl.enable(this@MainActivity)
                }
                if (ok) {
                    toast("无线调试已开启(5555会暂时掉线，看门狗自动切回)")
                } else {
                    toast("开启失败，请先完成配对并开启5555，或看日志")
                    openDeveloperSettings()
                }
                refresh()
            }
        }
        button("开始配对(通知栏输入配对码)") { postPairNotification() }

        val portInput = EditText(this).apply {
            hint = "配对端口(可不填，自动发现)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        root.addView(portInput, lp())
        val codeInput = EditText(this).apply {
            hint = "6位配对码(手动配对时填)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        root.addView(codeInput, lp())
        button("手动配对") {
            val code = codeInput.text.toString().trim()
            val port = portInput.text.toString().trim().toIntOrNull()
            if (code.length != 6) { toast("配对码应为6位"); return@button }
            scope.launch {
                val ok = withContext(Dispatchers.IO) { AdbOps.pair(this@MainActivity, code, port) }
                toast(if (ok) "配对成功" else "配对失败，看日志")
                if (ok) withContext(Dispatchers.IO) { AdbOps.enable5555(this@MainActivity) }
                refresh()
            }
        }
        button("立即开启 adb 5555") {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { AdbOps.enable5555(this@MainActivity) }
                toast(if (ok) "5555 已开启" else "开启失败，看日志")
                refresh()
            }
        }
        val connectPortInput = EditText(this).apply {
            hint = "无线调试连接端口(页面显示的端口，自动发现失败时填)"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        root.addView(connectPortInput, lp())
        button("用手动端口开启 5555") {
            val port = connectPortInput.text.toString().trim().toIntOrNull()
            if (port == null || port !in 1..65535) { toast("请填无线调试页面显示的端口"); return@button }
            scope.launch {
                val ok = withContext(Dispatchers.IO) { AdbOps.enable5555(this@MainActivity, port) }
                toast(if (ok) "5555 已开启" else "开启失败，看日志")
                refresh()
            }
        }
        button("验证 5555 连接") {
            scope.launch {
                val r = withContext(Dispatchers.IO) { AdbOps.verify5555() }
                LogStore.log("adb", "验证5555: $r")
                toast(r)
                refresh()
            }
        }
        button("打开开发者选项") { openDeveloperSettings() }
        button("电池优化设置(请设为不优化)") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) { toast("无法打开") }
        }

        fun toggle(label: String, key: String) {
            root.addView(Switch(this).apply {
                text = label
                isChecked = Prefs.getBool(this@MainActivity, key, true)
                setOnCheckedChangeListener { _, v ->
                    Prefs.putBool(this@MainActivity, key, v)
                    LogStore.log("ui", "$label = $v")
                }
            }, lp())
        }
        toggle("开机自启看门狗", "watchdog_enabled")
        toggle("保持 Tailscale 连接", "keep_tailscale")
        toggle("保持 adb 5555 开启", "keep_adb")

        root.addView(TextView(this).apply {
            text = "首次使用顺序: 1)装官方Tailscale并登录 2)开发者选项开无线调试 3)点开始配对,去无线调试点配对码,在通知栏输入6位码 4)一键启动看门狗 5)把本应用和Tailscale加入永不休眠/不优化电池"
            textSize = 13f
        }, lp())

        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 700
            )
        }
        logView = TextView(this).apply { textSize = 12f }
        logScroll.addView(logView)
        root.addView(logScroll, lp())

        button("刷新状态与日志") { refresh() }
        button("导出日志(分享)") {
            val text = LogStore.readTail(500)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                putExtra(Intent.EXTRA_SUBJECT, "S10远控看门狗日志")
            }
            startActivity(Intent.createChooser(intent, "导出日志"))
        }
        button("清空日志") {
            LogStore.clear()
            LogStore.log("ui", "日志已清空")
            refresh()
        }

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        scope.launch {
            val s = withContext(Dispatchers.IO) { Status.summary(this@MainActivity) }
            statusView.text = s
            logView.text = LogStore.readTail(300)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun openDeveloperSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Exception) {
            toast("无法打开开发者选项")
        }
    }

    private fun postPairNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) {
            LogStore.log("pair", "应用通知被关闭，无法用通知配对")
            toast("应用通知被关闭，请先开启通知权限")
            try {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            } catch (_: Exception) {}
            return
        }
        nm.createNotificationChannel(
            NotificationChannel("pairing", "无线调试配对", NotificationManager.IMPORTANCE_HIGH)
        )
        val remoteInput = RemoteInput.Builder(PairReplyReceiver.KEY_CODE)
            .setLabel("输入6位配对码")
            .build()
        val replyIntent = Intent(this, PairReplyReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            this, 0, replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val action = Notification.Action.Builder(
            android.R.drawable.ic_dialog_info, "点这里输入配对码", pi
        ).addRemoteInput(remoteInput).build()
        val openPi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, "pairing")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("无线调试配对")
            .setContentText("去无线调试打开配对码弹窗，看到6位码后点下方按钮输入")
            .setStyle(
                Notification.BigTextStyle().bigText(
                    "1. 开发者选项 > 无线调试 > 使用配对码配对设备\n" +
                    "2. 看到6位配对码后下拉通知栏\n" +
                    "3. 点本通知下方「点这里输入配对码」，输入6位码发送"
                )
            )
            .setContentIntent(openPi)
            .addAction(action)
            .setOngoing(true)
            .build()
        nm.notify(PairReplyReceiver.NOTIF_ID, notif)
        LogStore.log("pair", "已发出配对通知")
        toast("已发通知，请去无线调试打开配对码弹窗，再下拉通知栏输入")
        openDeveloperSettings()
    }
}
