package lin.server

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import com.lin.server.IRemoteProcess
import com.lin.server.ILinApplication
import com.lin.server.ILinService
import com.lin.server.IUserServiceCallback
import rikka.hidden.compat.PackageManagerApis
import lin.LinApiConstants
import lin.server.BinderSender.register
import lin.server.ServerConstants.MANAGER_APPLICATION_ID
import lin.server.binder.BinderDistributor
import lin.server.communication.CallerContext
import lin.server.communication.PermissionEnforcer
import lin.server.communication.LinCommunicationBridge
import lin.server.bootstrap.ServerBootstrap
import lin.server.ext.FollowLinStartupExt
import lin.server.grant.ManagerGrantHelper
import lin.server.ktx.mainHandler
import lin.server.monitor.PackageMonitor
import lin.server.query.ApplicationQueryHelper
import lin.server.service.LinServiceCore
import lin.server.shizuku.ShizukuApiConstants
import lin.server.shizuku.ShizukuCallbackFactory
import lin.server.shizuku.ShizukuServiceIntercept
import lin.server.userservice.UserServiceManager
import lin.server.util.Logger
import lin.server.daemon.DaemonManager
import kotlin.system.exitProcess

class LinService : ILinService.Stub() {

    private val clientManager: ClientManager
    private val configManager: ConfigManager
    private val userServiceManager: UserServiceManager
    private val managerAppId: Int

    private val serviceCore: LinServiceCore
    internal val permissionEnforcer: PermissionEnforcer
    private val bridge: LinCommunicationBridge

    internal lateinit var shizukuServiceIntercept: ShizukuServiceIntercept

    @Volatile
    private var daemonPid: Int = -1
    @Volatile
    private var daemonRestartCount: Int = 0
    @Volatile
    private var lastDaemonRestartTime: Long = 0L

