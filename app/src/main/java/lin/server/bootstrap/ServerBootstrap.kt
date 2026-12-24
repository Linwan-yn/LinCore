package lin.server.bootstrap

import android.content.pm.ApplicationInfo
import android.ddm.DdmHandleAppName
import android.os.Looper
import android.os.Process
import android.os.ServiceManager
import java.io.File
import lin.server.ServerConstants.MANAGER_APPLICATION_ID
import lin.server.LinService
import lin.server.util.Logger
import lin.server.util.PackageManagerCompat

object ServerBootstrap {
    private val LOGGER = Logger("ServerBootstrap")

    @JvmStatic
    fun main(args: Array<String>) {
        // 写启动日志到 launch.log
        Logger.appendToLaunchLog("=== LinServer 启动 ===")
        Logger.appendToLaunchLog("PID=${android.os.Process.myPid()}, UID=${android.os.Process.myUid()}")
        Logger.appendToLaunchLog("Java: ${System.getProperty("java.version")}")
        // 构建指纹：记录本进程实际加载的 APK 路径 / 大小 / mtime。
        // 用途：APK 覆盖安装后旧服务端进程不会自动退出（仍持旧 dex、旧 liblin 逻辑），
        // 管理器侧拿这条比对自身 sourceDir 即可判定「装了新版但跑的是旧代码」，
        // 不必等到某处行为不对才发现。协议版本号在同一 1.1.9.x 区间内不变，无法用于此判定。
        runCatching {
            // 取「本进程实际加载的 APK」有多条路，按可靠性排序逐级兜底。
            // 2026-12-20 真机：launch88 首版只读 /proc/self/cmdline 的 --apk=，实测取到
            // `apk=?`——app_process 方式拉起时参数被改写成 -Djava.class.path，cmdline 里
            // 根本没有 --apk=。只靠一条路会让指纹恒为 ?，漂移检测跟着失效。
            var apkPath: String? = null
            var source = "?"

            if (apkPath == null) {
                val cmdline = runCatching {
                    File("/proc/self/cmdline").readText().replace('\u0000', ' ').trim()
                }.getOrDefault("")
                apkPath = Regex("--apk=(\\S+)").find(cmdline)?.groupValues?.getOrNull(1)
                    ?.takeIf { it.endsWith(".apk") }
                if (apkPath != null) source = "cmdline"
            }
            if (apkPath == null) {
                apkPath = runCatching {
                    System.getProperty("java.class.path")?.split(':')
                        ?.firstOrNull { it.startsWith("/data/app/") && it.endsWith(".apk") }
                }.getOrNull()
                if (apkPath != null) source = "classpath"
            }
            if (apkPath == null) {
                // dex 被 mmap 之后在 maps 里能查到真实路径；过滤系统 framework，只认 /data/app 下的包
                apkPath = runCatching {
                    File("/proc/self/maps").readLines().firstNotNullOfOrNull { line ->
                        Regex("(/data/app/\\S+\\.apk)").find(line)?.groupValues?.getOrNull(1)
                    }
                }.getOrNull()
                if (apkPath != null) source = "maps"
            }

            val path = apkPath ?: "?"
            val apkFile = File(path)
            // 版本号一并落盘：只看 apk 路径时，覆盖安装前后路径可能只差一段随机串，
            // 日志里认不出「跑的是 1.1.9.1 还是 1.1.9.2」。这里是编译期常量，进 dex 后即字面值，
            // 服务端进程即使没有 Context 也能安全读取。
            val ver = runCatching {
                "${moe.shizuku.privileged.api.BuildConfig.VERSION_NAME}(${moe.shizuku.privileged.api.BuildConfig.VERSION_CODE})"
            }.getOrDefault("?")
            Logger.appendToLaunchLog(
                "构建指纹: ver=$ver apk=$path size=${if (apkFile.exists()) apkFile.length() else -1}" +
                    " mtime=${if (apkFile.exists()) apkFile.lastModified() else -1} 来源=$source"
            )
        }.onFailure { Logger.appendToLaunchLog("构建指纹: 读取失败 ${it.message}") }
        try {
            Logger.appendToLaunchLog("阶段: setAppName")
            DdmHandleAppName.setAppName("Lin_server", 0)
            // v4（MT 授权超时修复）：服务端启动时清理历史残留的服务端进程。
            // 覆盖升级后旧服务端进程（旧协议/旧版本，如 1.0.8 的 Stellar_server）不随
            // APK 覆盖而退出的场景——旧进程会继续拉起授权弹窗但收不到管理器回传的
            // 授权确认（intercept 105 空实现 / 协议错配），导致第三方应用授权超时。
            // 只保留当前进程（由 start.sh / 无线调试新拉起的新实例）。
            Logger.appendToLaunchLog("阶段: cleanupStaleServers")
            cleanupStaleServers()
            Logger.appendToLaunchLog("阶段: prepareMainLooper")
            Looper.prepareMainLooper()
            Logger.appendToLaunchLog("阶段: 构造 LinService")
            LinService()
            Logger.appendToLaunchLog("阶段: Looper.loop")
            Looper.loop()
        } catch (t: Throwable) {
            // 早死阶段（setAppName/cleanup/prepareMainLooper/构造）异常必须落 launch.log，
            // 否则只在横幅后中断、无堆栈可定位。
            Logger.appendToLaunchLog("bootstrap 异常退出: ${android.util.Log.getStackTraceString(t)}")
            throw t
        }
    }

