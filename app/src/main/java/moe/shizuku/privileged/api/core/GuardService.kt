package moe.shizuku.privileged.api.core

import moe.shizuku.privileged.api.R
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.app.PendingIntent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import moe.shizuku.privileged.api.util.AdbWirelessHelper

/**
 * A4（90n 实现）：双进程互守守护服务（独立进程 :guard）。
 *
 * 开启「进程守护」后：
 *  1. 服务端守护：LinCore / Shizuku 兼容服务端未运行时自动重启
 *     （优先 Root 启动；Root 不可用且开启 TCP 模式时走 127.0.0.1:端口 无线通道）；
 *  2. 主进程守护：主应用进程被系统回收后自动拉起 MainActivity。
 *
 * 防风暴：重启带 30s 冷却；连续失败会拉长间隔（最多 5 分钟）；
 * 关闭开关或 stop 后立即停止轮询并进入终止态。
 */
class GuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var running = false
    @Volatile private var wasLastRunning = false
    @Volatile private var lastSuccessLogAt = 0L
    @Volatile private var lastGuideAt = 0L

    /** 无障碍巡检节流计数：每 4 轮 tick（健康态约 2 分钟）检查一次。 */
    private var a11yTickCount = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification("LinCore 进程守护", "守护服务端与主进程，崩溃自动恢复"))
        Log.i(TAG, "GuardService created (进程 :guard)")
        DiagnosticLog.append("[进程守护] :guard 服务已创建")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // #119 理论隐患加固：系统粘性重建（START_STICKY）时复查开关；用户已关闭进程守护，
        // 不得被系统重建残留为存活 :guard 进程。
        if (!Prefs.processGuard) {
            runCatching { stopSelf() }
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            Log.i(TAG, "GuardService started")
            DiagnosticLog.append("[进程守护] 守护轮询已启动（健康 30s / 异常 5s，连续失败退避至 5min）")
            job = scope.launch {
                var failStreak = 0
                while (isActive && running) {
                    try { tick(failStreak) } catch (e: Throwable) { Log.w(TAG, "guard tick 异常", e) }
                    // 健康态（上一轮运行）30s 探活一次，降低空闲空转与唤醒；异常期保持 5s 快速重试；
                    // 连败 ≥5 退避 5min。异常恢复速度不削弱，仅拉低健康时的轮询密度。
                    val interval = when {
                        failStreak >= 5 -> 300_000L
                        failStreak > 0 -> 5_000L
                        else -> HEALTHY_HEARTBEAT_MS
                    }
                    delay(interval)
                    if (ShizukuManager.isRunningCompat()) failStreak = 0 else failStreak++
                }
            }
        }
        return START_STICKY
    }


    /** 服务端消失时的现场快照：两个日志文件各自最后一行（含时间戳）。 */
    private fun serverLastActivity(): String {
        fun tail(f: java.io.File): String? = runCatching {
            if (!f.exists()) return@runCatching null
            val len = f.length()
            if (len == 0L) return@runCatching null
            val start = if (len > 4096) len - 4096 else 0L
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8).lineSequence().lastOrNull { it.isNotBlank() }
            }
        }.getOrNull()
        val dir = java.io.File("/data/local/tmp/LinCore/Lin/log")
        val launchTail = tail(java.io.File(dir, "Lin_server_launch.log"))
        val runtimeTail = tail(java.io.File(dir, "Lin_server_runtime.log"))
        val launchTxt = launchTail?.let { if (it.length > 100) it.take(100) + "…" else it } ?: "（无/不可读）"
        val runtimeTxt = runtimeTail?.let { if (it.length > 100) it.take(100) + "…" else it } ?: "（无/不可读）"
        return "launch 末行=$launchTxt ｜ runtime 末行=$runtimeTxt"
    }

    private suspend fun tick(failStreak: Int) {
        // 无障碍保护：与保活模式解耦，standard 模式（只有进程守护）也照样守护。
        // 每 4 轮巡检一次，单次只是 Settings 读写，成本极低。
        if (Prefs.accessibilityGuard && (a11yTickCount++ % 4) == 0) {
            runCatching { AccessibilityGuard.ensure(this) }.onSuccess {
                if (it == AccessibilityGuard.Result.RESTORED) {
                    Log.i(TAG, "无障碍保护：检测到被系统关闭，已补回启用列表")
                }
            }
        }
        // 1. 服务端未运行 → 重启（带冷却）
        val running = ShizukuManager.isRunningCompat()
        // 用户主动点过「停止」：守护不再自动拉起。否则 30 秒冷却一过 here 会用 root 通道
        // 把服务端悄悄拉回来，用户接着走无线调试配对时 ADB 通道看到 root 服务端已在跑，
        // 按跳过逻辑不换身份，界面上就一直是「运行身份 root」。
        // 标记由任何一次 startService 清除，所以用户点启动/配对后守护立即恢复。
        val userStopped = ShizukuManager.isUserStopped(this)
        if (running) ShizukuManager.markServiceEverStarted(this)
        // 从未成功启动过（刚装完、还没配对、也没点过启动）：这里的「未运行」不是故障，
        // 别去尝试恢复、更别推「服务端恢复失败」——没 ADB、没配对，恢复必然失败，
        // 用户看到的就是「我什么都没做它就在报错」。
        val everStarted = ShizukuManager.hasServiceEverStarted(this)
        if (!running) {
            // 启动宽限：刚有人（主进程点启动 / 本服务自己上一轮）发起过启动，
            // binder 可能还没 ready。此时判失败会推「服务端还在启动」的假失败通知。
            // 宽限期只跳过「恢复判定」，后面的主进程存活检查仍要跑——
            // 直接 return 会让「主进程被回收」这段逻辑在启动窗口内失灵。
            val inGrace = ShizukuManager.msSinceStartRequest(this) < START_GRACE_MS
            if (inGrace) Log.d(TAG, "服务端未运行，但处于启动宽限期，跳过恢复判定")
            val now = System.currentTimeMillis()
            if (!everStarted) {
                // 从未成功启动过：静默等待用户自己去配对/启动，不发任何失败通知
                Log.d(TAG, "服务端从未成功启动过，守护不介入（等用户配对或启动）")
            } else if (!inGrace && !userStopped && now - lastRestartAt >= RESTART_COOLDOWN_MS) {
                lastRestartAt = now
                DiagnosticLog.append("[进程守护] 检测到服务端未运行，尝试恢复（连续失败 ${failStreak + 1} 次）")
                // 2026-12-20 真机：服务端在 10:39→10:59 之间静默消失（10652），launch.log
                // 里既没有「=== LinServer 启动 ===」之后的新记录、也没有任何退出痕迹，
                // 事后无从判断「被系统回收」还是「自己退了」。这里在发现消失的当口把两个
                // 日志文件的最后一行打出来，至少留下消失前的最后活动时间与内容。
                DiagnosticLog.append("[进程守护] 服务端消失现场：${serverLastActivity()}")
                val ok = tryRestartServer()
                Log.i(TAG, if (ok) "守护重启服务端成功" else "守护重启服务端失败（连续 $failStreak 次）")
                DiagnosticLog.append(if (ok) "[进程守护] 恢复服务端成功" else "[进程守护] 恢复服务端失败（连续 ${failStreak + 1} 次，退避等待）")
                if (ok) {
                    refreshForeground("LinCore 进程守护", "守护运行中，服务端已就绪")
                    // 服务端已就绪：撤掉「恢复失败」引导条，否则它会一直挂在通知栏，
                    // 与上面那条「已就绪」并存，看起来像还在失败。
                    dismissRecoveryGuide()
                } else {
                    refreshForeground("LinCore 进程守护", "服务端恢复失败（连续 ${failStreak + 1} 次），退避等待")
                    showRecoveryGuide(afterWaiting = true)
                }
            } else if (!inGrace) {
                Log.d(
                    TAG,
                    if (userStopped) "服务端未运行，用户已主动停止，守护不拉起"
                    else "服务端未运行，但处于 30s 恢复冷却期，跳过"
                )
            }
        } else {
            // #140 正向探活留痕：失败→成功翻转时立即记一条；持续成功每 5min 一条心跳，避免 5s 轮询刷屏。
            // 用于真机回归直接确认 :guard 进程已 ping 通 Lin/Shizuku binder，而非只靠失败计数反推。
            val now = System.currentTimeMillis()
            if (!wasLastRunning || now - lastSuccessLogAt >= SUCCESS_HEARTBEAT_MS) {
                DiagnosticLog.append("[跨进程] :guard 探活成功，binder 已就绪")
                Log.i(TAG, "guard 探活成功: binder online")
                lastSuccessLogAt = now
            }
            refreshForeground("LinCore 进程守护", "守护运行中，服务端已就绪")
            // 服务端在跑就一律撤掉失败引导条。不能只在「本服务恢复并成功」那条分支撤：
            // 服务也可能是被系统重拉、开机自启、用户手动点启动、或另一个进程（强力保活）
            // 恢复起来的，那些路径都走不到恢复成功分支，引导条就会一直挂在通知栏，
            // 与上面这条「已就绪」并存，看起来像还在失败（2026-12-21 03:10 真机现场）。
            // cancel 一条不存在的通知开销可忽略，无需额外标志位去判断它是否存在。
            dismissRecoveryGuide()
        }
        wasLastRunning = running
        // 2. 主进程被系统回收 → 拉起 MainActivity
        if (!isMainProcessAlive()) {
            Log.i(TAG, "主进程不在，拉起 MainActivity")
            DiagnosticLog.append("[进程守护] 主进程不在，拉起 MainActivity")
            runCatching {
                val intent = Intent(this, moe.shizuku.privileged.api.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                startActivity(intent)
            }
        }
    }

    /** 重启服务端：Root 优先（start.sh 按进程名精确清理，绝不误杀 :guard），
     *  仅 Root 不可用时才走 TCP/无线调试通道（杀旧进程存在连坐同 uid 进程的风险——
     *  1.1.2 起 Root 优先策略防自杀）。 */
    private suspend fun tryRestartServer(): Boolean {
        // Root 路径（含 A3 降权逻辑，由 startService 内部处理）
        if (ShizukuManager.isRooted()) {
            DiagnosticLog.append("[进程守护] 恢复通道：Root 启动（start.sh 精确清理，不误伤 :guard）")
            val result = ShizukuManager.startService(this)
            Log.d(TAG, "guard Root 重启: ${result.take(120)}")
            // startService 只保证「脚本跑完了」，native starter 拉起 app_process 到 binder
            // 可 ping 还要 1~3 秒。立即 isRunningCompat() 会把这个正常窗口判成失败，
            // 于是一次恢复既推「恢复失败」又发引导通知，而服务端其实马上就起来了。
            if (ShizukuManager.waitForBinder(ROOT_RESTART_WAIT_MS)) return true
            DiagnosticLog.append("[进程守护] Root 恢复未就绪（已等待 ${ROOT_RESTART_WAIT_MS / 1000}s）：${result.take(80)}")
        } else {
            DiagnosticLog.append("[进程守护] 设备无 Root，Root 通道跳过")
        }
        // TCP 固定端口通道（127.0.0.1 无需 WiFi）——仅在 Root 不可用/失败后兜底
        if (Prefs.tcpMode) {
            DiagnosticLog.append("[进程守护] 恢复通道：TCP 无线调试（127.0.0.1:${Prefs.tcpPort}）")
            try {
                val helper = AdbWirelessHelper()
                val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                helper.startShizukuViaAdb(
                    ctx = this,
                    host = "127.0.0.1",
                    port = Prefs.tcpPort,
                    coroutineScope = scope,
                    onOutput = { Log.d(TAG, "guard TCP 恢复: ${it.trim()}") },
                    onError = { Log.w(TAG, "guard TCP 恢复失败", it) },
                    onSuccess = { deferred.complete(true) },
                    tcpMode = false,
                    useSu = Prefs.wirelessSu
                )
                kotlinx.coroutines.withTimeoutOrNull(RESTART_TIMEOUT_MS) { deferred.await() }
                // 与 Root 通道同口径：adb 命令返回只代表 shell 执行完，binder 就绪要再等。
                // 无 root 设备走的就是这条通道，立即 isRunningCompat() 会把「正在启动」
                // 判成失败，于是服务已经在跑、通知栏还在推「自动恢复失败」。
                if (ShizukuManager.waitForBinder(ROOT_RESTART_WAIT_MS)) return true
                DiagnosticLog.append("[进程守护] TCP 恢复未就绪（已等待 ${ROOT_RESTART_WAIT_MS / 1000}s）")
            } catch (e: Throwable) {
                Log.w(TAG, "guard TCP 恢复异常", e)
                DiagnosticLog.append("[进程守护] TCP 恢复异常: ${e.message?.take(80)}")
            }
        } else {
            DiagnosticLog.append("[进程守护] TCP 模式未开启，无兜底通道")
        }
        return false
    }

    /** 主应用进程存活判断（本应用进程；getRunningAppProcesses 对第三方仅返回本应用）。 */
    private fun isMainProcessAlive(): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val myPid = android.os.Process.myPid()
            am.runningAppProcesses?.any { it.pid == myPid } != false
        } catch (_: Throwable) {
            true // 无法判断时视为存活，避免误拉起
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val channelId = "guard"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "进程守护", NotificationManager.IMPORTANCE_MIN)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        return Notification.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    /** N1：用最新任务结果刷新前台守护通知（IMPORTANCE_MIN 不发声，仅文案随恢复结果更新）。 */
    private fun refreshForeground(title: String, text: String) {
        val key = "$title|$text"
        if (key == lastForegroundKey) return   // 文案没变不重复 notify，避免通知时间反复跳「现在」
        lastForegroundKey = key
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(title, text))
        }
    }

    /** N2：三通道恢复全失败后发可点击引导通知，60s 冷却去重，点击回首页重新启动/配对。 */
    private fun showRecoveryGuide(afterWaiting: Boolean = false) {
        // 只有「等待过 binder 仍然没起来」才允许引导用户手动介入；
        // 没等待的调用点一律不推，避免服务端正在启动时先把人引去重配。
        if (!afterWaiting) return
        val now = System.currentTimeMillis()
        if (now - lastGuideAt < GUIDE_COOLDOWN_MS) return
        lastGuideAt = now
        // 复核窗口：tryRestartServer 返回不代表恢复流程真的走完——app_process fork 之后
        // 还要 JVM 冷启（实测 ~4s）+ binder 桥接。原来这里是同步发通知，重启后常见
        // 「通知说失败，点进首页却显示运行中」：主进程一拉 binder 就通了，而 :guard 在
        // 自己的进程里判的是另一个缓存。延迟 3 秒再复核一次，能吸收掉这段窗口。
        Handler(Looper.getMainLooper()).postDelayed({
            if (ShizukuManager.isRunningCompat()) {
                dismissRecoveryGuide()
                return@postDelayed
            }
            // 进程已起、只是 binder 还没桥接（开机冷启、主进程尚未拉起时最典型）：
            // launch.log 仍在写入说明服务端活着，不该推「失败」。只纠正前台文案。
            if (ShizukuManager.serverLaunchLogActiveWithin(BINDER_BRIDGE_GRACE_MS)) {
                refreshForeground("LinCore 进程守护", "服务端已启动，正在连接…")
                DiagnosticLog.append("[进程守护] 恢复判定复核：服务端进程仍在写日志，判为桥接中，不发失败引导")
                return@postDelayed
            }
            postRecoveryGuideNotification()
        }, RECOVERY_RECHECK_DELAY_MS)
    }

    private fun postRecoveryGuideNotification() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(RECOVERY_CHANNEL_ID, "恢复引导", NotificationManager.IMPORTANCE_DEFAULT)
                getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                this, 0x93,
                Intent(this, moe.shizuku.privileged.api.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, RECOVERY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("LinCore")
                .setContentText("服务端自动恢复失败，点击进入首页重新启动 / 配对")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build()
            getSystemService(NotificationManager::class.java).notify(GUIDE_NOTIFICATION_ID, notification)
        }
    }

    /** 服务端恢复后撤销引导条；与强力保活共用同一个通知 ID，两边撤的都是同一条。 */
    private fun dismissRecoveryGuide() {
        runCatching { getSystemService(NotificationManager::class.java).cancel(GUIDE_NOTIFICATION_ID) }
    }

    override fun onDestroy() {
        running = false
        job?.cancel()
        job = null
        Log.i(TAG, "GuardService stopped")
        DiagnosticLog.append("[进程守护] :guard 服务已停止（onDestroy）——若为异常消失，进程级兜底将在下次进程创建时重新拉起")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuardService"
        private const val NOTIFICATION_ID = 0x91
        /** 引导通知 ID 与 channel 必须与 [StrongKeepAliveService] 完全一致：
         *  两个服务分属 :guard 与主进程，各自独立判断恢复失败，各推一条就会出现
         *  「进程守护 恢复失败」+「LinCore 自动恢复失败」两条说同一件事的通知。 */
        private const val GUIDE_NOTIFICATION_ID = 0x92
        private const val RECOVERY_CHANNEL_ID = "recovery_guide"
        /** Root 恢复后等待 binder 就绪的上限。 */
        private const val ROOT_RESTART_WAIT_MS = 10_000L
        /** 启动宽限期：这段时间内只观测不判失败，避免把「正在启动」当「恢复失败」推送。 */
        private const val START_GRACE_MS = 15_000L
        private const val RESTART_COOLDOWN_MS = 30_000L
        /** 发失败引导前的复核延迟：吸收「app_process 已 fork、binder 尚未桥接」的窗口。 */
        private const val RECOVERY_RECHECK_DELAY_MS = 3_000L
        /** launch.log 仍在此时间内有写入 → 判定服务端进程活着、只是桥接没走完。 */
        private const val BINDER_BRIDGE_GRACE_MS = 180_000L
        /** 持续健康时的心跳留痕间隔。原 5 分钟一条，实测 2.5 小时刷了 41 条同一句话，
         *  把启动脚本/root 探测这些真正有用的记录全压掉了。失败→成功翻转仍即时记录，
         *  心跳只用来证明「长时间没断」，1 小时足够。 */
        private const val SUCCESS_HEARTBEAT_MS = 3_600_000L
        /** 健康态（服务端在跑）探活间隔：30s 一次，降低空闲空转；异常期仍 5s 快速重试。 */
        private const val HEALTHY_HEARTBEAT_MS = 30_000L
        /** 辅助通道（TCP/无线）恢复等待超时，与强力保活对齐，避免两服务口径不一。 */
        private const val RESTART_TIMEOUT_MS = 20_000L
        /** 恢复失败引导通知去重冷却，避免每次轮询失败都刷一条。 */
        private const val GUIDE_COOLDOWN_MS = 60_000L
        @Volatile private var lastRestartAt = 0L
        @Volatile private var lastForegroundKey: String? = null

        /** 1.1.9.3：返回是否真的发出启动请求。锁屏/后台限制下 startForegroundService 会抛
         *  BackgroundServiceStartNotAllowedException，以前被静默吞掉，日志里只剩假成功。 */
        fun start(context: Context): Boolean = runCatching {
            val intent = Intent(context, GuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        }.getOrDefault(false)

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, GuardService::class.java))
            }
        }
    }
}