    init {
        try {
            LOGGER.i("正在启动 Lin 服务...")

            LOGGER.i("等待系统服务...")
            ServerBootstrap.waitSystemService("package")
            ServerBootstrap.waitSystemService(Context.ACTIVITY_SERVICE)
            ServerBootstrap.waitSystemService(Context.USER_SERVICE)
            ServerBootstrap.waitSystemService(Context.APP_OPS_SERVICE)

            LOGGER.i("获取管理器应用信息...")
            val ai = ServerBootstrap.managerApplicationInfo
            if (ai == null) {
                LOGGER.e("无法获取管理器应用信息")
                exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
            }

            managerAppId = ai.uid
            LOGGER.i("管理器应用 UID: $managerAppId")

            Logger.initProvider()

            LOGGER.i("初始化配置管理器...")
            configManager = ConfigManager()
            clientManager = ClientManager(configManager)
            userServiceManager = UserServiceManager()

            LOGGER.i("初始化服务核心...")
            serviceCore = LinServiceCore(clientManager, configManager, userServiceManager)
            permissionEnforcer = PermissionEnforcer(clientManager, configManager, managerAppId)
            bridge = LinCommunicationBridge(serviceCore, permissionEnforcer)

            LOGGER.i("初始化 Shizuku 兼容层...")
            shizukuServiceIntercept = ShizukuServiceIntercept(
                ShizukuCallbackFactory.create(
                    clientManager, configManager, userServiceManager,
                    managerAppId, serviceCore,
                    shizukuNotifier = { uid, pid, requestCode, allowed ->
                        shizukuServiceIntercept.notifyPermissionResult(uid, pid, requestCode, allowed)
                    }
                )
            )

            // Binder 注册必须排到最前：客户端等的就这一步。
            // 旧顺序把三个旁路监听摆在它前面，任何一个在个别 ROM 上卡住（inotify 受限、
            // SELinux 差异、MTK systemMain 差异），客户端就永远等不到 Binder，
            // 表现为「等待 Binder 响应 → 启动失败」，且日志里看不到任何异常。
            LOGGER.i("注册 Binder...")
            bootStep("注册 Binder 观察者") {
                register(this)
            }

            // 旁路初始化搬到独立 HandlerThread：
            // bootStep 的 try/catch 只治抛错，治不了 hang。FileObserver 在部分设备上
            // 是直接阻塞在 native observe() 上，没有任何异常可捕获。
            // 独立线程后，即使永久卡死也只损失「管理器被卸载时自动退出」这条旁路，
            // Binder 已注册完成，客户端照常可用。
            val bootSideThread = HandlerThread("lin-boot-sidepath").apply { start() }
            val sidePathDone = java.util.concurrent.atomic.AtomicBoolean(false)
            // 旁路卡死时给出确定结论：10s 还没走完就在 launch.log 留一条，
            // 下一轮日志可直接判定是 FileObserver 卡死还是别的原因，不用再靠"没有下文"反推。
            mainHandler.postDelayed({
                if (!sidePathDone.get()) {
                    LOGGER.w("旁路监听 10s 未完成，疑似 FileObserver/inotify 卡死（不影响服务运行）")
                    Logger.appendToLaunchLog("旁路监听超时未完成，疑似 FileObserver/inotify 卡死")
                }
            }, 10_000)
            Handler(bootSideThread.looper).post {
                LOGGER.i("启动文件监听...")
                bootStep("启动文件监听") {
                    ApkChangedObservers.start(ai.sourceDir) {
                        LOGGER.w("检测到管理器应用文件变化，检查应用状态...")
                        if (ServerBootstrap.managerApplicationInfo == null) {
                            LOGGER.w("用户 0 中的管理器应用已卸载，正在退出...")
                            exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
                        } else {
                            LOGGER.i("管理器应用仍然存在，继续运行")
                            // 覆盖安装会替换 base.apk：延迟等待新包落盘后刷新安全 APK 缓存，避免旧版副本残留。
                            mainHandler.postDelayed({
                                runCatching { userServiceManager.warmUpManagerApkCache() }
                            }, 3000)
                        }
                    }
                }

                LOGGER.i("注册包移除监听...")
                bootStep("注册包移除监听") {
                    PackageMonitor.registerPackageRemovedReceiver(ai)
                }

                LOGGER.i("注册卸载残留清扫广播...")
                bootStep("注册卸载残留清扫广播") {
                    PackageMonitor.registerPackageRemovedSweepReceiver {
                        configManager.sweepRemovedUids()
                    }
                }

                sidePathDone.set(true)
                LOGGER.i("旁路监听初始化完成")
            }

            LOGGER.i("发送 Binder 到客户端...")
            mainHandler.post {
                try {
                    BinderDistributor.sendBinderToManager(this)
                    BinderSender.sendBinderToAuthorizedRunningClients(configManager)
                    // 全量补发：覆盖"进程早于服务启动且长期稳定运行"的应用（如 InstallerX），
                    // 它们不会有 uid 状态变化触发单发，必须在每次服务启动时主动补发
                    BinderSender.sendBinderToAllAuthorizedClients(configManager)
                    // 1.1.2：激活服务后自动授予本应用 WRITE_SECURE_SETTINGS
                    // （「关闭 USB 调试 / 无线调试 / 开发者选项」这类系统开关依赖该权限，
                    //  官方实现也是启动一次后自行取得）。授权命令含重试与 Root 兜底，
                    //  放后台线程执行，避免阻塞服务启动收尾。
                    Thread {
                        try {
                            ManagerGrantHelper.grantWriteSecureSettings(managerAppId)
                        } catch (_: Throwable) {
                        }
                        try {
                            if (configManager.isAccessibilityAutoStartEnabled()) {
                                ManagerGrantHelper.grantAccessibilityService()
                            }
                        } catch (_: Throwable) {
                        }
                        // 启动时预热安全 APK 缓存，确保副本与当前管理器版本一致。
                        runCatching { userServiceManager.warmUpManagerApkCache() }
                    }.start()
                    FollowLinStartupExt.schedule(this, configManager)
                    if (configManager.isDaemonEnabled()) {
                        startDaemon()
                        LOGGER.i("已启动进程守护")
                    }
                    notifyClientsServiceStarted()
                    startBinderResendLoop()
                    LOGGER.i("Lin 服务启动完成")
                } catch (e: Throwable) {
                    LOGGER.e(e, "发送 Binder 失败")
                }
            }
        } catch (e: Throwable) {
            LOGGER.e(e, "Lin 服务初始化失败")
            // 初始化阶段堆栈同时落 launch.log，避免 runtime.log 循环截断后丢失早死现场。
            Logger.appendToLaunchLog("LinService 初始化失败: ${android.util.Log.getStackTraceString(e)}")
            exitProcess(1)
        }
    }

    /**
     * 启动分段隔离：非核心步骤（文件监听 / 广播注册 / 观察者注册）失败只记录，
     * 不再让整条初始化链抛到外层 catch 后 exitProcess(1)。
     *
     * 背景（2026-12-18，Redmi Note 12T Pro / MTK 反馈）：旧实现中任一步骤抛错都会
     * 直接退出服务端，客户端只表现为「等待 Binder 响应 → 启动失败」，看不到真实原因；
     * 而在部分 ROM（inotify 实例受限、systemMain 不可用、SELinux 差异）上，
     * 这些旁路步骤恰恰最容易失败。
     */
    private fun bootStep(name: String, block: () -> Unit) {
        val start = android.os.SystemClock.elapsedRealtime()
        try {
            block()
            LOGGER.i("启动步骤完成: %s (%dms)", name, android.os.SystemClock.elapsedRealtime() - start)
        } catch (t: Throwable) {
            LOGGER.e(t, "启动步骤失败（已跳过，不阻断服务）: %s", name)
            Logger.appendToLaunchLog(
                "启动步骤失败（已跳过）: $name: ${android.util.Log.getStackTraceString(t)}"
            )
        }
    }

