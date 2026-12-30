package moe.shizuku.privileged.api.core

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import moe.shizuku.privileged.api.data.AppInfo
import moe.shizuku.privileged.api.util.Starter
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * Shizuku service manager.
 * Uses the official rikka.shizuku.Shizuku API for binder management
 * and IShizukuService / IRemoteProcess AIDL for privileged operations.
 */
object ShizukuManager {

    private const val TAG = "ShizukuManager"

    /**
     * #235 启动单飞标志：同进程内并发的通道（守护自愈、保活、AppTrigger 延迟重试、手动
     * 重启）只允许一次服务启动在执行，避免同一窗口 fork 出多个同名 Lin_server 互杀。
     * 跨进程并发（:guard 与主进程）由服务端 cleanup 的 starttime 判别兜底，不在此列。
     */
    @Volatile
    private var serviceStarting = false

    /**
     * 用户主动停止服务端的跨进程标记。
     *
     * 之前只有 HomeViewModel 里的 suppressWatchdogUntil，是主进程内存变量，而 :guard
     * 是独立进程，读不到——用户点「停止」后 30 秒冷却一过，守护就用自己的 root 通道
     * 把服务端悄悄拉起来。表现就是「停止 → 重新无线调试配对」，出来的仍然是 root 身份：
     * ADB 通道看到 root 服务端已在跑且是当前 APK，按跳过逻辑不换身份。
     *
     * 用 filesDir 下的标记文件跨进程共享（同包同 uid，:guard 可直接读）。任何一次主动
     * startService 都会清掉它，所以点了启动/配对就会恢复守护，不会永久卡死。
     */
    private fun userStopFlag(ctx: Context) = File(ctx.filesDir, "user_stopped.flag")

    fun setUserStopped(ctx: Context, stopped: Boolean) {
        runCatching {
            if (stopped) userStopFlag(ctx).writeText(System.currentTimeMillis().toString())
            else userStopFlag(ctx).delete()
        }
    }

    fun isUserStopped(ctx: Context): Boolean =
        runCatching { userStopFlag(ctx).exists() }.getOrDefault(false)

    /**
     * 「这台设备上成功启动过服务端」的落盘标记。
     *
     * 用来挡住一类假失败通知：刚装完 App、还没配对也没点过启动，守护服务就已经在跑，
     * 它发现「服务端未运行」→ 尝试恢复 → 必然失败 → 推「服务端恢复失败（连续 N 次）」。
     * 用户视角是「我什么都没做，它就在报错」。
     *
     * 判据必须落盘：进程重启、开机自启之后仍要知道「以前成功过」。
     */
    private fun everStartedFlag(ctx: Context) = File(ctx.filesDir, "service_ever_started.flag")

    fun markServiceEverStarted(ctx: Context) {
        runCatching { if (!everStartedFlag(ctx).exists()) everStartedFlag(ctx).writeText("1") }
    }

    fun hasServiceEverStarted(ctx: Context): Boolean =
        runCatching { everStartedFlag(ctx).exists() }.getOrDefault(false)

    /**
     * 启动后的「尘埃落定」窗口。
     *
     * 单飞标志只在 exec 那 100~300ms 内为 true，挡不住间隔 300ms~1s 的串行连发。
     * 而刚 fork 出来的服务端要先跑完 ART 初始化（实测 starter 返回 → `=== LinServer 启动 ===`
     * 约 300ms → Looper.loop 约 600ms）才 bind 得上；这段窗口里各通道的探活一律判
     * 「没起来」，于是首页自动启动 / 版本换血 / 死亡上报恢复 / 保活依次再补一次 root 启动，
     * starter 进门就 kill 掉上一个刚起来的进程，接力成风暴。
     * 2026-12-22 09:33:53~09:35:05 实测 72 秒起了 9 个服务端
     * （18076→18207→18314→19732→19764→19833→19932→20161→22984）。
     *
     * 不用纯时间判据：版本换血流程会先 stopServerCompat 杀旧再启动，一律按时间挡会把
     * 合法重启也挡掉。判据追加「上次成功拉起的那个 pid 现在仍然活着」——还是同一个进程，
     * 说明上一轮确实起来了，再杀一遍纯亏；进程已不在（换血、崩溃、被杀）则照常放行。
     */
    private const val LAUNCH_SETTLE_MS = 3_000L
    @Volatile private var lastLaunchOkAt = 0L
    @Volatile private var lastLaunchOkPid = ""

