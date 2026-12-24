package moe.shizuku.privileged.api.ui.home

import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.privileged.api.core.DiagnosticLog
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.core.ShizukuManager
import moe.shizuku.privileged.api.util.Starter
import rikka.shizuku.Shizuku

/** Which startup flow is currently running / was last run. */
enum class StartMode { NONE, ROOT, WADB }

/**
 * Home screen state. Mirrors the official `ServiceStatus` model
 * (uid / apiVersion / seContext / permission) adapted to the Compose UI.
 */
data class HomeUiState(
    val running: Boolean = false,
    val serverVersion: Int = -1,
    val serverUid: Int = -1,
    val seContext: String? = null,
    val rootAvailable: Boolean = false,
    val authorizedCount: Int = 0,
    val starting: Boolean = false,
    val dialogVisible: Boolean = false,
    val startMode: StartMode = StartMode.NONE,
    val output: String = "",
    /** 1.1.2：本次启动失败是因为还没配对/端口不可用——UI 据此把「去配对」主按钮显示出来。 */
    val needPair: Boolean = false
) {
    /** Same semantic as official ServiceStatus.isRunning: binder alive + uid known. */
    val isRunning: Boolean get() = running && serverUid != -1

    /** Identity of the running server, same logic as official launch-mode detection. */
    val identityText: String
        get() = when {
            !isRunning -> "未连接"
            serverUid == 0 -> "root"
            serverUid == 2000 -> "Shell (com.android.shell)"
            else -> "uid $serverUid"
        }
}

/**
 * ViewModel for the home screen: loads real service status from the Shizuku
 * binder (migrated from official HomeViewModel), and runs the root / wireless-adb
 * startup flows with streaming output (migrated from official StarterActivity).
 */
class HomeViewModel : ViewModel() {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    /** Watchdog: true once the service has been seen running; a later silent
     *  disappearance (without a user-initiated stop) is treated as a crash and
     *  triggers automatic recovery when enabled. */
    private var watchdogArmed = false

    /** Timestamp until which automatic recovery is suppressed (user pressed stop). */
    private var suppressWatchdogUntil = 0L

    private companion object {
        /** 恢复引导通知 ID，与 GuardService / StrongKeepAliveService.GUIDE_NOTIFICATION_ID 一致。 */
        const val GUIDE_NOTIFICATION_ID = 0x92
    }

