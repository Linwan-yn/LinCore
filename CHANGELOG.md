# 更新日志

格式参照 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.0.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

本仓从 1.1.9.2 起记录。1.1.9.1 及更早版本的更新日志与安装包见归档仓 [Lin-Shizuku](https://github.com/Linwan-yn/Lin-Shizuku)。

每条的写法：一件事一条，先说结果，再说机制；超长内容拆行不堆在一句里。

## [1.1.9.3] - 2026-12-24

### 新增

- 新增 `ClientLogDump`：把客户端侧 logcat 摘录进服务端日志
  - AutoJS6 的 `invalid binder`、bind 失败堆栈只打在客户端 logcat（`WrappedShizuku`），文件日志里一条看不到
  - 服务端以 shell / root 运行，自带 `READ_LOGS`，按 tag 取最近若干行并入 `Lin_server_runtime.log`，客户端证据与服务端日志落在同一时间轴
  - 10 秒节流，广播后与看门狗两处触发不重复抓

### 变更

- 底部导航默认材质由「液态玻璃」改为「原生液态玻璃」（第 5 档）
  - 只改「用户从未点过设置页」这条兜底路径；已落盘的档位原样保留，不会被新默认覆盖
  - 旧档位 1 / 2 / 3 仍映射到 4：它们代表旧的液态实现，语义上是「液态玻璃」不是「原生」
- 服务端运行日志轮转阈值 200KB → 1MB（保尾 800KB）
  - 连点压测下一轮约 588 次命令，200KB 约 20 秒就轮转一次，报告只剩尾部 94 次，`newProcess` / `releaseStreams` 配平计数因此失真
  - `Lin_server_launch.log` 仍为 200KB / 保尾 160KB
- `IRemoteProcess.aidl` 去掉全部 `= N` 显式编号，恢复 AIDL 隐式 1..8
  - 显式写法会让事务号变成 `FIRST_CALL_TRANSACTION + N`，整份接口错位一位
  - `moe.shizuku.server` 与 `com.stellar.server` 两份同步处理
- 重启服务改为首用「服务端自身身份」：旧服务端拉起新实例，新实例 Binder 就绪后旧实例退出
  - 不再先回显 `liblin.so --apk=…` 启动脚本；那份 `start.sh` 只服务 root(su) 通道，自重启走 `newProcess` 直接 fork `app_process`，不读它

### 修复

- UserService 记录按 `launchId` 隔离，修 AutoJS6 每 53ms 断连、30 秒 attach 超时自杀
  - 旧实现 `records[key]` 跨多次启动被复用，上一轮 token 的死亡回调迟到时拿到的是新一轮记录
  - 把刚 attach 上的客户端广播成 `died`，客户端于是每 53ms 重连、30 秒后判超时自杀
  - 现在每次启动分配唯一 `launchId`，迟到的旧回调用它与当前记录对账；`removeUserService` 迟到 300~600ms 也不再误删新一轮
- `onTransact` 抛出的异常按 Parcel 格式写回 reply
  - AIDL 生成的 Stub 不做异常兜底，异常冒出 `onTransact` 后 `Binder.execTransact` 只打印不写 reply
  - 客户端在空 reply 上 `readException()` 读到 0 = 没有异常、`readInt()` 读到 0 = PFD 为 null
  - 服务端真实异常被彻底吞掉，客户端只看到 `AutoCloseOutputStream.<init>` 的空 NPE，症状与「根本没连上」几乎一样
- UserService 进程安装后台崩溃保护，宿主协程崩溃不再连进程一起杀
  - AppOpsNext 的 `ApplicationSharedMemory not initialized` 让 WorkManager 未初始化，后台协程抛 `IllegalStateException` 被 `RuntimeInit` 默认处理成 SIGKILL
  - binder 通道与 AppOps 读写全在这个进程里，崩一次客户端整轮连不上；现在后台线程未捕获异常只留痕，主线程崩溃仍退出
- `destroy()` 收尾先等 stdin 传播线程搬完再关流
  - 直接关 `outputStream` 会打断正在把客户端字节搬进进程 stdin 的线程，命令只送进去一截
  - 表现为 `settings put` 没执行、随后的 `settings get` 读到旧值；现在 join 300ms 后再兜底关流
- `exitValue()` 在进程尚未退出时按官方行为返回 0，不再抛 `IllegalThreadStateException`
- 进程收尾不再泄漏 fd：`in` / `out` / 每次 `getErrorStream` 的 pipe 全部在收尾释放
  - 此前每个进程至少漏 3 个句柄，快速连点时 fd 逼近上限，`createPipe` 失败表现为「有时候操作失败」
  - `destroy()` 改成 20ms 轮询 `exitValue`、上限 4 秒，超时才真正 `destroy`
- 清理旧服务端实例的判据从 `/proc/<pid>/comm` 改成 cmdline 首段优先
  - `app_process` 主线程 comm 恒为 `main`（`setArgV0` 只改 argv[0] / cmdline），按名匹配永远命中不了
  - 清理函数每次「清理 0 个」，三个 `Lin_server` 因此能并存，合计白吃约 170MB
  - 新增 `server_pids.txt` 启动台账（`pid starttime`），cmdline 读不到时回查，必须 starttime 一致才杀，防 pid 复用误杀无关进程
  - 杀完隔 120ms 回读核验：`killProcess` 在 EPERM 下是静默失败，失败要打出来而不是当成功
- 重启服务不再把已经成功的重启判成失败
  - 旧判据读 `/data/local/tmp/LinCore/Lin/log/Lin_server_launch.log` 里的新 PID，该目录属 shell，管理器进不去，恒返回 -1
  - 于是每次都判失败、不杀旧进程，还退到无线调试通道空打 7 轮「未检测到可用端口」
  - 判据改为「Lin Binder 换代」：fork 前抓住旧 Binder，新实例由 `BinderSender` 派发新 Binder，引用不同即成功（20 秒 / 200ms 轮询）
  - 新 Binder 到达后才对旧进程 `exit()`，并保留新实例 bootstrap 的旧实例清理作第二道
  - 失败时若服务端仍在运行，不再回落无线调试，直接提示再点一次；按钮不再卡在「启动中...」
- 管理器 `linkToDeath` 只在新建 client 记录时注册一次
  - 主进程与 `:guard` 每 5 秒重连一次，2 小时内 attach 了 428 + 425 次
  - 旧实现每次 attach 都挂一个回调且从不 unlink，进程一死 41ms 内刷出几百条「管理器进程已死亡」
- `attachUserService` 补通知 adapter 层
  - 此前只喂 manager 层，adapter 拿不到 binder，客户端的 `conn.connected(binder)` 发不出去
  - 表现为客户端等满 20 秒后重建
- 安全 APK 根目录改为按可写性探测
  - 历史路径可能在某次 root 启动时被建成 `root:0700`，此后 shell 身份既不能建锁文件也不能建 `Apk` 子目录（实测 74 次 EACCES）
  - 三个候选按序探测「真的能创建文件」的目录，第一个可写者胜出；锁文件另有 `/data/local/tmp` 兜底
- UserService 的 `TRANSACTION_DESTROY` 改用 oneway 下发
  - 原来同步 `transact` 会一直等对端 `onTransact` 返回，对端被冻结或未实现该 code 时把调用线程长时间挂住
- 服务端关键入口与异常补文件日志：`newProcess`、`addUserService`（含权限校验拒绝）、`getOutputStream` 失败、转发的 `transact`（带 `callingUid` / `callingPid`）
  - 此前这些只进 logcat，AppOpsNext / AutoJS6 的失败在文件日志里完全无痕，排查只能靠猜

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
