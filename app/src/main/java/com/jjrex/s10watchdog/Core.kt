package com.jjrex.s10watchdog

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.flyfishxu.kadb.Kadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

object LogStore {
    private lateinit var file: File
    private val lock = Any()
    private const val MAX_BYTES = 512 * 1024

    fun init(context: Context) {
        file = File(context.filesDir, "watchdog.log")
    }

    fun log(tag: String, msg: String) {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        val line = "$ts [$tag] $msg\n"
        synchronized(lock) {
            try {
                if (file.exists() && file.length() > MAX_BYTES) {
                    val tail = file.readText().takeLast(MAX_BYTES / 2)
                    file.writeText(tail.substringAfter('\n'))
                }
                file.appendText(line)
            } catch (_: Exception) {
            }
        }
    }

    fun readTail(lines: Int = 300): String {
        synchronized(lock) {
            if (!file.exists()) return "(暂无日志)"
            val all = file.readLines()
            return all.takeLast(lines).joinToString("\n")
        }
    }

    fun clear() {
        synchronized(lock) { try { file.writeText("") } catch (_: Exception) {} }
    }
}

object Prefs {
    private const val NAME = "watchdog"
    fun getBool(c: Context, key: String, def: Boolean): Boolean =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(key, def)
    fun putBool(c: Context, key: String, v: Boolean) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(key, v).apply()
    fun getInt(c: Context, key: String, def: Int): Int =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(key, def)
    fun putInt(c: Context, key: String, v: Int) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(key, v).apply()
    fun getString(c: Context, key: String): String? =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(key, null)
    fun putString(c: Context, key: String, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(key, v).apply()
}

object Status {
    fun tailscaleInstalled(c: Context): Boolean = try {
        c.packageManager.getPackageInfo("com.tailscale.ipn", 0); true
    } catch (_: PackageManager.NameNotFoundException) { false }