    /** 当前 Lin_server 主进程 pid；查不到返回空串。
     *
     * 注意：`pidof Lin_server` 在本机恒为空——`--nice-name` 只改 argv[0]，/proc/pid/comm
     * 仍是 app_process64，pidof 按 comm 匹配所以命中不了（launch127 实测冷却因此一条没生效）。
     * 正常路径是从 starter 自己的输出里解析 pid，这里只作兜底。 */
    private fun currentServerPid(): String = try {
        val p = Runtime.getRuntime().exec(
            arrayOf("su", "-c", "grep -la Lin_server /proc/[0-9]*/cmdline 2>/dev/null | head -1")
        )
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        // 命中时输出形如 /proc/28561/cmdline
        out.split("/").getOrNull(2)?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } ?: ""
    } catch (_: Throwable) {
        ""
    }

    /** 指定 pid 是否仍存活。只认 `kill -0`，不依赖进程名。 */
    private fun isPidAlive(pid: String): Boolean = try {
        if (pid.isEmpty() || !pid.all(Char::isDigit)) {
            false
        } else {
            val p = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "kill -0 $pid 2>/dev/null && echo ALIVE")
            )
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains("ALIVE")
        }
    } catch (_: Throwable) {
        false
    }

    /** 90ba：服务状态变化广播——保活/配对/启动等任何使服务恢复就绪的路径发出，
     *  前台（首页状态卡等）收到后立即刷新，无需等待轮询间隔。 */
    const val ACTION_SERVICE_STATE_CHANGED =
        "moe.shizuku.privileged.api.action.SERVICE_STATE_CHANGED"

    /** 90ba：发送服务状态变化广播（App 内各组件互达，setPackage 限本应用）。 */
    fun notifyServiceStateChanged(ctx: Context) {
        try {
            ctx.sendBroadcast(
                Intent(ACTION_SERVICE_STATE_CHANGED).setPackage(ctx.packageName)
            )
        } catch (_: Throwable) {}
    }

    enum class Status { RUNNING, STOPPED, UNKNOWN }

    private const val FLAG_ALLOWED = 1 shl 1
    private const val FLAG_DENIED = 1 shl 2
    private const val MASK_PERMISSION = FLAG_ALLOWED or FLAG_DENIED
    /** UserHandle.PER_USER_RANGE：uid / 该值 = 所属用户号（0=主用户，999=双开副本）。 */
    private const val USER_PER_USER_RANGE = 100000

    private var serviceBinder: IBinder? = null
    private var serviceConnection: ServiceConnection? = null

    /** Get the Shizuku service interface from the current binder.
     *  A1（90n 实现）：「Shizuku 兼容层」开关关闭时禁用 rikka 兼容通道——所有走
     *  shizuku binder 的执行/查询调用返回 null，应用只使用 LinCore 服务端。 */
    private fun getService(): IShizukuService? {
        val compat = try { Prefs.shizukuCompat } catch (_: Throwable) { true }
        if (!compat) return null
        val binder = Shizuku.getBinder() ?: return null
        return try { IShizukuService.Stub.asInterface(binder) } catch (_: Throwable) { null }
    }

    // ---------- LinCore 服务端双通道运行判断 ----------
    // server 现在是 LinCore 服务端（.lin binder，ILinService 协议）；同时保留 shizuku 兼容通道（.shizuku binder）。
    // 任一通道存活即视为服务运行。
    fun isLinServerRunning(): Boolean = try { lin.Lin.pingBinder() } catch (_: Throwable) { false }

    /**
     * 服务端 launch.log 最近是否仍有写入（启动、拉起、清理都会写）。
     *
     * 用途：区分「服务端根本没起来」与「进程起来了、binder 还没桥接」。
     * 后者在开机冷启时很常见——app_process 已 fork、JVM 冷启 ~4s，
     * 而 App 的 Provider 进程可能还没被系统拉起，`Lin.binder` 自然为空。
     * 此时 :guard / 强力保活只看 binder 就会判成「恢复失败」并推通知，
     * 用户点进首页、主进程拉一次 binder 却又显示「运行中」。
     *
     * 取 launch.log 的 mtime 作为最便宜的进程存活旁证：服务端每次启动都会
     * 立即写 `=== LinServer 启动 ===`，且启动脚本里的 fallback 分支也会写一行。
     * 目录权限是 0777（启动命令里 chmod），App 与 :guard 都读得到。
     */
    fun serverLaunchLogActiveWithin(withinMs: Long): Boolean = runCatching {
        val f = java.io.File("/data/local/tmp/LinCore/Lin/log/Lin_server_launch.log")
        if (!f.exists() || !f.canRead()) return@runCatching false
        val age = System.currentTimeMillis() - f.lastModified()
        age in 0..withinMs
    }.getOrDefault(false)

    /**
     * 服务端 APK 漂移检测：服务端进程实际加载的 APK ≠ 当前安装的 base.apk。
     *
     * 背景（2026-12-20 真机）：覆盖安装新包后旧 `Lin_server` 进程不会退出，仍持旧 dex 与旧
     * `liblin.so` 逻辑，新代码一行都没跑；而 `lin.LinApiConstants.SERVER_VERSION`（协议版本）
     * 在同一 1.1.9.x 区间内是不变的，用它判「旧服务端」完全失效——日志里看到的是「运行正常」。
     * 这里改比 APK 路径：服务端启动时把 `--apk=` 写进 launch.log 的「构建指纹」行，路径不一致
     * 即判定漂移。返回运行中的旧 APK 路径；无漂移或读不到指纹返回 null。
     */
    /**
     * 无 Root、旧服务端仍存活时的重启通道：借旧服务端的身份（uid 2000）起新进程。
     *
     * 为什么 App 不能自己执行 start.sh：
     *  - App 是 uid 10363，起出来的 app_process 也是 10363，不是 shell 身份的服务端；
     *  - 让旧服务端 fork native starter 又会被 starter 的「kill 旧进程」连坐（#234 真机取证：
     *    starter 本身就在旧进程树里，旧进程被杀时它来不及 exec 新进程）。
     *
     * 这里的做法把「谁先杀谁」的时序问题删掉了：
     *  1. 旧服务端 fork 一个 `setsid sh -c 'exec app_process …'`：
     *     setsid 建新会话，旧进程组被清理时不连坐；exec 让 sh 的 PID 直接变成 app_process 的 PID；
     *  2. 新进程自己 init 时的 cleanupStaleServers 收掉旧进程；
     *  3. 全程不碰无线调试 / ADB 端口，端口探不到也能重启。
     *
     * 成功判据是「Lin Binder 换代」：新服务端起好后由 BinderSender 把新 Binder 派发回
     * 管理器，引用与 fork 前抓到的那个不同即视为成功（20 秒超时）。
     * 不要用 launch.log 里的新 PID 判定：那个目录属 shell，管理器进不去，
     * lastLaunchPid 恒返回 -1——旧实现据此每次重启都误判失败，白白回落 ADB 通道，
     * 旧进程也没人收（真机攒出三个 Lin_server 并存）。
     */
    suspend fun restartViaServerSelf(ctx: Context): String = withContext(Dispatchers.IO) {
        try {
            val apk = ctx.applicationInfo?.sourceDir
            if (apk.isNullOrEmpty()) return@withContext "服务端自重启失败：取不到 base.apk"

            // 必须在 fork 之前抓住旧 Binder：新进程起来后 Lin.binder 会被派发成新的，
            // 到那时再取拿到的就是新进程，exit() 会把刚起来的服务端关掉。
            val oldBinder = runCatching { lin.Lin.currentBinder() }.getOrNull()
                ?: return@withContext "服务端自重启失败：当前没有可用的服务端 Binder，无法确认换代"
            val oldService = runCatching { lin.Lin.getService() }.getOrNull()

            // launch.log 只用来补诊断信息，不参与成败判定。
            // 它在 /data/local/tmp/LinCore/Lin/log/ 下，该目录属 shell，管理器(u0_a363)
            // 进不去，lastLaunchPid 恒返回 -1。旧实现拿它判「新进程有没有起来」，
            // 于是每次重启都误判失败 —— 新进程其实起了（真机取证 11:24:54 / 11:25:22
            // 两条启动记录），管理器却退回无线调试通道，旧进程也没人收，攒出三个 Lin_server。
            val launchLog = File("/data/local/tmp/LinCore/Lin/log/Lin_server_launch.log")
            val beforePid = lastLaunchPid(launchLog)

            val logPath = launchLog.absolutePath
            // 关键：不能让 sh 用 exec 顶替成 app_process。
            // 旧版服务端（不认识自重启）会把 newProcess 的子进程挂到管理器的 linkToDeath 上，
            // 管理器一死就 destroy 那个「直接子进程」——如果它就是服务端本身，服务端会被一起带走
            // （2026-12-20 12:07 真机：19840 起好后 managers 进程换代，19840 随即消失，旧 24520 反倒活着）。
            // 所以这里让 sh 只当中转：后台起 app_process（自己再 setsid 一次），然后 sh 立刻退出。
            // sh 退出后 app_process 被 reparent 到 init，destroy(sh) 打不到它。
            val cmd = arrayOf<String?>(
                "setsid", "sh", "-c",
                "setsid app_process -Djava.class.path=$apk /system/bin " +
                    "--nice-name=Lin_server lin.server.LinService >> $logPath 2>&1 </dev/null &"
            )
            val spawned = runCatching {
                // 不需要持有 LinRemoteProcess 的管道：stdout/stderr 已重定向到 launch.log，
                // 进程的生命周期与新 PID 都由服务端自己管。
                lin.Lin.newProcess(cmd, null, null)
            }
            if (spawned.isFailure) {
                val e = spawned.exceptionOrNull()
                return@withContext "服务端自重启失败：服务端拒绝执行（${e?.javaClass?.simpleName}: ${e?.message}）"
            }

            // 成败判据换成「Binder 换代」：新服务端起来后由 BinderSender 把新的 binder
            // 派发回管理器，引用必然与旧的不同。这是权威信号，不依赖任何文件权限。
            var newBinder: IBinder? = null
            val deadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < deadline) {
                delay(200)
                val b = runCatching { lin.Lin.currentBinder() }.getOrNull()
                if (b != null && b !== oldBinder) {
                    newBinder = b
                    break
                }
            }
            val newPid = lastLaunchPid(launchLog)
            if (newBinder == null) {
                return@withContext "服务端自重启失败：20 秒内新服务端 Binder 未就绪（fork 已下发）"
            }

            // 新服务端已接管。收旧实例有两道：
            //  1. 新实例 bootstrap 的 cleanupStaleServers 按 starttime 杀掉更早的实例
            //     （fix27 起判据从 comm 改成 cmdline，之前那条路空转）；
            //  2. 这里再补一次优雅 exit()：它会顺带清理 UserService 与 daemon，
            //     比被 SIGKILL 干净。旧进程若已被收掉会抛 DeadObject，忽略即可。
            val exitMsg = if (oldService == null) {
                "，旧进程 Binder 未持有，交由新实例清理"
            } else {
                runCatching { oldService.exit() }
                "，已请求旧进程退出"
            }
            // PID 只是诊断信息，launch.log 读不到（目录属 shell）就整段不显示，
            // 不要打「旧 PID=-1，新 PID=-1」这种看起来像故障的噪声。
            val pidTxt = if (beforePid > 0 || newPid > 0) {
                val o = if (beforePid > 0) beforePid.toString() else "不可见"
                val n = if (newPid > 0) newPid.toString() else "不可见"
                "（旧 PID=$o，新 PID=$n）"
            } else ""
            "SELF-RESTART-OK$pidTxt$exitMsg"
        } catch (t: Throwable) {
            "服务端自重启失败：${t.javaClass.simpleName}: ${t.message}"
        }
    }

    /** 读 launch.log 尾部 8KB，取最后一条 `PID=数字`（启动行里的 PID=…, UID=…）。 */
    private fun lastLaunchPid(f: File): Int {
        return try {
            if (!f.exists()) return -1
            val len = f.length()
            val start = if (len > 8192) len - 8192 else 0L
            val tail = java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
            Regex("PID=(\\d+)").findAll(tail).lastOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: -1
        } catch (_: Throwable) { -1 }
    }

    fun serverApkDrift(ctx: Context): String? = try {
        val logFile = File("/data/local/tmp/LinCore/Lin/log/Lin_server_launch.log")
        val cur = ctx.applicationInfo?.sourceDir
        val curApk = if (cur.isNullOrEmpty()) null else File(cur)
        if (!logFile.exists() || curApk == null || !curApk.exists()) null
        else {
            // 只读尾部 8KB：launch.log 上限 200KB，避免整文件读入
            val len = logFile.length()
            val start = if (len > 8192) len - 8192 else 0L
            val tail = java.io.RandomAccessFile(logFile, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
            val lines = tail.lineSequence().toList()

            // 判据一（最准）：能取到「构建指纹: apk=<路径>」时直接比路径。
            val fpLine = lines.lastOrNull { it.contains("构建指纹: apk=") }
            if (fpLine != null) {
                val running = fpLine.substringAfter("构建指纹: apk=").substringBefore(" size=").trim()
                if (running.isNotEmpty() && running != "?" && running != cur) return running
                if (running == cur) return null
            }

            // 判据二（兜底，不依赖任何进程内信息）：APK 的 mtime 晚于服务端最后一次启动时刻
            // = 这个 APK 是在服务端起来之后才装的 → 正在跑的必然是旧代码。
            // launch88 及更早的版本指纹恒为 `apk=?`，判据一在那些版本上永远拿不到结果，
            // 只能靠时间来破环（2026-12-20 真机：装 launch89 后服务端仍是 11:00 的 24520）。
            val startLine = lines.lastOrNull { it.contains("=== LinServer 启动 ===") }
            if (startLine != null) {
                val ts = parseLaunchTimestamp(startLine) ?: 0L
                if (ts > 0L) {
                    // 用系统记录的 lastUpdateTime（安装/更新时间），不用文件 mtime——
                    // /data/app 下 base.apk 的 mtime 可能保留打包时间，装得晚也可能比服务端启动早。
                    val installTs = runCatching {
                        ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
                    }.getOrDefault(0L)
                    val refTs = if (installTs > 0L) installTs else curApk.lastModified()
                    if (refTs > ts + 5_000L) {
                        return "当前 APK ${formatTs(refTs)} 安装，服务端 ${formatTs(ts)} 启动，运行的是旧代码"
                    }
                }
            }
            null
        }
    } catch (_: Throwable) { null }

    /** 解析 launch.log 行首 `MM-dd HH:mm:ss.SSS`，补当前年份；失败返回 0。 */
    private fun parseLaunchTimestamp(line: String): Long? = try {
        val m = Regex("^(\\d{2})-(\\d{2}) (\\d{2}):(\\d{2}):(\\d{2})\\.(\\d{3})").find(line.trim())
        if (m == null) null else {
            val (mo, d, h, mi, se, ms) = m.destructured
            val cal = java.util.Calendar.getInstance()
            cal.set(
                cal.get(java.util.Calendar.YEAR), mo.toInt() - 1, d.toInt(),
                h.toInt(), mi.toInt(), se.toInt()
            )
            cal.set(java.util.Calendar.MILLISECOND, ms.toInt())
            cal.timeInMillis
        }
    } catch (_: Throwable) { null }

    private fun formatTs(ts: Long): String = try {
        java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(ts))
    } catch (_: Throwable) { ts.toString() }

    fun isRunningCompat(): Boolean {
        // A1（90n 实现）：兼容层关闭时 rikka shizuku binder 不算"运行"（应用连不上）
        val compat = try { Prefs.shizukuCompat } catch (_: Throwable) { true }
        return isLinServerRunning() || (compat && try { Shizuku.pingBinder() } catch (_: Throwable) { false })
    }

    /**
     * 1.1.2：确保本应用已持有 WRITE_SECURE_SETTINGS。
     *
     * 服务启动命令（Starter.getAdbShellCommand，内嵌 native/app_process）与服务端 ManagerGrantHelper
     * 都授予过一次；这里在应用已连上服务后再兜底补一次，覆盖：
     *  - 服务在安装本版之前就已启动（启动命令没机会执行）；
     *  - 授权时权限尚未在 AndroidManifest 声明（pm grant 静默无效）。
     * 判定以本应用 checkSelfPermission 为准，不看 pm 的退出码。
     */
    /** 最近一次 WRITE_SECURE_SETTINGS 授予/撤销失败的真实原因，供设置页 Toast 显示。 */
    @Volatile
    var lastSecureGrantHint: String? = null

    /**
     * 1.1.9.2（同类问题横向收口）：把一次命令执行的输出翻译成能指导操作的中文原因。
     *
     * 背景：1.1.6 起多处 UI 把"任意失败"统一翻译成「请确认服务正在运行」。服务实际在跑、
     * 只是被 SELinux / 权限 / ROM 限制时，用户会被误导去做重启、重新配对这类无效动作。
     * 这里按输出特征分类，调用方直接展示返回值即可。
     */
    fun classifyCommandFailure(out: String): String {
        val o = out.trim()
        val firstLine = o.lineSequence().firstOrNull { it.isNotBlank() }?.take(70) ?: ""
        return when {
            o.isEmpty() || o.contains("SHIZUKU_NO_PRIVILEGE") || o.contains("无可用") ->
                "服务通道不可用（无 Root 且无线调试未连接）"
            o.contains("Permission Denial") || o.contains("SecurityException") ||
                o.contains("not allowed") || o.contains("Operation not permitted") ->
                "系统拒绝，权限不足：$firstLine"
            o.contains("SELinux") || o.contains("avc: denied") ->
                "SELinux 拦截：$firstLine"
            o.contains("Unknown") || o.contains("not found") || o.contains("does not exist") ->
                "目标不存在：$firstLine"
            o.contains("Exception") || o.contains("Error") || o.contains("error") ->
                "执行报错：$firstLine"
            else -> "命令有返回但未生效：$firstLine"
        }
    }

    suspend fun ensureWriteSecureSettings(ctx: Context): Boolean {
        lastSecureGrantHint = null
        if (moe.shizuku.privileged.api.util.WirelessDebugController.hasWriteSecureSettings(ctx)) {
            return true
        }
        // 1.1.9.2-fix：不再按 isRooted() 一票否决。无 Root 的 Shell(2000) 通道在 HyperOS/MIUI
        // 上同样能授予 WRITE_SECURE_SETTINGS（Redmi Turbo 4 / Android 17 实测 pm grant 成功），
        // 旧实现提前 return false，导致设置页开关永远点不动，还弹「请确认服务正在运行」误导用户。
        // 现在一律真执行一次，只认 checkSelfPermission 的最终结果。
        val out = try {
            runCommand(
                "/system/bin/pm grant ${ctx.packageName} " +
                    "android.permission.WRITE_SECURE_SETTINGS 2>&1",
                Prefs.execIdentity
            ).trim()
        } catch (t: Throwable) {
            lastSecureGrantHint = "命令未能执行：${t.message ?: t.javaClass.simpleName}"
            return false
        }
        DiagnosticLog.append(
            "[权限] pm grant WRITE_SECURE_SETTINGS → ${out.take(160).replace('\n', ' ')}"
        )
        if (moe.shizuku.privileged.api.util.WirelessDebugController.hasWriteSecureSettings(ctx)) {
            DiagnosticLog.append("[权限] 授予结论: granted=true（pm 输出 ${if (out.isBlank()) "为空=无报错" else "有内容"}）")
            return true
        }
        // pm 与 PMS 之间存在极短窗口，补一次复检再判失败
        delay(350)
        if (moe.shizuku.privileged.api.util.WirelessDebugController.hasWriteSecureSettings(ctx)) {
            DiagnosticLog.append("[权限] 授予结论: granted=true（pm 输出 ${if (out.isBlank()) "为空=无报错" else "有内容"}）")
            return true
        }
        lastSecureGrantHint = when {
            out.contains("Unknown package") || out.contains("does not exist") ->
                "系统里没有 ${ctx.packageName}，请重装后再试"
            out.contains("not allowed") || out.contains("SecurityException") || out.contains("Permission Denial") ->
                "系统拒绝授予：${out.take(70)}"
            out.isBlank() || out.contains("SHIZUKU_NO_PRIVILEGE") || out.contains("无可用") ->
                "服务通道不可用（无 Root 且无线调试未连接）"
            else -> "命令已执行但权限未生效：${out.take(70)}"
        }
        return false
    }

    /**
     * 撤销 WRITE_SECURE_SETTINGS。设置页开关关闭时调用。
     */
    suspend fun revokeWriteSecureSettings(ctx: Context): Boolean {
        lastSecureGrantHint = null
        if (!moe.shizuku.privileged.api.util.WirelessDebugController.hasWriteSecureSettings(ctx)) {
            return true
        }
        val out = try {
            runCommand(
                "/system/bin/pm revoke ${ctx.packageName} " +
                    "android.permission.WRITE_SECURE_SETTINGS 2>&1",
                Prefs.execIdentity
            ).trim()
        } catch (t: Throwable) {
            lastSecureGrantHint = "命令未能执行：${t.message ?: t.javaClass.simpleName}"
            return false
        }
        DiagnosticLog.append(
            "[权限] pm revoke WRITE_SECURE_SETTINGS → ${out.take(160).replace('\n', ' ')}"
        )
        if (!moe.shizuku.privileged.api.util.WirelessDebugController.hasWriteSecureSettings(ctx)) {
            DiagnosticLog.append("[权限] 撤销结论: granted=false（pm 输出 ${if (out.isBlank()) "为空=无报错" else "有内容"}）")
            return true
        }
        delay(350)
        if (!moe.shizuku.privileged.api.util.WirelessDebugController.hasWriteSecureSettings(ctx)) {
            DiagnosticLog.append("[权限] 撤销结论: granted=false（pm 输出 ${if (out.isBlank()) "为空=无报错" else "有内容"}）")
            return true
        }
        lastSecureGrantHint = if (out.isBlank()) "命令无返回且权限仍在，服务通道可能不可用"
                           else "系统未撤销：${out.take(70)}"
        return false
    }

    /**
     * 1.1.2（保活自愈闭环）：本应用前台服务是否真实运行（getRunningServices 高版本
     * 仅返回本应用服务，正好符合判定需求）。用于开关验证/进程级兜底，替代「Prefs 值」
     * 判定，根治「开关显示开、实际没跑」的假开状态。
     */
    fun isServiceRunning(ctx: Context, cls: Class<*>): Boolean = try {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getRunningServices(Int.MAX_VALUE).any { it.service.className == cls.name }
    } catch (_: Throwable) {
        false
    }

    fun getServerVersionCompat(): Int = try {
        if (isLinServerRunning()) lin.Lin.version else Shizuku.getVersion()
    } catch (_: Throwable) { -1 }

    fun getServerUidCompat(): Int = try {
        if (isLinServerRunning()) lin.Lin.uid else Shizuku.getUid()
    } catch (_: Throwable) { -1 }

    fun stopServerCompat() {
        // 主动停服即作废启动冷却：换血流程就是「先停后启」，若不在这里清标记，
        // 1500ms 后那次启动可能因为旧进程还没彻底消失而被自己刚设的冷却挡回去。
        lastLaunchOkAt = 0L
        lastLaunchOkPid = ""
        try {
            if (isLinServerRunning()) {
                lin.Lin.exit()
                return
            }
        } catch (_: Throwable) {}
        try { getService()?.exit() } catch (_: Throwable) {}
    }

    fun getStatus(): Status {
        return try {
            if (isRunningCompat()) Status.RUNNING else {
                if (isShizukuServerRunning()) Status.RUNNING else Status.STOPPED
            }
        } catch (_: Throwable) {
            if (isShizukuServerRunning()) Status.RUNNING else Status.UNKNOWN
        }
    }

    /** Check if shizuku server process exists via pidof / ps. */
    private fun isShizukuServerRunning(): Boolean {
        return try {
            val pidof = Runtime.getRuntime().exec(
                arrayOf("sh", "-c",
                    "pidof shizuku_starter 2>/dev/null || pidof shizuku_server 2>/dev/null || echo ''")
            )
            val pidOutput = pidof.inputStream.bufferedReader().readText().trim()
            pidof.waitFor()
            if (pidOutput.isNotEmpty()) return true

            val proc = Runtime.getRuntime().exec(
                arrayOf("sh", "-c",
                    "ps -A 2>/dev/null | grep -E 'shizuku_starter|shizuku_server' | grep -v grep | wc -l")
            )
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            output.isNotEmpty() && output != "0"
        } catch (_: Throwable) {
            false
        }
    }

    fun getServerVersion(): Int = getServerVersionCompat()
    fun getServerUid(): Int = getServerUidCompat()
    fun getSELinuxContext(): String? = try {
        if (isLinServerRunning()) lin.Lin.sELinuxContext else Shizuku.getSELinuxContext()
    } catch (_: Throwable) { null }

    /** 当前存活服务端身份 uid；未运行返回 -1（读 Binder 上报，不依赖 ps 解析）。 */
    fun currentServerUid(): Int = getServerUidCompat()

    /** 存活服务是否以 Root(uid 0) 身份运行。Shell(2000) 通道命中此态即旧 Root 残留阻断。 */
    fun isRootServerRunning(): Boolean = isRunningCompat() && getServerUidCompat() == 0

    /**
     * #130：枚举正在运行的 Lin/Stellar 服务端进程，返回其中以 root(uid 0) 运行的 PID 列表。
     * 仅只读 ps 枚举；旧服务为 shell(2000) 时不在此列。探测通道不可用或解析失败返回空列表，
     * 不阻断启动（由调用方按「无残留」继续）。
     */
    suspend fun probeRootServerPids(): List<String> {
        if (!isLinServerRunning() && !isRunningCompat()) return emptyList()
        val out = runCommand(
            "ps -A -o PID,UID,CMD 2>/dev/null | grep -E 'Lin_server|Stellar_server' | grep -v grep",
            ExecIdentity.AUTO
        )
        return out.lines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            // UID 列兼容数字 0 与用户名 root（不同 ROM toybox ps 输出格式不一）。
            if (parts.size >= 2 && (parts[1] == "0" || parts[1].equals("root", ignoreCase = true))) {
                parts[0]
            } else null
        }
    }

    // ---------- 执行身份（68 轮：适配 com.android.shell） ----------

    /**
     * 命令执行身份：
     *  - [AUTO]  跟随服务端（root 服务→root 权限；shell 服务→shell 权限），默认；
     *  - [SHELL] 强制以 Shell (com.android.shell, uid 2000) 身份执行：服务端 root 时
     *            自动降级（setpriv / su 2000），服务端本就是 shell 时直接执行；
     *  - [ROOT]  强制以 Root (uid 0) 身份执行：服务端为 root 时直接下发；服务端不是 root 但
     *            设备已 root 时，改由 App 进程 fork su 执行（用 LinCore 自己的 root 授权，
     *            与服务器运行身份无关）。
     */
    enum class ExecIdentity(val key: Int, val label: String, val short: String) {
        AUTO(0, "智能（自动）", "auto"),
        SHELL(1, "Shell (com.android.shell)", "shell"),
        ROOT(2, "Root", "root");

        companion object {
            fun fromKey(k: Int): ExecIdentity = entries.firstOrNull { it.key == k } ?: AUTO
        }
    }

    /** 服务端实际身份（uid 0→ROOT；uid 2000→SHELL；其他→AUTO）。 */
    fun serverIdentity(): ExecIdentity = when (getServerUidCompat()) {
        0 -> ExecIdentity.ROOT
        2000 -> ExecIdentity.SHELL
        else -> ExecIdentity.AUTO
    }

    /** 降级工具探测缓存（root 服务端降级 shell 用：setpriv 优先，其次 su）。 */
    private var toolChecked = false
    private var hasSetpriv = false
    private var hasSu = false

    private suspend fun ensureShellDowngradeTools(): Boolean = withContext(Dispatchers.IO) {
        if (toolChecked) return@withContext hasSetpriv || hasSu
        // #236：su 可用性改由本地实测（isRooted() → Runtime.exec("su","-c","true")）判定。
        // 旧实现经服务端/普通 sh 跑 `command -v su` 与传统固定路径枚举：KernelSU su 不在
        // /sbin|/system/bin|/system/xbin|/debug_ramdisk，且服务端未就绪时回退到的普通应用
        // shell PATH 不含 su 目录，命令回显为空，把明明可用的 su 误判成“无降级工具”，
        // 导致 Root 服务端上固定 Shell 身份的命令在包装阶段被拒、根本不下发。
        hasSu = isRooted()
        // setpriv 是 toybox 降权二进制，普通 shell 也能 ls 到，保留命令探测；路径枚举补全。
        val probeCmd = "command -v setpriv 2>/dev/null; " +
            "ls /system/bin/setpriv /system/xbin/setpriv /vendor/bin/setpriv /sbin/setpriv 2>/dev/null"
        val out = runCommandInternal(probeCmd)
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        hasSetpriv = lines.any { it.contains("setpriv") }
        toolChecked = true
        DiagnosticLog.append(
            "[降权] 降级工具探测: setpriv=$hasSetpriv, su=$hasSu（本地实测）, setprivOut=${lines.joinToString(" | ").take(160)}"
        )
        hasSetpriv || hasSu
    }

    /** 身份不可用时的错误提示。 */
    private fun identityError(identity: ExecIdentity): String = when (identity) {
        ExecIdentity.SHELL ->
            "无法以 Shell (com.android.shell) 身份执行：当前服务端未提供降级工具（setpriv/su）且不是 Shell 用户"
        ExecIdentity.ROOT ->
            "无法以 Root 身份执行：设备未检测到可用的 su。请在 root 管理器（Magisk / KernelSU）中为 LinCore 授予 root 后重试"
        ExecIdentity.AUTO -> ""
    }

    /**
     * 按目标身份包装命令：返回包装后的命令；null 表示该身份当前不可用。
     * 命令经 `newProcess("sh","-c",cmd)` 直接传参（不经外层 shell 二次解析），
     * 包装层内用 base64 传递原始命令，避免引号/特殊字符嵌套问题。
     */
    private suspend fun wrapForIdentity(cmd: String, identity: ExecIdentity): String? {
        if (identity == ExecIdentity.AUTO) return cmd
        val uid = getServerUidCompat()
        return when (identity) {
            ExecIdentity.AUTO -> cmd
            ExecIdentity.SHELL -> when (uid) {
                2000 -> cmd // 服务端本身就是 shell（com.android.shell），无需包装
                0 -> {
                    if (!ensureShellDowngradeTools()) return null
                    val b64 = android.util.Base64.encodeToString(
                        cmd.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP
                    )
                    val inner = "echo $b64 | base64 -d | sh"
                    if (hasSetpriv) "setpriv --reuid 2000 --regid 2000 --clear-groups sh -c '$inner'"
                    else "su 2000 -c '$inner'"
                }
                else -> null
            }
            ExecIdentity.ROOT -> when (uid) {
                0 -> cmd
                // 服务端不是 root 时不再拒绝：由调用方切到本地 su 通道执行（见 runCommandStreamingEx /
                // runWithIdentity）。这里不能包 `su -c` 交给服务端跑——su 按调用方 uid 判授权，
                // 经 uid 2000 的服务端执行等于向 com.android.shell 要 root，而不是用用户已授予
                // LinCore 的那份授权，Magisk/KernelSU 上会弹框或直接拒绝。
                else -> null
            }
        }
    }

    /**
     * Detect whether a su binary is available on PATH.
     * Migrated from official EnvironmentUtils.isRooted().
     */
    /**
     * Root 探测：扫描 PATH 下是否存在 su。
     * 90o 性能轮：结果进程内缓存（root 环境在进程生命周期内几乎不变，原每次调用
     * 都遍历 PATH 目录做 File.exists，前台 5s 兜底轮询与多处状态刷新会反复触发）。
     */
    @Volatile
    private var rootedCache: Boolean? = null

    /** 探测为无 root 后的短 TTL：避免开机早期一次未就绪被永久钉死，同时避免每次调用都 exec su 卡顿。 */
    @Volatile
    private var lastFalseProbeAt: Long = 0L
    /** v11：false 缓存从 10 秒缩短到 2 秒。旧值让一次偶发超时影响后续 10 秒内的所有判定
     *  （保活、UI、降权分支），是「同一台机器时而有 root 时而无 root」的直接原因。 */
    private val ROOT_FALSE_TTL_MS = 2_000L

    /**
     * Root 探测：先看 PATH 下有无 su 文件，再实际拉起 `su -c true` 验证可授权可用
     * （KernelSU/Magisk 的 su 路径未必在传统扫描目录，仅查文件会漏判）。
     * 探测为 true 长期缓存；探测为 false 不长期缓存，10s 内节流返回 false，过后允许重试。
     */
    fun isRooted(): Boolean {
        rootedCache?.let { return it }
        val now = System.currentTimeMillis()
        if (now - lastFalseProbeAt < ROOT_FALSE_TTL_MS) return false
        val r = probeRoot()
        if (r) {
            rootedCache = true
        } else {
            lastFalseProbeAt = now
        }
        return r
    }

    /**
     * v11（#316）：root 探测加固。
     *
     * 旧实现两个致命缺陷，实测导致同一台有 root 的设备间歇性判成「无 Root」：
     *  1. 第一判据依赖 `System.getenv("PATH")`，而 App 进程的环境变量里 PATH 未必包含
     *     /system/bin，这道本该最稳的检查经常直接落空；
     *  2. `su -c true` 只等 1.5 秒。Magisk 每次调用要建 mount namespace、查授权库，
     *     冷启动经常超过 1.5 秒 → 超时 → false。而启动服务走的是同一个 su、无超时等待，
     *     于是出现「su 能把服务端拉成 root，探测器却说没有 root」。
     *
     * 判 false 的代价远大于判 true：保活链路整段跳过 root 通道（[进程守护] 设备无 Root，
     * Root 通道跳过），:guard 缺失时可能没人重建。所以这里改为「只要二进制在就算有 root」，
     * 能不能真的拿到 root 交给实际 exec 的退出码去判定。
     */
    private fun probeRoot(): Boolean {
        // 1) 固定路径：不依赖 PATH 环境变量
        val candidates = arrayOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su",
            "/system/bin/failsafe/su", "/data/local/su", "/data/local/bin/su",
            "/data/local/xbin/su", "/vendor/bin/su", "/system/sd/xbin/su"
        )
        for (p in candidates) {
            try {
                if (File(p).exists()) {
                    DiagnosticLog.append("[Root 探测] 命中固定路径 su: $p")
                    return true
                }
            } catch (_: Throwable) {
            }
        }
        // 2) PATH 兜底
        val fileSu = try {
            System.getenv("PATH")
                ?.split(File.pathSeparatorChar)
                ?.any { File("$it/su").exists() } == true
        } catch (_: Throwable) {
            false
        }
        if (fileSu) {
            DiagnosticLog.append("[Root 探测] 命中 PATH 内 su")
            return true
        }
        // 3) 真跑一次，超时放宽到 5 秒
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "true"))
            val finished = proc.waitFor(5_000, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroy()
                DiagnosticLog.append("[Root 探测] su -c true 5 秒未返回，判无 root")
                false
            } else {
                val ok = proc.exitValue() == 0
                DiagnosticLog.append("[Root 探测] su -c true exit=${proc.exitValue()}（固定路径与 PATH 均未命中）")
                ok
            }
        } catch (t: Throwable) {
            DiagnosticLog.append("[Root 探测] su 执行异常: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Poll until the Shizuku binder becomes available (service started), or the timeout is reached.
     * Returns true if the binder is alive when the call finishes.
     */
    suspend fun waitForBinder(timeoutMs: Long = 12_000): Boolean = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isRunningCompat()) return@withContext true
            delay(300)
        }
        isRunningCompat()
    }

    /**
     * v3（MT 授权超时修复）：等待 **Lin 协议通道**（lin.Lin binder）就绪。
     * 区别于 waitForBinder（lin 或 shizuku 任一通道）：旧协议服务端进程残留时
     * shizuku 兼容通道可能存活但 lin 通道不通，授权确认会送不到——必须等 lin 通道。
     */
    suspend fun waitForLinBinder(timeoutMs: Long = 12_000): Boolean = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isLinServerRunning()) return@withContext true
            delay(300)
        }
        isLinServerRunning()
    }

    /** v3 自愈节流锁：30 秒内只触发一次服务端重启，避免授权风暴/循环重启。 */
    private val selfHealLock = Any()
    @Volatile
    private var lastSelfHealAt = 0L

    /**
     * v3（MT 授权超时修复）：服务端协议自愈。
     * 旧版本服务端进程（如 1.0.8 StellarService，Lin_server 同名）在 APK 覆盖升级后
     * 不会随应用重启而退出——它会继续响应第三方应用的 attach/授权弹窗，但管理器
     * 的 lin 通道收不到它的 binder，授权确认因此丢失（MT 管理器"请求 Shell 权限超时"）。
     *
     * 本方法：root 设备上检测到 lin 通道不通时，执行启动脚本（先启后停：
     * 启动当前 LinService 并清理旧 Lin_server 进程），然后等待 lin 通道就绪。
     * 成功返回 true。带 30 秒节流。
     */
    suspend fun selfHealServerIfNeeded(ctx: Context, timeoutMs: Long = 6_000): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted()) return@withContext false
        if (isLinServerRunning()) return@withContext true
        synchronized(selfHealLock) {
            val now = System.currentTimeMillis()
            if (now - lastSelfHealAt < 30_000L) return@withContext isLinServerRunning()
            lastSelfHealAt = now
        }
        val out = runCatching { startService(ctx) }.getOrElse { "" }
        if (out.contains("RUNNING-OK") || out.contains("启动成功")) {
            waitForLinBinder(timeoutMs)
        } else {
            false
        }
    }

    fun bindService(ctx: Context, onConnected: () -> Unit = {}, onDisconnected: () -> Unit = {}) {
        try {
            val intent = Intent()
            intent.component = ComponentName(ctx, "moe.shizuku.privileged.api.core.EngineService")
            serviceConnection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    serviceBinder = service
                    onConnected()
                    // 服务连接成功 = Lin_server/Shizuku 服务就绪 → 触发模块引擎（幂等，App 打开即补齐）
                    triggerModuleEngine(ctx)
                }
                override fun onServiceDisconnected(name: ComponentName?) {
                    serviceBinder = null
                    onDisconnected()
                }
            }
            ctx.bindService(intent, serviceConnection!!, Context.BIND_AUTO_CREATE)
        } catch (_: Throwable) {}
    }

    fun unbindService(ctx: Context) {
        serviceConnection?.let { ctx.unbindService(it) }
        serviceConnection = null
        serviceBinder = null
    }

    /**
     * Run a shell command via Shizuku service (privileged: shell or root uid).
     * Returns stdout+stderr combined. Falls back to local sh if Shizuku unavailable.
     */
    /** 流式执行结果：finished=是否正常结束（未超时）；exitCode=结束时的退出码（超时/未知为 null）。 */
    data class StreamResult(val finished: Boolean, val exitCode: Int?)

    /** 最近一次执行的进程引用，供用户点停止时 destroy。 */
    @Volatile
    private var lastRemoteProcess: IRemoteProcess? = null

    /** 手动停止当前正在执行的命令（点停止按钮调用）。 */
    fun destroyLastProcess() {
        runCatching { lastRemoteProcess?.destroy() }
        lastRemoteProcess = null
    }

    /**
     * 流式执行单条命令：逐行回调 stdout（isError=false）/ stderr（isError=true），
     * 长驻脚本的输出也能实时显示；超时自动销毁进程。
     *
     * 超时语义为「空闲超时」：只有当进程持续 [timeoutMs] 毫秒没有任何新输出时才
     * 判定为卡死并销毁；只要仍在产出输出就继续等待。这样打包/备份等长任务即使
     * 运行几分钟也不会被误杀，而真正挂起的进程会在无输出一段时间后自动终止。
     */
    /** 流式执行（68 轮扩展）：按目标身份执行；额外返回退出码，供失败原因精准定位。 */
    /**
     * 启动/重启服务端的命令不能经「当前活着的服务端」执行。
     * native starter 的第一个动作是 killing old process——而承载本次执行的 shell 就在旧服务端
     * 进程树里，starter 杀旧进程等于连坐杀掉自己：输出全空、新进程 detach 失败，
     * 结果是「点了重启，服务反而彻底没了」。2026-12-20 真机日志（05:54:25 无任何输出 →
     * 05:54:31 判未运行 → 只能回落无线调试）即此现象。
     */
    private fun isServerStartCommand(cmd: String): Boolean =
        cmd.contains("liblin.so") || cmd.contains("Lin_server") ||
            cmd.contains("lin_starter") || cmd.contains("start.sh")

    suspend fun runCommandStreamingEx(
        cmd: String,
        identity: ExecIdentity = ExecIdentity.AUTO,
        onLine: suspend (String, Boolean) -> Unit,
        timeoutMs: Long = 30_000,
        task: CommandTask? = null
    ): StreamResult = withContext(Dispatchers.IO) {
        // ROOT 身份不再受服务端身份限制：用户已为 LinCore 授予 root 时，直接在 App 进程
        // fork su 执行。这条分支必须先于 wrapForIdentity 判断，否则 shell 服务端会在包装
        // 阶段就被判成「身份不可用」。
        if (identity == ExecIdentity.ROOT && getServerUidCompat() != 0) {
            if (!isRooted()) {
                onLine(identityError(ExecIdentity.ROOT), true)
                return@withContext StreamResult(true, 1)
            }
            val suProc = runCatching { ProcessBuilder("su", "-c", cmd).start() }.getOrNull()
            if (suProc == null) {
                onLine("无法以 Root 身份执行：su 启动失败（请确认 root 管理器可用）", true)
                return@withContext StreamResult(true, 1)
            }
            DiagnosticLog.append("[执行] 身份=Root（本地 su 通道，服务端 uid=${getServerUidCompat()}）")
            return@withContext streamProcess(suProc, onLine, timeoutMs, task)
        }
        val final = wrapForIdentity(cmd, identity)
        if (final == null) {
            onLine(identityError(identity), true)
            return@withContext StreamResult(true, 1)
        }
        // LinCore 服务端优先（manager 直连 lin 协议）；启动类命令除外，避免 starter 连坐自杀
        if (!isServerStartCommand(final) && isLinServerRunning()) {
            try {
                val proc = lin.Lin.newProcess(arrayOf("sh", "-c", final), null, null)
                return@withContext streamProcess(proc, onLine, timeoutMs, task)
            } catch (_: Throwable) {}
        }
        // Shizuku 兼容通道
        try {
            val service = getService()
            if (service != null && Shizuku.pingBinder()) {
                val remote = service.newProcess(arrayOf("sh", "-c", final), null, null)
                if (remote != null) {
                    return@withContext streamRemote(remote, onLine, timeoutMs, task)
                }
            }
        } catch (_: Throwable) {}
        StreamResult(false, null)
    }

    private suspend fun streamRemote(
        remote: IRemoteProcess,
        onLine: suspend (String, Boolean) -> Unit,
        timeoutMs: Long,
        task: CommandTask? = null
    ): StreamResult = coroutineScope {
        lastRemoteProcess = remote
        task?.attach(remote, null)
        val lastOutput = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val outJob = launch { streamLines(ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream), false, onLine, lastOutput) }
        val errJob = launch { streamLines(ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream), true, onLine, lastOutput) }
        var finished = false
        while (true) {
            val alive = try { remote.alive() } catch (_: Throwable) { false }
            if (!alive) { finished = true; break }
            // 空闲超时：无新输出达到 timeoutMs 才终止；有输出则继续等待
            if (System.currentTimeMillis() - lastOutput.get() >= timeoutMs) break
            delay(100)
        }
        if (!finished) runCatching { remote.destroy() }
        outJob.join(); errJob.join()
        val code = if (finished) try { remote.exitValue() } catch (_: Throwable) { null } else null
        StreamResult(finished, code)
    }

    private suspend fun streamProcess(
        proc: Process,
        onLine: suspend (String, Boolean) -> Unit,
        timeoutMs: Long,
        task: CommandTask? = null
    ): StreamResult = coroutineScope {
        task?.attach(null, proc)
        val lastOutput = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val outJob = launch { streamLines(proc.inputStream, false, onLine, lastOutput) }
        val errJob = launch { streamLines(proc.errorStream, true, onLine, lastOutput) }
        // 用 alive() 轮询等待（官方 API 全版本兼容），不用 Process.waitFor(timeout)：
        // LinRemoteProcess 未实现该方法，低版本设备会抛 NoSuchMethodError 导致命令被误杀
        // 空闲超时：无新输出达到 timeoutMs 才终止；有输出则继续等待
        var finished = false
        while (true) {
            val alive = try {
                if (proc is lin.LinRemoteProcess) proc.alive() else proc.isAlive
            } catch (_: Throwable) {
                false
            }
            if (!alive) { finished = true; break }
            if (System.currentTimeMillis() - lastOutput.get() >= timeoutMs) break
            delay(100)
        }
        if (!finished) runCatching { proc.destroy() }
        outJob.join(); errJob.join()
        val code = if (finished) try { proc.exitValue() } catch (_: Throwable) { null } else null
        StreamResult(finished, code)
    }

    private suspend fun streamLines(
        input: java.io.InputStream,
        isError: Boolean,
        onLine: suspend (String, Boolean) -> Unit,
        lastOutput: java.util.concurrent.atomic.AtomicLong
    ) {
        try {
            val reader = input.bufferedReader()
            while (true) {
                val line = reader.readLine() ?: break
                lastOutput.set(System.currentTimeMillis())
                withContext(Dispatchers.Main.immediate) { onLine(line, isError) }
            }
        } catch (_: Throwable) {}
    }

    /**
     * 按目标身份执行命令并返回 stdout+stderr。
     * 默认 [ExecIdentity.AUTO]（跟随服务端）——数据层/文件操作沿用此默认，不受全局身份设置影响；
     * 模块/脚本/终端等「执行类」显式传入目标身份。
     */
    suspend fun runCommand(cmd: String, identity: ExecIdentity = ExecIdentity.AUTO): String = withContext(Dispatchers.IO) {
        if (identity == ExecIdentity.AUTO) {
            // #232：AUTO 升级为智能自适应——按服务端身份首试，被拒后在能力允许范围内升级；
            // 手动 SHELL/ROOT 仍锁定指定身份，不自动回落。
            return@withContext runSmart(cmd)
        }
        val final = wrapForIdentity(cmd, identity)
        if (final == null) return@withContext identityError(identity)
        runCommandInternal(final)
    }

    /**
     * 带 stdin 的执行通道：把 [data] 写进远端进程的 stdin，返回 stdout+stderr。
     *
     * 存在的唯一原因：App 与 shell 两个 UID 互相看不到对方目录。
     * `/data/user/0/<pkg>/` 是 app_data_file，shell 域既穿不过目录也没有读权限
     * （cd 进去直接 Permission denied）；`/data/local/tmp` 属 shell，App 连 stat 都拿不到，
     * 所以 `File("/data/local/tmp/xxx").isFile` 这类判断在 App 侧恒为 false。
     * 把整棵模块目录在 App 侧打成 tar、走服务端进程 stdin 送过去，是不用 root 的唯一搬运通道。
     */
    suspend fun runCommandWithStdin(cmd: String, data: ByteArray, timeoutMs: Long = 180_000L): String =
        withContext(Dispatchers.IO) {
            val proc: Process? = try {
                if (!isServerStartCommand(cmd) && isLinServerRunning())
                    lin.Lin.newProcess(arrayOf("sh", "-c", cmd), null, null)
                else null
            } catch (_: Throwable) {
                null
            }
            if (proc == null) return@withContext "STDIN_NO_SERVER"
            val stdout = StringBuilder()
            val stderr = StringBuilder()
            // 写 stdin 必须和读 stdout 并发：管道缓冲区只有 64KB，几 MB 的 tar 先写满
            // 就会「进程等我们读完、我们等进程腾出空间」双向卡死。
            val writer = Thread(Runnable {
                try {
                    proc.getOutputStream().use { os ->
                        os.write(data)
                        os.flush()
                    }
                } catch (t: Throwable) {
                    stderr.append("stdin:${t.message};")
                }
            })
            writer.isDaemon = true
            writer.start()
            val errReader = Thread(Runnable {
                try {
                    stderr.append(proc.errorStream.bufferedReader().readText())
                } catch (_: Throwable) {
                }
            })
            errReader.isDaemon = true
            errReader.start()
            try {
                stdout.append(proc.inputStream.bufferedReader().readText())
            } catch (_: Throwable) {
            }
            runCatching { writer.join(minOf(timeoutMs, 120_000L)) }
            runCatching { errReader.join(5_000L) }
            runCatching { proc.waitFor() }
            stdout.toString() + stderr.toString()
        }

    /** 权限拒绝特征：用于判定首试身份是否被拒，决定是否升级通道。 */
    private val deniedRegex = Regex(
        "Permission Denial|Permission denied|SecurityException|not exported|权限不足|EPERM|Operation not permitted",
        RegexOption.IGNORE_CASE
    )

    /**
     * 只读/幂等命令白名单（按开头动词保守匹配）。只有这类命令允许被拒后自动换身份/通道
     * 重试一次；写命令、app_process/so 执行、模块脚本、终端任意命令一律不自动双重试，
     * 避免副作用被执行两遍。判定不了一律按非只读处理。
     */
    private fun isReadOnlyQuery(cmd: String): Boolean {
        val c = cmd.trim()
        val prefixes = listOf(
            "pm path", "pm list", "settings get", "settings list", "getprop",
            "cat ", "ls ", "ps ", "id ", "which ", "command -v", "wm size", "wm density"
        )
        return prefixes.any { c.startsWith(it, ignoreCase = true) }
    }

    /** 按指定身份包装并经服务端通道执行；身份不可用返回对应错误文案。 */
    private suspend fun runWithIdentity(cmd: String, identity: ExecIdentity): String {
        // 与 runCommandStreamingEx 同口径：ROOT 身份且服务端非 root 时走本地 su，
        // 用 LinCore 自己的 root 授权，不再依赖服务端起在 root 身份。
        if (identity == ExecIdentity.ROOT && getServerUidCompat() != 0) {
            return runLocalSu(cmd, 60_000L) ?: identityError(ExecIdentity.ROOT)
        }
        val final = wrapForIdentity(cmd, identity) ?: return identityError(identity)
        return runCommandInternal(final)
    }

    /**
     * 本地 su 强删目录（设备已 root 时）。
     *
     * 用于清理被旧版模块安装 `chcon -R shell_exec` 过的模块目录：那种类型下
     * untrusted_app（App 自己）和 shell 域都没有删除权限，App 的
     * `deleteRecursively()` 会静默失败、服务端 `rm -rf` 也可能被拒，
     * 只有 su 域能删。返回是否已删除。
     */
    suspend fun localSuRemove(path: String): Boolean = withContext(Dispatchers.IO) {
        if (!isRooted()) return@withContext false
        val out = runCatching {
            runLocalSu("rm -rf '$path' 2>/dev/null; [ -e '$path' ] || echo GONE", 15_000L)
        }.getOrNull()
        out?.contains("GONE") == true
    }

    /** 设备已 root 时绕过服务端，本地 `su -c` 兜底执行；无 root 或失败返回 null。 */
    private suspend fun runLocalSu(cmd: String, timeoutMs: Long = 10_000L): String? {
        if (!isRooted()) return null
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) p.destroy()
            out + err
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * #232 智能执行阶梯：
     *  ① 首试身份 = 服务端实际身份（Root 服务端→ROOT，Shell 服务端→SHELL，其他→AUTO）；
     *  ② 输出命中权限拒绝特征才考虑升级；写命令不自动重试；
     *  ③ Root 服务端优先 Root，能力已最全，被拒不再降权；Shell/未知服务端且命令只读、
     *     设备已 root 时走本地 su 兜底；
     *  ④ 升级结果仍被拒则回退首试原始输出，保留现场供诊断。
     */
    private suspend fun runSmart(cmd: String): String = withContext(Dispatchers.IO) {
        val uid = getServerUidCompat()
        val first = when (uid) {
            0 -> ExecIdentity.ROOT
            2000 -> ExecIdentity.SHELL
            else -> ExecIdentity.AUTO
        }
        val readOnly = isReadOnlyQuery(cmd)
        var result = runWithIdentity(cmd, first)
        if (!deniedRegex.containsMatchIn(result)) return@withContext result

        DiagnosticLog.append(
            "[智能] 首试 ${first.label} 被拒${if (readOnly) "，尝试升级通道" else "（写命令不自动双重试）"}"
        )
        if (!readOnly) return@withContext result

        if (uid != 0) {
            val suRes = runLocalSu(cmd)
            if (suRes != null) {
                DiagnosticLog.append("[智能] 本地 su 兜底执行完成")
                return@withContext suRes
            }
        }
        result
    }

    /**
     * 特权命令执行（70 轮：电池优化白名单等需要 DUMP/CHANGE_DEVICE_IDLE 权限的命令）。
     * 服务端运行在普通应用身份（非 root 非 shell）时 dumpsys 会 Permission Denial，
     * 按以下优先级取得特权：
     *  ① 服务端通道执行（root/shell 身份有 DUMP 权限），输出无权限拒绝即返回；
     *  ② 输出含 Permission Denial 或服务端不可用，且设备已 root → 本地 `su -c` 提权通道；
     *  ③ 均不可用 → 返回 `SHIZUKU_NO_PRIVILEGE:` 前缀错误文本（含 uid 与指引），供界面给出中文提示。
     */
    suspend fun runPrivilegedCommand(cmd: String): String = withContext(Dispatchers.IO) {
        // ① 服务端通道（AUTO：跟随服务端身份；root/shell 有 DUMP 权限）
        val viaServer = try {
            if (isRunningCompat()) runCommandInternal(cmd) else ""
        } catch (_: Throwable) { "" }
        if (viaServer.isNotBlank() && !viaServer.contains("Permission Denial")) {
            return@withContext viaServer
        }
        // ② 权限被拒或服务端不可用 → 设备已 root 时走本地 su 提权（首次需在 root 管理器授权本应用）
        if (isRooted()) {
            try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                val out = p.inputStream.bufferedReader().readText()
                val err = p.errorStream.bufferedReader().readText()
                val ok = p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                if (!ok) p.destroy()
                val all = out + err
                if (ok && all.isNotBlank() && !all.contains("Permission Denial")) return@withContext all
                if (all.isNotBlank()) return@withContext all // su 通道也失败：保留原始输出供诊断
            } catch (_: Throwable) {}
        }
        // ③ 明确错误：服务身份无权限且无提权通道
        "SHIZUKU_NO_PRIVILEGE: 服务运行身份（uid ${getServerUidCompat()}）无 DUMP 权限且无可用 root 提权通道，请用 Root 或无线调试（Shell）方式启动服务"
    }

    /** 无身份包装的原始执行（内部：探测命令、身份包装后的最终命令）。 */
    private suspend fun runCommandInternal(cmd: String): String = withContext(Dispatchers.IO) {
        // LinCore 服务端优先（manager 直连 lin 协议）；启动类命令除外，避免 starter 连坐自杀
        if (!isServerStartCommand(cmd) && isLinServerRunning()) {
            try {
                val proc = lin.Lin.newProcess(arrayOf("sh", "-c", cmd), null, null)
                val stdout = proc.inputStream.bufferedReader().readText()
                val stderr = proc.errorStream.bufferedReader().readText()
                proc.waitFor()
                return@withContext (stdout + stderr)
            } catch (_: Throwable) {}
        }
        // Try Shizuku second
        try {
            val service = getService()
            if (service != null && Shizuku.pingBinder()) {
                val remote: IRemoteProcess? = service.newProcess(
                    arrayOf("sh", "-c", cmd), null, null
                )
                if (remote != null) {
                    val stdout = try {
                        ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)
                            .bufferedReader().readText()
                    } catch (_: Throwable) { "" }
                    val stderr = try {
                        ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream)
                            .bufferedReader().readText()
                    } catch (_: Throwable) { "" }
                    try { remote.waitFor() } catch (_: Throwable) {}
                    return@withContext (stdout + stderr).ifEmpty { "" }
                }
            }
        } catch (_: Throwable) {}

        // Fallback: local sh (unprivileged)
        try {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            val err = p.errorStream.bufferedReader().readText()
            p.waitFor()
            out + err
        } catch (e: Throwable) {
            "Error: ${e.message}"
        }
    }

    suspend fun getShizukuApps(ctx: Context): List<AppInfo> = withContext(Dispatchers.IO) {
        val pm = ctx.packageManager
        // 局部数据类：解析 packagesJson 用（避免引入完整 LinConfig 依赖）
        class LinConfigPkgEntry {
            @com.google.gson.annotations.SerializedName("permissions")
            var permissions: MutableMap<String, Int>? = null

            @com.google.gson.annotations.SerializedName("packages")
            var packages: MutableList<String>? = null
        }
        // 服务端授权记录的 uid→state 映射（byServerAuth 填充）
        var serverAuthStateMap: Map<Int, Int> = emptyMap()
        // 服务端授权记录的 uid→持久化包名（双开/分身副本在当前用户 pm 查不到时兜底用）
        val serverEntryMap = mutableMapOf<Int, LinConfigPkgEntry>()
        // 生态应用标准特征：声明的权限中包含 Shizuku API 权限（新版 V23 或旧版 V22/API）
        val shizukuPerms = setOf(
            "moe.shizuku.manager.permission.API_V23",
            "moe.shizuku.manager.permission.API_V22",
            "moe.shizuku.manager.permission.API"
        )
        // 统一内部条目：包名 + uid + 可选 ApplicationInfo（缺 info 时按包名二次解析）
        class Resolved(val pkg: String, val uid: Int, val info: ApplicationInfo?)

        // 1) 权限声明匹配（正常 ROM 的标准路径，仅当前用户可见包）
        val byPerm = runCatching {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
                .filter { it.requestedPermissions?.any { p -> p in shizukuPerms } == true }
                .mapNotNull { pi -> pi.applicationInfo?.let { Resolved(pi.packageName, it.uid, it) } }
        }.getOrDefault(emptyList())

        // 90by：补充「服务端有授权记录但未声明权限」的应用（rish 模式等）
        // Scene 等用 rish（远程 shell）调 Shizuku，manifest 不声明 API_V23 权限，
        // byPerm 过滤不到；但服务端 ConfigManager.packages 有它的授权记录。
        // 直接读 Lin_server prefs 的 packagesJson（服务端持久化的授权 uid 表），
        // 避免遍历所有应用调 getFlagForUid（未记录 uid 也返回 FLAG_ASK=0，会误匹配全部应用）。
        // 同时解析 permissions 状态：rish 模式应用可能不主动请求权限，getAppPermissionState
        // 通过 Binder 查询时返回 0（未知），但 packagesJson 里有它的记录，用这里的状态兜底。
        val byServerAuth = runCatching {
            val packagesJson = ctx.getSharedPreferences("Lin_server", Context.MODE_PRIVATE)
                .getString("packagesJson", null) ?: return@runCatching emptyList()
            val type = object : com.google.gson.reflect.TypeToken<MutableMap<Int, LinConfigPkgEntry>>() {}.type
            val uidMap: MutableMap<Int, LinConfigPkgEntry> = com.google.gson.Gson().fromJson(packagesJson, type) ?: return@runCatching emptyList()
            val authUids = uidMap.keys.toSet()
            if (authUids.isEmpty()) return@runCatching emptyList()
            serverEntryMap.putAll(uidMap)
            // 建立 uid → state 映射（从 permissions map 解析）
            serverAuthStateMap = uidMap.mapValues { (_, entry) ->
                val perms = entry.permissions ?: mutableMapOf()
                val shizukuFlag = perms[lin.server.shizuku.ShizukuApiConstants.PERMISSION_NAME] ?: 0
                val linFlag = perms[lin.LinApiConstants.PERMISSION_LIN] ?: 0
                when {
                    shizukuFlag == lin.server.shizuku.ShizukuApiConstants.FLAG_GRANTED -> 1
                    linFlag == lin.server.ConfigManager.FLAG_GRANTED -> 1
                    shizukuFlag == lin.server.shizuku.ShizukuApiConstants.FLAG_DENIED -> -1
                    linFlag == lin.server.ConfigManager.FLAG_DENIED -> -1
                    else -> 2  // 有记录但未决定 → 询问
                }
            }
            // 用 getInstalledApplications(GET_META_DATA) 而非 getInstalledPackages(0)：
            // 部分 ROM 下后者返回的 PackageInfo.applicationInfo 为 null，按 uid 过滤会把已安装
            // 授权应用整体漏掉，条目退化到兜底分支显示包名末段 + 首字母占位块。
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { it.uid in authUids }
                .map { Resolved(it.packageName, it.uid, it) }
        }.getOrDefault(emptyList())

        // 2) 本地授权记录 uid 兜底：部分 ROM 剥离 requestedPermissions 时，
        //    仍按"用户曾授权/设置过的应用"显示，避免列表为空或混入全部已安装应用
        val localAuthUids = ctx.getSharedPreferences("auth_state", Context.MODE_PRIVATE)
            .all.keys.mapNotNull { it.removePrefix("uid_").toIntOrNull() }.toSet()
        val byLocal = if ((byPerm + byServerAuth).isEmpty()) {
            runCatching {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .filter { it.uid in localAuthUids }
                    .map { Resolved(it.packageName, it.uid, it) }
            }.getOrDefault(emptyList())
        } else emptyList()

        // 合并去重：按 uid 而非包名——双开/分身副本与主实例同包名、不同 uid，必须分别成行，
        // 否则副本条目被主实例掩盖，无法单独授权（A3）。
        val merged = (byPerm + byServerAuth + byLocal).distinctBy { it.uid }

        val result = mutableListOf<AppInfo>()
        val seenUids = mutableSetOf<Int>()
        // 包名 → 主实例已解析的名称/图标：副本与主实例同 APK、同包名，应用资源一致，
        // 副本兜底时复用，避免退化成包名末段与首字母占位块。
        val labelByPkg = mutableMapOf<String, Pair<String, Drawable?>>()

        // 名称/图标解析：优先已有 ApplicationInfo；缺失时按包名二次 getApplicationInfo，
        // 都取不到才退化为包名末段、图标 null（UI 走首字母占位块）。
        fun resolveLabelIcon(pkg: String, info: ApplicationInfo?): Pair<String, Drawable?> {
            val resolved = info ?: runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            val label = if (resolved != null) {
                runCatching { pm.getApplicationLabel(resolved).toString() }.getOrDefault(null)
            } else null
            val icon = if (resolved != null) {
                runCatching { pm.getApplicationIcon(resolved) }.getOrNull()
            } else null
            return (label ?: pkg.substringAfterLast('.')) to icon
        }

        for (app in merged) {
            // 排除管理器自身：自身不进授权列表、不计入已允许数，避免被当成普通客户端改询问/拒绝
            if (app.pkg == ctx.packageName) continue
            if (!seenUids.add(app.uid)) continue
            val (appName, appIcon) = resolveLabelIcon(app.pkg, app.info)
            labelByPkg[app.pkg] = appName to appIcon
            // 1.1.2：以服务端实时 flags 为准，快照（packagesJson）只做兜底。
            // 反过来（快照优先）在覆盖安装后会读到过期快照，整片列表显示成「询问」，
            // 与实际授权（应用 attach 时拿到的 granted）自相矛盾。
            val liveState = getAppPermissionState(app.uid, ctx)
            val state = if (liveState != 0) liveState else (serverAuthStateMap[app.uid] ?: 0)
            result += AppInfo(
                packageName = app.pkg,
                name = appName,
                icon = appIcon,
                state = state,
                uid = app.uid,
                userHandle = app.uid / USER_PER_USER_RANGE
            )
        }

        // 分身/历史记录兜底：副本属于非主用户（如双开 user 999），当前用户 PackageManager 枚举不到，
        // 但服务端持久表按真实 uid 存了包名；名称/图标优先复用主实例同包名条目，主实例不在
        // 列表时再按包名二次解析，仍取不到才退化为包名末段 + 首字母占位。
        for ((uid, entry) in serverEntryMap) {
            if (!seenUids.add(uid)) continue
            val pkg = entry.packages?.firstOrNull() ?: continue
            if (pkg == ctx.packageName) continue
            val state = serverAuthStateMap[uid] ?: getAppPermissionState(uid, ctx)
            val main = labelByPkg[pkg]
            val (name, icon) = main ?: resolveLabelIcon(pkg, null)
            result += AppInfo(
                packageName = pkg,
                name = name,
                icon = icon,
                state = state,
                uid = uid,
                userHandle = uid / USER_PER_USER_RANGE
            )
        }

        result.sortedBy { it.name.lowercase() }
    }

    /** 应用图标内存缓存（避免每次刷新重复加载 462 个图标）。 */
    private val iconCache = LruCache<String, Drawable>(512)

    /**
     * 轻量版应用列表（电池优化白名单页专用）：
     * - 不查询权限状态（省去每个应用 1~2 次 Binder IPC，白名单页不显示权限状态）
     * - 图标并发加载 + LRU 内存缓存（首次 1~2 秒，之后刷新秒级）
     * 返回按 label 排序的 AppInfo（state=0，图标缓存命中时即时返回）。
     */
    suspend fun getAllAppsLight(ctx: Context): List<AppInfo> = withContext(Dispatchers.IO) {
        val pm = ctx.packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        coroutineScope {
            apps.map { appInfo ->
                async {
                    val name = try { pm.getApplicationLabel(appInfo).toString() } catch (_: Throwable) { appInfo.packageName }
                    val icon = iconCache.get(appInfo.packageName) ?: runCatching {
                        pm.getApplicationIcon(appInfo)
                    }.getOrNull()?.also { iconCache.put(appInfo.packageName, it) }
                    AppInfo(
                        packageName = appInfo.packageName,
                        name = name,
                        icon = icon,
                        state = 0,
                        uid = appInfo.uid
                    )
                }
            }.awaitAll().sortedBy { it.name.lowercase() }
        }
    }

    /**
     * Permission state: 0=unknown, 1=granted, 2=asking, -1=denied
     *
     * 服务运行时以服务端 flags 为准；服务未运行时回退到本地持久化的授权记录
     * （本应用即 Shizuku 服务端，授权状态本地留存，未激活也能显示真实状态）。
     */
    fun getAppPermissionState(uid: Int, ctx: Context? = null): Int {
        // LinCore 服务端优先（服务端 configManager 是唯一权威）；shizuku 兼容通道次之；最后本地
        if (isLinServerRunning()) {
            try {
                // 优先读 shizuku 兼容权限（大多数兼容应用）。
                // 注意：服务端 LinService 对 "shizuku" 权限返回 shizuku 位掩码协议
                // （FLAG_GRANTED=2 / FLAG_DENIED=4 / FLAG_ASK=0），不能与 lin 数值（1/2/0）混用。
                val shizukuFlag = lin.Lin.getFlagForUid(uid, lin.server.shizuku.ShizukuApiConstants.PERMISSION_NAME)
                if (shizukuFlag != 0) {
                    return when (shizukuFlag) {
                        lin.server.shizuku.ShizukuApiConstants.FLAG_GRANTED -> 1
                        lin.server.shizuku.ShizukuApiConstants.FLAG_DENIED -> -1
                        else -> 2
                    }
                }
                return when (lin.Lin.getFlagForUid(uid, lin.LinApiConstants.PERMISSION_LIN)) {
                    lin.server.ConfigManager.FLAG_GRANTED -> 1
                    lin.server.ConfigManager.FLAG_DENIED -> -1
                    else -> 2
                }
            } catch (_: Throwable) {
                // 1.1.2：服务端查询失败（刚重启、binder 还没就绪）时，不要继续往下掉进
                // Shizuku 兼容分支——那条分支在服务端未连接时读不到真实 flags，会返回 0，
                // 授权列表就会整片显示成「询问」。这里直接用本地留存的授权记录兜底。
                return localAuthPrefs(ctx)?.getInt("uid_$uid", 0) ?: 0
            }
        }
        if (Shizuku.pingBinder()) {
            try {
                val flags = Shizuku.getFlagsForUid(uid, MASK_PERMISSION)
                when {
                    (flags and FLAG_ALLOWED) != 0 -> 1
                    (flags and FLAG_DENIED) != 0 -> -1
                    else -> 2
                }
            } catch (_: Throwable) {
                localAuthPrefs(ctx)?.getInt("uid_$uid", 0) ?: 0
            }
        }
        return localAuthPrefs(ctx)?.getInt("uid_$uid", 0) ?: 0
    }

    /** 本地持久化的授权记录（uid -> 1 允许 / -1 拒绝）。 */
    private fun localAuthPrefs(ctx: Context?): android.content.SharedPreferences? {
        return ctx?.getSharedPreferences("auth_state", Context.MODE_PRIVATE)
    }

    /** uid 是否属于管理器自身包名（自身永不参与授权改写/计数）。 */
    private fun isSelfUid(uid: Int, ctx: Context?): Boolean {
        if (ctx == null || uid < 0) return false
        return runCatching {
            ctx.packageManager.getPackagesForUid(uid)?.contains(ctx.packageName) == true
        }.getOrDefault(false)
    }

    fun setAppPermission(uid: Int, allowed: Boolean, ctx: Context? = null) {
        if (isSelfUid(uid, ctx)) return
        // 先写本地持久化（服务未运行时也能保留授权决定）
        localAuthPrefs(ctx)?.edit()?.putInt("uid_$uid", if (allowed) 1 else -1)?.apply()
        // LinCore 服务端（configManager 权威）优先：双写 lin + shizuku 两个权限名，
        // 保证 LinCore 客户端（查 "lin"）与 Shizuku 兼容应用（查 "shizuku"）都生效。
        // 注意：服务端 LinService 对 "shizuku" 权限要求 shizuku 位掩码（GRANTED=2/DENIED=4），
        // 对 "lin" 权限要求 lin 数值（GRANTED=1/DENIED=2），两者协议不同，不能混用。
        if (isLinServerRunning()) {
            val linFlag = if (allowed) lin.server.ConfigManager.FLAG_GRANTED
            else lin.server.ConfigManager.FLAG_DENIED
            val shizukuFlag = if (allowed) lin.server.shizuku.ShizukuApiConstants.FLAG_GRANTED
            else lin.server.shizuku.ShizukuApiConstants.FLAG_DENIED
            try {
                lin.Lin.updateFlagForUid(uid, lin.LinApiConstants.PERMISSION_LIN, linFlag)
                lin.Lin.updateFlagForUid(uid, lin.server.shizuku.ShizukuApiConstants.PERMISSION_NAME, shizukuFlag)
                return
            } catch (_: Throwable) {}
        }
        try {
            if (!Shizuku.pingBinder()) return
            val service = getService() ?: return
            val value = if (allowed) FLAG_ALLOWED else FLAG_DENIED
            service.updateFlagsForUid(uid, MASK_PERMISSION, value)
        } catch (_: Throwable) {}
    }

    /** 恢复「询问」状态：清除服务端权限标志与本地持久化记录。 */
    fun setAppPermissionAsk(uid: Int, ctx: Context? = null) {
        if (isSelfUid(uid, ctx)) return
        localAuthPrefs(ctx)?.edit()?.remove("uid_$uid")?.apply()
        if (isLinServerRunning()) {
            try {
                lin.Lin.updateFlagForUid(uid, lin.LinApiConstants.PERMISSION_LIN, lin.server.ConfigManager.FLAG_ASK)
                lin.Lin.updateFlagForUid(uid, lin.server.shizuku.ShizukuApiConstants.PERMISSION_NAME, lin.server.shizuku.ShizukuApiConstants.FLAG_ASK)
                return
            } catch (_: Throwable) {}
        }
        try {
            if (!Shizuku.pingBinder()) return
            val service = getService() ?: return
            service.updateFlagsForUid(uid, MASK_PERMISSION, 0)
        } catch (_: Throwable) {}
    }

    /**
     * 将授权请求弹窗的用户决定回复给服务端（官方 server 等待的
     * dispatchPermissionConfirmationResult 回调）。
     */
    fun dispatchPermissionResult(
        ctx: Context,
        uid: Int, pid: Int, requestCode: Int, allowed: Boolean, onetime: Boolean,
        permission: String = "shizuku"
    ) {
        // v4（MT 授权超时修复）：双通道回传——lin 通道（LinService）与 Shizuku 兼容通道
        // （服务端 intercept 105）都发送，任一通道送达服务端即完成授权确认（服务端两处
        // 处理等价且幂等：updatePermission 同值覆盖、notify 重复回调由客户端幂等消化）。
        // 覆盖 lin 通道 ping 通过但事务异常、桥接 binder 失效、1.0.8 遗留服务端等场景，
        // 不再因单一通道静默失败导致 MT 管理器收不到授权回调而超时。
        if (isLinServerRunning()) {
            try {
                lin.Lin.dispatchPermissionConfirmationResult(
                    uid, pid, requestCode, allowed, onetime, permission
                )
            } catch (_: Throwable) {
                // v5：lin 通道瞬时失败（ping 通过但 transact 抛异常）时后台延迟重试一次，
                // 覆盖"授权确认刚发出、服务端/桥接 binder 恰好抖动"导致确认丢失的场景。
                GlobalScope.launch(Dispatchers.IO) {
                    try {
                        kotlinx.coroutines.delay(600)
                        lin.Lin.dispatchPermissionConfirmationResult(
                            uid, pid, requestCode, allowed, onetime, permission
                        )
                    } catch (_: Throwable) {}
                }
            }
        }
        try {
            val service = getService() ?: run {
                // 两个通道都没有可用 binder：root 下异步自愈服务端后重试
                // （救"旧协议服务端进程残留导致管理器无 lin 通道"场景）
                if (isRooted()) {
                    GlobalScope.launch(Dispatchers.IO) {
                        try {
                            if (selfHealServerIfNeeded(ctx)) {
                                lin.Lin.dispatchPermissionConfirmationResult(
                                    uid, pid, requestCode, allowed, onetime, permission
                                )
                                return@launch
                            }
                        } catch (_: Throwable) {}
                        try {
                            val svc = getService() ?: return@launch
                            val d = android.os.Bundle().apply {
                                putBoolean(
                                    rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED,
                                    allowed
                                )
                                putBoolean(
                                    rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME,
                                    onetime
                                )
                            }
                            svc.dispatchPermissionConfirmationResult(uid, pid, requestCode, d)
                        } catch (_: Throwable) {}
                    }
                }
                return
            }
            val data = android.os.Bundle().apply {
                putBoolean(
                    rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED,
                    allowed
                )
                putBoolean(
                    rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME,
                    onetime
                )
            }
            service.dispatchPermissionConfirmationResult(uid, pid, requestCode, data)
        } catch (_: Throwable) {}
    }

    suspend fun getAuthorizedCount(ctx: Context): Int = withContext(Dispatchers.IO) {
        // 优先基于"去重后的生态应用列表"统计：列表每个应用的状态（允许/询问/拒绝）
        // 由服务端授权表实时得出（getAppPermissionState），与授权管理页口径完全一致；
        // 同时天然规避"同一应用双开/分身副本 uid 重复授权导致计数虚增"的问题。
        try {
            val apps = getShizukuApps(ctx)
            if (apps.isNotEmpty()) {
                return@withContext apps.count { it.state == 1 }
            }
        } catch (_: Throwable) {}
        // 列表不可用（未授予应用列表权限等）：回退服务端授权表计数
        if (isLinServerRunning()) {
            try {
                val n = lin.Lin.getAuthorizedCount()
                if (n >= 0) return@withContext n
            } catch (_: Throwable) {}
        }
        // 兜底：本地已允许（ALLOWED）记录数（排除管理器自身 uid）
        try {
            val prefs = localAuthPrefs(ctx) ?: return@withContext 0
            val selfUid = ctx.applicationInfo?.uid ?: -1
            prefs.all.entries.count { it.key != "uid_$selfUid" && it.value is Int && it.value == 1 }
        } catch (_: Throwable) { 0 }
    }

    /**
     * Start Shizuku via root (su).
     * Returns the console output from the start script.
     */
    /**
     * 「最近一次启动请求」的跨进程时间戳。
     *
     * :guard 与主进程是两个进程，静态变量不共享；只靠各自的 lastRestartAt 会漏掉
     * 「用户刚点了启动、guard 同时在轮询」这种情形，于是服务端还在启动窗口里就被判成
     * 恢复失败并推通知。落一个文件当共享时钟，两边都能查。
     */
    private fun startMarkFile(ctx: Context) = java.io.File(ctx.filesDir, "last_start_request_at")

    fun markStartRequest(ctx: Context) {
        runCatching {
            startMarkFile(ctx).writeText(System.currentTimeMillis().toString())
        }
    }

    /** 距上次启动请求的毫秒数；从没请求过返回 Long.MAX_VALUE。 */
    fun msSinceStartRequest(ctx: Context): Long = runCatching {
        val t = startMarkFile(ctx).readText().trim().toLongOrNull() ?: 0L
        if (t <= 0L) Long.MAX_VALUE else System.currentTimeMillis() - t
    }.getOrDefault(Long.MAX_VALUE)

    suspend fun startService(ctx: Context, downgradeToShell: Boolean? = null): String = withContext(Dispatchers.IO) {
        // 启动一发起就落时间戳，让 :guard / 强力保活知道「现在正在启动，别急着判失败」
        markStartRequest(ctx)
        // 用户表达了启动意图（手动启动 / 配对后启动 / 版本换血），撤销「主动停止」标记，
        // 让进程守护恢复工作。放在这里而不是成功分支：失败也算用户想启动，否则一次
        // 失败会让守护永久沉默。
        setUserStopped(ctx, false)
        if (!isRooted()) {
            return@withContext "错误：未检测到 su，无法以 root 启动。\n请确认设备已获取 root 且 su 可用（如 Magisk）。"
        }
        // #235 进程内单飞：已有一次启动在执行时，并发通道直接跳过，不再 fork 第二个同名服务端。
        if (serviceStarting) {
            appendStartupLog("启动进行中：已有一次服务启动在执行，本次并发请求跳过")
            return@withContext "启动进行中：已有一次服务启动在执行，避免并发重复拉起。"
        }
        // 启动冷却：上一次拉起证明成功、且那个 pid 现在还是活的，说明服务端正处在
        // 「已 fork、还没 bind 上」的初始化窗口，此时再发一次只会把刚起来的进程杀掉重来。
        // 只有「上一次的进程已经不在了」（换血已杀、崩溃、被系统回收）才继续往下走。
        val settleGap = System.currentTimeMillis() - lastLaunchOkAt
        if (lastLaunchOkAt > 0L && settleGap < LAUNCH_SETTLE_MS && lastLaunchOkPid.isNotEmpty()) {
            if (isPidAlive(lastLaunchOkPid)) {
                appendStartupLog(
                    "启动冷却：${settleGap}ms 前刚拉起 pid=$lastLaunchOkPid 且仍在运行，跳过重复重启"
                )
                return@withContext "启动冷却：${settleGap}ms 前刚拉起 pid=$lastLaunchOkPid 且仍在运行，本次跳过。"
            }
        }
        serviceStarting = true
        try {
        try {
            val cmd = Starter.getSdcardCommand(ctx)
            // A3（90n 实现）：「降权激活」开启时，root 启动的服务端进程降权到 Shell(uid 2000) 运行。
            // 优先 setpriv（干净地 reuid/regid），不可用则用 su 2000 切换用户执行；
            // 两者仅影响服务端进程身份，不影响启动结果校验（RUNNING-OK 由 pgrep 判定）。
            // 1.0.11d：与"执行身份"统一——选 Shell 时自动降权，跟随服务/Root 不降权。
            // #234：自重启场景传入 downgradeToShell 对齐旧服务端实际身份，避免 Shell 服务被 su 通道拉成 Root。
            val wantShell = downgradeToShell ?: (Prefs.execIdentity == ExecIdentity.SHELL)
            var finalCmd = cmd
            if (wantShell) {
                val toolsReady = ensureShellDowngradeTools()
                if (hasSetpriv) {
                    finalCmd = "setpriv --reuid=2000 --regid=2000 --init-groups sh -c '$cmd'"
                    appendStartupLog("降权激活：使用 setpriv 将服务端降权到 Shell(uid 2000) 运行")
                } else if (toolsReady && hasSu) {
                    finalCmd = "su 2000 -c '$cmd'"
                    appendStartupLog("降权激活：无 setpriv，使用 su 2000 降权到 Shell(uid 2000) 运行")
                } else {
                    appendStartupLog("降权激活：未找到 setpriv/su 降级工具，保持 Root 身份运行")
                }
            }
            appendStartupLog("Root 启动命令: $finalCmd")
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", finalCmd))
            val out = proc.inputStream.bufferedReader().readText()
            val err = proc.errorStream.bufferedReader().readText()
            val exit = proc.waitFor()
            // v11：su 真的把命令跑通了，就是有 root。用这个事实纠正探测器的偶发误判，
            // 避免「服务端明明是 root，保活却以为无 root 而跳过 root 通道」。
            if (exit == 0) {
                rootedCache = true
            }
            var result = (out + err).ifEmpty { "启动命令已执行（无输出）" }
            result.lines().forEach { appendStartupLog(it) }
            // 启动成功标志与 start.sh / fallbackCommand 输出对齐：
            // "启动成功：Lin_server 服务正在运行" 或 "RUNNING-OK"。
            // 内嵌 native starter(liblin.so) 两种都不打，它只打 `info: lin_server pid is N` +
            // `info: lin_starter exit with 0`；按旧判据 root 通道年年判失败，于是每次启动都
            // 白跑一趟 `su cat` 拉 80 行 runtime/launch 日志（launch126 之前正是这堆回显灌满诊断日志），
            // 上一版的启动冷却也因此一次都记不上（launch127 10:11 实测 3 连）。
            val started = result.contains("启动成功") || result.contains("RUNNING-OK") ||
                result.contains("lin_server pid is") || result.contains("lin_starter exit with 0")
            if (started) {
                // pid 从 starter 自己的输出里取（`info: lin_server pid is 18076`），比事后
                // pidof 可靠：这一刻进程刚 fork 完，pidof 偶尔还没挂进 /proc 的进程名索引。
                lastLaunchOkPid = Regex("lin_server pid is (\\d+)").find(result)?.groupValues?.get(1)
                    ?: currentServerPid()
                lastLaunchOkAt = System.currentTimeMillis()
            }
            if (!started) {
                try {
                    // 只回显服务端进程自己的 runtime / launch 两段。诊断日志（外部/内部）必须排除：
                    // 它正是下面 appendStartupLog 的落盘目标，读出来再写回去等于把上一份启动
                    // 回显整段抄进这一份，每启动一次复制一遍，行数滚雪球
                    // （2026-12-22 09:12 实测 82 行里 54 行是这种自我复制）。
                    val logProc = Runtime.getRuntime().exec(arrayOf("su", "-c", "echo \"── 服务端日志(runtime) ──\"; cat /data/local/tmp/LinCore/Lin/log/Lin_server_runtime.log 2>/dev/null | tail -40; echo \"── 服务端日志(launch) ──\"; cat /data/local/tmp/LinCore/Lin/log/Lin_server_launch.log 2>/dev/null | tail -40"))
                    val logOut = logProc.inputStream.bufferedReader().readText()
                    logProc.waitFor()
                    if (logOut.isNotBlank()) {
                        // 全文只进启动面板，不逐行落盘。这段是 runtime/launch 各 40 行，
                        // 一次启动 80 行；遇上装包后的连环重启会成百上千行灌满诊断日志
                        // （2026-12-22 09:34 实测 72 秒内 9 次启动，851 行里 587 行是这种回显）。
                        // TCP 通道此前已改成同样的口径：一条总量摘要 + 全文只进面板。
                        appendStartupLogUi("已拉取服务端日志 ${logOut.length} 字符（全文见启动面板 / zip 内 Lin_server_*.log）")
                        logOut.lines().forEach { appendStartupLogUi("服务端日志: $it") }
                    }
                } catch (_: Throwable) {}
            }
            result
        } catch (e: Throwable) {
            appendStartupLog("Root 启动异常: ${e.message ?: e.javaClass.simpleName}")
            "启动失败: ${e.message ?: e.javaClass.simpleName}"
        }
        } finally {
            // 成功 / 失败 / 异常全部退出路径对称复位单飞标志。
            serviceStarting = false
        }
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun startService(ctx: Context, callback: (String) -> Unit) {
        GlobalScope.launch(Dispatchers.IO) {
            val result = startService(ctx)
            withContext(Dispatchers.Main) { callback(result) }
            // 服务就绪 → 触发模块引擎（拉起所有已启用模块，幂等）
            if (result.contains("启动成功") || result.contains("RUNNING-OK")) {
                triggerModuleEngine(ctx)
            }
        }
    }

    /**
     * 触发模块引擎：服务就绪（root / adb / 无线调试 / bind 成功）后统一拉起已启用模块。
     * 幂等：模块 start.sh 用 kill -0 判断已在跑则跳过。
     */
    fun triggerModuleEngine(ctx: Context) {
        GlobalScope.launch(Dispatchers.IO) {
            // 76 轮：服务就绪后统一应用「自动开启 USB 调试」（保持 adb_enabled 开启）
            try { applyAutoUsbDebug(ctx) } catch (_: Throwable) {}
            // 1.1.2（保活底座）：服务就绪后自动申请电池优化白名单 + RUN_IN_BACKGROUND AppOps，
            // 降低服务端/守护进程被系统静默清理的概率（用户反馈三种启动方式服务都会挂）
            try { applyKeepAliveBase(ctx) } catch (_: Throwable) {}
            try {
                // 85 轮：先清理未启用模块的孤儿进程（开关已关但后台仍在跑的残留），再统一拉起已启用模块
                ModuleStore.cleanupOrphanModules(ctx)
                ModuleStore.applyEnabledModules(ctx)
            } catch (_: Throwable) {}
        }
    }

    /** 76 轮：自动开启 USB 调试——开启时保持 `settings put global adb_enabled 1`。
     *  服务端为 root/shell 身份时一般可直接写入；失败时走本地 su 提权。异步执行，不阻塞调用方。 */
    fun applyAutoUsbDebug(ctx: Context) {
        if (!Prefs.autoUsbDebug) return
        GlobalScope.launch(Dispatchers.IO) {
            val result = runPrivilegedCommand("settings put global adb_enabled 1")
            if (result.startsWith("SHIZUKU_NO_PRIVILEGE:")) {
                Log.w(TAG, "applyAutoUsbDebug 无特权: $result")
            } else {
                appendStartupLog("自动开启 USB 调试: $result")
                Log.d(TAG, "applyAutoUsbDebug: $result")
            }
        }
    }

    /**
     * 1.1.2（保活底座自动申请）：服务就绪后自动执行：
     *  1) dumpsys deviceidle whitelist +包名 —— 电池优化白名单（Doze 不再批量冻结本应用进程）；
     *  2) cmd appops set 包名 RUN_IN_BACKGROUND allow —— 允许后台运行（国产 ROM 常单独限制）。
     * 经服务端（shell/root 身份）执行；无特权时记录诊断日志不阻断。异步执行。
     */
    fun applyKeepAliveBase(ctx: Context) {
        GlobalScope.launch(Dispatchers.IO) {
            val pkg = ctx.packageName
            val cmds = arrayOf(
                "dumpsys deviceidle whitelist +$pkg",
                "cmd appops set $pkg RUN_IN_BACKGROUND allow"
            )
            for (cmd in cmds) {
                try {
                    val result = runPrivilegedCommand(cmd)
                    if (result.startsWith("SHIZUKU_NO_PRIVILEGE:")) {
                        DiagnosticLog.append("[保活底座] $cmd 无特权，跳过")
                    } else {
                        DiagnosticLog.append("[保活底座] $cmd → ${result.trim().ifEmpty { "ok" }.take(120)}")
                    }
                } catch (e: Throwable) {
                    DiagnosticLog.append("[保活底座] $cmd 异常: ${e.message?.take(80)}")
                }
            }
        }
    }

    fun stopService() {
        stopServerCompat()
    }

    // ---------- 启动诊断日志 ----------
    private val startupLog = java.util.ArrayDeque<String>()

    /** 格式化器单例（90o 性能轮：原每次 append new 一个 SimpleDateFormat；synchronized 保护下线程安全）。 */
    private val startupLogFormat = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault())

    /** 追加一条启动日志（时间戳 + 内容），全局静态可访问（无线调试/ADB 路径也可写入）。
     *  同时写入统一诊断日志（应用专属目录 files/日志.log）。 */
    fun appendStartupLog(line: String) {
        appendStartupLogUi(line)
        DiagnosticLog.append("[启动] " + line)
    }

    /**
     * 只写启动面板环形缓冲，不落诊断日志。
     * ADB 通道已单独把原文记为「[启动] 命令输出: …」，再走 appendStartupLog 会双写同一条输出。
     */
    fun appendStartupLogUi(line: String) {
        synchronized(startupLog) {
            startupLog.addLast(startupLogFormat.format(java.util.Date()) + " " + line)
            while (startupLog.size > 200) startupLog.removeFirst()
        }
    }
}