    override fun getVersion(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetVersion(caller)
    }

    override fun getUid(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetUid(caller)
    }

    override fun getSELinuxContext(): String? {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetSELinuxContext(caller)
    }

    override fun getVersionName(): String? {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetVersionName(caller)
    }

    override fun getVersionCode(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetVersionCode(caller)
    }

    override fun checkSelfPermission(permission: String?): Boolean {
        if (permission == null) return false
        val caller = CallerContext.fromBinder()
        return bridge.handleCheckSelfPermission(caller, permission)
    }

    override fun requestPermission(permission: String, requestCode: Int) {
        val caller = CallerContext.fromBinder()
        bridge.handleRequestPermission(caller, permission, requestCode)
    }

    override fun shouldShowRequestPermissionRationale(): Boolean {
        val caller = CallerContext.fromBinder()
        return bridge.handleShouldShowRequestPermissionRationale(caller)
    }

    override fun getSupportedPermissions(): Array<String> {
        return bridge.handleGetSupportedPermissions()
    }

    override fun dispatchPermissionConfirmationResult(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        data: Bundle?
    ) {
        if (data == null) return

        val permission = data.getString(
            LinApiConstants.REQUEST_PERMISSION_REPLY_PERMISSION,
            LinApiConstants.PERMISSION_LIN
        )
        if (LinApiConstants.normalizePermissionKey(permission) == ShizukuApiConstants.PERMISSION_NAME) {
            val allowed = data.getBoolean(LinApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, false)
            val onetime = data.getBoolean(LinApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME, false)

            LOGGER.i("Shizuku 权限结果: uid=$requestUid, pid=$requestPid, code=$requestCode, allowed=$allowed, onetime=$onetime")

            val record = clientManager.findClient(requestUid, requestPid)
            // 1.1.7 #113/#121 观测：权限结果回落时若既无 pid 精确匹配、也无同 uid client，
            // 结果写不到 onetimeMap/授权表（客户端未 attach 或已死亡），这是「两次选择才生效」
            // 「重连授权不保持」的可疑分叉点。此处只落诊断日志，不改判定与写表逻辑，
            // 待真机复现日志区分 findClient 未命中 / 本地与服务端表不一致。
            if (record == null) {
                val byUid = clientManager.findClients(requestUid)
                if (byUid.isEmpty()) {
                    LOGGER.w("权限结果无匹配 client：uid=%d, pid=%d, code=%d, allowed=%b, onetime=%b（客户端未 attach 或已死亡，结果未落表）",
                        requestUid, requestPid, requestCode, allowed, onetime)
                } else {
                    LOGGER.i("权限结果按 uid 回退匹配：uid=%d, pid=%d 未命中，命中 %d 个同 uid client",
                        requestUid, requestPid, byUid.size)
                }
            }
            if (onetime) {
                if (record != null) {
                    record.onetimeMap[ShizukuApiConstants.PERMISSION_NAME] = allowed
                } else {
                    clientManager.findClients(requestUid).forEach {
                        it.onetimeMap[ShizukuApiConstants.PERMISSION_NAME] = allowed
                    }
                }
            } else {
                val newFlag = if (allowed) ConfigManager.FLAG_GRANTED else ConfigManager.FLAG_DENIED
                configManager.updatePermission(requestUid, ShizukuApiConstants.PERMISSION_NAME, newFlag)
                // 74 轮修复：双写 stellar 键——兼容应用经 rikka(shizuku) 弹窗授权后，
                // 自家 stellar 生态应用（按 stellar 键查询）也立即生效，避免"授予无效/无特权"。
                configManager.updatePermission(requestUid, LinApiConstants.PERMISSION_LIN, newFlag)
                clientManager.findClients(requestUid).forEach { it.onetimeMap.remove(ShizukuApiConstants.PERMISSION_NAME) }
                // 授权变更后立即补发 Binder：已 attach 的兼容/生态应用无需重启进程即可重新绑定并生效
                if (newFlag == ConfigManager.FLAG_GRANTED) {
                    BinderSender.resendBinderToUid(requestUid)
                }
            }

            if (!allowed) {
                val now = System.currentTimeMillis()
                if (record != null) {
                    record.lastDenyTimeMap[ShizukuApiConstants.PERMISSION_NAME] = now
                } else {
                    clientManager.findClients(requestUid).forEach {
                        it.lastDenyTimeMap[ShizukuApiConstants.PERMISSION_NAME] = now
                    }
                }
            }

            shizukuServiceIntercept.notifyPermissionResult(requestUid, requestPid, requestCode, allowed)
            // 1.1.2：rish 通道没有 IShizukuApplication，结果靠这里唤醒阻塞中的 rish 事务
            shizukuServiceIntercept.completeRishPermission(requestCode, allowed)
            return
        }

        val caller = CallerContext.fromBinder()
        bridge.handleDispatchPermissionConfirmationResult(caller, requestUid, requestPid, requestCode, data)
    }

