# 更新日志

格式参照 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.0.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

本仓从 1.1.9.2 起记录。1.1.9.1 及更早版本的更新日志与安装包见归档仓 [Lin-Shizuku](https://github.com/Linwan-yn/Lin-Shizuku)。

每条的写法：一件事一条，先说结果，再说机制；超长内容拆行不堆在一句里。

## [1.1.9.4] - 2026-12-30

### 新增

- 无障碍保护：系统关掉无障碍后自动补回启用列表，设置页可看状态与累计恢复次数
  - 巡检点：前台保活 15 秒、进程守护 2 分钟、打开 App 各一次，关掉保活也能兜底
  - 缺少写权限时如实提示「需先激活一次服务端」，不再静默失败
- 模块能力分级：Shell / 部分 Root / 需 Root 三档，附 nohup、setsid、busybox 等命令预检
- 模块 ZIP 支持多一层目录，`action.sh` 全链路（run.sh → action.sh → service.sh）可用

### 变更

- 安装包签名补齐 v3：此前只有 v2，vivo / OriginOS 会以「签名方案不完整」拒装
- 自动配对等待由 1200ms 收到 400ms，进入配对即预热密钥，失败再补试一次

### 修复

- 服务已启动、配对页却停在「连接 ADB 服务」：就绪复核改常驻，60 秒无进展给出明确原因
- 刚安装什么都没做就推「服务端恢复失败」：新增「曾经成功启动过」判据，没启动过不报警
- 配对成功通知仍停「正在配对…」：页面成功即收口通知，另加 45 秒工作超时
- 模块开关自己关闭：同一模块被两套路径重复算指纹，改为先取内部 id 集合
- 模块脚本跑在副本目录：执行根改为模块自部署目录优先
- 模块部署根不可写：自动重建并回显结果
- 模块私有目录 shell 读不到：改由 stdin 搬运 tar 镜像到 `/data/local/tmp`
- 模块 WebUI 自检全红：桥命令不再切进无权限目录

## [1.1.9.3] - 2026-12-24

### 新增

- 服务端日志并入客户端 logcat 摘录，客户端失败与服务端证据落在同一条时间轴上

### 变更

- 底部导航默认材质改为「原生液态玻璃」，已手动选过的档位不受影响
- 服务端运行日志轮转阈值 200KB → 1MB，连点压测不再只留尾部
- 重启服务改为首用服务端自身身份，不再先走无线调试脚本通道

### 修复

- UserService 记录跨启动复用：上一轮的死亡回调迟到会误杀新一轮连接，AutoJS6 因此每 53ms 断连、30 秒判超时自杀
- `IRemoteProcess` 事务号整体错位一位：客户端取流拿到 null 管道，报空 NPE，症状与「没连上」几乎一样
- 进程收尾时机：先等 stdin 搬完再关流，`exitValue` 不再误抛异常，进程 fd 全部释放
- 管道真实异常被吞：`onTransact` 抛出时按 Parcel 格式回写，客户端不再只看到空 NPE
- 宿主协程崩溃连坐整个 UserService 进程，改为只留痕不退出
- 旧实例清理失效：判据由 comm 改 cmdline + starttime 台账，三个服务端不再同时空转
- 重启服务必失败：判据由管理器读不到的日志改为 Binder 换代，失败也不再空打无线调试
- 管理器死亡回调累积：改为只在新建连接时注册一次
- `attachUserService` 补 adapter 层通知，客户端不再等满 20 秒重建
- 安全 APK 根目录改为按可写性探测，不再因历史 root 目录反复 EACCES

## [1.1.9.2] - 2026-12-23

### 新增

- 更新包下载改由前台服务 `UpdateDownloadService` 承载
  - 常驻进度通知：`19% · 12.4 MB / 64.5 MB`
  - 切后台、退出设置页都不再中断
  - 完成与失败在同一通知位改写文案，点击直达「软件更新」页
- 模块卡片支持 `module.prop` 的 `banner=` 封面
  - 卡片顶部 104dp 圆角横幅 + 下沿渐变遮罩
  - 三级回退读取（缓存 → 直读 → shell 取回），并落盘缓存
- WebUI 改用 `https://lin.webui/` 虚拟域
  - 由 `WebViewAssetLoader` 按请求流式读取 `webroot`，零复制零落地
  - 内容指纹未变时跳过重复复制

### 变更

- 模块 description 不再截断为 3 行，改为 13sp / 行高 19sp 自然换行

### 修复

- UserService：`createPackageContextAsUser` 之前先回填 `mBoundApplication.appInfo`
  - 此前该字段为 null，平台 Context 构造必然 NPE，只能退到手动构造
- UserService：`Application.attach` 后补 `LoadedApk.mApplication`
  - 修复 `Application.onCreate` 每轮抛 `getApplicationContext(...) must not be null`
  - AutoJS 等应用因此不再每 30 秒重建一次用户服务
- `Application.onCreate` 失败日志改打完整 cause 链与现场探针，不再只有 message 为 null 的外层异常