    fun vpnActive(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    fun tailscaleIp(): String? {
        try {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address) {
                        val b = addr.address
                        if ((b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64) {
                            return addr.hostAddress
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    fun ownAddresses(): List<String> {
        val out = mutableListOf<String>()
        try {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    val h = addr.hostAddress?.substringBefore('%') ?: continue
                    if (h !in out) out += h
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun wifiAdbEnabled(c: Context): Boolean =
        Settings.Global.getInt(c.contentResolver, "adb_wifi_enabled", 0) == 1

    fun writeSecureGranted(c: Context): Boolean =
        c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun portOpen(port: Int): Boolean = try {
        Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 800); true }
    } catch (_: Exception) { false }

    fun summary(c: Context): String {
        val tsIp = tailscaleIp()
        return buildString {
            appendLine("Tailscale 已安装: ${if (tailscaleInstalled(c)) "是" else "否"}")
            appendLine("VPN 活跃: ${if (vpnActive(c)) "是" else "否"}")
            appendLine("Tailscale IP: ${tsIp ?: "无"}")
            appendLine("无线调试: ${if (wifiAdbEnabled(c)) "开" else "关"}")
            appendLine("写安全设置权限: ${if (writeSecureGranted(c)) "已授予" else "未授予(配对后自动自授)"}")
            appendLine("adb 5555: ${if (portOpen(5555)) "监听中" else "未开启"}")
            append("看门狗服务: ${if (WatchdogService.running) "运行中" else "未运行"}")
        }
    }
}

object TailscaleCtl {
    fun connect(c: Context) {
        val intent = Intent("com.tailscale.ipn.CONNECT_VPN").setPackage("com.tailscale.ipn")
        c.sendBroadcast(intent)
        LogStore.log("tailscale", "已发送 CONNECT_VPN 广播")
    }

    fun openApp(c: Context) {
        val intent = c.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            c.startActivity(intent)
        } else {
            LogStore.log("tailscale", "未找到 Tailscale 应用")
        }
    }
}

object WifiAdbCtl {
    fun enable(c: Context): Boolean {
        if (!Status.writeSecureGranted(c)) {
            LogStore.log("adb", "无 WRITE_SECURE_SETTINGS 权限，无法自动开无线调试")
            return false
        }
        return try {
            val wrote = Settings.Global.putInt(c.contentResolver, "adb_wifi_enabled", 1)
            val now = Status.wifiAdbEnabled(c)
            LogStore.log("adb", "写 adb_wifi_enabled=1 返回=$wrote 读回=${if (now) 1 else 0}")
            wrote && now
        } catch (e: Exception) {
            LogStore.log("adb", "写 adb_wifi_enabled 失败: ${e.message}")
            false
        }
    }
}

object Mdns {
    data class Endpoint(val host: String, val port: Int)

    /** Discover a local adbd mDNS service; returns host+port or null.
     *  Samsung binds the TLS connect listener to the Wi-Fi interface only,
     *  so the discovered host must be used, not 127.0.0.1. */
    suspend fun discover(context: Context, serviceType: String, timeoutMs: Long = 12_000): Endpoint? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("s10watchdog-mdns")?.apply {
            setReferenceCounted(false); acquire()
        }
        try {
            return withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var done = false
                    var fallback: Endpoint? = null
                    val handler = Handler(Looper.getMainLooper())
                    lateinit var listener: NsdManager.DiscoveryListener
                    fun finish(ep: Endpoint?) {
                        if (done) return
                        done = true
                        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(ep)
                    }
                    listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(regType: String) {}
                        override fun onServiceFound(service: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            nsd.resolveService(service, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(si: NsdServiceInfo, err: Int) {}
                                override fun onServiceResolved(si: NsdServiceInfo) {
                                    val host = si.host?.hostAddress
                                    LogStore.log("mdns", "$serviceType 候选 $host:${si.port}")
                                    if (host != null && isOwnAddress(host)) {
                                        LogStore.log("mdns", "$serviceType 发现本机端点 $host:${si.port}")
                                        finish(Endpoint(host, si.port))
                                    } else if (fallback == null && host != null) {
                                        fallback = Endpoint(host, si.port)
                                    }
                                }
                            })
                        }
                        override fun onServiceLost(service: NsdServiceInfo) {}
                        override fun onDiscoveryStopped(serviceType: String) {}
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                            finish(null)
                        }
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    }
                    cont.invokeOnCancellation {
                        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
                    }
                    nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                    handler.postDelayed({
                        if (fallback != null) {
                            LogStore.log("mdns", "$serviceType 无本机匹配，用候选 ${fallback!!.host}:${fallback!!.port}")
                        }
                        finish(fallback)
                    }, timeoutMs)
                }
            }
        } finally {
            try { lock?.release() } catch (_: Exception) {}
        }
    }

    /** Collect all own-address endpoints for a service over a window.
     *  Stale mDNS records (old ports) can coexist with the live one, so
     *  callers should probe each candidate instead of trusting the first. */
    suspend fun discoverAll(
        context: Context, serviceType: String, windowMs: Long = 6_000
    ): List<Endpoint> {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return emptyList()
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("s10watchdog-mdns")?.apply {
            setReferenceCounted(false); acquire()
        }
        try {
            return withTimeoutOrNull(windowMs + 2_000) {
                suspendCancellableCoroutine { cont ->
                    val found = mutableListOf<Endpoint>()
                    var done = false
                    val handler = Handler(Looper.getMainLooper())
                    lateinit var listener: NsdManager.DiscoveryListener
                    fun finish() {
                        if (done) return
                        done = true
                        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(found.toList())
                    }
                    listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(regType: String) {}
                        override fun onServiceFound(service: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            nsd.resolveService(service, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(si: NsdServiceInfo, err: Int) {}
                                override fun onServiceResolved(si: NsdServiceInfo) {
                                    val host = si.host?.hostAddress ?: return
                                    val ep = Endpoint(host, si.port)
                                    synchronized(found) {
                                        if (isOwnAddress(host) && ep !in found) {
                                            found += ep
                                            LogStore.log("mdns", "$serviceType 候选端点 $host:${si.port}")
                                        }
                                    }
                                }
                            })
                        }
                        override fun onServiceLost(service: NsdServiceInfo) {}
                        override fun onDiscoveryStopped(serviceType: String) {}
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { finish() }
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    }
                    cont.invokeOnCancellation {
                        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
                    }
                    nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                    handler.postDelayed({ finish() }, windowMs)
                }
            } ?: emptyList()
        } finally {
            try { lock?.release() } catch (_: Exception) {}
        }
    }

    private fun isOwnAddress(host: String): Boolean {
        if (host == "127.0.0.1") return true
        try {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                for (addr in iface.inetAddresses) {
                    if (addr.hostAddress == host) return true
                }
            }
        } catch (_: Exception) {}
        return false
    }
}