    override fun getFlagForUid(uid: Int, permission: String): Int {
        // 惰性清扫已卸载/已移除副本的残留授权条目（节流），避免双开关闭后持久表残留导致列表补出死条目。
        configManager.sweepRemovedUidsThrottled()
        if (LinApiConstants.normalizePermissionKey(permission) == ShizukuApiConstants.PERMISSION_NAME) {
            val linFlag = configManager.getPermissionFlag(uid, ShizukuApiConstants.PERMISSION_NAME)
            return ShizukuApiConstants.linToShizukuFlag(linFlag)
        }

        val caller = CallerContext.fromBinder()
        return bridge.handleGetFlagForUid(caller, uid, permission)
    }

    /** 已授权应用数：统计服务端授权表（configManager 权威）中任一权限为 GRANTED 的 uid 数。 */
    override fun getAuthorizedCount(): Int {
        configManager.sweepRemovedUidsThrottled()
        val n = configManager.getAuthorizedUidCount()
        LOGGER.d("getAuthorizedCount：已授权应用数=%d（授权表 uid 数=%d）", n, configManager.packages.size)
        return n
    }

    override fun updateFlagForUid(uid: Int, permission: String, flag: Int) {
        val caller = CallerContext.fromBinder()
        if (LinApiConstants.normalizePermissionKey(permission) == ShizukuApiConstants.PERMISSION_NAME) {
            // 授权表写入仅管理器可调用：Shizuku 键内联分支与 Lin 键分支同样收口到 manager。
            permissionEnforcer.enforceManager(caller, "updateFlagForUid")
            val linFlag = ShizukuApiConstants.shizukuToLinFlag(flag)
            configManager.updatePermission(uid, ShizukuApiConstants.PERMISSION_NAME, linFlag)
            // 同步刷新已挂客户端的内存权限位，避免旧记录缓存拒绝态
            val granted = linFlag == ConfigManager.FLAG_GRANTED
            clientManager.findClients(uid).forEach {
                it.onetimeMap.remove(ShizukuApiConstants.PERMISSION_NAME)
                it.allowedMap[ShizukuApiConstants.PERMISSION_NAME] = granted
            }
            // 授权变更后立即补发 Binder：授权为「允许/询问」的应用若进程已在运行
            // （早于服务启动或早于授权），无需重启进程即可收到 Shizuku Binder 并生效
            if (linFlag == ConfigManager.FLAG_GRANTED || linFlag == ConfigManager.FLAG_ASK) {
                BinderSender.resendBinderToUid(uid)
            }
            return
        }

        bridge.handleUpdateFlagForUid(caller, uid, permission, flag)
    }

