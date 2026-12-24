# LinCore

基于 Shizuku 13.5.4 与 Sui 深度定制的授权管理工具。保留原版全部能力，另加无线调试自启、进程守护、模块 WebUI、内置更新等系统级功能，装好即用。

`v1.1.9.3` · 包名 `lin.core` · Android 7.0+ · 无线调试 / ADB / Root

## 特性

- **三种启动方式** —— 无线调试（无需电脑）、连接电脑 ADB、Root 直启
- **开机自启** —— Root → 本地回环 → mDNS 三通道恢复
- **断网不断服务** —— 切 TCP 模式后断开 WiFi，服务仍在运行
- **进程守护** —— 双进程互守，崩溃后自动拉起
- **模块系统** —— 兼容 Magisk 模块目录，内置 WebView 渲染 WebUI
- **应用授权** —— 批量管理使用情况访问、悬浮窗等权限
- **电池优化** —— 白名单管理与电量曲线
- **内置更新** —— 前台服务下载，通知栏进度，切后台不中断

## 下载

| 版本 | 日期 | 安装包 |
| :--- | :--- | :---: |
| **v1.1.9.3** 最新 | 2026-12-24 | [APK](https://github.com/Linwan-yn/LinCore/releases/download/v1.1.9.3/LinCore-1.1.9.3-20261224.apk) |
| v1.1.9.2 | 2026-12-23 | [APK](https://github.com/Linwan-yn/LinCore/releases/download/v1.1.9.2/LinCore-1.1.9.2-20261223.apk) |
| v1.1.9.1 | 2026-12-20 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.9.1) |
| v1.1.8 | 2026-12-17 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.8) |

从 `v1.1.7` / `v1.1.8` 升级的用户请装 **v1.1.9.1**，可直接覆盖，见下方[升级与包名](#升级与包名)。

<details>
<summary>更早版本（v1.1.7 及以前）</summary>

| 版本 | 日期 | 安装包 |
| :--- | :--- | :---: |
| v1.1.7 | 2026-12-07 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.7) |
| v1.1.6 | 2026-12-01 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.6) |
| v1.1.5 | 2026-11-19 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.5) |
| v1.1.4 | 2026-11-14 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.4) |
| v1.1.3 | 2026-11-09 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.3) |
| v1.1.2 | 2026-11-05 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.2) |
| v1.1.1 | 2026-10-21 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.1) |
| v1.1.0 | 2026-10-16 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.0) |
| v1.0.9 | 2026-10-13 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.9) |
| v1.0.8 | 2026-10-08 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.8) |
| v1.0.7 | 2026-10-05 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.7) |
| v1.0.6 | 2026-10-03 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.6) |
| v1.0.5 | 2026-10-01 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.5) |
| v1.0.4 | 2026-09-30 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.4) |
| v1.0.3 | 2026-09-29 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.3) |
| v1.0.2 | 2026-09-27 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.2) |
| v1.0.1 | 2026-09-21 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.1) |
| v1.0.0 | 2026-09-19 | [APK](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.0) |

</details>

## 升级与包名

**从旧版升级，直接装 v1.1.9.1。**

- `v1.1.7` / `v1.1.8` → `v1.1.9.1` —— 同为 `moe.shizuku.privileged.api`，签名一致，直接覆盖安装，配置、授权、模块都保留
- `v1.1.9.2` —— 包名 `lin.core`，等于另一个应用，需单独安装
  - 数据迁移尚未完成：旧版的配置、授权、模块搬不过去，装完是全新状态
  - 想换包名又不想丢配置，建议先继续用 v1.1.9.1，等迁移做完

## 安装

1. 安装 APK 并打开
2. 按引导开启**无线调试**并配对：开发者选项 → 无线调试 → 使用配对码配对设备，在通知栏或应用内输入 6 位配对码
3. 配对成功后自动启动服务，首页显示「正在运行中」

## 最近版本要点

### v1.1.9.3 — 2026-12-24

- 修 UserService 记录跨启动复用：上一轮的死亡回调迟到会误杀新一轮连接，AutoJS6 因此每 53ms 断连、30 秒判超时自杀
- 修 `IRemoteProcess` 事务号整体错位一位：显式 `= N` 让客户端取流拿到 null 管道，报空 NPE，症状像「没连上」
- 修服务端进程收尾：`destroy()` 先等 stdin 数据搬完再关流，进程 fd 全部释放，不再「有时候操作失败」
- 修旧实例清理失效：`app_process` 的 comm 恒为 `main`，按名匹配永远清不掉，三个服务端曾同时空转
- 修「重启服务」必失败：旧判据读的是管理器进不去的目录，恒判失败；改按 Binder 换代判定，且首用服务端自身身份重启
- 底部导航默认改为「原生液态玻璃」；服务端日志轮转放宽到 1MB，长稳压测不再丢前半段

### v1.1.9.2 — 2026-12-23

- 更新包下载改由前台服务承载，通知栏显示进度，切后台不中断
- 修复 UserService 每 30 秒重建：补 `LoadedApk.mApplication`，让 `Application.onCreate` 正常执行
- 模块卡片支持 `module.prop` 的 `banner=` 封面，说明文字不再截断
- WebUI 改 https 虚拟域，内容未变时跳过重复复制

### v1.1.9.1 — 2026-12-20

- `applicationId` 回退至 `moe.shizuku.privileged.api`，保证旧版可直接覆盖升级
- UI 重绘收口，ADB / Shell 脚本链路修复

完整的逐版本明细见 [CHANGELOG.md](CHANGELOG.md)。

## 源码与构建

- 源码在 `main` 分支，可直接克隆；构建步骤见 [BUILD.md](BUILD.md)
- `release/` 目录归档 1.1.9.2 起的 APK，便于与源码比对
- 1.1.9.1 及更早的安装包与更新日志在归档仓 [Lin-Shizuku](https://github.com/Linwan-yn/Lin-Shizuku)
- 仓库不附带签名私钥，自行构建请使用自己的 keystore

## 说明

- 部分实验性功能仍在完善，个别定制 ROM（MIUI / HyperOS）可能需要额外权限配置
- 代码命名空间仍沿用 `moe.shizuku.privileged.api`，便于合并上游补丁，与包名无关

## 开源协议

[MIT License](LICENSE) © 2026 Linwan-yn
