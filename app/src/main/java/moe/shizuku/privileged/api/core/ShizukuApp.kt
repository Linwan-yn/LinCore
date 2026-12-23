package moe.shizuku.privileged.api.core

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Environment
import android.os.LocaleList
import java.util.Locale
import moe.shizuku.privileged.api.util.CrashHandler
import org.conscrypt.Conscrypt
import java.security.Security

class ShizukuApp : Application() {

    override fun attachBaseContext(base: Context) {
        // 强制简体中文：不跟随系统、不支持切换
        val wrapped = try {
            val loc = Locale.SIMPLIFIED_CHINESE
            Locale.setDefault(loc)
            val cfg = Configuration(base.resources.configuration)
            if (Build.VERSION.SDK_INT >= 24) {
                cfg.setLocales(LocaleList(loc))
            } else {
                @Suppress("DEPRECATION")
                cfg.locale = loc
            }
            base.createConfigurationContext(cfg)
        } catch (_: Throwable) {
            base
        }
        super.attachBaseContext(wrapped)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // P0-1 冷启动提速：Conscrypt 类加载 + Provider 注册从启动路径移到后台线程。
        // 使用点仅 ADB 配对（AdbKey/AdbPairingClient），远晚于启动，注入安全性不受影响。
        Thread {
            runCatching { Security.insertProviderAt(Conscrypt.newProvider(), 1) }
        }.start()
        // Install crash handler BEFORE any other init
        CrashHandler.install(this)
        try {
            Prefs.init(this)
        } catch (_: Throwable) {}
        // 诊断日志目录在进程创建早期就固定下来（主进程 / :guard / 开机自启等所有上下文一致），
        // 避免早于 MainActivity 的进程里 fallbackDir 为 null 导致日志被直接丢弃。
        // getExternalFilesDir 既可能返回 null，也可能在外部存储未就绪时抛异常，两者都回落 filesDir。
        runCatching {
            val ext = runCatching { getExternalFilesDir(null) }.getOrNull()
            DiagnosticLog.setFallbackDir(ext)
            DiagnosticLog.setInternalFallback(filesDir)
        }
        // 历史版本外部目录不可写时回落写过 filesDir/日志.log，日志会劈成两份。
        // 启动时并入外部那份并删除内部残留，之后只维护外部一条路径。
        runCatching { DiagnosticLog.mergeInternalIntoExternal() }
        // #140 多进程 Binder 同步：主进程是 Provider 进程，服务端经 .lin / .shizuku Provider 直接
        // 注入 Binder；独立 :guard 进程收不到服务端 call，必须主动向主进程 Provider 拉取 Binder
        // 并注册广播监听，否则该进程 Lin/Shizuku binder 恒为 null，isRunningCompat() 恒 false，
        // 守护把存活的服务端误判为「未运行」（连续失败计数持续递增）。
        runCatching { initCrossProcessBinder() }
        // 1.1.1：无线调试关闭守护——进程级注册（Application.onCreate），不依赖 MainActivity。
        // 任一进程创建即注册（含 :guard 守护进程），主进程被系统回收后监听仍存活，
        // 「无线调试关闭服务依旧运行」守护不因界面未打开/进程回收而失效。
        runCatching { WirelessDebugGuard.register(this) }
        // #247 进程级电量曲线采样：与界面解耦，切页/后台（进程存活）继续记点。
        runCatching { BatterySampler.start(this) }
        // 1.1.2（保活自愈闭环·进程级兜底）：任一进程被创建（含被系统重建/开机/打开应用/
        // 通知拉起）时，检查开关开启但服务未真实运行的守护并立即补拉起——
        // 根治「:guard 修一次就消失后再无人守护」「进程守护只生效一次」：
        // 把「打开一次」升级为「每次进程创建都自检自愈」。
        runCatching { ensureGuardProcess() }
        runCatching { ensureKeepAliveProcess() }
        // 1.1.9.3：:guard 周期自检。守护轮询本身跑在 :guard 里，它一死就没人管它——
        // 02:40:40 锁屏清理把主进程和 :guard 一起带走，02:41 主进程重建时判活滞后误报「还活着」，
        // 结果到 02:52 抓取时 :guard 仍然缺席，守护形同虚设。这里由主进程定期补位。
        runCatching { startGuardWatchdog() }
        runCatching {
            if (Prefs.autoActivate &&
                !moe.shizuku.privileged.api.core.ShizukuManager.isServiceRunning(this, moe.shizuku.privileged.api.core.AppTriggerService::class.java)
            ) {
                moe.shizuku.privileged.api.core.AppTriggerService.start(this)
                moe.shizuku.privileged.api.core.DiagnosticLog.append("[保活] 进程级兜底：Scene/黑阈自动激活不在，已自动拉起（进程 ${processName()}）")
            }
        }
    }