    override fun grantRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        val caller = CallerContext.fromBinder()
        bridge.handleGrantRuntimePermission(caller, packageName, permissionName, userId)
    }

    override fun revokeRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        val caller = CallerContext.fromBinder()
        bridge.handleRevokeRuntimePermission(caller, packageName, permissionName, userId)
    }

    override fun newProcess(cmd: Array<String?>?, env: Array<String?>?, dir: String?): IRemoteProcess {
        val caller = CallerContext.fromBinder()
        return bridge.handleNewProcess(caller, cmd ?: emptyArray(), env, dir)
    }

    override fun newPtyProcess(cmd: Array<String?>?, env: Array<String?>?, dir: String?): com.lin.server.IRemotePtyProcess {
        val caller = CallerContext.fromBinder()
        return bridge.handleNewPtyProcess(caller, cmd ?: emptyArray(), env, dir)
    }

    override fun getSystemProperty(name: String?, defaultValue: String?): String {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetSystemProperty(caller, name ?: "", defaultValue ?: "")
    }

    override fun setSystemProperty(name: String?, value: String?) {
        val caller = CallerContext.fromBinder()
        bridge.handleSetSystemProperty(caller, name ?: "", value ?: "")
    }

    override fun startUserService(args: Bundle?, callback: IUserServiceCallback?): String? {
        val caller = CallerContext.fromBinder()
        return bridge.handleStartUserService(caller, args, callback)
    }

    override fun stopUserService(token: String?) {
        val caller = CallerContext.fromBinder()
        bridge.handleStopUserService(caller, token)
    }

    override fun attachUserService(binder: IBinder?, options: Bundle?) {
        bridge.handleAttachUserService(binder, options)
        // 1.1.9.3：bridge 只喂 manager 层（打「UserService 已附加」），adapter 层拿不到，
        // 客户端的 conn.connected(binder) 就永远发不出去——表现为客户端等满 20 秒后重建。
        // 这里补上 adapter 通知，两条码位（ILinService / IShizukuService）走同一套解析。
        if (binder != null && options != null) {
            runCatching { shizukuServiceIntercept.onUserServiceAttached(options, binder) }
                .onFailure { LOGGER.w(it, "attachUserService: 通知 adapter 层失败") }
        }
    }

    override fun getUserServiceCount(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetUserServiceCount(caller)
    }

    override fun getLogs(): List<String> {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetLogs(caller)
    }

    override fun getLogsForUid(uid: Int): List<String>? {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetLogsForUid(caller, uid)
    }

    override fun clearLogs() {
        val caller = CallerContext.fromBinder()
        bridge.handleClearLogs(caller)
    }

    override fun isShizukuCompatEnabled(): Boolean {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "isShizukuCompatEnabled")
        return configManager.isShizukuCompatEnabled()
    }

    override fun setShizukuCompatEnabled(enabled: Boolean) {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "setShizukuCompatEnabled")
        configManager.setShizukuCompatEnabled(enabled)
        LOGGER.i("Shizuku 兼容层已%s", if (enabled) "启用" else "禁用")
    }

    override fun isDaemonEnabled(): Boolean {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "isDaemonEnabled")
        return configManager.isDaemonEnabled()
    }

    override fun setDaemonEnabled(enabled: Boolean) {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "setDaemonEnabled")
        configManager.setDaemonEnabled(enabled)

        if (enabled) {
            startDaemon()
        } else {
            stopDaemon()
            daemonPid = -1
        }

        LOGGER.i("进程守护已%s", if (enabled) "启用" else "禁用")
    }

    override fun getSystemService(name: String?): IBinder? {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforcePermission(caller, "getSystemService")

        if (name == null) return null

        // 90bp：缓存 ServiceManager Class（原实现每次调用 Class.forName 反射加载）
        return serviceManagerClass
            .getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder
    }

    private fun stopDaemon() {
        DaemonManager.stopDaemon()
    }

    override fun exit() {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "exit")
        // 1.1.7 埋点：服务端退出前记 caller 身份与当前栈，区分管理器主动 stop / 客户端异常退出 /
        // 自重启退出。纯观测，不改退出行为；进程随即 exitProcess，日志同步落盘避免丢失。
        runCatching {
            LOGGER.i("exit：caller uid=%d, pid=%d, pkg=%s", caller.uid, caller.pid, caller.packageName ?: "?")
            Logger.appendToLaunchLog("exit: caller uid=${caller.uid}, pid=${caller.pid}, pkg=${caller.packageName ?: "?"}")
            Logger.appendToLaunchLog("exit stack:\n${android.util.Log.getStackTraceString(Throwable())}")
        }
        userServiceManager.cleanupManagerApkCache()
        daemonPid = -1
        stopDaemon()
        exitProcess(0)
    }

    override fun attachApplication(application: ILinApplication?, args: Bundle?) {
        if (application == null || args == null) {
            return
        }

        val requestPackageName =
            args.getString(LinApiConstants.ATTACH_APPLICATION_PACKAGE_NAME) ?: return
        val apiVersion = args.getInt(LinApiConstants.ATTACH_APPLICATION_API_VERSION, -1)

        val callingPid = getCallingPid()
        val callingUid = getCallingUid()
        val isManager: Boolean = MANAGER_APPLICATION_ID == requestPackageName
        var clientRecord: ClientRecord? = null

        val packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid)
        if (!packages.contains(requestPackageName)) {
            LOGGER.w("请求包 $requestPackageName 不属于 uid $callingUid")
            throw SecurityException("请求包 $requestPackageName 不属于 uid $callingUid")
        }

        val existingClient = clientManager.findClient(callingUid, callingPid)
        if (existingClient == null) {
            LOGGER.i("创建新客户端记录: uid=%d, pid=%d, package=%s", callingUid, callingPid, requestPackageName)
            synchronized(this) {
                clientRecord = clientManager.addClient(
                    callingUid,
                    callingPid,
                    application,
                    requestPackageName,
                    apiVersion,
                    isManager
                )
            }
            if (clientRecord == null) {
                LOGGER.w("添加客户端失败")
                return
            }
        } else {
            LOGGER.i("使用已存在的客户端记录: uid=%d, pid=%d, package=%s", callingUid, callingPid, requestPackageName)
            clientRecord = existingClient
        }

        if (isManager) {
            if (configManager.isAccessibilityAutoStartEnabled()) {
                LOGGER.i("管理器已连接，授予无障碍服务权限...")
                ManagerGrantHelper.grantAccessibilityService()
            }
            // 只在**新建** client 记录时注册一次死亡回调。
            // #344 真机取证（12-24 12:21）：管理器主进程与 :guard 每 5 秒重连一次，
            // 日志覆盖的 2 小时内 attach 了 428 + 425 次；旧实现每次 attach 都
            // linkToDeath 且从不 unlink，同一个 binder 上累积几百个回调，进程一死
            // 41ms 内刷出几百条「管理器进程已死亡」，还重复跑几百次无障碍授予。
            if (existingClient == null) {
                try {
                    // 带 pid/uid：管理器有主进程与 :guard 两个 binder 连接，各注册一次，
                    // 原文案一模一样，一次重装会打出两条「管理器进程已死亡」让人误以为崩了两次。
                    val deadUid = callingUid
                    val deadPid = callingPid
                    application.asBinder().linkToDeath({
                        LOGGER.i("管理器进程已死亡: uid=%d, pid=%d（该连接已断开；主进程/guard 各一条属正常）",
                            deadUid, deadPid)
                        if (configManager.isAccessibilityAutoStartEnabled()) {
                            LOGGER.i("正在授予无障碍服务权限...")
                            ManagerGrantHelper.grantAccessibilityService()
                        }
                    }, 0)
                } catch (e: Throwable) {
                    LOGGER.w(e, "监控管理器进程死亡失败")
                }
            }
        }

        LOGGER.i("attachApplication 完成: %s %d %d", requestPackageName, callingUid, callingPid)

        val reply = Bundle()
        reply.putInt(LinApiConstants.BIND_APPLICATION_SERVER_UID, serviceCore.serviceInfo.getUid())
        reply.putInt(
            LinApiConstants.BIND_APPLICATION_SERVER_VERSION,
            LinApiConstants.SERVER_VERSION
        )
        reply.putString(
            LinApiConstants.BIND_APPLICATION_SERVER_SECONTEXT,
            serviceCore.serviceInfo.getSELinuxContext()
        )
        if (!isManager) {
            val cr = clientRecord ?: return
            // 放行口径与 checkSelfPermission 对齐：持久 GRANTED 直接放行；两键都 DENIED 不放行；
            // 询问态看本次会话临时授权。lin / shizuku 两个权限位任一允许即放行，避免只落在
            // 兼容位的授权在自有通道 attach 时被误判未授权。
            val linFlag = configManager.getPermissionFlag(callingUid, LinApiConstants.PERMISSION_LIN)
            val shizukuFlag = configManager.getPermissionFlag(callingUid, ShizukuApiConstants.PERMISSION_NAME)
            val permissionGranted = when {
                linFlag == ConfigManager.FLAG_GRANTED || shizukuFlag == ConfigManager.FLAG_GRANTED -> true
                linFlag == ConfigManager.FLAG_DENIED && shizukuFlag == ConfigManager.FLAG_DENIED -> false
                else -> cr.allowedMap[LinApiConstants.PERMISSION_LIN] == true ||
                        cr.allowedMap[ShizukuApiConstants.PERMISSION_NAME] == true ||
                        cr.onetimeMap[LinApiConstants.PERMISSION_LIN] == true ||
                        cr.onetimeMap[ShizukuApiConstants.PERMISSION_NAME] == true
            }
            val shouldShowRationale =
                linFlag == ConfigManager.FLAG_DENIED || shizukuFlag == ConfigManager.FLAG_DENIED
            LOGGER.i("权限状态检查: uid=%d, pid=%d, package=%s, granted=%s, rationale=%s, allowedMap=%s",
                callingUid, callingPid, requestPackageName, permissionGranted, shouldShowRationale,
                cr.allowedMap.toString()
            )
            reply.putBoolean(
                LinApiConstants.BIND_APPLICATION_PERMISSION_GRANTED,
                permissionGranted
            )
            reply.putBoolean(
                LinApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE,
                shouldShowRationale
            )
        }
        try {
            application.bindApplication(reply)
        } catch (e: Throwable) {
            LOGGER.w(e, "attachApplication")
        }
    }

    /** 非本协议事务的节流留痕：同一 descriptor 60 秒最多记一条。 */
    private val foreignTransactAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** interface token 嗅探诊断：同一个 transaction code 只记一次。 */
    private val tokenSniffCodes = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
    )

    /**
     * 按 Parcel 的实际布局还原 interface token：int32 长度头（高 16 位为字符数）
     * + 每个字符占 4 字节对齐。仅用于诊断留痕。
     */
    private fun shuffleString16(data: Parcel): String? = try {
        val saved = data.dataPosition()
        data.setDataPosition(0)
        val hdr = data.readInt()
        val n = hdr ushr 16
        if (n <= 0 || n > 256) {
            data.setDataPosition(saved)
            null
        } else {
            val sb = StringBuilder(n)
            for (i in 0 until n) sb.append((data.readInt() and 0xFFFF).toChar())
            data.setDataPosition(saved)
            sb.toString()
        }
    } catch (_: Throwable) {
        null
    }

    private fun noteForeignTransact(descriptor: String, code: Int) {
        val now = System.currentTimeMillis()
        val last = foreignTransactAt[descriptor] ?: 0L
        if (now - last < 60_000L) return
        foreignTransactAt[descriptor] = now
        LOGGER.w("拒收非本协议事务: descriptor=%s, code=%d", descriptor, code)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Scene/rish 双协议分发（Scene 适配 v2）：
        // rish（Scene 等未声明 Shizuku meta-data 的应用）经 ShizukuReceiver 广播拿到的
        // 是管理器进程持有的裸 LinService Binder（BinderDistributor.sendBinderToManager
        // 发送的就是 LinService 自身），但 rish 按官方 IShizukuService 协议调用
        // （attachApplicationV13=18、requestPermission=14、checkSelfPermission 等）。
        // 裸 LinService 的 AIDL super.onTransact 只 enforceInterface(com.lin.server.ILinService)，
        // 对 shizuku descriptor 必然抛 SecurityException → rish attach 失败 → Scene 回退弹 up.sh。
        // 修复：嗅探 descriptor 后把整个事务转给已完整实现的 ShizukuServiceIntercept，
        // 让 rish 从任意出口拿到的 Binder 都能完成 Shizuku 握手与授权。
        val savedPos = data.dataPosition()
        data.setDataPosition(0)
        val descriptor = try {
            data.readString()
        } catch (_: Throwable) {
            null
        }
        // 诊断（每种 code 只记一次）：Parcel.writeInterfaceToken 写的长度头是
        // (len shl 16)，readString 按普通 String16 解释，实测大概率读出 null。
        // 这里按 Parcel 的真实布局（int32 长度头 + 每 char 占 4 字节对齐）再读一遍，
        // 只做留痕，不参与转发判定，避免猜错格式把 rish 兼容搞坏。
        if (descriptor == null && tokenSniffCodes.add(code)) {
            val sniffed = shuffleString16(data)
            LOGGER.w("interface token 嗅探: readString=null, 按4字节char还原=%s, code=%d", sniffed, code)
        }
        data.setDataPosition(savedPos)
        if (descriptor == ShizukuApiConstants.BINDER_DESCRIPTOR) {
            return shizukuServiceIntercept.onTransact(code, data, reply, flags)
        }

        // 已知协议之外的事务不再落给 super：AIDL Stub.onTransact 内部会
        // enforceInterface(com.lin.server.ILinService)，descriptor 不符时 libbinder 在
        // native 层直接打 "expected 'com.lin.server.ILinService' but read 'xxx'" 的 W。
        // 实测 2026-12-22 11:21 有外部客户端每 5 秒轮询一次（8360/8361 两个 binder 线程
        // 交替），一天近两万条，把 logcat 刷满，还把真正的异常埋掉。
        //
        // 兜底条件必须带 descriptor != null：Parcel.writeInterfaceToken 写的长度头是
        // (len shl 16)，而 readString() 按普通 String16 解释这个头，几乎必然读不出内容
        // 返回 null。launch131 初版漏了这个判断，null != 本协议 → 合法调用被整片拒绝，
        // 首页「服务版本」直接变「—」。读不出 token 时一律放行给 super，由 native 按
        // 真实 token 判定（就是原来会打 W 的那条路径），功能优先于降噪。
        if (descriptor != null && descriptor != LinApiConstants.BINDER_DESCRIPTOR) {
            noteForeignTransact(descriptor, code)
            return false
        }

        if (code == ServerConstants.BINDER_TRANSACTION_getApplications) {
            data.enforceInterface(LinApiConstants.BINDER_DESCRIPTOR)
            // 10001 仅管理器用于拉取可授权应用列表：非 manager/非自身调用拒绝，
            // 避免普通客户端枚举全量已安装包（信息泄露面）。
            val caller = CallerContext.fromBinder()
            permissionEnforcer.enforceManager(caller, "getApplications")
            val userId = data.readInt()
            val result = ApplicationQueryHelper.getApplications(userId, configManager)
            reply?.let {
                it.writeNoException()
                result.writeToParcel(it, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            }
            return true
        } else if (code == LinApiConstants.BINDER_TRANSACTION_transact) {
            data.enforceInterface(LinApiConstants.BINDER_DESCRIPTOR)
            transactRemote(data, reply, flags)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun transactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforcePermission(caller, "transactRemote")

        val targetBinder = data.readStrongBinder()
        val targetCode = data.readInt()
        val targetFlags: Int

        val clientRecord = clientManager.findClient(caller.uid, caller.pid)

        targetFlags = if (clientRecord != null && clientRecord.apiVersion >= 13) {
            data.readInt()
        } else {
            flags
        }

        LOGGER.d(
            "transact: uid=%d, descriptor=%s, code=%d",
            caller.uid,
            targetBinder.interfaceDescriptor,
            targetCode
        )

        val newData = Parcel.obtain()
        try {
            newData.appendFrom(data, data.dataPosition(), data.dataAvail())
        } catch (tr: Throwable) {
            LOGGER.w(tr, "appendFrom")
            return
        }
        try {
            val id = clearCallingIdentity()
            targetBinder.transact(targetCode, newData, reply, targetFlags)
            restoreCallingIdentity(id)
        } finally {
            newData.recycle()
        }
    }

    override fun checkPermission(permission: String?): Int {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforcePermission(caller, "checkPermission")
        return rikka.hidden.compat.PermissionManagerApis.checkPermission(permission, serviceCore.serviceInfo.getUid())
    }

    private fun notifyClientsServiceStarted() {
        clientManager.allClients().forEach { record ->
            try {
                record.client?.onServiceStarted()
            } catch (e: Throwable) {
                LOGGER.w(e, "通知客户端服务启动失败: uid=%d, pid=%d, package=%s", record.uid, record.pid, record.packageName)
            }
        }
    }

    private fun startDaemon() {
        try {
            val myPid = android.os.Process.myPid()
            val classpath = System.getProperty("java.class.path") ?: return
            val startCmd = "CLASSPATH=$classpath app_process /system/bin --nice-name=Lin_server lin.server.LinService &"
            daemonPid = DaemonManager.startDaemon(myPid, startCmd)
            if (daemonPid > 0) {
                startDaemonMonitor()
            }
        } catch (e: Throwable) {
            LOGGER.e(e, "启动守护进程失败")
        }
    }

    /**
     * 90ba：Binder 心跳重发——provider 进程（:stellar）被系统（ColorOS 省电策略 /
     * LMKD）杀掉重建后，进程内 Lin.binder 丢失，应用主进程拉不到服务端 Binder，
     * 表现为「服务进程(PID)存在但等待 Binder 响应超时」。
     * 这里每 15 秒向管理器 provider 重发服务端 Binder（幂等：provider 同对象忽略、
     * 异对象替换），保证 provider 重建后 15 秒内自动恢复桥接，无需手动点启动。
     */
    private fun startBinderResendLoop() {
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                try {
                    BinderDistributor.sendBinderToManager(this@LinService)
                } catch (e: Throwable) {
                    LOGGER.e(e, "Binder 心跳重发失败")
                }
                mainHandler.postDelayed(this, 15_000L)
            }
        }, 15_000L)
    }

    private fun startDaemonMonitor() {
        Thread {
            while (configManager.isDaemonEnabled()) {
                try {
                    Thread.sleep(5000)
                    if (daemonPid > 0 && !isProcessAlive(daemonPid)) {
                        val now = System.currentTimeMillis()
                        
                        if (now - lastDaemonRestartTime < 60_000) {
                            daemonRestartCount++
                        } else {
                            daemonRestartCount = 1
                        }
                        lastDaemonRestartTime = now

                        if (daemonRestartCount > 5) {
                            LOGGER.e("守护进程频繁死亡，已停止自动拉起守护进程")
                            daemonPid = -1
                            break
                        }

                        LOGGER.w("检测到守护进程死亡，第 $daemonRestartCount 次尝试重新启动...")
                        startDaemon()
                        break
                    }
                } catch (e: Exception) {
                    LOGGER.e(e, "守护进程监控错误")
                }
            }
        }.start()
    }

    private fun isProcessAlive(pid: Int): Boolean {
        return try {
            java.io.File("/proc/$pid").exists()
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private val LOGGER = Logger("LinService")

        /** 90bp：ServiceManager Class 缓存（getSystemService 高频反射路径） */
        private val serviceManagerClass: Class<*> by lazy {
            Class.forName("android.os.ServiceManager")
        }

        @JvmStatic
        fun main(args: Array<String>) {
            ServerBootstrap.main(args)
        }
    }
}