object AdbOps {
    suspend fun pair(context: Context, code: String, manualPort: Int?): Boolean {
        val ep = if (manualPort != null) Mdns.Endpoint("127.0.0.1", manualPort)
            else Mdns.discover(context, "_adb-tls-pairing._tcp", 15_000)
        if (ep == null) {
            LogStore.log("pair", "未发现配对端口，请确认无线调试配对弹窗已打开")
            return false
        }
        val hosts = listOf(ep.host, "127.0.0.1").distinct()
        for ((i, host) in hosts.withIndex()) {
            try {
                LogStore.log("pair", "开始配对 $host:${ep.port}")
                Kadb.pair(host, ep.port, code, "S10Watchdog")
                LogStore.log("pair", "配对成功")
                return true
            } catch (e: Exception) {
                LogStore.log("pair", "配对失败($host): ${e.javaClass.simpleName}: ${e.message}")
                val refused = e is java.net.ConnectException ||
                    e.cause is java.net.ConnectException
                if (!refused || i == hosts.lastIndex) return false
                LogStore.log("pair", "连接被拒，换地址重试")
            }
        }
        return false
    }

    private fun grantVia(kadb: Kadb) {
        val grant = kadb.shell(
            "pm grant com.jjrex.s10watchdog android.permission.WRITE_SECURE_SETTINGS"
        )
        LogStore.log(
            "adb",
            "自授 WRITE_SECURE_SETTINGS: exit=${grant.exitCode} out=${grant.output.trim()} err=${grant.errorOutput.trim()}"
        )
        kadb.shell("settings put global adb_allowed_connection_time 0")
        kadb.shell("dumpsys deviceidle whitelist +com.jjrex.s10watchdog")
    }

    /** Self-grant WRITE_SECURE_SETTINGS via the already-open 5555 endpoint. */
    suspend fun selfGrant(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (Status.writeSecureGranted(context)) return@withContext true
        if (!Status.portOpen(5555)) {
            LogStore.log("adb", "自授失败: 5555 未开启且无权限")
            return@withContext false
        }
        try {
            Kadb.create("127.0.0.1", 5555, connectTimeout = 5000, socketTimeout = 10000).use { kadb ->
                grantVia(kadb)
            }
        } catch (e: Exception) {
            LogStore.log("adb", "自授异常: ${e.javaClass.simpleName}: ${e.message}")
            return@withContext false
        }
        val ok = Status.writeSecureGranted(context)
        LogStore.log("adb", "自授后权限检查: ${if (ok) "已授予" else "仍未授予"}")
        ok
    }

