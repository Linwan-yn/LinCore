package moe.shizuku.privileged.api.core

import moe.shizuku.privileged.api.R
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.privileged.api.util.AdbWirelessHelper

/**
 * 强力保活（76 轮）：在进程守护之上增加：
 * 1) 闹钟心跳兜底——AlarmManager 周期唤醒（setAndAllowWhileIdle，Doze 下也能执行），
 *    检测服务端是否存活，不存活则自动恢复（Root → TCP 127.0.0.1）；
 * 2) 息屏持续检测——闹钟在息屏/Doze 下仍触发，实现「息屏也持续守护」；
 * 3) 划掉任务后自动复活——onTaskRemoved 主动重新拉起，服务被划掉也能回到运行状态。
 * 耗电量会略微增加（周期闹钟唤醒）。
 */
class StrongKeepAliveService : Service() {

    companion object {
        private const val TAG = "StrongKeepAlive"
        private const val CHANNEL_ID = "strong_keep_alive"
        private const val NOTIFICATION_ID = 43
        /** 必须与 GuardService.GUIDE_NOTIFICATION_ID 相同——两个服务会各自判断恢复失败，
         *  各用各的 ID 就会出现两条内容一样的「自动恢复失败」通知。 */
        private const val GUIDE_NOTIFICATION_ID = 0x92
        private const val RECOVERY_CHANNEL_ID = "recovery_guide"

        /** 辅助通道（TCP/无线）恢复等待超时，与进程守护对齐，避免两服务口径不一。 */
        private const val RESTART_TIMEOUT_MS = 20_000L

        /** Root 恢复后等待 binder 就绪的上限，与 GuardService 对齐。 */
        private const val ROOT_RESTART_WAIT_MS = 10_000L

        /** 启动宽限期，与 GuardService 对齐。 */
        private const val START_GRACE_MS = 15_000L

        /** 发失败引导前的复核延迟，与 GuardService 对齐。 */
        private const val RECOVERY_RECHECK_DELAY_MS = 3_000L

        /** launch.log 仍在此时间内有写入 → 判为「进程活着、桥接未完成」。 */
        private const val BINDER_BRIDGE_GRACE_MS = 180_000L

        /** 上一次写到前台通知的文案，用于去抖。 */
        @Volatile private var lastForegroundKey: String? = null

        /** 恢复冷却：闹钟/亮屏/解锁/充电多路唤醒共用，避免并发重复发起恢复。 */
        private const val RESTART_COOLDOWN_MS = 30_000L

        /** 恢复失败引导通知去重冷却。 */
        private const val GUIDE_COOLDOWN_MS = 60_000L

        /** 1.1.2：唤醒广播是否已注册（onDestroy 注销用）。 */
        @Volatile private var wakeRegistered = false

        /** 心跳周期：10 分钟一次（精确闹钟，Doze 下也能执行）。 */
        const val HEARTBEAT_MS = 10 * 60_000L

        const val ACTION_ALARM = "moe.shizuku.privileged.api.action.STRONG_KEEP_ALIVE_ALARM"

        /** 闹钟广播移交服务执行恢复：广播本身不持有 goAsync/长等待（对齐 #117 载体模式）。 */
        const val ACTION_RECOVER = "moe.shizuku.privileged.api.action.STRONG_KEEP_ALIVE_RECOVER"

        fun start(ctx: Context) {
            try {
                val intent = Intent(ctx, StrongKeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "start failed", e)
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, StrongKeepAliveService::class.java))
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(alarmPendingIntent(ctx))
            } catch (_: Throwable) {}
        }

        fun scheduleAlarm(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = alarmPendingIntent(ctx)
                val triggerAt = System.currentTimeMillis() + HEARTBEAT_MS
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    // 1.1.2（T6 心跳升级）：Doze 下用精确闹钟（USE_EXACT_ALARM 声明即授），
                    // 避免 setAndAllowWhileIdle 在深度 Doze 被大幅推迟导致心跳中断；
                    // 无精确闹钟权限（极少 ROM 拒绝）时回退 setAndAllowWhileIdle。
                    try {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } catch (_: SecurityException) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "schedule failed", e)
            }
        }

        fun alarmPendingIntent(ctx: Context): PendingIntent {
            val intent = Intent(ctx, StrongKeepAliveReceiver::class.java)
                .setAction(ACTION_ALARM)
            return PendingIntent.getBroadcast(
                ctx, 0x57, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        /**
         * 三通道恢复：Root → TCP 127.0.0.1 → 上次成功无线端口。
         * 闹钟心跳与亮屏/解锁/充电即时探活共用同一套兜底，避免即时探活只走 Root、
         * 非 Root 设备亮屏后服务掉了起不来。
         */
        suspend fun recoverServer(context: Context, scope: CoroutineScope): Boolean {
            // 1. Root 启动（start.sh 按进程名精确清理，不误伤 :guard）
            if (ShizukuManager.isRooted()) {
                DiagnosticLog.append("[强力保活] 恢复通道：Root 启动")
                val result = ShizukuManager.startService(context)
                Log.d(TAG, "Root 恢复: ${result.take(100)}")
                // 与 :guard 同口径：startService 只代表脚本执行完，binder 就绪要再等 1~3s。
                // 不等就判失败会把「正在启动」当成「恢复失败」，连推失败文案与引导通知。
                if (ShizukuManager.waitForBinder(ROOT_RESTART_WAIT_MS)) {
                    DiagnosticLog.append("[强力保活] Root 恢复成功")
                    return true
                }
                DiagnosticLog.append("[强力保活] Root 恢复未就绪（已等待 ${ROOT_RESTART_WAIT_MS / 1000}s）：${result.take(80)}")
            } else {
                DiagnosticLog.append("[强力保活] 设备无 Root，Root 通道跳过")
            }
            // 2. TCP 模式固定端口（127.0.0.1，无需 WiFi）——Root 失败后兜底
            if (Prefs.tcpMode) {
                DiagnosticLog.append("[强力保活] 恢复通道：TCP 无线调试（127.0.0.1:${Prefs.tcpPort}）")
                try {
                    val helper = AdbWirelessHelper()
                    val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    helper.startShizukuViaAdb(
                        ctx = context,
                        host = "127.0.0.1",
                        port = Prefs.tcpPort,
                        coroutineScope = scope,
                        onOutput = { Log.d(TAG, "TCP 恢复: ${it.trim()}") },
                        onError = { Log.w(TAG, "TCP 恢复失败", it) },
                        onSuccess = { deferred.complete(true) },
                        tcpMode = false,
                        useSu = Prefs.wirelessSu
                    )
                    kotlinx.coroutines.withTimeoutOrNull(RESTART_TIMEOUT_MS) { deferred.await() }
                    // adb 命令返回 ≠ binder 就绪。无 root 设备只走这条通道，
                    // 立即判会把「正在启动」当「恢复失败」，服务已在跑却推失败通知。
                    if (ShizukuManager.waitForBinder(ROOT_RESTART_WAIT_MS)) {
                        DiagnosticLog.append("[强力保活] TCP 恢复成功")
                        return true
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "TCP 恢复异常", e)
                    DiagnosticLog.append("[强力保活] TCP 恢复异常: ${e.message?.take(80)}")
                }
            }
            // 3. 上次成功的无线调试端口：配对密钥与端口仍在，可直接复用。
            val lastPort = runCatching {
                context.getSharedPreferences("boot_auto", Context.MODE_PRIVATE)
                    .getInt("last_adb_port", 0)
            }.getOrDefault(0)
            if (lastPort in 1..65535) {
                DiagnosticLog.append("[强力保活] 恢复通道：无线调试（上次端口 $lastPort）")
                try {
                    val helper = AdbWirelessHelper()
                    val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    helper.startShizukuViaAdb(
                        ctx = context,
                        host = "127.0.0.1",
                        port = lastPort,
                        coroutineScope = scope,
                        onOutput = { Log.d(TAG, "无线恢复: ${it.trim()}") },
                        onError = { Log.w(TAG, "无线恢复失败", it) },
                        onSuccess = { deferred.complete(true) },
                        tcpMode = Prefs.tcpMode,
                        tcpPort = Prefs.tcpPort,
                        useSu = Prefs.wirelessSu
                    )
                    kotlinx.coroutines.withTimeoutOrNull(RESTART_TIMEOUT_MS) { deferred.await() }
                    // 同上：delay(2s) 只是经验值，改为轮询等 binder，避免固定时长不够。
                    if (ShizukuManager.waitForBinder(ROOT_RESTART_WAIT_MS)) {
                        DiagnosticLog.append("[强力保活] 无线调试恢复成功")
                        return true
                    }
                    DiagnosticLog.append("[强力保活] 无线调试恢复未就绪（端口已失效，需重新配对启动）")
                } catch (e: Throwable) {
                    Log.w(TAG, "无线恢复异常", e)
                    DiagnosticLog.append("[强力保活] 无线恢复异常: ${e.message?.take(80)}")
                }
            } else {
                DiagnosticLog.append("[强力保活] 无线调试无历史端口记录，无兜底通道")
            }
            return false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Volatile private var lastRestartAt = 0L
    @Volatile private var lastGuideAt = 0L

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification("LinCore", "强力保活运行中，息屏也持续守护服务"))
        scheduleAlarm(this)
        startAccessibilityHeartbeat()
        // 1.1.2（T6 补充唤醒源）：亮屏/充电广播触发即时探活——系统高压清进程往往发生在
        // 息屏待机期，亮屏/充电是最早的「系统压力解除」信号，此时立即自检恢复（比等
        // 闹钟心跳更早介入）。SCREEN_ON 无法静态注册，只能服务存活期动态监听。
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(wakeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(wakeReceiver, filter)
            }
            wakeRegistered = true
        }
        Log.d(TAG, "强力保活已启动，心跳周期 ${HEARTBEAT_MS / 60000} 分钟 + 无障碍 15s 心跳 + 亮屏/充电即时探活")
        DiagnosticLog.append("[强力保活] 服务已启动：精确闹钟心跳 + 亮屏/充电即时探活")
    }

    /** 亮屏/解锁/充电即时探活接收器：与心跳共用三通道恢复，不再只走 Root。 */
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d(TAG, "唤醒广播：${intent.action}，立即探活")
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (!Prefs.strongKeepAlive) return@launch
                    if (ShizukuManager.isRunningCompat()) {
                        // 服务在跑：顺手把上一次失败留下的引导条和「恢复失败」文案纠正回来。
                        // 恢复成功的可能不是本服务（用户在首页手动启动、系统重拉、:guard 先恢复），
                        // 那些路径不会走到成功分支，通知就会一直停在失败态。
                        dismissRecoveryGuide()
                        refreshForeground("LinCore", "强力保活运行中，服务端已就绪")
                        return@launch
                    }
                    // 用户主动点过「停止」：强保活也不能用 Root 通道把服务端拉回来。
                    // strong 是默认保活模式，亮屏/解锁/充电都会走到这里；不拦的话用户
                    // 点停止后几秒内服务端就被 Root 起回来，界面上永远是「运行身份 root」，
                    // 再走无线调试配对时 ADB 通道看到 root 在跑直接跳过，身份换不掉。
                    if (ShizukuManager.isUserStopped(context)) {
                        DiagnosticLog.append("[强力保活] ${intent.action} 探活：用户已主动停止，不恢复")
                        refreshForeground("LinCore", "已停止（用户主动）")
                        dismissRecoveryGuide()
                        return@launch
                    }
                    // 从未成功启动过（刚装完、没配对也没点过启动）：这不是故障，
                    // 恢复必然失败，别推「服务端恢复失败」。
                    if (!ShizukuManager.hasServiceEverStarted(context)) {
                        DiagnosticLog.append("[强力保活] ${intent.action} 探活：从未成功启动过，静默等待用户操作")
                        return@launch
                    }
                    ShizukuManager.markServiceEverStarted(context)
                    // 启动宽限：刚发过启动请求时 binder 可能还没 ready，先别判失败
                    if (ShizukuManager.msSinceStartRequest(context) < START_GRACE_MS) return@launch
                    val now = System.currentTimeMillis()
                    if (now - lastRestartAt < RESTART_COOLDOWN_MS) return@launch
                    lastRestartAt = now
                    DiagnosticLog.append("[强力保活] ${intent.action} 触发探活：服务端不在，尝试恢复")
                    val ok = recoverServer(context, this)
                    if (ok) {
                        refreshForeground("LinCore", "强力保活运行中，服务端已就绪")
                        dismissRecoveryGuide()
                    } else {
                        refreshForeground("LinCore", "服务端恢复失败，退避等待")
                        showRecoveryGuide()
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "唤醒探活异常", e)
                }
            }
        }
    }

    /**
     * 90ba：无障碍服务心跳——ColorOS 17 系统安全中心/省电策略会强制关闭无障碍
     * 服务。本应用已被服务端授予 WRITE_SECURE_SETTINGS（ManagerGrantHelper），
     * 这里每 15 秒检查 Settings.Secure 启用列表，发现本应用无障碍服务被移除则
     * 追加回写（追加模式，绝不覆盖其他无障碍服务），并确保 accessibility_enabled=1。
     * 受「无障碍自启（accessibilityBoot）+ 强力保活（strongKeepAlive）」开关控制。
     */
    private fun startAccessibilityHeartbeat() {
        CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                try {
                    // 90bb：保活开启即执行无障碍心跳，不再依赖 accessibilityBoot 开关——
                    // 「无障碍自启」只控制开机唤醒序列；保活心跳负责对抗系统强杀，二者独立。
                    if (Prefs.accessibilityGuard) {
                        ensureAccessibilityEnabled()
                        // 常态巡检（15s 一次，很轻）：服务端在跑就把「恢复失败」文案与
                        // 引导条纠正回来。:guard 与主进程各判各的，本服务可能一直没被
                        // 唤醒到、前台文案停在失败态，而实际上服务早就好了。
                        if (ShizukuManager.isRunningCompat()) {
                            dismissRecoveryGuide()
                            refreshForeground("LinCore", "强力保活运行中，服务端已就绪")
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "无障碍心跳异常", e)
                }
                delay(15_000L)
            }
        }
    }

    private fun ensureAccessibilityEnabled() {
        when (AccessibilityGuard.ensure(this)) {
            AccessibilityGuard.Result.RESTORED -> {
                Log.i(TAG, "无障碍服务被系统关闭，已自动回写恢复（追加模式，保留其他服务）")
                // N3：回写恢复后推一条提示通知，便于用户察觉系统曾干预无障碍
                showAccessibilityRestoredNotification()
                // UI 联动：恢复成功 → 广播通知前台刷新状态（首页状态卡立即显示最新状态）
                runCatching {
                    sendBroadcast(Intent(ShizukuManager.ACTION_SERVICE_STATE_CHANGED).setPackage(packageName))
                }
            }
            AccessibilityGuard.Result.NO_PERMISSION -> {
                // 已由 AccessibilityGuard 写诊断日志；这里不刷通知，避免每次心跳都弹。
                Log.w(TAG, "无障碍回写失败：缺少 WRITE_SECURE_SETTINGS，需先成功激活一次服务端")
            }
            AccessibilityGuard.Result.ALREADY_OK -> Unit
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 每次启动（含系统恢复、被划掉后重启）都确保闹钟心跳在排程
        scheduleAlarm(this)
        // #117 同型：闹钟广播只拉起本服务，真正的三通道恢复在本服务协程内执行，
        // 广播上下文不持有长等待，避免逼近后台广播 60s 阈值被判 ANR。
        if (intent?.action == ACTION_RECOVER) {
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    if (!ShizukuManager.isRunningCompat()) {
                        if (ShizukuManager.isUserStopped(this@StrongKeepAliveService)) {
                            DiagnosticLog.append("[强力保活] 心跳：用户已主动停止，不恢复")
                            refreshForeground("LinCore", "已停止（用户主动）")
                            dismissRecoveryGuide()
                            return@launch
                        }
                        if (!ShizukuManager.hasServiceEverStarted(this@StrongKeepAliveService)) {
                            DiagnosticLog.append("[强力保活] 心跳：从未成功启动过，静默等待用户操作")
                            return@launch
                        }
                        if (ShizukuManager.msSinceStartRequest(this@StrongKeepAliveService) < START_GRACE_MS) return@launch
                        val now = System.currentTimeMillis()
                        if (now - lastRestartAt < RESTART_COOLDOWN_MS) return@launch
                        lastRestartAt = now
                        Log.w(TAG, "心跳：服务不在，尝试恢复")
                        DiagnosticLog.append("[强力保活] 心跳触发：服务端不在，尝试恢复")
                        val ok = recoverServer(this@StrongKeepAliveService, this)
                        if (ok) {
                            refreshForeground("LinCore", "强力保活运行中，服务端已就绪")
                            dismissRecoveryGuide()
                        } else {
                            refreshForeground("LinCore", "服务端恢复失败，退避等待")
                            showRecoveryGuide()
                        }
                    } else {
                        // 心跳到点，服务本来就在跑：纠正可能残留的失败态通知。
                        ShizukuManager.markServiceEverStarted(this@StrongKeepAliveService)
                        dismissRecoveryGuide()
                        refreshForeground("LinCore", "强力保活运行中，服务端已就绪")
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "心跳恢复异常", e)
                }
            }
        }
        return START_STICKY
    }

    /** 划掉任务后：延迟 3 秒重新拉起（START_STICKY 之外再加主动复活，加快恢复）。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "onTaskRemoved：任务被划掉，3 秒后主动复活")
        CoroutineScope(Dispatchers.IO).launch {
            delay(3_000L)
            try {
                if (!ShizukuManager.isRunningCompat()) {
                    start(this@StrongKeepAliveService)
                }
            } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 1.1.2：注销唤醒广播（服务停止后不再探活）
        if (wakeRegistered) {
            runCatching { unregisterReceiver(wakeReceiver) }
            wakeRegistered = false
        }
        DiagnosticLog.append("[强力保活] 服务已停止（onDestroy）——开关关闭或主进程被杀")
        // 正常停止时取消闹钟（由 stop() 统一处理）
    }

    private fun buildNotification(title: String, text: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "强力保活",
                NotificationManager.IMPORTANCE_MIN
            ).apply { description = "闹钟心跳守护 Shizuku 服务（息屏也持续检测）" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
    }

    /** N1：用最新恢复结果刷新前台保活通知（IMPORTANCE_MIN 不发声，仅文案更新）。 */
    private fun refreshForeground(title: String, text: String) {
        val key = "$title|$text"
        if (key == lastForegroundKey) return   // 文案没变不重复 notify
        lastForegroundKey = key
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(title, text))
        }
    }

    /** N2：三通道恢复全失败后发可点击引导通知，60s 冷却去重，点击回首页重新启动/配对。 */
    private fun showRecoveryGuide() {
        val now = System.currentTimeMillis()
        if (now - lastGuideAt < GUIDE_COOLDOWN_MS) return
        lastGuideAt = now
        // 与 :guard 同口径：recoverServer 返回时 app_process 可能刚 fork，JVM 冷启 + binder
        // 桥接还没走完。同步发通知会出现「通知说失败、点进首页却在运行」。延迟复核一次。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (ShizukuManager.isRunningCompat()) {
                dismissRecoveryGuide()
                return@postDelayed
            }
            if (ShizukuManager.serverLaunchLogActiveWithin(BINDER_BRIDGE_GRACE_MS)) {
                refreshForeground("LinCore", "服务端已启动，正在连接…")
                DiagnosticLog.append("[强力保活] 恢复判定复核：服务端进程仍在写日志，判为桥接中，不发失败引导")
                return@postDelayed
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(RECOVERY_CHANNEL_ID, "恢复引导", NotificationManager.IMPORTANCE_DEFAULT)
                    getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
                }
                val pi = PendingIntent.getActivity(
                    this, 0x94,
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
        }, RECOVERY_RECHECK_DELAY_MS)
    }

    /** 服务端恢复后撤销引导条；与 :guard 共用同一个通知 ID，撤的是同一条。 */
    private fun dismissRecoveryGuide() {
        runCatching { getSystemService(NotificationManager::class.java).cancel(GUIDE_NOTIFICATION_ID) }
    }

    /** N3：无障碍被系统关闭后已自动回写恢复，推一条提示通知，便于用户察觉系统干预。 */
    private fun showAccessibilityRestoredNotification() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel("a11y_restore", "无障碍恢复", NotificationManager.IMPORTANCE_DEFAULT)
                getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
            }
            val notification = Notification.Builder(this, "a11y_restore")
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("LinCore")
                .setContentText("无障碍服务被系统关闭，已自动恢复")
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build()
            getSystemService(NotificationManager::class.java).notify(0x95, notification)
        }
    }
}

/**
 * 心跳广播：检查服务端是否存活，不存活则自动恢复。
 * 恢复顺序：Root 启动 → TCP 模式 127.0.0.1（无需 WiFi / 无线调试）。
 */
class StrongKeepAliveReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "StrongKeepAlive"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != StrongKeepAliveService.ACTION_ALARM) return
        try {
            Prefs.init(context)
        } catch (_: Throwable) {}
        if (!Prefs.strongKeepAlive) return

        // #117 同型：广播不持有 goAsync/pendingResult，三通道恢复移交 StrongKeepAliveService
        // 协程执行；广播立即返回，避免长等待逼近后台广播 60s 阈值被判 ANR。
        runCatching {
            val svc = Intent(context, StrongKeepAliveService::class.java)
                .setAction(StrongKeepAliveService.ACTION_RECOVER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        }
    }
}