    /**
     * Reload service status from the Shizuku API.
     * Official logic: only read binder info when pingBinder() succeeds.
     *
     * @param includeCount whether to (re)scan the authorized-app count (heavier).
     */
    fun refresh(ctx: Context, includeCount: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val running = moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()
            val version = if (running) moe.shizuku.privileged.api.core.ShizukuManager.getServerVersionCompat() else -1
            val uid = if (running) moe.shizuku.privileged.api.core.ShizukuManager.getServerUidCompat() else -1
            val seContext = if (running && version >= 6) {
                try { Shizuku.getSELinuxContext() } catch (_: Throwable) { null }
            } else null
            val root = ShizukuManager.isRooted()
            val prev = _state.value
            // 计数始终实时扫描：getAuthorizedCount 仅读本地授权 prefs（内存缓存，开销可忽略），
            // 保证在授权管理页修改授权后返回首页，3 秒轮询即把最新已授权数同步到首页
            val count = try {
                ShizukuManager.getAuthorizedCount(ctx)
            } catch (_: Throwable) {
                prev.authorizedCount
            }
            _state.update {
                it.copy(
                    running = running,
                    serverVersion = version,
                    serverUid = uid,
                    seContext = seContext,
                    rootAvailable = root,
                    authorizedCount = count
                )
            }
            // v3（MT 授权超时修复）：root 设备上服务未运行也武装看门狗——
            // 覆盖「升级后旧协议服务端进程残留导致 lin 通道不通」的错配场景，
            // 打开管理器即自动重启服务端（先启后停），保证管理器与服务端协议一致。
            if (running || root) watchdogArmed = true
            // 主进程一确认就绪就撤掉「恢复失败」引导条。
            // :guard / 强力保活在各自进程里判活，重启后存在「服务端进程已起、binder 尚未桥接」
            // 的窗口，它们会据此推失败通知；而用户点进首页时主进程拉一次 binder 就通了，
            // 界面显示「运行中」、通知却还挂着（2026-12-23 02:23 真机现场）。
            // 这里不依赖守护进程是否还活着，主进程自己看到 running 就撤，覆盖所有恢复路径。
            if (running) {
                runCatching {
                    (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                        .cancel(GUIDE_NOTIFICATION_ID)
                }
            }
            maybeAutoRecover(ctx)
            // 1.1.9.2（APK 漂移）：覆盖安装后旧服务端进程不退出，仍跑旧 dex / 旧 liblin 逻辑，
            // 而协议版本号在同区间内不变 → 只能比 APK 路径。无 root 设备无法自动重启，
            // 至少要把真相写进日志，避免「装了新版以为已生效」。
            val apkDrift = if (running) ShizukuManager.serverApkDrift(ctx) else null
            if (apkDrift != null) {
                // 降噪：同一条漂移只记一次。此前每 30 秒重写一遍，覆盖安装后放着不管
                // 一小时就是 200 多条同样的话，反而把真正的异常冲掉了。
                if (apkDrift != lastDriftKey) {
                    lastDriftKey = apkDrift
                    DiagnosticLog.append(
                        "[版本] 服务端不是当前 APK 的代码：$apkDrift；准备重启服务端"
                    )
                }
            } else {
                lastDriftKey = null
            }
            // 1.1.9.3：漂移自动换血。此前自动重启被 `&& root` 挡住——无 root 设备上
            // 「检测到旧代码」只会写日志，实测 12-20 14:23 装包后旧服务端一直跑到 16:04
            // （1 小时 40 分，每 30 秒一条告警），用户不主动点重启就一直跑旧 dex。
            // 现在：APK 漂移走 1.1.9.2 做好的「服务端自身身份换血」通道（lin.Lin.newProcess），
            // 它不需要 root；协议大版本不一致仍只在 root 下自动停启（旧服务端可能不认识 newProcess）。
            val serverVerMismatch = version != -1 && version != lin.LinApiConstants.SERVER_VERSION
            val canDriftRestart = apkDrift != null && !serverVerMismatch
            val needRestart = running && version != -1 && (serverVerMismatch || apkDrift != null)
            val nowMs = System.currentTimeMillis()
            if (needRestart && (root || canDriftRestart) &&
                nowMs - autoRestartAt > 60_000L && autoRestartFails < 2
            ) {
                autoRestartAt = nowMs
                viewModelScope.launch(Dispatchers.IO) {
                    // 进协程第一件事就打启动点。markStartRequest 原本只在 startService 内部调，
                    // 而本流程开头要先 stopServerCompat 杀旧服务端，这中间 UserService 会 ping 不通
                    // 并上报「服务器已死亡」；此时读到的还是上一次启动的时间戳（可能几十秒前），
                    // 10 秒宽限拦不住，于是又多跑一轮恢复（2026-12-22 09:34:16 现场）。
                    ShizukuManager.markStartRequest(ctx)
                    val ok: Boolean
                    if (root) {
                        // 旧文案不分原因，一律打「服务端版本 X ≠ 期望 X」，两个数字相同时也照打，
                        // 现场读起来像自相矛盾（2026-12-22 09:33 实测）。这里分开写：
                        // 协议版本不一致、或 APK 被覆盖安装换了路径，是两回事。
                        val why = buildList {
                            if (serverVerMismatch) {
                                add("协议版本 $version ≠ ${lin.LinApiConstants.SERVER_VERSION}")
                            }
                            if (apkDrift != null) {
                                add("APK 已换，服务端仍跑 ${apkDrift.take(60)}")
                            }
                        }.joinToString("；").ifEmpty { "服务端需要换血" }
                        DiagnosticLog.append("[版本] 重启服务端（先停后启）：$why")
                        ShizukuManager.stopServerCompat()
                        delay(1500)
                        val r = ShizukuManager.startService(ctx)
                        ShizukuManager.waitForLinBinder(12_000)
                        DiagnosticLog.append("[版本] 服务端已按新版本重启: ${r.take(60)}")
                        ok = ShizukuManager.serverApkDrift(ctx) == null
                    } else {
                        DiagnosticLog.append("[版本] 无 root，走服务端自身身份换血（newProcess 通道）")
                        val r = ShizukuManager.restartViaServerSelf(ctx)
                        DiagnosticLog.append("[版本] 换血结果: $r")
                        ShizukuManager.waitForLinBinder(15_000)
                        ok = r.contains("SELF-RESTART-OK") && ShizukuManager.serverApkDrift(ctx) == null
                    }
                    // 连续两次失败就不再自动尝试：旧服务端可能太老、不认识 newProcess，
                    // 反复调用只会每次断一次 Binder，交给用户手动重启更稳。
                    autoRestartFails = if (ok) 0 else autoRestartFails + 1
                    if (!ok && autoRestartFails >= 2) {
                        DiagnosticLog.append("[版本] 自动换血连续失败 $autoRestartFails 次，停止自动重试，请在首页手动点「重启服务」")
                    }
                    refresh(ctx, includeCount = true)
                }
            }
        }
    }