    /** adbd publishes its live TLS connect port in service.adb.tls.port.
     *  mDNS records can be stale (Samsung), the property is authoritative. */
    fun tlsPortFromProp(): Int? {
        try {
            val cls = Class.forName("android.os.SystemProperties")
            val v = cls.getMethod("get", String::class.java)
                .invoke(null, "service.adb.tls.port") as? String
            val port = v?.trim()?.toIntOrNull()
            LogStore.log("adb", "service.adb.tls.port=$v")
            if (port != null && port in 1..65535) return port
        } catch (e: Exception) {
            LogStore.log("adb", "反射读 service.adb.tls.port 失败: ${e.javaClass.simpleName}")
        }
        try {
            val proc = Runtime.getRuntime().exec(arrayOf("getprop", "service.adb.tls.port"))
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            LogStore.log("adb", "getprop service.adb.tls.port=$out")
            val port = out.toIntOrNull()
            if (port != null && port in 1..65535) return port
        } catch (e: Exception) {
            LogStore.log("adb", "getprop 失败: ${e.javaClass.simpleName}: ${e.message}")
        }
        return null
    }

    /** Listening ports from /proc/net/tcp{,6}; may be filtered to own uid. */
    fun procNetListeningPorts(): List<Int> {
        val ports = mutableSetOf<Int>()
        for (path in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                val lines = java.io.File(path).readLines()
                for (line in lines.drop(1)) {
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size > 3 && cols[3] == "0A") {
                        val port = cols[1].substringAfter(':').toIntOrNull(16)
                        if (port != null && port > 1024) ports += port
                    }
                }
            } catch (e: Exception) {
                LogStore.log("adb", "读 $path 失败: ${e.javaClass.simpleName}")
            }
        }
        LogStore.log("adb", "/proc/net 监听端口: ${ports.sorted().joinToString(",")}")
        return ports.sorted()
    }

    /** Last-resort discovery: scan loopback ephemeral range for open ports.
     *  Local RSTs are immediate, so this takes seconds with parallelism. */
    fun scanLoopbackOpenPorts(): List<Int> {
        val open = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(128)
        val latch = java.util.concurrent.CountDownLatch(65535 - 30000 + 1)
        for (port in 30000..65535) {
            pool.execute {
                try {
                    Socket().use {
                        it.connect(java.net.InetSocketAddress("127.0.0.1", port), 250)
                        open += port
                    }
                } catch (_: Exception) {
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await(90, java.util.concurrent.TimeUnit.SECONDS)
        pool.shutdownNow()
        val result = open.sorted()
        LogStore.log("adb", "回环扫描开放端口: ${result.joinToString(",")}")
        return result
    }

    /** Connect via wireless debugging endpoint, self-grant, then switch adbd to tcpip 5555. */
    suspend fun enable5555(context: Context, manualPort: Int? = null): Boolean = withContext(Dispatchers.IO) {
        if (Status.portOpen(5555)) {
            if (!Status.writeSecureGranted(context)) {
                LogStore.log("adb", "5555 已监听但无写安全设置权限，补自授")
                selfGrant(context)
            } else {
                LogStore.log("adb", "5555 已在监听，跳过")
            }
            return@withContext true
        }
        WifiAdbCtl.enable(context)
        val propPort = manualPort ?: tlsPortFromProp()
        var candidates = Mdns.discoverAll(context, "_adb-tls-connect._tcp", 6_000)
        if (propPort != null) {
            val propEp = Mdns.Endpoint("127.0.0.1", propPort)
            candidates = (listOf(propEp) + candidates).distinctBy { it.port }
            LogStore.log("adb", "属性/手动端口 $propPort 置于候选首位")
        }
        if (candidates.isEmpty()) {
            val lastPort = Prefs.getInt(context, "last_connect_port", 0)
            val lastHost = Prefs.getString(context, "last_connect_host")
            if (lastPort > 0 && lastHost != null) {
                LogStore.log("adb", "mDNS 无结果，试上次端点 $lastHost:$lastPort")
                candidates = listOf(Mdns.Endpoint(lastHost, lastPort))
            }
        }
        if (candidates.isEmpty()) {
            LogStore.log("adb", "未发现无线调试连接端口(无线调试未开或未配对?)")
            return@withContext false
        }
        LogStore.log(
            "adb",
            "连接端点候选: ${candidates.joinToString(",") { "${it.host}:${it.port}" }}"
        )
        var connected = false
        outer@ for (ep in candidates) {
            val hosts = (listOf(ep.host, "127.0.0.1") + Status.ownAddresses()).distinct()
            for (host in hosts) {
                // Plain TCP probe first: stale mDNS records point at dead ports.
                val reachable = try {
                    Socket().use {
                        it.connect(java.net.InetSocketAddress(host, ep.port), 1500); true
                    }
                } catch (_: Exception) { false }
                LogStore.log("adb", "探测 $host:${ep.port} -> ${if (reachable) "可达" else "拒连"}")
                if (!reachable) continue
                try {
                    LogStore.log("adb", "连接无线调试端点 $host:${ep.port}")
                    Kadb.create(host, ep.port, connectTimeout = 5000, socketTimeout = 10000).use { kadb ->
                        val id = kadb.shell("id")
                        LogStore.log("adb", "shell 身份: ${id.output.trim()}")
                        grantVia(kadb)
                        LogStore.log("adb", "已关闭 adb 授权超时并加入电池白名单")
                        val resp = kadb.open("tcpip:5555").use { stream ->
                            stream.source.readUtf8Line() ?: ""
                        }
                        LogStore.log("adb", "tcpip:5555 响应: $resp")
                    }
                    Prefs.putInt(context, "last_connect_port", ep.port)
                    Prefs.putString(context, "last_connect_host", ep.host)
                    connected = true
                    break@outer
                } catch (e: Exception) {
                    LogStore.log("adb", "开启 5555 失败($host:${ep.port}): ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
        if (!connected && manualPort == null) {
            LogStore.log("adb", "常规候选全拒连，尝试 /proc/net 与回环扫描发现端口")
            val extraPorts = (procNetListeningPorts() + scanLoopbackOpenPorts())
                .distinct()
                .filter { p -> p != 5555 && candidates.none { it.port == p } }
            for (port in extraPorts) {
                try {
                    LogStore.log("adb", "尝试扫描端口 127.0.0.1:$port")
                    Kadb.create("127.0.0.1", port, connectTimeout = 3000, socketTimeout = 8000).use { kadb ->
                        val id = kadb.shell("id")
                        LogStore.log("adb", "shell 身份: ${id.output.trim()}")
                        grantVia(kadb)
                        val resp = kadb.open("tcpip:5555").use { stream ->
                            stream.source.readUtf8Line() ?: ""
                        }
                        LogStore.log("adb", "tcpip:5555 响应: $resp")
                    }
                    Prefs.putInt(context, "last_connect_port", port)
                    Prefs.putString(context, "last_connect_host", "127.0.0.1")
                    connected = true
                    break
                } catch (e: Exception) {
                    LogStore.log("adb", "端口 $port 非无线调试端点: ${e.javaClass.simpleName}")
                }
            }
        }
        if (!connected) return@withContext false
        // adbd restarts; wait for 5555
        repeat(20) {
            if (Status.portOpen(5555)) {
                LogStore.log("adb", "5555 已监听")
                return@withContext true
            }
            Thread.sleep(500)
        }
        LogStore.log("adb", "tcpip 已发送但 5555 未监听")
        false
    }

    fun verify5555(): String = runBlocking(Dispatchers.IO) {
        try {
            Kadb.create("127.0.0.1", 5555, connectTimeout = 5000, socketTimeout = 10000).use {
                it.shell("echo ok; getprop ro.product.model").output.trim()
            }
        } catch (e: Exception) {
            "失败: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}


object Notif {
    fun pairResult(context: Context, ok: Boolean, detail: String) {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(
            android.app.NotificationChannel(
                "pairing", "无线调试配对",
                android.app.NotificationManager.IMPORTANCE_HIGH
            )
        )
        val notif = android.app.Notification.Builder(context, "pairing")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if (ok) "配对成功" else "配对失败")
            .setContentText(detail)
            .setAutoCancel(true)
            .build()
        nm.notify(1003, notif)
    }
}