    /**
     * #140：按进程角色初始化跨进程 Binder 共享。
     * 主进程（进程名 = 包名）是 Provider 进程，服务端经 `.lin` / `.shizuku` Provider 直接注入
     * Binder；开启多进程转发后，收到新 Binder 会广播给同包其他进程。非主进程（`:guard` 等）
     * 关闭 Provider 角色，注册 Binder 广播接收器并主动向主进程 Provider 拉取当前 Binder。
     */
    private fun initCrossProcessBinder() {
        val processName = currentProcessName()
        val isMain = processName == packageName
        if (isMain) {
            lin.LinProvider.enableMultiProcessSupport(true)
            rikka.shizuku.ShizukuProvider.enableMultiProcessSupport(true)
        } else {
            lin.LinProvider.enableMultiProcessSupport(false)
            rikka.shizuku.ShizukuProvider.enableMultiProcessSupport(false)
            lin.LinProvider.requestBinderForNonProviderProcess(this)
            rikka.shizuku.ShizukuProvider.requestBinderForNonProviderProcess(this)
            DiagnosticLog.append("[跨进程] 非主进程($processName) 已拉取并监听 Lin/Shizuku Binder")
        }
    }

    /** 当前进程名；P 以上用 [Application.getProcessName]，低版本回退 ActivityManager 按 pid 匹配。 */
    private fun currentProcessName(): String = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.app.Application.getProcessName()
        } else {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.runningAppProcesses?.find { it.pid == android.os.Process.myPid() }?.processName ?: packageName
        }
    } catch (_: Throwable) {
        packageName
    }

    /**
     * #116 加固：兜底拉起 :guard 守护进程。
     * 主进程刚被系统重建的瞬间，runningAppProcesses 枚举可能滞后/不全，单次「判不在」存在误判；
     * 后台延迟二次核验，两次都不在才真正 start，并加 30s 节流，避免主进程反复重建时重复拉起。
     */
    private fun ensureGuardProcess() {
        if (!Prefs.processGuard) return
        if (isGuardProcessAlive()) return
        Thread {
            runCatching {
                Thread.sleep(SECOND_CHECK_DELAY_MS)
                if (isGuardProcessAlive()) return@runCatching
                synchronized(this@ShizukuApp) {
                    val now = System.currentTimeMillis()
                    if (now - lastGuardStartAt < GUARD_START_THROTTLE_MS) return@runCatching
                    lastGuardStartAt = now
                }
                val ok = GuardService.start(this@ShizukuApp)
                if (ok) {
                    DiagnosticLog.append("[保活] 二次核验 :guard 仍缺失，已拉起 GuardService（所在进程 ${processName()}）")
                } else {
                    // 锁屏/后台启动受限时 startForegroundService 会抛异常，以前被静默吞掉，
                    // 日志里只剩「已拉起」的假成功。现在如实记录，交给周期自检补位。
                    DiagnosticLog.append("[保活] 二次核验 :guard 缺失，拉起被拒（进程 ${processName()}），等周期自检重试")
                }
            }
        }.start()
    }

    /**
     * :guard 存活判定。#116 原来只看 ActivityManager.runningAppProcesses，这个枚举在进程刚死、
     * 锁屏清理、Doze 冻结的窗口里会滞后（02:40:40 :guard 已死却仍报存活 → 02:41 不补拉）。
     * 这里补 /proc 直读兜底：同 UID 可以读同包其他进程的 cmdline，读不到就当死。
     */
    private fun isGuardProcessAlive(): Boolean {
        val name = "$packageName:guard"
        if (isProcessAlive(name)) return true
        return try {
            java.io.File("/proc").listFiles()?.any { d ->
                d.name.isNotEmpty() && d.name.all { it in '0'..'9' } && runCatching {
                    java.io.File(d, "cmdline").readText().trim('\u0000').startsWith(name)
                }.getOrDefault(false)
            } == true
        } catch (_: Throwable) {
            false
        }
    }

    /** 1.1.9.3：主进程每 3 分钟核一次 :guard，缺失补拉。扫 /proc 放后台线程。 */
    private fun startGuardWatchdog() {
        if (currentProcessName() != packageName) return   // 只在主进程跑，:guard 自己不需要
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val task = object : Runnable {
            override fun run() {
                Thread {
                    runCatching {
                        if (!Prefs.processGuard) return@runCatching
                        if (isGuardProcessAlive()) return@runCatching
                        val ok = GuardService.start(this@ShizukuApp)
                        DiagnosticLog.append(
                            if (ok) "[保活] 周期自检：:guard 缺失，已补拉起"
                            else "[保活] 周期自检：:guard 缺失，拉起被拒，等下一轮"
                        )
                    }
                }.start()
                handler.postDelayed(this, GUARD_WATCHDOG_MS)
            }
        }
        handler.postDelayed(task, GUARD_WATCHDOG_MS)
    }

    /** #116 加固：兜底拉起强力保活服务，二次核验 + 30s 节流，口径同 [ensureGuardProcess]。 */
    private fun ensureKeepAliveProcess() {
        if (!Prefs.strongKeepAlive) return
        if (ShizukuManager.isServiceRunning(this, StrongKeepAliveService::class.java)) return
        Thread {
            runCatching {
                Thread.sleep(SECOND_CHECK_DELAY_MS)
                if (ShizukuManager.isServiceRunning(this@ShizukuApp, StrongKeepAliveService::class.java)) return@runCatching
                synchronized(this@ShizukuApp) {
                    val now = System.currentTimeMillis()
                    if (now - lastKeepAliveStartAt < KEEPALIVE_START_THROTTLE_MS) return@runCatching
                    lastKeepAliveStartAt = now
                }
                StrongKeepAliveService.start(this@ShizukuApp)
                DiagnosticLog.append("[保活] 二次核验强力保活仍缺失，已拉起 StrongKeepAliveService（所在进程 ${processName()}）")
            }
        }.start()
    }

    /** 1.1.2：指定进程名是否存活（runningAppProcesses 对本应用可见）。 */
    private fun isProcessAlive(processName: String): Boolean = try {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.runningAppProcesses?.any { it.processName == processName } == true
    } catch (_: Throwable) {
        false
    }

    /** 当前进程名（诊断日志用）。 */
    private fun processName(): String = try {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        am.runningAppProcesses?.find { it.pid == android.os.Process.myPid() }?.processName ?: "?"
    } catch (_: Throwable) {
        "?"
    }

    // 公平运行内存机制：响应系统内存通知，按级别主动释放缓存
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching { FairMemory.onTrimMemory(this, level) }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { FairMemory.onLowMemory(this) }
    }

    companion object {
        lateinit var instance: ShizukuApp
            private set

        /** #116：兜底拉起节流窗口，30s 内不重复拉起同一服务。 */
        private const val GUARD_START_THROTTLE_MS = 30_000L
        private const val KEEPALIVE_START_THROTTLE_MS = 30_000L
        /** #116：二次核验前延迟，等待进程枚举/进程状态稳定。 */
        private const val SECOND_CHECK_DELAY_MS = 400L
        /** 1.1.9.3：:guard 周期自检间隔（3 分钟，扫 /proc 的开销可忽略）。 */
        private const val GUARD_WATCHDOG_MS = 180_000L

        @Volatile private var lastGuardStartAt = 0L
        @Volatile private var lastKeepAliveStartAt = 0L
    }
}