    /** Watchdog: silently restart the service if it crashed and recovery is enabled. */
    /** [版本] 最近一次已记录的漂移描述：只在漂移内容变化时写日志。 */
    private var lastDriftKey: String? = null
    /** [版本] 上次自动换血时间（60 秒冷却，避免 refresh 反复触发）。 */
    private var autoRestartAt = 0L
    /** [版本] 自动换血连续失败次数（≥2 停止自动重试）。 */
    private var autoRestartFails = 0

    private suspend fun maybeAutoRecover(ctx: Context) {
        val s = _state.value
        if (!watchdogArmed) return          // never seen running → nothing to recover
        if (s.isRunning || s.starting) return
        if (System.currentTimeMillis() < suppressWatchdogUntil) return
        if (!Prefs.watchdog) return
        if (!s.rootAvailable) return        // non-root cannot auto-restart; user starts via wireless adb

        watchdogArmed = false
        _state.update {
            it.copy(starting = true, startMode = StartMode.ROOT, output = "检测到服务异常退出，正在自动恢复...\n")
        }
        val sb = StringBuilder("检测到服务异常退出，正在自动恢复...\n\n")
        val exec = ShizukuManager.startService(ctx)
        sb.append(exec).append('\n')
        sb.append("\nWaiting for service...\n")
        _state.update { it.copy(output = sb.toString()) }
        // v3：等待 lin 协议通道就绪（而非任意通道），避免旧协议服务端进程残留时误判恢复成功
        val bound = ShizukuManager.waitForLinBinder()
        sb.append(
            when {
                bound -> "服务已自动恢复 ✓\n"
                // 同一条误判链的第二个落点：waitForLinBinder 超时不等于服务端没起来，
                // 开机冷启时 app_process 已 fork、JVM 与 binder 桥接还在走。此时报
                // 「失败，请手动启动」会诱导用户重复点启动，反而把刚起来的进程杀掉重来。
                ShizukuManager.serverLaunchLogActiveWithin(180_000L) ->
                    "服务端已启动，正在连接…（就绪后会自动刷新）\n"
                else -> "自动恢复失败，请手动启动。\n"
            }
        )
        _state.update { it.copy(output = sb.toString()) }

        refresh(ctx, includeCount = true)
        _state.update { it.copy(starting = false) }
    }