    private const val SERVER_NAME_LIN = "Lin_server"
    private const val SERVER_NAME_LEGACY = "Stellar_server"

    /**
     * 读取进程在 /proc/<pid>/stat 中的 starttime（jiffies，自内核启动起），用于判断新旧。
     * 解析失败返回 null——保守跳过，不参与杀旧，避免误杀。
     */
    private fun procStartTime(pid: Int): Long? {
        return try {
            val stat = File("/proc/$pid/stat").readText()
            val lparen = stat.indexOf('(')
            val rparen = stat.lastIndexOf(')')
            if (lparen < 0 || rparen < 0) return null
            // 去掉 pid(1)/comm(2) 后，starttime 为原字段 22，剩余段索引 19。
            stat.substring(rparen + 2).split(' ').getOrNull(19)?.toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 清理历史残留的旧版/旧协议服务端进程。
     *
     * #235：旧实现用 `pgrep -f` 杀掉除自身外**所有**同名进程。多通道（守护自愈 / 保活 /
     * 开机自启 / 手动重启）在服务未就绪窗口并发拉起时，同批刚 fork、尚未注册 Binder 的
     * 新实例会被彼此的 cleanup 互杀，表现为 starter 上报 pid+exit 0，新进程却停在
     * prepareMainLooper、lin Binder 始终未注册。
     *
     * 现改为按 /proc starttime 判别：只杀掉启动时间**早于自身**的旧实例；同批并发、
     * starttime 相同或更晚的新实例一律保留，不再互杀。
     */
    private fun cleanupStaleServers() {
        try {
            val myPid = Process.myPid()
            val myStart = procStartTime(myPid)
            if (myStart == null) {
                LOGGER.w("无法读取自身 starttime，跳过残留清理（避免误杀并发新实例）")
                return
            }
            recordSelfPid(myPid, myStart)

            // 候选来源两条，命中任一即列为待清理：
            //  A) 扫 /proc 按进程名命中（cmdline 首段优先，comm 兜底）
            //  B) 读启动台账（cmdline / comm 都读不到时的最后兜底）
            val candidates = LinkedHashMap<Int, Long?>()   // pid -> 台账登记的 starttime（有则用于防 pid 复用）
            for ((pid, st) in readPidLedger()) if (pid != myPid) candidates[pid] = st

            var scanned = 0
            var byName = 0
            runCatching {
                File("/proc").listFiles()?.forEach { entry ->
                    val pid = entry.name.toIntOrNull() ?: return@forEach
                    if (pid == myPid) return@forEach
                    scanned++
                    if (isServerProcess(pid)) {
                        byName++
                        if (!candidates.containsKey(pid)) candidates[pid] = null
                    }
                }
            }

            var killed = 0
            for ((pid, ledgerStart) in candidates) {
                if (pid == myPid) continue
                try {
                    val otherStart = procStartTime(pid) ?: continue
                    // 台账登记过 starttime 的必须一致才杀：防 pid 复用到无关进程上。
                    if (ledgerStart != null && ledgerStart != otherStart) continue
                    // 只杀启动时间早于自身的旧实例；同批并发、starttime 相同或更晚的一律保留（#235）。
                    if (otherStart >= myStart) continue
                    Process.killProcess(pid)
                    killed++
                    LOGGER.i("已清理旧服务端进程 PID=%d（starttime=%d，自身=%d）", pid, otherStart, myStart)
                } catch (_: Throwable) {
                }
            }

            // 核验：killProcess 在 EPERM 下是静默失败，隔一拍回读确认真的没了。
            if (killed > 0) {
                try {
                    Thread.sleep(120)
                } catch (_: InterruptedException) {
                }
                val survivors = candidates.keys.filter { it != myPid && procStartTime(it) != null }
                if (survivors.isNotEmpty()) {
                    LOGGER.w("旧服务端未清理掉：%s（身份不同或无权限时需 root 收）", survivors.joinToString(","))
                }
            }

            LOGGER.i(
                "残留清理完成：保留 PID=%d，扫描 %d，按名命中 %d，清理 %d",
                myPid, scanned, byName, killed
            )
            trimPidLedger()
        } catch (t: Throwable) {
            LOGGER.w("残留清理异常: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 是否本服务端进程（现名 Lin_server / 旧名 Stellar_server）。
     *
     * #344 根因：旧实现按 /proc/<pid>/comm 比对名字，这条路永远不成立 ——
     * app_process 的 Process.setArgV0("Lin_server") 只改 argv[0]（即 cmdline），
     * 主线程的 comm 恒为 "main"。真机取证（12-24 12:21）：11459 / 26543 / 29622
     * 三个实例并存，全部 comm=main、cmdline=Lin_server，而清理函数的日志一直是
     * 「清理旧实例 0 个」，于是每次「重启服务」都漏一个旧进程不退出。
     * 改为 cmdline 首段优先，comm 仅作兜底（兼容被 rename / 老命名的情况）。
     */
    private fun isServerProcess(pid: Int): Boolean {
        val cmd = runCatching {
            val b = File("/proc/$pid/cmdline").readBytes()
            if (b.isEmpty()) null
            else String(b, 0, minOf(b.size, 256), Charsets.UTF_8).substringBefore('\u0000')
        }.getOrNull()
        if (!cmd.isNullOrEmpty()) {
            val base = cmd.substringAfterLast('/').trim()
            if (base == SERVER_NAME_LIN || base == SERVER_NAME_LEGACY) return true
        }
        val comm = runCatching { File("/proc/$pid/comm").readText().trim() }.getOrNull()
        return comm == SERVER_NAME_LIN || comm == SERVER_NAME_LEGACY
    }

    /** 启动台账：跨身份/跨权限时 /proc 名字读不到，仍能凭「pid + starttime」精确收回自己人。 */
    private val pidLedger: File
        get() = File("/data/local/tmp/LinCore/Lin/log/server_pids.txt")

    private fun recordSelfPid(pid: Int, start: Long) {
        runCatching {
            val f = pidLedger
            f.parentFile?.mkdirs()
            f.appendText("$pid $start\n")
        }
    }

    private fun readPidLedger(): List<Pair<Int, Long>> = runCatching {
        pidLedger.readLines().mapNotNull { line ->
            val p = line.trim().split(' ')
            val pid = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val st = p.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            pid to st
        }
    }.getOrDefault(emptyList())

    private fun trimPidLedger() {
        runCatching {
            val f = pidLedger
            if (!f.exists() || f.length() < 8192) return
            f.writeText(f.readLines().takeLast(40).joinToString("\n", postfix = "\n"))
        }
    }

    fun waitSystemService(name: String) {
        while (ServiceManager.getService(name) == null) {
            try {
                LOGGER.i("服务 $name 尚未启动，等待 1 秒。")
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
            }
        }
    }

    val managerApplicationInfo: ApplicationInfo?
        get() = PackageManagerCompat.getApplicationInfo(MANAGER_APPLICATION_ID, 0, 0)
}
