package lin.server.userservice

import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.lin.server.IUserServiceCallback
import lin.server.ApkChangedObservers
import lin.server.ServerConstants
import lin.server.util.Logger
import lin.server.util.PackageManagerCompat
import lin.server.util.UserHandleCompat
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class UserServiceManager {
    companion object {
        private val LOGGER = Logger("UserServiceManager")
        /**
         * 安全 APK 根目录候选。第一个是历史路径：它可能在某次 root 身份启动时被建成
         * root:0700，此后 Lin_server 以 shell(2000) 运行时既不能在其中新建锁文件、
         * 也不能建 Apk 子目录（实测 74 次 EACCES + 75 次回退原路径）。
         * 按顺序探测「真的能创建文件」的目录，第一个可写者胜出。
         */
        private val SAFE_ROOT_CANDIDATES = arrayOf(
            "/data/local/tmp/LinCore/Lin",
            "/data/local/tmp/.lin_safe_apk",
            "/data/local/tmp/LinCore/Lin/log"
        )
        private const val SAFE_APK_FILE_NAME = "Lin_safe.apk"
        private const val CROSS_LOCK_FILE_NAME = ".safe_apk.lock"
        /** 锁文件兜底位置：/data/local/tmp 本身是 shell:shell 0771，shell 恒可写。 */
        private const val CROSS_LOCK_FALLBACK = "/data/local/tmp/.lin_safe_apk.lock"
        // 旧版路径残留：升级后自动清理（/data/local/tmp/stellar 与 /data/local/tmp/stellar_manager_safe.apk）
        private const val LEGACY_SAFE_APK_DIR = "/data/local/tmp/stellar"
        private const val LEGACY_SAFE_APK_PATH = "/data/local/tmp/stellar_manager_safe.apk"
        // 上一版路径残留（1.1.9.2 及以前）：/data/local/tmp/Lin-Shizuku/stellar/manager_safe.apk
        private const val LEGACY_V1_SAFE_APK_DIR = "/data/local/tmp/Lin-Shizuku/stellar"
        private const val LEGACY_V1_SAFE_APK_PATH = "/data/local/tmp/Lin-Shizuku/stellar/manager_safe.apk"
        /** v7：UserService「已拉起但未 attach」的容忍上限。超过即视为僵尸记录并重建。
         *  取 12 秒——服务端自己的告警线是 8 秒，再留 4 秒给慢设备上的冷启动。 */
        private const val STARTUP_GRACE_MS = 12_000L

        private const val DIRECTORY_MODE = 0x1C0 // 0700
        private const val FILE_MODE = 0x100 // 0400
        private const val PERMISSION_MASK = 0x1FF // 0777
        private val safeApkLock = Any()

        /** 探测结果缓存：同一次进程生命周期内不变，避免每轮 UserService 启动都探一次。 */
        @Volatile
        private var resolvedSafeRoot: String? = null

        /**
         * 解析安全 APK 根目录。命中降级路径时打一条 W，下次取证能直接看出走了哪条。
         */
        private fun safeRoot(): String {
            resolvedSafeRoot?.let { return it }
            synchronized(safeApkLock) {
                resolvedSafeRoot?.let { return it }
                var chosen: String? = null
                for (candidate in SAFE_ROOT_CANDIDATES) {
                    if (probeWritableDir(candidate)) {
                        chosen = candidate
                        break
                    }
                }
                val root = chosen ?: SAFE_ROOT_CANDIDATES[0]
                resolvedSafeRoot = root
                if (root != SAFE_ROOT_CANDIDATES[0]) {
                    LOGGER.w(
                        "安全 APK 主目录不可写（当前身份 uid=%d），改用降级目录: %s",
                        Process.myUid(), root
                    )
                } else if (chosen != null) {
                    LOGGER.i("安全 APK 根目录: %s", root)
                }
                return root
            }
        }

        private fun safeApkPath(): String = "${safeRoot()}/$SAFE_APK_FILE_NAME"

        /** 真正建一个探测文件再删掉——只有 hasWrite 权限通不过的目录才会在这里暴露。 */
        private fun probeWritableDir(path: String): Boolean = runCatching {
            val dir = File(path)
            if (dir.exists() && !dir.isDirectory) return@runCatching false
            if (!dir.exists() && !dir.mkdirs()) return@runCatching false
            val probe = File(dir, ".lin_write_probe_${Process.myPid()}")
            val ok = runCatching { probe.createNewFile() }.getOrDefault(false)
            if (ok) runCatching { probe.delete() }
            ok
        }.getOrDefault(false)

        /** 同 key 的「8 秒内未附加」告警节流：60 秒内只报一次 ERROR，其余降为 WARN。 */
        private val attachWarnAt = ConcurrentHashMap<String, Long>()
        /** 同 key 的「复用已存在的服务」日志节流：应用（如 autojs6）会每 10 秒轮询一次，
         *  不节流时每小时刷 360 行同文案，把 runtime 日志的有效内容挤掉。 */
        private val reuseLogAt = ConcurrentHashMap<String, Long>()
    }

    private val servicesByToken = ConcurrentHashMap<String, UserServiceRecord>()

    private val servicesByPackage = ConcurrentHashMap<String, MutableList<UserServiceRecord>>()

    /** 1.1.2：startUserService 并发去重锁——查重与注册必须在同一临界区内完成，
     *  否则两个并发请求会各建一条记录、各拉一个 app_process（实测日志同一毫秒
     *  出现两份 UserServiceStarter 启动记录）。 */
    private val startLock = Any()

    private val apkListeners = ConcurrentHashMap<UserServiceRecord, () -> Unit>()

    fun startUserService(
        callingUid: Int,
        callingPid: Int,
        args: Bundle,
        callback: IUserServiceCallback?
    ): String? {
        val packageName = args.getString(UserServiceConstants.ARG_PACKAGE_NAME)
        val className = args.getString(UserServiceConstants.ARG_CLASS_NAME)
        val processNameSuffix = args.getString(UserServiceConstants.ARG_PROCESS_NAME_SUFFIX)
            ?: "userservice"
        val debug = args.getBoolean(UserServiceConstants.ARG_DEBUG, false)
        val use32Bit = args.getBoolean(UserServiceConstants.ARG_USE_32_BIT, false)
        val versionCode = args.getLong(UserServiceConstants.ARG_VERSION_CODE, 0)
        val serviceMode = args.getInt(UserServiceConstants.ARG_SERVICE_MODE, UserServiceConstants.MODE_ONE_TIME)
        val verificationToken = args.getString(UserServiceConstants.ARG_VERIFICATION_TOKEN) ?: ""
        val userId = UserHandleCompat.getUserId(callingUid)

        if (packageName.isNullOrEmpty() || className.isNullOrEmpty()) {
            LOGGER.w("参数无效: packageName=%s, className=%s", packageName, className)
            notifyStartFailed(callback, UserServiceConstants.ERROR_INVALID_ARGS,
                "Invalid arguments: packageName or className is empty")
            return null
        }

        val packageInfo = PackageManagerCompat.getPackageInfo(packageName, 0, userId)
        if (packageInfo == null) {
            LOGGER.w("包未找到: %s", packageName)
            notifyStartFailed(callback, UserServiceConstants.ERROR_PACKAGE_NOT_FOUND,
                "Package not found: $packageName")
            return null
        }

        val applicationInfo = packageInfo.applicationInfo
        if (applicationInfo == null) {
            LOGGER.w("应用信息为空: %s", packageName)
            notifyStartFailed(callback, UserServiceConstants.ERROR_PACKAGE_NOT_FOUND,
                "Application info is null: $packageName")
            return null
        }

        val apkPath = applicationInfo.sourceDir

        val token = UUID.randomUUID().toString()

        val key = "$packageName:$className:$processNameSuffix"
        // 1.1.2：并发去重——查重、启动中判断与注册放在同一临界区，杜绝双启。
        var reuseRecord: UserServiceRecord? = null
        var newRecord: UserServiceRecord? = null
        synchronized(startLock) {
            val existingRecord = findRecordByKey(key, callingUid)
            if (existingRecord != null) {
                when {
                    existingRecord.versionCode == versionCode && existingRecord.isConnected -> {
                        reuseRecord = existingRecord
                    }
                    // 正在启动（进程已拉起但尚未 attach）：绝不能走「停止旧服务以升级」，
                    // 否则会把刚拉起的进程杀掉再重启，客户端在窗口内看不到任何服务。
                    // v7（MT 授权超时修复·僵尸复用）：但这个「正在启动」不能没有上限。
                    // 实测 bin.mt.plus 的 UserService（l.ܺۛۘ）拉起后客户端始终不回调
                    // attachUserService，记录永远停在 started=true && isConnected=false，
                    // 此后每次请求都命中这个分支复用同一个僵尸 token → 该应用永久卡死，
                    // 只能重启服务端才能恢复。超过 STARTUP_GRACE_MS 就判定僵尸、杀掉重建。
                    existingRecord.started && !existingRecord.isConnected -> {
                        val aliveMs = System.currentTimeMillis() - existingRecord.startedAt
                        if (existingRecord.startedAt > 0L && aliveMs > STARTUP_GRACE_MS) {
                            LOGGER.w(
                                "启动中记录已超 %d 秒仍未附加，判定僵尸并重建: %s",
                                aliveMs / 1000, key
                            )
                            existingRecord.removeSelf(silent = true)
                        } else {
                            reuseRecord = existingRecord
                        }
                    }
                    else -> {
                        LOGGER.i("停止旧服务以升级: %s", key)
                        existingRecord.removeSelf(silent = true)
                    }
                }
            }

            if (reuseRecord == null) {
                val record = UserServiceRecord(
                    token = token,
                    callingUid = callingUid,
                    callingPid = callingPid,
                    packageName = packageName,
                    className = className,
                    processNameSuffix = processNameSuffix,
                    versionCode = versionCode,
                    serviceMode = serviceMode,
                    verificationToken = verificationToken,
                    callback = callback,
                    onRemove = { removeRecord(it) }
                )
                servicesByToken[token] = record
                servicesByPackage.getOrPut(packageName) {
                    Collections.synchronizedList(mutableListOf())
                }.add(record)
                // 1.1.2（并发双启二次修复）：started 必须在这里、在锁内立即置位。
                // exec 在锁外执行，若等到 exec 成功才置 started，就存在一个窗口：
                // 第二个并发请求进锁后看到 started=false && isConnected=false，
                // 会把这个「刚注册、正要启动」的记录当成旧服务 removeSelf 掉再起一个新进程，
                // 用户服务日志里就会看到同一毫秒成对的两条“UserServiceStarter 启动”。
                record.started = true
                record.startedAt = System.currentTimeMillis()
                newRecord = record
            }
        }

        reuseRecord?.let { existing ->
            // 复用是高频事件（autojs6 实测每 10 秒一次），同 key 60 秒内只记一条；
            // 首次创建走的是下方 newRecord 分支，日志全量保留，排障信息不丢。
            val reuseNow = System.currentTimeMillis()
            val lastReuseLog = reuseLogAt[key]
            if (lastReuseLog == null || reuseNow - lastReuseLog > 60_000L) {
                reuseLogAt[key] = reuseNow
                LOGGER.i("复用已存在的服务: %s（同 key 60 秒内只记一条）", key)
            }
            // 启动中的记录 binder 仍为 null，此时只返回同一 token，由首次请求的
            // callback 在 attachUserService 时收到连接通知。
            val binder = existing.serviceBinder
            if (binder != null) {
                try {
                    callback?.onServiceConnected(binder, existing.verificationToken)
                } catch (e: Exception) {
                    LOGGER.w(e, "通知复用服务失败")
                }
            }
            return existing.token
        }

        val record = newRecord!!

        // 1.1.9.3-fix10（对齐官方 UserServiceManager.addUserService）：
        // 官方实现里 RPC 线程只做「建记录 → register(conn) → executor.execute(startUserService) → return 0」，
        // 进程启动、命令拼装全部在单线程 executor 上跑，RPC 毫秒级返回。
        //
        // LinCore 原来把 setupApkObserver + generateStartCommand + exec 全压在 AIDL 线程上，而
        // generateStartCommand → prepareSafeManagerApk 会拿跨进程文件锁并做两次全量 SHA-256
        // （source 与 dest 各算一遍 5.6MB）。实测这段吃掉 10 秒，正好等于 AutoJS6 的
        // SERVICE_BIND_TIMEOUT_MILLIS：客户端 10 秒等待窗口被服务端 RPC 本身占满，
        // 于是每轮都在「服务还没 attach」时超时，跟进程启动快慢无关。
        // 现在启动动作整体挪到独立线程，RPC 只负责把记录交出去。
        startLaunchTask(record, apkPath, debug, use32Bit)

        // v6（MT 授权超时修复）：启动 UserService 进程后开启看门狗——
        // 8 秒内用户服务（MT 管理器的 Dhizuku server）未回连 attach 即记录错误，
        // 并在运行日志中提示查看 UserServiceStarter 落盘日志定位失败环节。
        val watchdogRecord = record
        val watchdogKey = key
        Thread {
            try {
                Thread.sleep(8000)
            } catch (_: InterruptedException) {
            }
            val rec = watchdogRecord
            if (!rec.isConnected) {
                // 降噪 + 防误导：紧邻上一行往往正是「addUserService 成功 + stellarToken=…」，
                // 只报 ERROR 会让人以为服务没起来。实际情况是实例已创建、应用侧没回调
                // attachUserService（适配不完整的应用会反复重建实例）。同 key 60 秒内只报一次
                // ERROR，其余降 WARN；文案把这两种事实分开写清。
                val now = System.currentTimeMillis()
                val last = attachWarnAt[watchdogKey]
                if (last == null || now - last > 60_000L) {
                    attachWarnAt[watchdogKey] = now
                    // 1.1.9.3-fix11（取证）：8 秒还没 attach，同时把客户端 logcat 摘进日志，
                    // 直接看 AutoJS6 那边 bind 是否抛异常、有没有打印 onServiceConnected。
                    lin.server.util.ClientLogDump.dump("启动后 8 秒未附加 key=$watchdogKey")
                    LOGGER.e(
                        "用户服务启动后 8 秒内未附加：key=%s，进程已启动=%s。服务实例本身已创建成功（上一行 addUserService 成功即为凭证），这里是该应用没有回调 attachUserService——其 UserService 适配不完整时会反复重建实例，优先按应用侧适配排查。排查见 /data/local/tmp/LinCore/Lin/log/Lin_user_service.log",
                        watchdogKey, rec.started
                    )
                } else {
                    LOGGER.w(
                        "用户服务仍未附加（同 key 60 秒内已告警过，抑制）：key=%s",
                        watchdogKey
                    )
                }
                // v7：光记日志不清理，僵尸记录会一直留在表里被复用（见上方复用分支）。
                // 再等一个宽限期，仍未 attach 就主动移除，让下一次请求重建干净实例。
                try {
                    Thread.sleep(STARTUP_GRACE_MS - 8000L)
                } catch (_: InterruptedException) {
                }
                if (!rec.isConnected) {
                    LOGGER.w("僵尸 UserService 清理: key=%s（从未 attach，进程一并回收）", watchdogKey)
                    rec.removeSelf(silent = true)
                }
            }
        }.start()

        return token
    }

    /**
     * 1.1.9.3-fix10：进程启动的全套动作（APK 变化观察、命令拼装、安全 APK 准备、exec）放到独立线程。
     *
     * 对齐官方 `UserServiceManager.addUserService`：RPC 线程只做记录登记，重的 IO 一律不在
     * binder 线程上跑。原来这一段同步执行时，`generateStartCommand` → `prepareSafeManagerApk`
     * 会拿跨进程文件锁 + 对 source/dest 各做一次全量 SHA-256，实测耗掉 10 秒；而 AutoJS6 的
     * `SERVICE_BIND_TIMEOUT_MILLIS` 正好是 10 秒，客户端等待窗口被 RPC 本身吃满，必然超时。
     */
    private fun startLaunchTask(
        record: UserServiceRecord,
        apkPath: String,
        debug: Boolean,
        use32Bit: Boolean
    ) {
        Thread {
            try {
                runCatching { setupApkObserver(record, apkPath) }
                    .onFailure { LOGGER.w(it, "注册 APK 变化观察失败: %s", record.className) }

                val cmd = generateStartCommand(record, apkPath, debug, use32Bit)
                LOGGER.i("启动 UserService: %s", record.className)

                // 用户服务进程启动后要经 Manager 的 Lin Provider 回传 service binder。
                // Manager 常是刚被 Provider call 拉起的冷进程，此时 Lin.binder 还没注入，
                // 回传会失败、进程直接退出。exec 之前主动补发一次 Binder，让回传链路一启动就可用。
                runCatching {
                    val managerUid = PackageManagerCompat.getApplicationInfo(
                        ServerConstants.MANAGER_APPLICATION_ID, 0, 0
                    )?.uid
                    if (managerUid != null) {
                        lin.server.BinderSender.resendBinderToUid(managerUid)
                    }
                }.onFailure {
                    LOGGER.w(it, "启动前补发 Manager Binder 失败")
                }

                Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
                record.started = true

                // v7/v11 启动即崩留痕：exec 只代表 shell 接受命令，子进程可能在 app_process
                // 加载类之前就退出。400ms 首查 + 1.6 秒复查，任一次命中或已 attach 就不报。
                val probeToken = record.token
                try { Thread.sleep(400) } catch (_: InterruptedException) { }
                if (findUserServicePidByToken(probeToken) < 0 && !record.isConnected) {
                    try { Thread.sleep(1_600) } catch (_: InterruptedException) { }
                    if (findUserServicePidByToken(probeToken) < 0 && !record.isConnected) {
                        LOGGER.e(
                            "UserService 进程 exec 后 2 秒仍无对应进程（启动即崩，未进入 main）：className=%s, 参考 Lin_user_service_stderr.log",
                            record.className
                        )
                    }
                }
            } catch (e: Throwable) {
                LOGGER.e(e, "启动 UserService 进程失败")
                removeRecord(record)
                notifyStartFailed(
                    record.callback, UserServiceConstants.ERROR_PROCESS_START_FAILED,
                    "Failed to start process: ${e.message}"
                )
            }
        }.apply {
            isDaemon = true
            name = "LinUserServiceLaunch-${record.token.take(8)}"
        }.start()
    }

    /** v7：按命令行的 token 定位用户服务进程，返回 pid；找不到返回 -1。 */
    private fun findUserServicePidByToken(token: String): Int {
        val myPid = android.os.Process.myPid()
        runCatching {
            java.io.File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val cmd = runCatching {
                    java.io.File(dir, "cmdline").readBytes()
                        .toString(Charsets.UTF_8).replace('\u0000', ' ')
                }.getOrNull() ?: return@forEach
                if (cmd.contains(token) && cmd.contains("UserServiceStarter")) return pid
            }
        }
        return -1
    }

    fun stopUserService(token: String): Boolean {
        val record = servicesByToken[token] ?: return false

        LOGGER.i("停止 UserService: %s", record.className)
        record.removeSelf()
        return true
    }

    fun attachUserService(binder: IBinder, options: Bundle): Boolean {
        val token = options.getString(UserServiceConstants.OPT_TOKEN)
        if (token == null) {
            LOGGER.w("attachUserService: 缺少 token")
            return false
        }

        val record = servicesByToken[token]
        if (record == null) {
            LOGGER.w("未找到 token 对应的记录: %s (未授权的启动)", token)
            return false
        }

        val pid = options.getInt(UserServiceConstants.OPT_PID, -1)
        LOGGER.i("UserService 已附加: token=%s, package=%s, pid=%d",
            token, record.packageName, pid)

        record.onServiceAttached(binder, pid)
        return true
    }

    fun getUserServiceCount(callingUid: Int): Int =
        servicesByToken.values.count { it.callingUid == callingUid }

    fun removeUserServicesForPackage(packageName: String) {
        val records = servicesByPackage[packageName]?.toList() ?: return
        for (record in records) {
            record.removeSelf()
        }
    }

    fun onClientDisconnected(callingUid: Int, callingPid: Int) {
        LOGGER.i("客户端断开连接: uid=%d, pid=%d", callingUid, callingPid)

        val recordsToRemove = servicesByToken.values.filter { record ->
            record.callingUid == callingUid &&
            record.serviceMode == UserServiceConstants.MODE_ONE_TIME
        }

        for (record in recordsToRemove) {
            LOGGER.i("停止一次性服务: package=%s, class=%s",
                record.packageName, record.className)
            record.removeSelf()
        }
    }

    fun getDaemonServices(packageName: String, callingUid: Int): List<UserServiceRecord> {
        return servicesByToken.values.filter { record ->
            record.packageName == packageName &&
            record.callingUid == callingUid &&
            record.serviceMode == UserServiceConstants.MODE_DAEMON &&
            record.isConnected
        }
    }

    private fun findRecordByKey(key: String, callingUid: Int): UserServiceRecord? =
        servicesByToken.values.find { it.getKey() == key && it.callingUid == callingUid }

    private fun removeRecord(record: UserServiceRecord) {
        servicesByToken.remove(record.token)
        servicesByPackage[record.packageName]?.remove(record)
        apkListeners.remove(record)
    }

    private fun setupApkObserver(record: UserServiceRecord, apkPath: String) {
        val listener: () -> Unit = {
            val userId = UserHandleCompat.getUserId(record.callingUid)
            val newPi = PackageManagerCompat.getPackageInfo(record.packageName, 0, userId)

            if (newPi == null) {
                LOGGER.i("包已移除，停止服务: %s", record.packageName)
                record.removeSelf()
            } else {
                LOGGER.i("包已更新，服务将在下次请求时重启")
            }
        }

        apkListeners[record] = listener
        ApkChangedObservers.start(apkPath, listener)
    }

    private fun generateStartCommand(
        record: UserServiceRecord,
        apkPath: String,
        debug: Boolean,
        use32Bit: Boolean
    ): String {
        val appProcess = if (use32Bit && File("/system/bin/app_process32").exists()) {
            "/system/bin/app_process32"
        } else {
            "/system/bin/app_process"
        }

        val fallbackSource = PackageManagerCompat.getApplicationInfo(
            ServerConstants.MANAGER_APPLICATION_ID, 0, 0
        )?.sourceDir ?: ""
        // 1.1.9.3-fix11（启动耗时）：安全 APK 已就位就直接用，绝不在启动路径上重算哈希。
        // 原来无条件调 prepareSafeManagerApk，它要对 source/dest 各算一次 5.6MB 全量 SHA-256
        // 并抢一次跨进程文件锁，实测占掉 10 秒 —— 等于客户端整个 SERVICE_BIND_TIMEOUT_MILLIS。
        // 缓存刷新交给 warmUpManagerApkCache（服务启动 / 包变更时）。
        val cachedSafeApk = safeApkPath()
        val preparedPath = if (isReadableApk(cachedSafeApk)) {
            cachedSafeApk
        } else {
            val prepareStartedAt = System.currentTimeMillis()
            prepareSafeManagerApk(fallbackSource).also {
                LOGGER.i(
                    "安全 APK 首次准备耗时 %d ms（之后走缓存快路径）",
                    System.currentTimeMillis() - prepareStartedAt
                )
            }
        }
        // 拿到路径到真正 spawn 之间还有窗口：另一个进程可能正在重建安全目录、或属主自愈把
        // Lin_safe.apk 删了重拷。这里当场复检一次，不可读就退回管理器自己的 base.apk。
        // 宁可让 classpath 暴露真实安装路径，也不能让 app_process 带着一个不存在的 classpath
        // 起 JVM —— ART 在 startReg 阶段会带着没人清理的 ClassNotFoundException 直接 abort，
        // 现场只剩一个 tombstone，连失败原因都读不到。
        val managerApkPath = if (isReadableApk(preparedPath)) preparedPath else fallbackSource

        val processName = "${record.packageName}:${record.processNameSuffix}"
        val debugArgs = if (debug) getDebugArgs() else ""
        val debugName = if (debug) " --debug-name=$processName" else ""

        return String.format(
            Locale.ENGLISH,
            UserServiceConstants.USER_SERVICE_CMD_FORMAT,
            managerApkPath,
            appProcess,
            debugArgs,
            processName,
            record.token,
            record.packageName,
            record.className,
            record.callingUid,
            record.serviceMode,
            record.verificationToken,
            debugName
        )
    }

    private fun isReadableApk(path: String): Boolean = try {
        val f = File(path)
        path.isNotBlank() && f.isFile && f.canRead() && f.length() > 0
    } catch (_: Throwable) {
        false
    }

    /** 取安全 APK 的跨进程文件锁。主路径建不出锁文件时退到 /data/local/tmp 一级，仍失败只降级为进程内互斥。 */
    private fun acquireCrossProcessLock(): java.io.RandomAccessFile? {
        val candidates = arrayOf(
            "${safeRoot()}/$CROSS_LOCK_FILE_NAME",
            CROSS_LOCK_FALLBACK
        )
        var lastError: Throwable? = null
        for (path in candidates) {
            var raf: java.io.RandomAccessFile? = null
            try {
                File(path).parentFile?.mkdirs()
                val handle = java.io.RandomAccessFile(path, "rw")
                raf = handle
                handle.channel.lock()
                return handle
            } catch (e: Throwable) {
                lastError = e
                runCatching { raf?.close() }
            }
        }
        LOGGER.w(lastError, "获取安全 APK 跨进程锁失败，降级为进程内互斥")
        return null
    }

    /** close 会顺带释放该 channel 上的全部 FileLock。 */
    private fun releaseCrossProcessLock(handle: java.io.RandomAccessFile?) {
        runCatching { handle?.close() }
    }

    private fun prepareSafeManagerApk(sourcePath: String): String = synchronized(safeApkLock) {
        if (sourcePath.isBlank()) return@synchronized sourcePath

        // 跨进程互斥。synchronized 只拦得住本进程内的并发，而 Lin_server 与 user_service
        // 各自持有一份 UserServiceManager 实例，彼此看不见。没有这把锁时，一边在 Os.rename
        // 原子覆盖、另一边在 ensureSafeDir 按属主漂移重建目录，就会出现「路径刚算好、
        // spawn 时文件已被删」的窗口（2026-12-22 04:43 tombstone_05 就是踩在这里）。
        // 锁文件放在安全根目录下，不随 Apk 子目录重建被一起删掉；根目录不可写时自动退到 tmp 一级。
        val crossLock = acquireCrossProcessLock()
        try {
            val sourceFile = File(sourcePath)
            checkSafePath(sourceFile, directory = false, expectedMode = null, checkOwner = false)

            val safeDir = File(safeRoot())
            ensureSafeDir(safeDir)

            deleteOwnedFile(File(LEGACY_SAFE_APK_PATH))
            deleteOwnedDir(File(LEGACY_SAFE_APK_DIR))
            deleteOwnedFile(File(LEGACY_V1_SAFE_APK_PATH))
            deleteOwnedDir(File(LEGACY_V1_SAFE_APK_DIR))

            val destFile = File(safeApkPath())
            val existingDest = lstatOrNull(destFile)
            if (existingDest != null) {
                // 先只校验类型/链接，属主不在此强校验：身份轮换后旧 APK 可能属主漂移。
                // 能 chown 到当前 uid 则保留；失败则删除旧文件，按下方 needsUpdate 走临时包重拷。
                checkSafePath(destFile, directory = false, expectedMode = null, checkOwner = false)
                if (existingDest.st_uid != Process.myUid()) {
                    var repaired = false
                    try {
                        Os.chown(destFile.absolutePath, Process.myUid(), existingDest.st_gid)
                        repaired = true
                    } catch (e: ErrnoException) {
                        LOGGER.w(e, "安全 APK 属主漂移，chown 失败，删除后重拷: %s", destFile.absolutePath)
                    }
                    if (!repaired) {
                        check(destFile.delete()) { "无法删除属主漂移的安全 APK: ${destFile.absolutePath}" }
                    }
                }
            }

            // 1.1.9.3-fix11（启动耗时）：快路径 —— dest 长度与 mtime 都和 source 一致时直接判未变，
            // 不再做两次全量 SHA-256。哈希只在两者不一致、需要真正复制时才用。
            // 原来每次都无条件 sha256(source) + sha256(dest)，实测这一段落在一个 UserService
            // 启动路径上要 10 秒，与 AutoJS6 的 SERVICE_BIND_TIMEOUT_MILLIS 正好撞满。
            val sourceLength = sourceFile.length()
            val sourceMtime = sourceFile.lastModified()
            val needsUpdate = run {
                if (lstatOrNull(destFile) == null) return@run true
                if (destFile.length() != sourceLength) return@run true
                if (destFile.lastModified() == sourceMtime) return@run false
                sha256(destFile) != sha256(sourceFile)
            }
            if (needsUpdate) {
                val tempFile = File(safeDir, ".Lin_safe.apk.tmp-${Process.myPid()}")
                try {
                    if (lstatOrNull(tempFile) != null) {
                        checkSafePath(tempFile, directory = false, expectedMode = null)
                        check(tempFile.delete()) { "无法删除旧临时 APK" }
                    }
                    FileOutputStream(tempFile).use { output ->
                        sourceFile.inputStream().use { it.copyTo(output) }
                        output.fd.sync()
                    }
                    check(tempFile.setLastModified(sourceFile.lastModified())) {
                        "无法同步临时 APK 修改时间"
                    }
                    Os.chmod(tempFile.absolutePath, FILE_MODE)
                    checkSafePath(tempFile, directory = false, expectedMode = FILE_MODE)
                    check(MessageDigest.isEqual(sha256(sourceFile), sha256(tempFile))) {
                        "临时 APK SHA-256 校验失败"
                    }
                    Os.rename(tempFile.absolutePath, destFile.absolutePath)
                } finally {
                    deleteOwnedFile(tempFile)
                }
            }

            Os.chmod(destFile.absolutePath, FILE_MODE)
            checkSafePath(destFile, directory = false, expectedMode = FILE_MODE)
            destFile.absolutePath
        } catch (e: Throwable) {
            LOGGER.e(e, "准备安全 APK 失败，回退到原路径")
            sourcePath
        } finally {
            releaseCrossProcessLock(crossLock)
        }
    }

    /**
     * 启动 / 覆盖安装后主动预热安全 APK 缓存：取当前管理器 base.apk，按哈希比对刷新旧版副本。
     * 失败仅记 W，不阻断服务启动；实际加载仍由 prepareSafeManagerApk 兜底。
     */
    fun warmUpManagerApkCache() {
        val sourcePath = PackageManagerCompat.getApplicationInfo(
            ServerConstants.MANAGER_APPLICATION_ID, 0, 0
        )?.sourceDir ?: return
        runCatching { prepareSafeManagerApk(sourcePath) }
            .onFailure { LOGGER.w(it, "预热安全 APK 缓存失败") }
    }

    fun cleanupManagerApkCache() = synchronized(safeApkLock) {
        // 与 prepareSafeManagerApk 共用同一把跨进程锁：清理会删 Lin_safe.apk 与安全目录，
        // 若另一个进程正好在 spawn，同样会踩到「路径有效、文件没了」。
        val crossLock = acquireCrossProcessLock()
        try {
            deleteOwnedFile(File(LEGACY_SAFE_APK_PATH))
            deleteOwnedDir(File(LEGACY_SAFE_APK_DIR))
            deleteOwnedFile(File(LEGACY_V1_SAFE_APK_PATH))
            deleteOwnedDir(File(LEGACY_V1_SAFE_APK_DIR))
            val safeDir = File(safeRoot())
            val stat = lstatOrNull(safeDir)
            if (stat != null && !OsConstants.S_ISLNK(stat.st_mode) &&
                OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid()) {
                deleteOwnedFile(File(safeApkPath()))
                safeDir.listFiles()
                    ?.filter { it.name.startsWith(".Lin_safe.apk.tmp-") }
                    ?.forEach(::deleteOwnedFile)
                safeDir.delete()
            }
        } finally {
            releaseCrossProcessLock(crossLock)
        }
    }

    /**
     * 确保安全 APK 目录存在、属主为当前进程、权限 0700。
     * 目录可能在 root/shell 身份轮换后属主漂移：先尝试 chown 到当前 uid；
     * 无权限时在「路径固定为 safeRoot()、非符号链接、确为目录」前提下删除重建；
     * 仍失败抛错，由 prepareSafeManagerApk 外层回退到原 APK 路径。
     */
    private fun ensureSafeDir(safeDir: File) {
        val stat = lstatOrNull(safeDir)
        if (stat == null) {
            check(safeDir.mkdirs()) { "无法创建安全 APK 目录: ${safeDir.absolutePath}（当前身份 uid=${Process.myUid()}）" }
        } else {
            check(!OsConstants.S_ISLNK(stat.st_mode)) { "拒绝符号链接: ${safeDir.absolutePath}" }
            check(OsConstants.S_ISDIR(stat.st_mode)) { "路径类型错误: ${safeDir.absolutePath}" }
            if (stat.st_uid != Process.myUid()) {
                var repaired = false
                try {
                    Os.chown(safeDir.absolutePath, Process.myUid(), stat.st_gid)
                    repaired = true
                } catch (e: ErrnoException) {
                    LOGGER.w(e, "安全目录属主漂移，chown 失败，尝试重建: %s", safeDir.absolutePath)
                }
                if (!repaired) {
                    check(safeDir.absolutePath == safeRoot()) { "安全目录路径异常: ${safeDir.absolutePath}" }
                    check(safeDir.deleteRecursively()) { "无法清理属主漂移的安全目录" }
                    check(safeDir.mkdirs()) { "无法重建安全 APK 目录" }
                }
            }
        }
        Os.chmod(safeDir.absolutePath, DIRECTORY_MODE)
        checkSafePath(safeDir, directory = true, expectedMode = DIRECTORY_MODE)
    }

    private fun checkSafePath(
        file: File,
        directory: Boolean,
        expectedMode: Int?,
        checkOwner: Boolean = true
    ) {
        val stat = lstatOrNull(file) ?: error("路径不存在: ${file.absolutePath}")
        check(!OsConstants.S_ISLNK(stat.st_mode)) { "拒绝符号链接: ${file.absolutePath}" }
        check(if (directory) OsConstants.S_ISDIR(stat.st_mode) else OsConstants.S_ISREG(stat.st_mode)) {
            "路径类型错误: ${file.absolutePath}"
        }
        if (checkOwner) check(stat.st_uid == Process.myUid()) { "路径所有者不匹配: ${file.absolutePath}" }
        if (expectedMode != null) {
            check(stat.st_mode and PERMISSION_MASK == expectedMode) { "路径权限不安全: ${file.absolutePath}" }
        }
    }

    private fun deleteOwnedFile(file: File) {
        val stat = lstatOrNull(file) ?: return
        if (stat.st_uid == Process.myUid() &&
            (OsConstants.S_ISREG(stat.st_mode) || OsConstants.S_ISLNK(stat.st_mode))) {
            file.delete()
        }
    }

    /** 删除自建的目录（仅限 owner 匹配且非符号链接，防止跟随链接误删其它位置）。 */
    private fun deleteOwnedDir(file: File) {
        val stat = lstatOrNull(file) ?: return
        if (stat.st_uid == Process.myUid() &&
            OsConstants.S_ISDIR(stat.st_mode) && !OsConstants.S_ISLNK(stat.st_mode)) {
            file.deleteRecursively()
        }
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun lstatOrNull(file: File) = try {
        Os.lstat(file.absolutePath)
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) null else throw e
    }

    private fun getDebugArgs(): String =
        " -Xcompiler-option --debuggable" +
        " -XjdwpProvider:adbconnection" +
        " -XjdwpOptions:suspend=n,server=y"

    private fun notifyStartFailed(callback: IUserServiceCallback?, errorCode: Int, message: String) {
        try {
            callback?.onServiceStartFailed(errorCode, message)
        } catch (e: Exception) {
            LOGGER.w(e, "通知启动失败失败")
        }
    }
}