    /** Start Shizuku via root (su). Adapted from official StarterActivity.startRoot(). */
    fun startRoot(ctx: Context) {
        if (_state.value.starting) return
        viewModelScope.launch {
            _state.update {
                it.copy(starting = true, dialogVisible = true, startMode = StartMode.ROOT, output = "")
            }
            val sb = StringBuilder()
            sb.append("Starting with root...\n\n")
            _state.update { it.copy(output = sb.toString()) }

            val execOutput = withContext(Dispatchers.IO) {
                if (!ShizukuManager.isRooted()) {
                    "错误：未检测到 su，无法以 root 启动。\n请确认设备已获取 root，且 su 可用（如 Magisk）。"
                } else {
                    try {
                        Starter.writeSdcardFiles(ctx)
                        val cmd = Starter.getSdcardCommand(ctx)
                        sb.append("执行: $cmd\n\n")
                        _state.update { it.copy(output = sb.toString()) }

                        val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                        val out = proc.inputStream.bufferedReader().readText()
                        val err = proc.errorStream.bufferedReader().readText()
                        proc.waitFor()
                        (out + err).ifEmpty { "（无输出）" }
                    } catch (e: Throwable) {
                        "启动失败: ${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }
            sb.append(execOutput).append('\n')
            _state.update { it.copy(output = sb.toString()) }

            // Wait for the server binder, same as official StarterActivity.
            sb.append("\nWaiting for service...\n")
            _state.update { it.copy(output = sb.toString()) }
            val bound = ShizukuManager.waitForBinder()
            sb.append(if (bound) "Service started ✓\n" else "服务未就绪，请检查上方输出。\n")
            _state.update { it.copy(output = sb.toString()) }

            refresh(ctx, includeCount = true)
            _state.update { it.copy(starting = false) }
        }
    }

    /**
     * 重启服务端，首用「服务端自身身份」：旧服务端拉起新实例，新实例 Binder 就绪后旧实例退出，
     * 全程不碰无线调试端口 / WiFi。只有无活服务端时才走 Root（su -c）通道。
     * @return true 表示新服务已接管且 Binder 就绪。
     */
    private suspend fun restartViaScript(ctx: Context, sb: StringBuilder): Boolean {
        val linAlive = ShizukuManager.isLinServerRunning()
        val rooted = ShizukuManager.isRooted()

        // 首用服务端自身身份。这条路径不读 start.sh、不需要 ADB 端口，所以既不生成脚本
        // 也不回显命令——start.sh 只服务 root(su) 通道，以前在这里无脑先打一遍，
        // 用户点「重启服务」看到的第一屏是 liblin.so --apk=…/pm grant 一大段跟自己
        // 无关的命令，容易误判成「要我去开无线调试」。
        if (!rooted && linAlive) {
            sb.append("正在以服务端自身身份重启（旧服务端拉起新实例，新实例就绪后旧实例退出）...\n")
            _state.update { it.copy(output = sb.toString()) }
            val selfOut = runCatching { ShizukuManager.restartViaServerSelf(ctx) }
                .getOrElse { "服务端自重启失败：${it.javaClass.simpleName}: ${it.message}" }
            sb.append(selfOut).append('\n')
            _state.update { it.copy(output = sb.toString()) }
            if (selfOut.contains("SELF-RESTART-OK")) {
                // Binder 换代只代表 JVM 已进 bootstrap，再等一次绑定就绪，
                // 避免页面先闪「已启动」再掉回未运行。
                val bound = ShizukuManager.waitForLinBinder(15_000)
                sb.append(if (bound) "新服务端 Binder 已就绪\n" else "新服务端进程已起，但 15 秒内 Binder 未就绪\n")
                _state.update { it.copy(output = sb.toString()) }
                return bound
            }
            sb.append("服务端自重启未成功，改走无线调试（ADB）通道重启...\n")
            _state.update { it.copy(output = sb.toString()) }
            return false
        }

        if (!rooted) {
            sb.append("脚本执行通道不可用：服务通道已断开且未检测到 Root。\n")
            _state.update { it.copy(output = sb.toString()) }
            return false
        }

        // 以下只有 root(su) 通道，才需要 start.sh 预演与下发。
        try { Starter.writeSdcardFiles(ctx) } catch (_: Throwable) {}
        val cmd = try { Starter.getSdcardCommand(ctx) } catch (_: Throwable) { "" }
        if (cmd.isEmpty()) {
            sb.append("错误：无法生成启动脚本 start.sh\n")
            _state.update { it.copy(output = sb.toString()) }
            return false
        }
        sb.append("执行启动脚本（先启后停，重启服务端进程）...\n")
        sb.append("命令: $cmd\n\n")
        _state.update { it.copy(output = sb.toString()) }

        // #221：旧 Root(uid 0) 残留而本次非 Root 通道时，经旧 Root Binder 下发 Shell 包装命令
        // 会被身份包装拒绝（262），Shell 也无权 kill 旧 Root 进程。
        val rootResidual = linAlive && ShizukuManager.isRootServerRunning() &&
            Prefs.execIdentity == ShizukuManager.ExecIdentity.SHELL
        // #234：su 会话独立，不被旧进程树连坐；旧 Binder 通道在旧 Lin_server 内 fork starter，
        // starter 杀掉旧服务端后执行上下文随旧进程销毁，新进程无法可靠 detach。
        if (rootResidual) {
            sb.append("检测到旧 Root 残留服务，Shell 通道无法停止；改用 Root(su) 通道清除并重启...\n\n")
        } else {
            sb.append("已检测到 su，自重启走独立 Root 通道，避免旧进程树被杀连坐...\n\n")
        }
        val out = ShizukuManager.startService(
            ctx,
            downgradeToShell = ShizukuManager.serverIdentity() == ShizukuManager.ExecIdentity.SHELL
        )
        sb.append(out).append('\n')
        _state.update { it.copy(output = sb.toString()) }

        runCatching { ShizukuManager.notifyServiceStateChanged(ctx) }
        return ShizukuManager.waitForLinBinder(12_000) || ShizukuManager.isRunningCompat()
    }

    /** Start Shizuku via wireless debugging (adb tcp). */
    fun startWireless(ctx: Context, onNeedPair: () -> Unit = {}, forceRestart: Boolean = false) {
        if (_state.value.starting) return
        viewModelScope.launch {
            _state.update {
                it.copy(starting = true, dialogVisible = true, startMode = StartMode.WADB, output = "")
            }
            val sb = StringBuilder()

            // 服务运行中点「重启服务」：直接执行 start.sh 先启后停，不再先探无线调试端口。
            // 脚本通道成功且新 Binder 就绪即返回；失败再回落下方无线调试激活流程。
            if (forceRestart) {
                val restarted = restartViaScript(ctx, sb)
                _state.update { it.copy(output = sb.toString()) }
                if (restarted) {
                    sb.append("\nWaiting for service...\n")
                    sb.append("Service started ✓\n")
                    _state.update { it.copy(output = sb.toString()) }
                    refresh(ctx, includeCount = true)
                    _state.update { it.copy(starting = false) }
                    return@launch
                }
                // 服务端还在应答 = 只是没换成新实例。此时切无线调试毫无意义：
                // 那条通道要先配对、再探本地端口，而这里根本不需要 ADB。
                // 旧实现会往下空打 7 轮「未检测到可用端口」，把用户引到错误方向，
                // 而且按钮会一直停在「启动中...」。
                if (ShizukuManager.isLinServerRunning()) {
                    sb.append("\n重启未生效：服务端仍在运行（旧实例）。\n")
                    sb.append("已跳过无线调试通道——它要求先配对且端口可达，与服务端自重启无关。\n")
                    sb.append("请再点一次「重启服务」；若连续失败，请回传「诊断日志」。\n")
                    _state.update { it.copy(output = sb.toString()) }
                    refresh(ctx, includeCount = true)
                    _state.update { it.copy(starting = false) }
                    return@launch
                }
                sb.append("\n脚本通道未能拉起新进程，尝试无线调试通道...\n\n")
                _state.update { it.copy(output = sb.toString()) }
            }

            // 先检查服务是否已在运行
            // 1.1.2 交互打磨：首页在「运行中」状态下主按钮语义变为「重启服务」，
            // 此时要强制走一遍重启流程，而不是被这里"已在运行中，无需重复启动"挡回去
            // （原来用户点了才发现什么都没发生）。
            // #300：同样不能只看「binder 活着」——覆盖安装后旧服务端仍会应答，
            // 原文案会让用户以为「已在运行、无需启动」，新版本永远装不上。
            val driftForStart = runCatching { ShizukuManager.serverApkDrift(ctx) }.getOrNull()
            if (!forceRestart && driftForStart == null &&
                moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()
            ) {
                // v4（MT 授权超时修复）：兼容通道"运行中"但 lin 通道不可用 = 旧协议
                // 服务端进程残留（如 1.0.8 的 Stellar_server 未随升级退出）——
                // 旧进程会拉起授权弹窗但收不到管理器回传的授权确认，导致第三方应用
                // 授权超时。此时不视为"已在运行"，强制走启动流程（先清后启）。
                if (moe.shizuku.privileged.api.core.ShizukuManager.isLinServerRunning()) {
                    sb.append("Starting with wireless adb...\n\n")
                    sb.append("服务已在运行中，无需重复启动。\n")
                    _state.update { it.copy(output = sb.toString()) }
                    refresh(ctx, includeCount = true)
                    _state.update { it.copy(starting = false) }
                    return@launch
                } else {
                    sb.append("检测到旧协议服务端残留（无 Lin 通道），正在重启服务端...\n")
                    _state.update { it.copy(output = sb.toString()) }
                }
            }

            // 智能检测可用端口前，先确保无线调试已开启（移植分支版：WRITE_SECURE_SETTINGS 自动开启）
            sb.append("正在检查无线调试状态...\n")
            _state.update { it.copy(output = sb.toString()) }
            val wirelessController = moe.shizuku.privileged.api.util.WirelessDebugController
            val hasSecureSetting = wirelessController.hasWriteSecureSettings(ctx)
            if (hasSecureSetting) {
                sb.append("已检测到 WRITE_SECURE_SETTINGS 权限\n")
                if (!wirelessController.isWirelessDebuggingEnabled(ctx)) {
                    sb.append("正在自动开启无线调试...\n")
                    _state.update { it.copy(output = sb.toString()) }
                    wirelessController.enableWirelessDebugging(ctx)
                    delay(2000) // 等待无线调试启动
                } else {
                    sb.append("无线调试已开启\n")
                }
            } else {
                sb.append("未检测到 WRITE_SECURE_SETTINGS 权限，请确保无线调试已手动开启\n")
            }
            sb.append("\n")
            _state.update { it.copy(output = sb.toString()) }

            // 智能检测可用端口：系统属性 → 保存端口 → 固定 TCP 端口
            // 重启服务/无线调试刚被重新开启时，adbd 监听端口可能尚未就绪，
            // 单轮探测易误判为「无端口」；这里最多 8 轮、间隔 1.5s 轮询兜底。
            // 重装 APK、无线调试刚被系统重开、WiFi 切回时，adbd 的无线端口要几秒才重新监听，
            // 原 3 轮（约 3 秒）在真机上多次直接判死（2026-12-20 11:41 实测）。
            sb.append("正在检测可用的无线调试端口...\n")
            _state.update { it.copy(output = sb.toString()) }
            val helper = moe.shizuku.privileged.api.util.AdbWirelessHelper()
            var port = 0
            repeat(8) { attempt ->
                port = withContext(Dispatchers.IO) {
                    helper.detectAvailablePort(ctx, "127.0.0.1")
                }
                if (port > 0) return@repeat
                if (attempt < 7) {
                    sb.append("第 ${attempt + 1} 轮未检测到可用端口，1.5s 后重试...\n")
                    _state.update { it.copy(output = sb.toString()) }
                    delay(1500)
                }
            }

            if (port <= 0) {
                // adb 通道全不可用：设备已 root 时改用 Root 通道兜底拉起。
                // Root uid 进程不受无线调试开关 / WiFi 断开影响，可在无线调试关闭、
                // WiFi 断开的状态下把服务端重新拉起；无 root 才落到下方提示。
                if (ShizukuManager.isRooted()) {
                    sb.append("adb 通道不可用，检测到 Root，改用 Root 通道重启服务...\n\n")
                    _state.update { it.copy(output = sb.toString()) }
                    val rootOut = withContext(Dispatchers.IO) {
                        ShizukuManager.startService(ctx)
                    }
                    sb.append(rootOut).append('\n')
                    _state.update { it.copy(output = sb.toString()) }
                    sb.append("\nWaiting for service...\n")
                    _state.update { it.copy(output = sb.toString()) }
                    val bound = ShizukuManager.waitForBinder()
                    sb.append(if (bound) "Service started ✓\n" else "Root 通道也未把服务拉起来，请检查上方输出。\n")
                    _state.update { it.copy(output = sb.toString()) }
                    refresh(ctx, includeCount = true)
                    _state.update { it.copy(starting = false) }
                    return@launch
                }

                // 1.1.2 交互打磨：不再静默 delay 一秒然后自动跳配对页。
                // 原来点「启动」发现没端口就直接把用户甩到配对页，用户视角就是
                // 「点了启动结果被送回配对」（2→1→3）；现在留在当前弹窗把原因写清楚，
                // 由用户决定是「去配对」还是先排查无线调试。
                sb.append("未检测到可用的无线调试端口。\n\n")
                sb.append("常见原因：① 还没完成配对；② 无线调试刚被系统关闭；③ 应用在后台被限制联网。\n")
                if (moe.shizuku.privileged.api.core.Prefs.tcpMode) {
                    sb.append("已开启 TCP 固定端口通道：若曾成功激活，可保持无线调试/WiFi 关闭，直连本地固定端口重启；")
                    sb.append("若固定通道已失效，仍需重新开启无线调试后点「启动」。\n")
                }
                sb.append("请点下方「去配对」完成配对后再点「启动」；如果之前已经配对成功，先确认系统「无线调试」开关仍是打开状态。\n")
                _state.update { it.copy(output = sb.toString(), starting = false, needPair = true) }
                return@launch
            }

            sb.append("检测到端口: $port\n\n")
            _state.update { it.copy(output = sb.toString()) }

            // #222：ADB(Shell uid 2000) 直连前先判旧 Root(uid 0) 残留；否则 Shell starter
            // 杀不掉 Root 进程，EPERM 直接 fatal(can't kill)。已 root → 改走 su 通道清除重启；
            // 无 root → 拦截引导，不再发送 Shell 启动命令。
            val rootResidual = ShizukuManager.isRootServerRunning() &&
                Prefs.execIdentity == ShizukuManager.ExecIdentity.SHELL
            if (rootResidual) {
                if (ShizukuManager.isRooted()) {
                    sb.append("检测到旧 Root 残留服务，Shell 通道无法停止；改用 Root(su) 通道清除并重启...\n\n")
                    _state.update { it.copy(output = sb.toString()) }
                    val rootOut = withContext(Dispatchers.IO) { ShizukuManager.startService(ctx) }
                    sb.append(rootOut).append('\n')
                    _state.update { it.copy(output = sb.toString()) }
                    sb.append("\nWaiting for service...\n")
                    _state.update { it.copy(output = sb.toString()) }
                    val bound = ShizukuManager.waitForBinder()
                    sb.append(if (bound) "Service started ✓\n" else "Root 通道也未把服务拉起来，请检查上方输出。\n")
                    _state.update { it.copy(output = sb.toString()) }
                    refresh(ctx, includeCount = true)
                    _state.update { it.copy(starting = false) }
                    return@launch
                }
                sb.append("检测到 Root 身份残留服务，当前 Shell 身份无权停止它。请重启手机后再以 Shell 启动，或临时授予 Root 后停止旧服务，再重启本应用服务。\n")
                _state.update { it.copy(output = sb.toString(), starting = false) }
                return@launch
            }

            val execOutput = withContext(Dispatchers.IO) {
                try {
                    // 1.1.2：这里不再预先伪造 "info: killing old process..." 之类的
                    // 预期输出。之前是先把 starter 的典型输出写进日志、再追加真实输出，
                    // 排查时无法区分"真的杀了旧进程"和"只是模板里写了这一行"。
                    sb.append("Starting with wireless adb in port $port...\n\n")
                    val apkPath = ctx.applicationInfo.sourceDir ?: "/data/app/base.apk"
                    sb.append("服务端 APK: ").append(apkPath).append('\n')
                    _state.update { it.copy(output = sb.toString()) }

                    val deferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    var connectFailed = false
                    helper.startShizukuViaAdb(
                        ctx = ctx,
                        host = "127.0.0.1",
                        port = port,
                        coroutineScope = viewModelScope,
                        onOutput = { line -> sb.append(line.trim()).append("\n"); _state.update { s -> s.copy(output = sb.toString()) } },
                        onError = { e ->
                            sb.append("error: ").append(e.message ?: "").append("\n")
                            connectFailed = true
                            _state.update { s -> s.copy(output = sb.toString()) }
                        },
                        onSuccess = { deferred.complete(true) },
                        tcpMode = moe.shizuku.privileged.api.core.Prefs.tcpMode,
                        tcpPort = moe.shizuku.privileged.api.core.Prefs.tcpPort,
                        useSu = moe.shizuku.privileged.api.core.Prefs.wirelessSu
                    )
                    kotlinx.coroutines.withTimeoutOrNull(20_000L) { deferred.await() }
                    if (connectFailed) {
                        sb.append("error: failed to connect to port $port\n")
                        // 连接失败：自动重新检测端口再试一次
                        sb.append("正在重新检测端口...\n")
                        _state.update { it.copy(output = sb.toString()) }
                        val retryPort = withContext(Dispatchers.IO) {
                            helper.detectAvailablePort(ctx, "127.0.0.1")
                        }
                        if (retryPort > 0 && retryPort != port) {
                            sb.append("检测到新端口: $retryPort，正在重试...\n\n")
                            _state.update { it.copy(output = sb.toString()) }
                            val retryDeferred = kotlinx.coroutines.CompletableDeferred<Boolean>()
                            var retryFailed = false
                            helper.startShizukuViaAdb(
                                ctx = ctx,
                                host = "127.0.0.1",
                                port = retryPort,
                                coroutineScope = viewModelScope,
                                onOutput = { line -> sb.append(line.trim()).append("\n"); _state.update { s -> s.copy(output = sb.toString()) } },
                                onError = { e ->
                                    sb.append("error: ").append(e.message ?: "").append("\n")
                                    retryFailed = true
                                    _state.update { s -> s.copy(output = sb.toString()) }
                                },
                                onSuccess = { retryDeferred.complete(true) },
                                tcpMode = moe.shizuku.privileged.api.core.Prefs.tcpMode,
                                tcpPort = moe.shizuku.privileged.api.core.Prefs.tcpPort,
                                useSu = moe.shizuku.privileged.api.core.Prefs.wirelessSu
                            )
                            kotlinx.coroutines.withTimeoutOrNull(20_000L) { retryDeferred.await() }
                            if (retryFailed) {
                                "端口 $retryPort 连接失败，无线调试可能已关闭。"
                            } else {
                                sb.append("info: lin_server started successfully\n")
                                sb.append("info: lin_starter exit with 0\n")
                                "启动命令已执行。"
                            }
                        } else {
                            "端口 $port 连接失败，无线调试端口可能已变化。"
                        }
                    } else {
                        sb.append("info: lin_server started successfully\n")
                        sb.append("info: lin_starter exit with 0\n")
                        "启动命令已执行。"
                    }
                } catch (e: Throwable) {
                    "启动失败: ${e.message ?: e.javaClass.simpleName}"
                }
            }
            sb.append(execOutput).append('\n')
            _state.update { it.copy(output = sb.toString()) }

            sb.append("\nWaiting for service...\n")
            _state.update { it.copy(output = sb.toString()) }
            val bound = moe.shizuku.privileged.api.core.ShizukuManager.waitForBinder()
            if (bound) {
                sb.append("Service started, this window will be automatically closed in 3 seconds\n")
                _state.update { it.copy(output = sb.toString()) }
            } else {
                // 1.1.2：同样不再自动跳配对页，把失败原因和下一步写在弹窗里
                sb.append("服务未就绪：端口已经连上，但服务端进程没有拉起来。\n\n")
                sb.append("如果这是第一次使用，请先完成「配对」；如果之前一直能用，可以直接点「重新启动」重试，")
                sb.append("或检查开发者选项里的「USB 调试（安全设置）」（MIUI/ColorOS 需要单独打开）。\n")
                _state.update { it.copy(output = sb.toString(), needPair = true) }
            }

            refresh(ctx, includeCount = true)
            _state.update { it.copy(starting = false) }
        }
    }

    /** Stop the Shizuku service. Same as official menu "Stop" action (Shizuku.exit()). */
    fun stop(ctx: Context) {
        // User-initiated stop must not trigger the watchdog.
        suppressWatchdogUntil = System.currentTimeMillis() + 30_000L
        // 上面的变量只在本进程有效，:guard 是独立进程读不到。跨进程再落一份标记，
        // 否则停止 30 秒后被守护用 root 通道拉回来，用户再走无线调试配对仍是 root 身份。
        ShizukuManager.setUserStopped(ctx, true)
        viewModelScope.launch(Dispatchers.IO) {
            ShizukuManager.stopService()
            delay(600)
            refresh(ctx, includeCount = false)
        }
    }

    fun dismissDialog() {
        _state.update { it.copy(dialogVisible = false, output = "", needPair = false) }
    }
}
