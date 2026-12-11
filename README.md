# S10-WatchDog

<p align="center"><img src="docs/icon.png" width="128" alt="S10-WatchDog 图标"></p>

三星 S10e（SM-G970U，OneUI 3.1 / Android 11）远程控制看门狗：配合官方 Tailscale App，让手机开机后自动连上 tailnet、自动开启 adb 固定端口 5555，控制端经 Tailscale 用 scrcpy 镜像物理屏。无需 Root。

当前版本：**v0.1.8**（versionCode 9，包名 `com.jjrex.s10watchdog`，minSdk 30）

## 为什么做这个

虚拟屏方案（多窗口增强）下某些软件看不到界面，scrcpy 物理屏镜像可以正常显示。scrcpy 需要 adb 连接，而普通 App 没有 shell 身份、不能直接执行 `adb tcpip 5555`。本应用走无线调试自配对路线：内置 ADB 客户端（[Kadb](https://github.com/flyfishxu/Kadb)）与本机 adbd 配对后执行 `tcpip:5555`，把随机端口的无线调试切换成固定 5555，供局域网 / tailnet 内的控制端连接。

## 功能

- **拉起 Tailscale**：巡检发现 VPN 不活跃时，广播 `com.tailscale.ipn.CONNECT_VPN` 拉起官方 Tailscale 连接
- **开启无线调试**：自授 `WRITE_SECURE_SETTINGS` 后写 `adb_wifi_enabled=1`
- **无线调试自配对**：通知栏输入 6 位配对码（或手动填端口+配对码），配对身份持久化在应用私有目录
- **开启 adb 5555**：连接无线调试端点后执行 `tcpip:5555`；配对后自动三件套——自授写安全设置权限、关闭 adb 授权超时（7 天过期）、加入电池优化白名单
- **端口自动发现**：依次尝试系统属性 `service.adb.tls.port`、mDNS `_adb-tls-connect._tcp` 候选（逐个 TCP 探测）、`/proc/net` 监听端口、回环端口扫描兜底；也支持手动填无线调试页面显示的端口
- **开机自启看门狗**：前台服务每 30 秒巡检，VPN 掉线自动拉起、5555 没开自动恢复、缺权限自动补授
- **状态页与日志**：Tailscale IP / 无线调试 / 5555 / 权限状态一目了然；日志本地循环保存，可导出分享、清空

## 部署步骤

### 前置条件

- 被控手机：Android 11+（无线调试），已开启开发者选项，无需 Root
- 官方 Tailscale App 已安装并登录同一 tailnet
- 控制端（电脑或 NAS）已加入同一 tailnet，或与手机在同一局域网

### 首次安装（只需一次手动操作）

1. 手机装官方 Tailscale，登录，在系统设置里开启「始终开启 VPN」
2. 安装本应用 APK（见 Releases）
3. 开发者选项里打开「无线调试」
4. 打开看门狗，点「开始配对」→ 跳到开发者选项 → 无线调试 →「使用配对码配对设备」，看到 6 位码后下拉通知栏，在通知里输入配对码发送
   - 配对成功会自动尝试开启 5555
   - 若日志显示连接端点拒连（mDNS 记录过期），看无线调试页面显示的端口，在看门狗里填「无线调试连接端口」，点「用手动端口开启 5555」
5. 点「一键启动看门狗」
6. 把看门狗和 Tailscale 都加入三星「永不休眠应用」，电池优化设为不优化

### 日常使用

- 重启手机后不用碰它：看门狗开机自启，自动拉 Tailscale、开无线调试、发现端口、切 5555
- 控制端连接：`adb connect <手机 Tailscale IP>:5555`，首次在手机上授权控制端的 adb 密钥
- scrcpy：`scrcpy -s <手机 Tailscale IP>:5555`（物理屏镜像，支持声音、`--turn-screen-off` 熄面板）
- NAS 桥接形态：NAS 作 tailnet 节点 + adb 客户端 + 浏览器 scrcpy（ws-scrcpy-web 类），任意浏览器打开即可控制；子网路由只解决手机主动访问家里 LAN，控制流量由 NAS 发起连手机 100.x

### 安全收口（强烈建议）

- adb 密钥等于整机 shell 权限，5555 是明文 TCP，只靠 Tailscale 的 WireGuard 包裹；家里 LAN 上任何设备都能摸到该端口
- Tailscale ACL 只允许 NAS 与自己的电脑连手机的 5555 端口
- 手机尽量连隔离 SSID / 访客网；老机型系统已停更，adbd 长期暴露 LAN 有老漏洞风险
- 关闭 NAS 与手机的 Tailscale 节点密钥过期（否则约 180 天被踢下线）
- 安卓只能同时开一个 VPN，手机上其他代理类 App 会与 Tailscale 冲突

## 已知坑（三星 OneUI 3.1 / Android 11 实测）

| 现象 | 原因与处理 |
|---|---|
| 配对失败 `PolicyViolation: Only RSA private keys with CRT parameters are supported` | 系统 RSA KeyFactory 解析出的私钥不带 CRT 接口。已修复：把 BouncyCastle 提至安全提供者第一位，启动做身份自检，失败自动轮换密钥 |
| 通知栏配对无反应 | 配对工作已改到前台服务执行（广播接收器进程易被回收），并加结果通知 |
| 「开启无线调试」显无权限 | 自授只在开 5555 时做、5555 已开时跳过。已修复：按钮与巡检都会经 5555 补自授 |
| 开 5555 一直拒连，日志端口与无线调试页面对不上 | mDNS 连接记录过期（广播旧端口、活端口不在发现结果里），`service.adb.tls.port` 属性读空。已修复：候选逐个探测 + `/proc/net` + 回环扫描兜底 + 手动端口入口 |
| 开无线调试后 5555 掉线 | 正常轮换：adbd 切到无线调试模式，看门狗随后自动切回 5555，无线调试随之关闭。5555 开着时不需要无线调试 |

## 从源码构建

- JDK 17、Android SDK platform 36、build-tools 36.0.0
- Gradle 8.9+（AGP 8.9.1、Kotlin 2.2.20）
- 依赖：`com.flyfishxu:kadb:2.1.1`（2.1.2+ 需 compileSdk 37）、`org.bouncycastle:bcprov-jdk18on:1.83`、kotlinx-coroutines-android 1.7.3；spake2-java 在 JitPack，`settings.gradle.kts` 已配仓库

```bash
gradle :app:assembleDebug
# 产物 app/build/outputs/apk/debug/app-debug.apk
```

注意：debug 签名决定覆盖安装兼容性。自己构建的包与 Releases 里的包签名不同，互装需先卸载（配对身份与设置会丢失，需重新配对）。

## 版本记录

- v0.1.8：常规候选全拒时 `/proc/net` + 回环端口扫描自动发现
- v0.1.7：读 `service.adb.tls.port` 属性 + 手动连接端口入口（手动端口实测开 5555 成功并自授）
- v0.1.6：mDNS 候选全收集 + 逐个 TCP 探测
- v0.1.5：连接尝试本机全部网卡地址
- v0.1.4：连 mDNS 发现的真实 IP，拒连回退回环
- v0.1.3：BouncyCastle 置首位修复三星配对 PolicyViolation，启动身份自检
- v0.1.2：经 5555 补自授 `WRITE_SECURE_SETTINGS`
- v0.1.1：狗头图标，通知配对改前台服务执行
- v0.1.0：首版，手动配对可用

## 许可

应用代码 MIT。第三方依赖遵循各自许可：Kadb、spake2-java（GPL-3.0）、BouncyCastle、kotlinx-coroutines。
