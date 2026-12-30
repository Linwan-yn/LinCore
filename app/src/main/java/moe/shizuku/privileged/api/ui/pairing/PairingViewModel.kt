package moe.shizuku.privileged.api.ui.pairing

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbPairingClient
import moe.shizuku.manager.adb.AdbPairingService
import moe.shizuku.manager.adb.PairingOutcome
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.privileged.api.core.DiagnosticLog
import moe.shizuku.privileged.api.core.LinAccessibilityService
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.core.PairingStage
import moe.shizuku.privileged.api.core.PairingStatus
import moe.shizuku.privileged.api.core.PairingStatusBus
import moe.shizuku.privileged.api.core.ShizukuManager
import moe.shizuku.privileged.api.util.AdbWirelessHelper
import moe.shizuku.privileged.api.util.Android17Compat
import moe.shizuku.privileged.api.util.EnvironmentUtils
import moe.shizuku.privileged.api.util.MdnsDiscovery
import moe.shizuku.privileged.api.util.MdnsOneShot
import moe.shizuku.privileged.api.util.Starter
import rikka.shizuku.Shizuku
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import kotlin.time.Duration.Companion.milliseconds

/** 配对/启动输出缓冲封顶行数（90o 性能轮：防长期使用内存无限增长）。 */
private const val OUTPUT_MAX_LINES = 500

/**
 * 连接端口等待窗口。
 * 覆盖「Raw 通道零收包自愈」的一次完整重建（6s 判定 + 2s 冷却 + 重建后 600ms 快查 ≈ 8.6s）。
 * 回环端口扫描与本等待并行，不叠加时长。
 */
private const val CONNECT_PORT_WAIT_MS = 10_000L
/** 配对端口等待窗口：配对码有时效，拿到端口必须立即配对，不能空等。 */
private const val PAIR_PORT_WAIT_MS = 5_000L
/** 配对端点发现失败后的 Raw 通道重建轮数：两轮 × 5s，比让用户关弹窗重开更省事。 */
private const val MAX_PAIR_DISCOVERY_REBUILD = 2
/** 连接失败自动重试上限：端口失效时每 2 秒打一次 TLS，超过即落失败态。 */
private const val MAX_CONNECT_RETRY = 2
/** fix42：就绪观测的轮询间隔与「连接 ADB 服务」放弃阈值（ticks × 800ms ≈ 60s）。 */
private const val READY_WATCH_TICK_MS = 800L
private const val CONNECT_GIVEUP_TICKS = 75

enum class StepStatus { PENDING, RUNNING, COMPLETED, ERROR, WARNING }

data class PairingStep(
    val title: String,
    val icon: ImageVector,
    val status: StepStatus = StepStatus.PENDING,
    val description: String = "",
    val needsUserAction: Boolean = false
)

/**
 * Wireless-debugging pairing & startup flow, migrated from LinCore `StarterViewModel`
 * (wireless branch). Steps advance automatically from real ADB / mDNS / shell output;
 * user actions (enable wireless debugging, grant notification permission, finish
 * pairing) are surfaced as [PairingStep.needsUserAction] and resumed via
 * [continueAfterSetup].
 */
class PairingViewModel(private val context: Context) : ViewModel() {

    private val _steps = MutableStateFlow<List<PairingStep>>(emptyList())
    val steps: StateFlow<List<PairingStep>> = _steps.asStateFlow()

    private val _currentStepIndex = MutableStateFlow(0)
    val currentStepIndex: StateFlow<Int> = _currentStepIndex.asStateFlow()

    private val _isCompleted = MutableStateFlow(false)
    val isCompleted: StateFlow<Boolean> = _isCompleted.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _outputLines = MutableStateFlow<List<String>>(emptyList())
    val outputLines: StateFlow<List<String>> = _outputLines.asStateFlow()

    private val _pairCode = MutableStateFlow("")
    val pairCode: StateFlow<String> = _pairCode.asStateFlow()

    /** 1.1.1：手动输入的配对端口（替代 mDNS 自动发现，不触发本地网络权限弹窗）。 */
    private val _pairingPort = MutableStateFlow("")
    val pairingPort: StateFlow<String> = _pairingPort.asStateFlow()

    /** mDNS 配对端点对应的真实局域网 IP，供 UI 与日志排障。 */
    private val _pairHost = MutableStateFlow("127.0.0.1")
    val pairHost: StateFlow<String> = _pairHost.asStateFlow()

    /** v4.14：端口自动获取状态（"正在搜索…"/"已自动获取端口: 37319"/失败提示），
     *  UI 端口框旁绿色/灰色展示——对齐玄戒/Stellar「端口自动填好、只填配对码」体验。 */
    private val _portStatus = MutableStateFlow("")
    val portStatus: StateFlow<String> = _portStatus.asStateFlow()

    /** 分层重试：是否已尝试过配对（区分「首次弹窗出现自动配对」与「失败后是否自动重试」）。 */
    private var hasPairAttempted = false

    /** 分层重试：仅端口类失败（Socket is closed 等，码是对的但端口失效）置 true——
     *  弹窗重开端口轮换时可自动重试；码错/超时保持 false，绝不自动重试。 */
    private var retryOnNewPort = false

    /** 本次握手是否由无障碍/mDNS 自动触发（区别于用户手动点按钮）。
     *  自动触发在系统配对弹窗刚渲染、会话尚未完全就绪时抢跑连接，可能被部分 ROM
     *  当成异常会话收回弹窗；自动源先延迟一个稳定窗口再握手，手动点击不延迟。 */
    private var autoTriggered = false

    /** 自动握手起步稳定窗口：给系统配对会话留出初始化时间，避免压在就绪前的窗口上。 */
    private companion object {
        // fix41：原 1_200ms 纯睡是「弹窗出现→开始输码 1~3 秒」里最大的一块固定开销。
        // 稳定窗口只需覆盖「配对会话已在监听、但 ROM 尚未 accept」这一小段，且握手
        // 失败已有端口类补试兜住，故降到 400ms；原本串行压在窗口里的
        // 「起配对前台服务」「构造 AdbKey（首次含 RSA2048 生成）」改为并行进窗。
        const val AUTO_PAIR_SETTLE_MS = 400L
        /** fix41：自动源首次握手属端口类失败时的补试间隔。 */
        const val AUTO_PAIR_FAST_RETRY_MS = 500L
    }

    private val _pairingNow = MutableStateFlow(false)
    val pairingNow: StateFlow<Boolean> = _pairingNow.asStateFlow()

    /** 配对互斥：compareAndSet 先占位再启动协程，避免"读后写"导致双发配对。 */
    private val pairingGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 连接重试计数：旧实现无上限，端口失效时每 2 秒打一次 TLS，永远不落失败态。 */
    private var connectRetryCount = 0

    private val _pairError = MutableStateFlow<String?>(null)
    val pairError: StateFlow<String?> = _pairError.asStateFlow()

    /** 阶段总线监听句柄：通知栏链路的握手阶段/结果回灌本页，保持页面与通知镜像一致。 */
    private var busStatusHandle: (() -> Unit)? = null

    private val helper = AdbWirelessHelper()
    private var detectedPort = 0

    /** 修复：暴露 ADB 连接端口给 UI（配对卡片「需要您操作」上方显示）。
     *  这是连接端口（_adb-tls-connect / service.adb.wifi.tcp.port），
     *  不是配对端口（配对端口仅弹窗期间有效，不展示给用户）。 */
    private val _connectPort = MutableStateFlow(0)
    val connectPort: StateFlow<Int> = _connectPort.asStateFlow()

    /** mDNS 连接端点对应的真实局域网 IP，供 UI 与日志排障。 */
    private val _connectHost = MutableStateFlow("127.0.0.1")
    val connectHost: StateFlow<String> = _connectHost.asStateFlow()

    private fun updateDetectedPort(port: Int) {
        detectedPort = port
        _connectPort.value = port
    }

    /** 最新连接端口：本地缓存优先，缺失时回读共享发现层快照（listener 错过首帧也不漏）。 */
    private fun latestMdnsConnectPort(): Int? =
        mdnsConnectPort.takeIf { it in 1..65535 } ?: MdnsDiscovery.connectPort.takeIf { it in 1..65535 }

    /** v4.5：mDNS 配对端口发现（官方系机制，Stellar 健壮实现移植）——
     *  端口双通道之一（无障碍抓取 + mDNS 发现互备）。
     *  v5.2：mDNS 同时发现配对端口与连接端口（_adb-tls-connect）。 */
    private var mdnsPairPort = 0

    /** v5.2：mDNS 发现的连接端口（官方机制，替代系统属性/盲扫优先）。 */
    private var mdnsConnectPort = 0

    /** mDNS 发现端点对应的真实局域网 IP（回环兜底 127.0.0.1），仅留痕/排障用。 */
    private var mdnsPairHost = "127.0.0.1"
    private var mdnsConnectHost = "127.0.0.1"

    /** mDNS 监听解绑句柄，页面销毁 / 重置时释放。 */
    private var pairListenerHandle: (() -> Unit)? = null
    private var connectListenerHandle: (() -> Unit)? = null

    /** 本页是否已占用共享 mDNS 引用计数（保证 start/stop 各一次，配平不泄漏）。 */
    private var mdnsHeld = false

    private var hasNotificationPermission: Boolean = runCatching {
        context.getSystemService(android.app.NotificationManager::class.java)
            ?.areNotificationsEnabled()
    }.getOrNull() == true

    /** Android 17+ 本地网络权限是否已授予（低版本豁免视为 true）。 */
    private var hasLocalNetworkPermission = Android17Compat.isLocalNetworkGranted(context)

    private enum class PairingPhase { NONE, ENABLE_WIRELESS, PAIRING }
    private var pairingPhase = PairingPhase.NONE

    /** 通知栏配对成功广播 → 自动继续启动流程（无需手动点「配对完成，继续」）。 */
    private val pairSuccessReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AdbPairingService.ACTION_ADB_PAIR_SUCCESS) {
                // 先收束页面失败/警告残留（与继续锁解耦），通知侧成功不被旧矛盾态掩盖。
                markPairingResolved(true, null)
                // 防重入：广播（含延迟重发）与落盘标记可能双通道触发，只执行一次
                if (autoContinueLock.compareAndSet(false, true)) {
                    addOutputLine("通知栏配对成功，自动继续启动...")
                    DiagnosticLog.append("[配对] 通知栏配对成功，自动继续启动")
                    continueAfterSetup()
                }
            }
        }
    }

    /** 自动继续防重入锁（广播重发 / 落盘标记 / 轮询兜底多通道只执行一次） */
    private val autoContinueLock = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 自动化配对广播（90ah + 1.1.1）：无障碍服务提取到系统配对弹窗的 6 位码
     *  （以及配对端口）→ 自动填入并配对。端口抓到 → 全自动「只填码/零输入」；
     *  端口未抓到 → 码已自动填入，仅需手动补端口（不再倒退到全手动抄端口）。
     *  v4.1：消费逻辑抽为 [consumePendingPairInfo]，广播与配对页主动消费共用。 */
    private val autoPairCodeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == LinAccessibilityService.ACTION_AUTO_PAIR_CODE) {
                consumePendingPairInfo()
            }
        }
    }

    /** v4.1：消费无障碍服务抓取的配对码/端口（Pre 剩余残留不依赖广播时序——
     *  配对页晚于配对弹窗打开时广播无人接收，残留码会阻塞服务再次抓取；
     *  配对页打开即主动消费，与广播路径行为一致）。
     *  auto_pair.py 时序版：配对端口由 mDNS 在弹窗出现时广播，未到时等待，不盲扫。 */
    private fun consumePendingPairInfo() {
        val code = Prefs.pendingPairCode
        if (code.length != 6 || !code.all { it.isDigit() }) return
        // 残留过期校验：超过 60 秒的旧配对码/端口视为过期，清掉不参与本轮配对，
        // 避免上一弹窗遗留的死码/死端口被当成当前配对信息自动发出握手。
        val pendingTime = Prefs.pendingPairTime
        if (pendingTime > 0 && System.currentTimeMillis() - pendingTime > 60_000L) {
            Prefs.clearPendingPair()
            DiagnosticLog.append("[配对] 残留配对信息已超 60 秒，过期丢弃")
            return
        }
        // D3：先取端口再清空——旧实现先 clearPendingPair() 再读 pendingPairPort，
        // 端口恒为空字符串，无障碍抓到的端口永远用不上。
        val port = Prefs.pendingPairPort
        Prefs.clearPendingPair()
        _pairCode.value = code
        // 全自动源抓码后先确保通知服务存活，否则上一轮收尾后监听者为空，后续阶段通知不刷新。
        ensurePairingService()
        PairingStatusBus.update(
            PairingStatus(
                PairingStage.CODE_WRITTEN,
                "自动配对进行中",
                "已自动识别 6 位配对码，正在等待配对端口发起自动配对"
            )
        )
        if (port.toIntOrNull() in 1..65535) {
            _pairingPort.value = port
            addOutputLine("检测到系统配对码 $code，自动识别配对端口 $port，自动配对...")
            DiagnosticLog.append("[配对] 自动化配对：系统配对码 $code，端口 $port")
            autoStartPairing()
            return
        }
        val mdnsPort = mdnsPairPort.takeIf { it in 1..65535 } ?: MdnsDiscovery.pairPort
        if (mdnsPort in 1..65535) {
            _pairingPort.value = mdnsPort.toString()
            addOutputLine("检测到系统配对码 $code，mDNS 发现配对端口 $mdnsPort，自动配对...")
            DiagnosticLog.append("[配对] 自动化配对：系统配对码 $code，mDNS 端口 $mdnsPort")
            autoStartPairing()
            return
        }
        // auto_pair.py 时序：配对端口由 mDNS 在弹窗出现时广播，未到时等待，不盲扫
        addOutputLine("已自动填入配对码 $code，正在等待系统配对弹窗广播配对端口...")
        _portStatus.value = "等待配对弹窗广播端口..."
        DiagnosticLog.append("[配对] 配对码已填，端口等待 mDNS（不盲扫）")
    }

    /**
     * 67 轮：轮询兜底自动继续。
     *
     * 背景：广播通道依赖 ViewModel 注册时序（后台配对/晚进入可能收不到），
     * 落盘标记只在 init 读一次（ViewModel 已存在时错过）。两种通道任一断点
     * 都会导致"配对成功后仍要手动点「配对完成，继续」"。
     *
     * 兜底：配对/开启无线调试步骤需要用户操作期间，每 2 秒检测"配对已完成"证据：
     *  ① 服务端落盘标记 pair_success（任何配对通道成功后都会写入，同进程立即可见）；
     *  ② ADB 配对状态由"未配对"翻转为"已配对"（避免"本来就配对过"误触发，
     *     重新配对场景：旧配对失效时先翻转为 false，新配对成功后再翻转 true）。
     * 命中任一证据 → 清除标记 → 带锁自动 continueAfterSetup()，无需手动点按钮。
     */
    private fun startAutoContinuePolling() {
        viewModelScope.launch {
            var lastAdbPaired: Boolean? = null
            while (true) {
                delay(2000)
                val step = _steps.value.getOrNull(_currentStepIndex.value)
                val needsPolling = pairingPhase == PairingPhase.PAIRING ||
                    pairingPhase == PairingPhase.ENABLE_WIRELESS ||
                    (step?.title == "无线调试配对" && step.needsUserAction)
                if (!needsPolling) {
                    lastAdbPaired = null
                    continue
                }
                if (autoContinueLock.get()) continue

                // 证据①：服务端配对成功落盘标记（通知中心/应用内任意通道都写入）
                val flag = runCatching {
                    context.getSharedPreferences("pair_state", Context.MODE_PRIVATE)
                        .getBoolean("pair_success", false)
                }.getOrDefault(false)

                // 证据②：ADB 配对状态翻转（false→true 才算"刚配对成功"）。
                // 90aw：探测端口扩展——mDNS 未发现端口（detectedPort==0）但开启了 TCP 自定义
                // 端口时，直接用 Prefs.tcpPort 探测，避免「系统设置配对成功后页面仍停留需要您操作」。
                val probePort = when {
                    detectedPort > 0 -> detectedPort
                    Prefs.tcpMode && Prefs.tcpPort in 1..65535 -> Prefs.tcpPort
                    else -> 0
                }
                val pairedNow = if (flag) true else (probePort > 0 && runCatching {
                    // v4.2：socket 探测移入 IO 线程，杜绝主线程阻塞导致的「应用没有响应」ANR
                    withContext(Dispatchers.IO) {
                        helper.hasAdbPermission(context, "127.0.0.1", probePort)
                    }
                }.getOrDefault(false))
                val flipped = lastAdbPaired == false && pairedNow
                lastAdbPaired = pairedNow

                if ((flag || flipped) && autoContinueLock.compareAndSet(false, true)) {
                    // 90az：不再清除 pair_success——持久配对证据保留到用户主动重新配对，
                    // 配对页后台被回收重建 / 广播错过时新实例仍能读到标记自动继续。
                    markPairingResolved(true, null)
                    addOutputLine("检测到配对已完成，自动继续启动...")
                    DiagnosticLog.append("[配对] 轮询检测到配对完成，自动继续启动")
                    continueAfterSetup()
                }
            }
        }
    }

    /**
     * 90az：配对页（重新）进入时重新评估配对状态并自动继续。
     *
     * 背景：配对成功回调可能发生在配对页后台 / Activity 被回收期间（广播错过、
     * 标记被旧实例消费、ViewModel 保留但状态未推进）——重新进入配对页时
     * 仍显示「需要我的操作」。这里在组合恢复时重新读取持久配对标记 + ADB
     * 连通性，命中即自动 continueAfterSetup（自动走检测端口→启动→回首页）。
     */
    fun reEvaluatePairedState() {
        viewModelScope.launch {
            if (_isCompleted.value || autoContinueLock.get()) return@launch
            val step = _steps.value.getOrNull(_currentStepIndex.value)
            val onPairingStep = pairingPhase == PairingPhase.PAIRING ||
                (step?.title == "无线调试配对" && step.needsUserAction)
            if (!onPairingStep) return@launch
            val pairFlag = runCatching {
                context.getSharedPreferences("pair_state", Context.MODE_PRIVATE)
                    .getBoolean("pair_success", false)
            }.getOrDefault(false)
            val port = when {
                detectedPort > 0 -> detectedPort
                Prefs.tcpMode && Prefs.tcpPort in 1..65535 -> Prefs.tcpPort
                else -> EnvironmentUtils.getAdbTcpPort()
            }
            val paired = pairFlag || (port in 1..65535 && runCatching {
                // v4.2：socket 探测移入 IO 线程，防主线程阻塞 ANR
                withContext(Dispatchers.IO) {
                    helper.hasAdbPermission(context, "127.0.0.1", port)
                }
            }.getOrDefault(false))
            if (paired && autoContinueLock.compareAndSet(false, true)) {
                addOutputLine("检测到已配对，自动继续启动...")
                DiagnosticLog.append("[配对] 页面恢复检测到已配对，自动继续启动")
                _outputLines.value = emptyList()
                _errorMessage.value = null
                pairingPhase = PairingPhase.NONE
                if (lin.Lin.pingBinder()) {
                    setSuccess()
                } else {
                    initializeSteps()
                    launch(Dispatchers.Main) {
                        // 不再在流程开跑前就把「检测配对状态」打成完成：那会让步骤顺序倒过来
                        //（后面的步骤先 Completed，第一步还在 Running），头部计数也被压回 1。
                        // 交给 startDetection 在端口检测完成后按「端口完成 → 配对状态完成」顺序标记。
                        insertNotificationStep()
                        startDetection()
                    }
                }
            }
        }
    }

    init {
        // 兼容场景：通知配对成功时配对页尚未创建（广播已错过），读取落盘标记自动继续。
        // 必须在默认 initializeSteps/startProcess 之前处理，避免与默认检测流程并发。
        // 90az：pair_success 只读不删——作为持久配对证据保留到用户主动重新配对
        //（repairPairing 清除），避免「配对页后台被回收重建 / 标记被旧实例消费」后
        // 新实例读不到标记、回退到再次弹配对「需要我的操作」。
        val pairFlag = runCatching {
            val sp = context.getSharedPreferences("pair_state", Context.MODE_PRIVATE)
            sp.getBoolean("pair_success", false)
        }.getOrDefault(false)

        // 注册通知栏配对成功广播（Android 13+ 动态注册需 RECEIVER_NOT_EXPORTED）
        val filter = IntentFilter(AdbPairingService.ACTION_ADB_PAIR_SUCCESS)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(pairSuccessReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(pairSuccessReceiver, filter)
            }
        }

        // 90ah：注册自动化配对广播（无障碍服务提取到系统配对码后触发自动配对）
        val autoPairFilter = IntentFilter(LinAccessibilityService.ACTION_AUTO_PAIR_CODE)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(autoPairCodeReceiver, autoPairFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(autoPairCodeReceiver, autoPairFilter)
            }
        }

        if (pairFlag && autoContinueLock.compareAndSet(false, true)) {
            addOutputLine("检测到已完成配对，自动继续启动...")
            DiagnosticLog.append("[配对] 检测到配对完成标记，自动继续启动")
            _outputLines.value = emptyList()
            _errorMessage.value = null
            pairingPhase = PairingPhase.NONE
            // 90az：服务已在运行（历史配对已启动过）→ 直接标记成功回首页，避免重复重启服务
            // 1.1.9.2（#300）：但「binder 活着」不等于「跑的是当前版本」。覆盖安装后旧
            // Lin_server 进程不会退出，binder 一直 ping 得通，于是这里永远直接 setSuccess，
            // 新包的代码一次都没被执行（2026-12-20 真机：10:21 / 10:39 两次装包后启动链
            // 都停在这一句，launch.log 始终是旧 PID）。漂移时按「未就绪」处理，走重启流程。
            val apkDrift = runCatching { ShizukuManager.serverApkDrift(context) }.getOrNull()
            if (apkDrift != null) {
                DiagnosticLog.append(
                    "[版本] 配对完成但服务端仍在运行旧 APK：$apkDrift，改为重启服务端"
                )
            }
            if (lin.Lin.pingBinder() && apkDrift == null) {
                setSuccess()
            } else {
                // 1.1.2（配对后进入不闪"无线调试配对"）：pair_success 已存在，
                // 直接走检测端口→ADB连接→启动流程，不要再走 continueAfterSetup 的
                // NONE 分支（它会 initializeSteps+startProcess，detectPort 失败时
                // 会插入"无线调试配对"步骤，与"已配对"事实矛盾）。
                initializeSteps()
                viewModelScope.launch(Dispatchers.Main) {
                    // 同上：配对状态由 startDetection 在端口就绪后按序标记，
                    // 避免「后一步已完成、第一步还在跑」的倒序观感。
                    insertNotificationStep()
                    startDetection()
                }
            }
        } else {
            initializeSteps()
            startProcess()
            // v4.1：配对页打开即主动消费无障碍抓取的残留码/端口（广播晚到时不再丢）
            consumePendingPairInfo()
        }
        // 轮询兜底：无论 init 走哪条分支都启动，覆盖广播/标记单点失效
        startAutoContinuePolling()

        // 订阅阶段总线：通知栏链路（RemoteInput 握手 / 服务端结果）的阶段与结果回灌本页，
        // 通知中心配对成功/失败时页面立即刷新，与页面→通知方向形成双向镜像。
        busStatusHandle = PairingStatusBus.register { status ->
            Handler(Looper.getMainLooper()).post { onBusStatus(status) }
        }
    }

    /** 总线快照回灌页面状态：只刷新可见 StateFlow，不反向写总线，避免回环。 */
    private fun onBusStatus(status: PairingStatus) {
        when (status.stage) {
            PairingStage.PAIR_ENDPOINT_FOUND -> {
                _pairHost.value = status.pairHost
                if (status.pairPort in 1..65535) _pairingPort.value = status.pairPort.toString()
                _portStatus.value = "已自动获取配对端口: ${status.pairPort}"
            }
            PairingStage.CONNECT_ENDPOINT_FOUND -> {
                _connectHost.value = status.connectHost
                if (status.connectPort in 1..65535) _connectPort.value = status.connectPort
            }
            PairingStage.CODE_CAPTURED,
            PairingStage.CODE_WRITTEN -> {
                _pairingNow.value = true
                _portStatus.value = status.text
            }
            PairingStage.CONNECTING,
            PairingStage.WORKING -> {
                _pairingNow.value = true
                _portStatus.value = status.text
            }
            PairingStage.SUCCESS -> {
                // 先收束页面上的失败/警告残留（与 continueAfterSetup 锁判断解耦），
                // 避免通知侧成功回灌后页面仍挂着「需要配对/配对中」的矛盾态。
                markPairingResolved(true, null)
                // 防重入：与 pairSuccessReceiver 同一把锁，成功继续只跑一次。
                if (autoContinueLock.compareAndSet(false, true)) {
                    addOutputLine("通知栏配对成功，自动继续启动...")
                    DiagnosticLog.append("[配对] 总线回灌：配对成功，自动继续启动")
                    continueAfterSetup()
                }
            }
            PairingStage.FAILED -> {
                markPairingResolved(false, status.text)
            }
            PairingStage.SEARCHING -> {
                _pairingNow.value = false
                _pairError.value = null
            }
        }
    }

    /**
     * 配对结果双向镜像收口：总线回灌（通知→页面）与页内握手两条链路得出同一结果时，
     * 统一回写页面步骤态与可见 StateFlow。成功收束「检测配对状态/无线调试配对」为完成，
     * 根除「配对成功仍显示检测配对状态·需要配对」；失败把配对步骤置错误并落下错误文案，
     * 不再停在配对中。只写页面态，不反向写总线，避免回环。
     */
    private fun markPairingResolved(success: Boolean, message: String?) {
        if (success) {
            _pairingNow.value = false
            _pairError.value = null
            _errorMessage.value = null
            updateStepByTitle("检测配对状态", StepStatus.COMPLETED, "已配对")
            updateStepByTitle("无线调试配对", StepStatus.COMPLETED, "配对完成")
        } else {
            _pairingNow.value = false
            _pairError.value = message?.ifBlank { null } ?: "配对失败"
            updateStepByTitle("无线调试配对", StepStatus.ERROR, message ?: "配对失败")
        }
    }

    // ---------- steps ----------

    private fun step(title: String, icon: ImageVector, desc: String) =
        PairingStep(title, icon, StepStatus.PENDING, desc)

    private fun initializeSteps() {
        // 「授权通知权限」「无线调试配对」不预置：仅当未配对时由 showPairingSteps()
        // 动态插入，避免已配对自动启动时残留"等待"步骤且按钮区空白。
        _steps.value = listOf(
            step("检测 ADB 端口", Icons.Filled.Wifi, "正在检测可用的 ADB 端口..."),
            step("检测配对状态", Icons.Filled.Key, "等待检测"),
            step("连接 ADB 服务", Icons.Filled.SettingsEthernet, "等待连接"),
            step("验证连接状态", Icons.Filled.Verified, "等待验证"),
            step("检查现有服务", Icons.Filled.Search, "等待执行"),
            step("启动服务进程", Icons.Filled.RocketLaunch, "等待执行"),
            step("等待 Binder 响应", Icons.Filled.Refresh, "等待执行"),
            step("启动完成", Icons.Filled.Check, "等待完成")
        )
        _currentStepIndex.value = 0
        // fix42：武装点从 startAdbSteps 上移到步骤初始化，覆盖「检测即直连」「配对后续跑」
        // 「首页启动进页」全部入口；watcher 自身有 RUNNING 判据，不会在空页误收口。
        armServiceReadyWatcher()
    }

    private fun updateStep(index: Int, status: StepStatus, description: String, needsUserAction: Boolean = false) {
        viewModelScope.launch {
            if (status == StepStatus.RUNNING || status == StepStatus.COMPLETED) {
                delay(300.milliseconds)
            }
            // 流程已完成（setSuccess）后，禁止迟到的 RUNNING 更新把步骤打回"进行中"、
            // 或把计数拉回旧值——成功态不允许回退。
            if (_isCompleted.value && status == StepStatus.RUNNING) return@launch
            val currentSteps = _steps.value.toMutableList()
            if (index in currentSteps.indices) {
                currentSteps[index] = currentSteps[index].copy(
                    status = status,
                    description = description,
                    needsUserAction = needsUserAction
                )
                _steps.value = currentSteps
                if (status == StepStatus.RUNNING) {
                    _currentStepIndex.value = index
                }
            }
        }
    }

    /**
     * 90ay：按标题定位步骤更新（免疫步骤插入/移位导致的索引错位）。
     * 「无线调试配对」「授权通知权限」插入列表头部后，原先按固定索引
     * （0=检测端口、1=检测配对状态）的迟到更新会打在错误的步骤上——
     * 典型现象：授权通知权限步骤显示"正在检测可用的 ADB 端口..."。
     */
    private fun updateStepByTitle(title: String, status: StepStatus, description: String, needsUserAction: Boolean = false) {
        viewModelScope.launch {
            if (status == StepStatus.RUNNING || status == StepStatus.COMPLETED) {
                delay(300.milliseconds)
            }
            if (_isCompleted.value && status == StepStatus.RUNNING) return@launch
            val currentSteps = _steps.value
            val index = currentSteps.indexOfFirst { it.title == title }
            if (index >= 0) {
                val list = currentSteps.toMutableList()
                list[index] = list[index].copy(
                    status = status,
                    description = description,
                    needsUserAction = needsUserAction
                )
                _steps.value = list
                // 修改：如果当前正在等待用户输入（如配对），后台步骤的 RUNNING 更新不应抢走 UI 焦点
                if (status == StepStatus.RUNNING) {
                    val currentFocusedStep = _steps.value.getOrNull(_currentStepIndex.value)
                    if (currentFocusedStep?.needsUserAction != true) {
                        _currentStepIndex.value = index
                    }
                }
            }
        }
    }

    private fun insertStep(afterIndex: Int, newStep: PairingStep) {
        val currentSteps = _steps.value.toMutableList()
        if (afterIndex in -1 until currentSteps.size) {
            currentSteps.add(afterIndex + 1, newStep)
            _steps.value = currentSteps
        }
    }

    private fun addOutputLine(line: String) {
        viewModelScope.launch {
            // 90o 性能轮：输出缓冲封顶（原无上限，长时间反复配对时 List 无限增长拖内存）
            val current = _outputLines.value
            _outputLines.value = (current + line).takeLast(OUTPUT_MAX_LINES)
        }
    }

    // ---------- entry ----------

    private fun startProcess() = startDetection()

    private fun setSuccess() {
        viewModelScope.launch {
            // 90au：成功时清除历史错误——之前失败残留的 errorMessage 会阻断
            // PairingScreen「成功后自动返回首页」的判定（isCompleted && errorMessage==null）。
            _errorMessage.value = null
            // fix43：成功终态必须同时收掉通知侧。
            //
            // 两种进入本函数的路径都可能是「页面已判定成功、但 AdbPairingService 里那条
            // 影子握手还挂在 WORKING」：① 独立复核观测到服务端已就绪直接收口（握手协程
            // 可能对同一端口再连而阻塞）；② watcher 收口。此时通知中心会一直停在
            // 「正在配对…」，而页面早已全绿。总线补一次 SUCCESS（让 renderStageNotification
            // 走结果态），再 stopAndCancel 把阶段通知撤掉。
            runCatching {
                PairingStatusBus.update(
                    PairingStatus(PairingStage.SUCCESS, "配对成功", "Shizuku 服务已就绪")
                )
            }
            runCatching { AdbPairingService.stopAndCancel(context) }
            // 90ba：服务就绪 → 广播通知首页状态卡立即刷新「正在运行中」（Binder
            // sticky 监听之外的双保险；无监听方时广播无害）
            runCatching {
                moe.shizuku.privileged.api.core.ShizukuManager.notifyServiceStateChanged(context)
            }
            // 原子整体更新：一次性替换全部步骤为完成态。
            // 之前用 N 个异步 updateStep 并发改同一 StateFlow，协程基于旧快照
            // 读-改-写会互相覆盖，可能丢状态/计数错位；这里整体替换一次完成。
            val current = _steps.value
            val lastIndex = current.lastIndex
            val newSteps = current.mapIndexed { index, s ->
                if (s.status != StepStatus.COMPLETED) {
                    // 成功是最高终态：WARNING（需要配对/注意）、ERROR、PENDING、RUNNING
                    // 一律收束为完成，禁止成功终态残留橙色「需要配对」或红色错误卡片。
                    // 同时清 needsUserAction：成功终态不再挂内联操作按钮。
                    s.copy(
                        status = StepStatus.COMPLETED,
                        needsUserAction = false,
                        description = if (index == lastIndex) "Shizuku 服务已成功启动" else "完成"
                    )
                } else s.copy(needsUserAction = false)
            }
            _steps.value = newSteps
            // 顶部状态同步到最后一格（"启动完成"），避免显示停留在 8/9 之类的错位计数
            _currentStepIndex.value = lastIndex.coerceAtLeast(0)
            _isCompleted.value = true
        }
    }

    private fun setError(error: Throwable, stepIndex: Int) {
        viewModelScope.launch {
            updateStep(stepIndex, StepStatus.ERROR, error.message ?: "执行失败")
            _errorMessage.value = error.message ?: "未知错误"
        }
    }

    // ---------- step 1-2: detect port & pairing status ----------

    private fun startDetection(forcePairing: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            launch(Dispatchers.Main) {
                updateStepByTitle("检测 ADB 端口", StepStatus.RUNNING, "正在检测可用的 ADB 端口...")
            }

            // 90bj：配对流程统一（撤回 90ax/90bd/90be 的「TCP 开关影响配对、配对分两种」
            // 设计——用户确认该设计有误）。无论 TCP 开关状态，启动前都统一检测无线调试
            // 端口：已配对 → 直连启动（startShizukuViaAdb 内部按 tcpMode 决定是否把 adbd
            // 切到固定端口 5555，TCP 开关只保留这个作用）；未配对 → 引导无线调试配对；
            // 端口为 0 → mDNS 兜底补检测。
            val systemPort = EnvironmentUtils.getAdbTcpPort()
            val pairFlag = runCatching {
                context.getSharedPreferences("pair_state", Context.MODE_PRIVATE)
                    .getBoolean("pair_success", false)
            }.getOrDefault(false)
            // launch119：回环验活未过时补验 mDNS 解析出的真实局域网地址——
            // 个别 ROM 把 adbd 绑在具体网卡上，回环不可达但局域网可达。
            val alreadyPaired = pairFlag || (systemPort in 1..65535 &&
                (helper.hasAdbPermission(context, "127.0.0.1", systemPort) ||
                    (mdnsConnectHost != "127.0.0.1" &&
                        helper.hasAdbPermission(context, mdnsConnectHost, systemPort))))
            if (alreadyPaired && !forcePairing) {
                if (systemPort in 1..65535) {
                    updateDetectedPort(systemPort)
                    launch(Dispatchers.Main) {
                        updateStepByTitle("检测 ADB 端口", StepStatus.COMPLETED, "端口可用: $systemPort")
                        updateStepByTitle("检测配对状态", StepStatus.COMPLETED, "已配对")
                        insertNotificationStep()
                        delay(300.milliseconds)
                        startAdbSteps()
                    }
                } else {
                    // 90bg：已配对（pair_success 标记）但系统无线调试端口为 0——
                    // 服务被停止后无线调试端口可能未就绪/读取失败，配对标记只表示
                    // adb 密钥授权过，不代表端口此刻可用。绝不能连接 127.0.0.1:0
                    // （此前直接 detectedPort=systemPort=0 → 15s 超时 → 反复失败）。
                    // 1.1.1：改用系统属性直读（service.adb.wifi.tcp.port），不再 mDNS 扫描；
                    // 读不到则引导开启无线调试/TCP 模式。
                    launch(Dispatchers.Main) {
                        updateStepByTitle("检测 ADB 端口", StepStatus.RUNNING, "正在读取可用端口...")
                        // 配对状态不在这里标完成：detectPortWithFallback 端口成功后
                        // 会按「端口完成 → 配对状态完成」顺序标记，这里提前标会倒序。
                        delay(300.milliseconds)
                        detectPortWithFallback()
                    }
                }
                return@launch
            }

            // 未配对 / 需重新配对：先检测端口（立即显示「端口可用: X」），
            // 检测完成后 detectPortWithFallback 内部会引导无线调试配对——
            // 顺序自然：检测ADB端口(完成) → 检测配对状态(需要配对) → 无线调试配对(RUNNING)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                launch(Dispatchers.Main) {
                    detectPortWithFallback(forcePairing)
                }
            } else {
                launch(Dispatchers.Main) {
                    updateStepByTitle("检测 ADB 端口", StepStatus.WARNING, "未检测到端口")
                    showEnableWirelessAdbStep()
                }
            }
        }
    }

    /**
     * 端口检测：先系统属性直读（无线调试开启即有 service.adb.tls.port，秒级返回并显示
     * 「端口可用: X」）→ mDNS 连接端口作为刷新/兜底（配对后端口可能轮换，mDNS 广播的是
     * 最新端口）。不再盲扫本机端口。未配对时检测完成后引导配对（showPairingSteps）。
     */
    private fun detectPortWithFallback(forcePairing: Boolean = false, freshlyPaired: Boolean = false) {
        viewModelScope.launch {
            updateStepByTitle("检测 ADB 端口", StepStatus.RUNNING, "正在检测可用的 ADB 端口...")
            // #229：前置端口检测阶段同样受 LNP 约束。先刷新本地网络权限；未授予时补权限步骤并记日志，
            // 避免权限被屏蔽却只报「未发现无线调试端口」、误导读成无线调试未开启。
            refreshLocalNetworkPermission()
            if (!hasLocalNetworkPermission) {
                ensureLocalNetStep(false)
                DiagnosticLog.append("[配对] 前置检测：本地网络权限未授予，mDNS 可能被 LNP 屏蔽")
            }
            // 确保 mDNS 已启动（配对+连接双服务；幂等）——属性读不到时靠它兜底
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startMdnsPairingDiscovery()
            }
            // 1. 系统属性直读：无线调试开启即有，秒级返回
            val rawSystemPort = withContext(Dispatchers.IO) { EnvironmentUtils.getAdbTcpPort() }
            val propPort = rawSystemPort.takeIf { it in 1..65535 }
            val mdnsCached = latestMdnsConnectPort()

            // launch119：每次检测独立发一轮 mDNS 查询，不再只读常驻订阅快照。
            // 先前的行为是「读 mdnsCached（常驻通道快照）」，而常驻通道一旦哑掉，
            // 快照就停在旧值或 0，重试、点「已开启，继续」、重进页面读的都是同一个死值
            // ——这正是「怎么扫都发现不了端口」的机制。一次性探测不共享任何状态。
            val probed = withContext(Dispatchers.IO) { MdnsOneShot.probeConnect(context) }
            DiagnosticLog.append(
                "[配对] 端口检测: 系统属性端口=$rawSystemPort mDNS缓存=${mdnsCached ?: "无"} " +
                    "一次性探测=${probed?.let { "${it.host}:${it.port}" } ?: "未命中"}"
            )
            if (probed != null) {
                mdnsConnectHost = probed.host
                _connectHost.value = probed.host
            }

            // 验活地址顺序：mDNS 广播出来的是设备真实局域网 IP（如 192.168.0.16），
            // 回环之所以能连是因为 adbd 绑 0.0.0.0；个别 ROM 绑具体网卡时回环不通。
            // 旧实现五处全写死 127.0.0.1，mdnsConnectHost 存了却从未用于验活，
            // 会出现「端口已经拿到了，验活却判它不可用」。
            val hosts = LinkedHashSet<String>()
            probed?.host?.takeIf { it.isNotBlank() }?.let { hosts.add(it) }
            mdnsConnectHost.takeIf { it.isNotBlank() && it != "127.0.0.1" }?.let { hosts.add(it) }
            hosts.add("127.0.0.1")

            suspend fun verifyPort(port: Int): Boolean {
                for (h in hosts) {
                    val alive = withContext(Dispatchers.IO) {
                        helper.hasAdbPermission(context, h, port, connectTimeoutMs = 1000)
                    }
                    DiagnosticLog.append("[配对] 候选端口 $h:$port ADB验活=$alive")
                    if (alive) return true
                }
                return false
            }

            // 一次性探测命中的端口排最前：它是 mDNS 当下广播的真实监听值。
            val candidates = LinkedHashSet<Int>()
            probed?.port?.let { candidates.add(it) }
            propPort?.let { candidates.add(it) }
            mdnsCached?.let { candidates.add(it) }

            var picked: Int? = null
            for (p in candidates) {
                if (verifyPort(p)) {
                    picked = p
                    break
                }
            }

            // 候选全不通或压根没有：再独立探一轮 + 回环扫描并行，再验一轮。
            if (picked == null) {
                val scanJob = async(Dispatchers.IO) { EnvironmentUtils.scanAdbPortCandidates() }
                // 第二轮探测：mDNS 应答可能刚好落在上一轮窗口之后（mdnsd 缓存应答有抖动）。
                val retry = withContext(Dispatchers.IO) { MdnsOneShot.probeConnect(context, 1200L) }
                if (retry != null) {
                    if (retry.host.isNotBlank() && hosts.add(retry.host)) {
                        DiagnosticLog.append("[配对] 二次探测新增验活地址 ${retry.host}")
                    }
                    if (candidates.add(retry.port)) {
                        DiagnosticLog.append("[配对] 二次探测命中 ${retry.host}:${retry.port}")
                    }
                }
                val scanCandidates = runCatching { scanJob.await() }.getOrDefault(emptyList())
                scanCandidates.forEach { candidates.add(it) }
                DiagnosticLog.append("[配对] 候选端口=${candidates.joinToString()}")
                for (p in candidates) {
                    if (verifyPort(p)) {
                        picked = p
                        break
                    }
                }
            }
            // 全不通时保留一个值交给外层「刚配对成功瞬时窗口」逻辑判断，不在这里直接判死。
            var connPort = picked ?: propPort ?: mdnsCached
            // 非空化：后续 if/canConnect/检测步骤引用需要非空 Int（EnvironmentUtils
            // 返回 Int（-1 无），takeIf 后为 Int?——统一转 Int? 再 ?: -1）
            val systemPort = connPort ?: -1
            if (systemPort in 1..65535) {
                // 已通过候选验活的端口直接复用结论，不再二次握手（省一次 1s 往返）。
                val canConnect = if (picked != null) true else withContext(Dispatchers.IO) {
                    verifyPort(systemPort)
                }
                DiagnosticLog.append("[配对] 连接端口 $systemPort 验活 canConnect=$canConnect")
                launch(Dispatchers.Main) {
                    updateStepByTitle("检测 ADB 端口", StepStatus.COMPLETED, "端口可用: $systemPort")
                    updateDetectedPort(systemPort)
                    if (canConnect && !forcePairing) {
                        DiagnosticLog.append("[配对] 判定已配对，进入 ADB 启动步骤")
                        updateStepByTitle("检测配对状态", StepStatus.COMPLETED, "已配对")
                        insertNotificationStep()
                        delay(300.milliseconds)
                        startAdbSteps()
                    } else if (freshlyPaired) {
                        // 1.1.7 #219：刚完成配对握手（密钥刚被 adbd 接受），connect 通道授权/端口
                        // 可能尚有瞬时生效窗口，单次验活未过不能推翻刚落盘的配对结论。不清标记、
                        // 不退回配对页，直接进启动步骤：由 helper 连接退避 + 连接重试兜底瞬断；
                        // 真死端口会在连接重试耗尽后落失败态，不会无限卡死。
                        DiagnosticLog.append("[配对] 刚配对成功，验活瞬时未过，交由启动链路重试，不清除配对标记")
                        updateStepByTitle("检测配对状态", StepStatus.COMPLETED, "已配对")
                        insertNotificationStep()
                        delay(300.milliseconds)
                        startAdbSteps()
                    } else {
                        DiagnosticLog.append("[配对] 验活未过或强制重配，转入配对步骤")
                        // 验活未过（旧密钥/端口已失效）：清掉残留已配对标记，避免下次进页
                        // 仍被判「已配对」走直连等待；forcePairing 是用户主动重配，标记已在 repairPairing 清过
                        if (!canConnect) {
                            clearStalePairFlag("端口验活未过，旧配对标记已失效")
                        }
                        updateStepByTitle("检测配对状态", StepStatus.WARNING,
                            if (forcePairing) "需要重新配对" else "需要配对")
                        delay(300.milliseconds)
                        showPairingSteps()
                    }
                }
            } else {
                // 1.1.7 #185：连接端口（_adb-tls-connect）缺失 ≠ 配对端点（_adb-tls-pairing）
                // 缺失。无线调试开启后 mDNS 两个服务广播有时序差，或配对后连接端口轮换尚未
                // 重广播；此时 pairing 端点已就绪，应直接进配对步骤，不再回退引导「开启无线调试」。
                val readyPairPort = mdnsPairPort.takeIf { it in 1..65535 }
                if (readyPairPort != null) {
                    DiagnosticLog.append("[配对] 连接端口缺失，但 pairing 端点=$mdnsPairHost:$readyPairPort 就绪，直接进入配对步骤")
                    updateStepByTitle("检测 ADB 端口", StepStatus.WARNING, "未发现连接端口，已进入配对")
                    delay(300.milliseconds)
                    showPairingSteps()
                    return@launch
                }
                // 系统属性也读不到：无线调试未开启或广播未到——引导开启，不盲扫。
                // 直连不可达时清掉残留已配对标记：标记只代表密钥曾授权，不代表当前可达，
                // 否则下次进页仍走「已配对直连」等待，反复卡在这一步。
                clearStalePairFlag("未发现可达无线调试端口，残留已配对标记失效")
                DiagnosticLog.append("[配对] 未发现连接端口；当前 pairing 端点=$mdnsPairHost:$mdnsPairPort，回退引导开启无线调试")
                updateStepByTitle("检测 ADB 端口", StepStatus.WARNING, "未发现无线调试连接端口")
                val localNetBlocked = !hasLocalNetworkPermission
                if (localNetBlocked) ensureLocalNetStep(false)
                _errorMessage.value = if (localNetBlocked)
                    "本地网络权限未授予：mDNS 无法在同一 WLAN 发现配对设备。请先在上方「授权本地网络」中允许访问本地网络；" +
                        "同时确认「开发者选项 → 无线调试」已开启并保持 WiFi 连接，授权后回到本页重试。"
                else
                    "未发现无线调试端口：请确认「开发者选项 → 无线调试」已开启并保持网络连接；" +
                        "开启后回到本页重试（App 会通过 mDNS 自动获取端口）。"
                showEnableWirelessAdbStep()
            }
        }
    }

    // ---------- user action: enable wireless debugging ----------

    private fun showEnableWirelessAdbStep() {
        pairingPhase = PairingPhase.ENABLE_WIRELESS
        val existing = _steps.value.indexOfFirst { it.title == "开启无线调试" }
        if (existing >= 0) {
            // 已存在同名步骤：只刷新状态，不重复插入（检测协程重入/并发时会叠出第二张卡片）。
            updateStep(
                existing,
                StepStatus.RUNNING,
                "请打开 设置 → 开发者选项 → 无线调试，开启后返回本页点击「继续」",
                needsUserAction = true
            )
        } else {
            insertStep(
                0,
                PairingStep(
                    title = "开启无线调试",
                    icon = Icons.Filled.WifiOff,
                    status = StepStatus.RUNNING,
                    description = "请打开 设置 → 开发者选项 → 无线调试，开启后返回本页点击「继续」",
                    needsUserAction = true
                )
            )
        }
        _currentStepIndex.value = 1
    }

    // ---------- pairing ----------

    /**
     * 已配对自动启动时也显示「授权通知权限」步骤（非阻塞）：
     * 权限已授予 → 完成；未授予 → 黄色提示，不阻断启动。
     */
    private fun insertNotificationStep() {
        if (_steps.value.any { it.title == "授权通知权限" }) return
        val hasPermission = hasNotificationPermission
        insertStep(
            1,
            PairingStep(
                title = "授权通知权限",
                icon = Icons.Filled.Notifications,
                status = if (hasPermission) StepStatus.COMPLETED else StepStatus.WARNING,
                description = if (hasPermission) "通知权限已授予" else "通知权限未授予，可稍后在系统设置中开启",
                needsUserAction = false
            )
        )
    }

    /**
     * 90ay：实时刷新通知权限状态（用户在系统设置授权/关闭后返回本页时，
     * 避免沿用 ViewModel 创建时的旧值导致「授权通知权限」状态展示滞后）。
     */
    private fun refreshNotificationPermission() {
        hasNotificationPermission = runCatching {
            context.getSystemService(android.app.NotificationManager::class.java)
                .areNotificationsEnabled()
        }.getOrDefault(false)
    }

    /** 刷新本地网络权限授予状态（低版本豁免，视为已授予）。 */
    private fun refreshLocalNetworkPermission() {
        hasLocalNetworkPermission = Android17Compat.isLocalNetworkGranted(context)
    }

    /**
     * 插入/刷新「授权本地网络」步骤——前置端口检测与配对阶段共用。
     * SDK<37 豁免不插；未授予 WARNING + 需要操作（授予按钮在 Screen 内联），授予后 COMPLETED。
     */
    private fun ensureLocalNetStep(granted: Boolean) {
        if (Build.VERSION.SDK_INT < 37) return
        val desc = if (granted) "本地网络权限已授予"
            else "Android 17 本地网络保护：需要授权本应用发现同一 WLAN 下的配对设备，" +
                "否则 mDNS 无法获取配对端口（系统会反复弹出「选择要连接的设备」）。"
        val existing = _steps.value.indexOfFirst { it.title == "授权本地网络" }
        if (existing >= 0) {
            updateStepByTitle(
                "授权本地网络",
                if (granted) StepStatus.COMPLETED else StepStatus.WARNING,
                desc,
                needsUserAction = !granted
            )
        } else {
            val portIndex = _steps.value.indexOfFirst { it.title == "检测 ADB 端口" }
            insertStep(
                if (portIndex >= 0) portIndex else -1,
                PairingStep(
                    title = "授权本地网络",
                    icon = Icons.Filled.Wifi,
                    status = if (granted) StepStatus.COMPLETED else StepStatus.WARNING,
                    description = desc,
                    needsUserAction = !granted
                )
            )
        }
    }

    private fun showPairingSteps(statusDesc: String = "需要配对") {
        pairingPhase = PairingPhase.PAIRING
        refreshNotificationPermission()
        refreshLocalNetworkPermission()
        val hasPermission = hasNotificationPermission
        val hasLocalNet = hasLocalNetworkPermission

        // 90bo：悬浮窗配对方式已删除（ROM 在系统开发者选项/无线调试页不显示悬浮窗，前台服务无效）。
        // 配对码输入方式保留两种：小窗（默认，App 内配对页）/ 通知（兜底，通知栏 RemoteInput 输入）。

        // 更新「检测配对状态」为待配对（如果存在）
        val currentSteps = _steps.value
        val statusIndex = currentSteps.indexOfFirst { it.title == "检测配对状态" }
        if (statusIndex >= 0) {
            updateStep(statusIndex, StepStatus.WARNING, statusDesc)
        }

        // 1. 先插入「授权通知权限」（最前面）
        insertStep(
            -1,
            PairingStep(
                title = "授权通知权限",
                icon = Icons.Filled.Notifications,
                status = if (hasPermission) StepStatus.COMPLETED else StepStatus.RUNNING,
                description = if (hasPermission) "通知权限已授予" else "需要通知权限，用于在通知栏输入配对码",
                needsUserAction = !hasPermission
            )
        )

        // 2. 找到「检测 ADB 端口」的当前索引，将「无线调试配对」插入到它后面——
        // 先检测端口、再配对、后检测配对状态，顺序自然顺畅
        val adbPortIndex = _steps.value.indexOfFirst { it.title == "检测 ADB 端口" }
        insertStep(
            adbPortIndex, // 插在「检测 ADB 端口」之后
            PairingStep(
                title = "无线调试配对",
                icon = Icons.Filled.QrCodeScanner,
                status = if (hasPermission && hasLocalNet) StepStatus.RUNNING else StepStatus.PENDING,
                description = "先点系统「使用配对码配对设备」让配对弹窗保持显示；" +
                    "App 正在通过 mDNS 持续监听，弹窗出现后会自动获取配对端口（无需手动抄端口）。" +
                    "配对码自动识别或手动输入后点「开始配对」。",
                needsUserAction = hasPermission && hasLocalNet
            )
        )

        // 3. Android 17+：本地网络保护（LNP）运行时权限步骤，插在「无线调试配对」之前。
        //    未授予时 mDNS / NsdManager 会被系统屏蔽（picker 反复弹出、发现挂起），先拦在这里申请，
        //    不发起会被屏蔽的空订阅；授予后由 [setLocalNetworkPermission] 补起发现。低版本豁免不插。
        ensureLocalNetStep(hasLocalNet)

        // 4. 更新当前焦点步骤索引：通知未授权 → 通知；本地网络未授权 → 本地网络；否则配对
        val notifIndex = _steps.value.indexOfFirst { it.title == "授权通知权限" }
        val localNetIndex = _steps.value.indexOfFirst { it.title == "授权本地网络" }
        val pairIndex = _steps.value.indexOfFirst { it.title == "无线调试配对" }
        _currentStepIndex.value = when {
            !hasPermission -> notifIndex
            !hasLocalNet && localNetIndex >= 0 -> localNetIndex
            else -> pairIndex
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasPermission) {
            startPairingService()
            // v4.5：同步启动 mDNS 配对端口发现（官方系机制）——与无障碍抓取双通道互备。
            // 本地网络权限未授予时不起 mDNS（会被系统屏蔽并反复拉 picker），等授权回调后补起。
            if (hasLocalNet) {
                startMdnsPairingDiscovery()
            } else {
                DiagnosticLog.append("[配对] 本地网络权限未授予，跳过 mDNS 发现，等待用户授权")
            }
        }
    }

    /** v4.5：mDNS 发现配对端口（_adb-tls-pairing）——官方系机制（Stellar/thedjchi 同款）。
     *  发现后存入 mdnsPairPort；已有配对码（手动输入）时立即自动配对。
     *  与无障碍抓取双通道互备：任一通道拿到端口+码 → 自动配对。
     *  auto_pair.py 持续监听版：超时只提示（继续等待弹窗），不再转盲扫。 */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.R)
    private fun startMdnsPairingDiscovery() {
        runCatching {
            // 双保险：Android 17+ 本地网络权限未授予时，NsdManager / mDNS 会被系统屏蔽，
            // 不发起订阅，避免被屏蔽空转并反复拉出「选择要连接的设备」picker。
            if (!Android17Compat.isLocalNetworkGranted(context)) {
                DiagnosticLog.append("[配对] mDNS 未启动：本地网络权限未授予")
                return@runCatching
            }
            // 共享发现层：全进程单一 mDNS 订阅，本页只占用引用计数一次（start/stop 配平）。
            if (!mdnsHeld) {
                MdnsDiscovery.start(context)
                mdnsHeld = true
            }
            if (pairListenerHandle == null) {
                pairListenerHandle = MdnsDiscovery.registerPairListener { (host, port) ->
                    if (port in 1..65535) {
                        mdnsPairHost = host
                        mdnsPairPort = port
                        _pairHost.value = host
                        _pairingPort.value = port.toString()
                        _portStatus.value = "已自动获取端口: $port"
                        DiagnosticLog.append("[配对] mDNS 发现配对端点 $host:$port，已回填")
                        addOutputLine("mDNS 已发现配对端口: $port")
                        ensurePairingService()
                        PairingStatusBus.update(
                            PairingStatus(
                                PairingStage.PAIR_ENDPOINT_FOUND,
                                "已找到配对服务",
                                "配对端点 $host:$port",
                                pairHost = host,
                                pairPort = port
                            )
                        )
                        // 分层重试：首次（未尝试过）→ 自动配对；端口类失败后新端口 → 自动重试；
                        // 码错/超时失败 → 不自动重试（等用户改码/重开弹窗手动触发）
                        val code = _pairCode.value
                        if (code.length == 6 && code.all { it.isDigit() } && !_pairingNow.value) {
                            if (retryOnNewPort) {
                                retryOnNewPort = false
                                addOutputLine("检测到配对端口变化，自动重试配对...")
                                DiagnosticLog.append("[配对] 端口类失败后检测到新端口，自动重试")
                                autoStartPairing()
                            } else if (!hasPairAttempted) {
                                autoStartPairing()
                            }
                        }
                    }
                }
            }
            if (connectListenerHandle == null) {
                connectListenerHandle = MdnsDiscovery.registerConnectListener { (host, port) ->
                    // v5.2：mDNS 发现连接端口（官方机制）——检测端口时优先使用
                    // 90bx：端口未变化时不重复打日志，避免 mDNS 周期回调刷屏
                    if (port in 1..65535) {
                        val changed = port != mdnsConnectPort
                        mdnsConnectHost = host
                        mdnsConnectPort = port
                        // 同步上屏 StateFlow：此前只写内存变量，配对卡片的「ADB 连接端口」读不到 mDNS 回填值
                        _connectHost.value = host
                        _connectPort.value = port
                        if (changed) {
                            DiagnosticLog.append("[配对] mDNS 发现连接端点 $host:$port")
                        }
                    }
                }
            }
        }
    }

    /** 释放共享 mDNS 引用与监听（页面重置 / 销毁调用，start/stop 配平）。 */
    private fun releaseMdnsDiscovery() {
        pairListenerHandle?.invoke(); pairListenerHandle = null
        connectListenerHandle?.invoke(); connectListenerHandle = null
        if (mdnsHeld) {
            runCatching { MdnsDiscovery.stop() }
            mdnsHeld = false
        }
    }

    fun setNotificationPermission(granted: Boolean) {
        hasNotificationPermission = granted
        if (granted) {
            val currentSteps = _steps.value
            val notificationIndex = currentSteps.indexOfFirst { it.title == "授权通知权限" }
            if (notificationIndex >= 0) {
                updateStep(notificationIndex, StepStatus.COMPLETED, "通知权限已授予")
                val pairingIndex = currentSteps.indexOfFirst { it.title == "无线调试配对" }
                if (pairingIndex >= 0) {
                    updateStep(
                        pairingIndex,
                        StepStatus.RUNNING,
                        "先点系统「使用配对码配对设备」让配对弹窗保持显示；App 正在通过 mDNS 持续监听，弹窗出现后会自动获取配对端口（无需手动抄端口）。配对码自动识别或手动输入后点「开始配对」。",
                        needsUserAction = true
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startPairingService()
            }
        } else {
            // Permission dialog denied (or never shown, e.g. on MIUI). Keep the step
            // active and tell the user to enable notifications manually.
            val currentSteps = _steps.value
            val notificationIndex = currentSteps.indexOfFirst { it.title == "授权通知权限" }
            if (notificationIndex >= 0) {
                updateStep(
                    notificationIndex,
                    StepStatus.WARNING,
                    "未获得通知权限，请在系统「通知」设置中允许本应用通知（或点击「打开通知设置」手动开启）",
                    needsUserAction = true
                )
            }
        }
    }

    /**
     * 本地网络权限运行时申请回调（Android 17+）。
     * 授予：本地网络步骤转完成，若已在配对阶段且通知权限就绪，补起服务与被拦下的 mDNS 发现；
     * 拒绝：步骤保持 WARNING 并提示手动到系统设置开启，不假装已搜到服务。
     */
    fun setLocalNetworkPermission(granted: Boolean) {
        hasLocalNetworkPermission = granted
        val currentSteps = _steps.value
        val localNetIndex = currentSteps.indexOfFirst { it.title == "授权本地网络" }
        if (granted) {
            if (localNetIndex >= 0) {
                updateStep(localNetIndex, StepStatus.COMPLETED, "本地网络权限已授予")
            }
            val pairingIndex = currentSteps.indexOfFirst { it.title == "无线调试配对" }
            if (pairingIndex >= 0 && hasNotificationPermission) {
                updateStep(
                    pairingIndex,
                    StepStatus.RUNNING,
                    "先点系统「使用配对码配对设备」让配对弹窗保持显示；App 正在通过 mDNS 持续监听，" +
                        "弹窗出现后会自动获取配对端口（无需手动抄端口）。" +
                        "配对码自动识别或手动输入后点「开始配对」。",
                    needsUserAction = true
                )
            }
            if (pairingPhase == PairingPhase.PAIRING && hasNotificationPermission &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                startPairingService()
                startMdnsPairingDiscovery()
            } else if (pairingPhase == PairingPhase.ENABLE_WIRELESS || pairingPhase == PairingPhase.NONE) {
                // #229：前置检测阶段刚授予——清错误态、重置步骤后重跑端口检测，
                // 否则前置阶段停在「未发现端口」不会自动恢复；已配对直连分支不经过此回调。
                viewModelScope.launch(Dispatchers.Main) {
                    _errorMessage.value = null
                    initializeSteps()
                    delay(300.milliseconds)
                    startProcess()
                }
            }
            DiagnosticLog.append("[配对] 本地网络权限已授予，恢复 mDNS 发现")
        } else {
            if (localNetIndex >= 0) {
                updateStep(
                    localNetIndex,
                    StepStatus.WARNING,
                    "未获得本地网络权限，mDNS 无法发现配对设备；请到系统「权限」设置中允许本应用访问本地网络",
                    needsUserAction = true
                )
            }
            DiagnosticLog.append("[配对] 本地网络权限被拒绝，mDNS 发现保持停用")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun startPairingService() {
        val intent = AdbPairingService.startIntent(context)
        try {
            context.startForegroundService(intent)
        } catch (t: Throwable) {
            // foreground service may be blocked by the system; pairing UI still works
            DiagnosticLog.append("[配对] 拉起配对通知服务失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 确保配对通知服务存活：页内全自动握手（无障碍/mDNS 源）写总线快照前调用。
     * 上一轮收尾可能已 stopSelf 通知服务，此时总线监听者为空，页面写的阶段快照
     * 没人渲染通知，表现为「全自动配对全程没有通知提示」。服务已运行时复用实例，
     * 新实例 onCreate 注册监听后立即回灌当前快照并渲染。
     */
    private fun ensurePairingService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) startPairingService()
    }

    /** Resume after the user finished the current action (enable / pair). */
    fun continueAfterSetup() {
        // 不在此处释放共享 mDNS：配对成功后连接端口可能轮换，仍需继续监听 _adb-tls-connect；
        // 引用由本页占用，在 resetState / onCleared 时经 releaseMdnsDiscovery 统一释放。
        viewModelScope.launch {
            // 1.1.2 修复（重复启动）：配对成功后的自动继续与「手动/自动启动」可能先后命中，
            // 此前无条件再走一遍启动流程，starter 会把刚拉起的 lin_server 杀掉重新拉起
            // （实测 07:51:58 起 pid 15315 → 07:52:00 killed 15315 → pid 15466，
            //  已授权的应用在重启窗口内全部掉线）。服务已在运行则直接标记完成。
            // #221：存活的若是旧 Root(uid 0) 残留而本次非 Root 通道，不能据此判成功跳过——
            // 否则首页会一直显示旧 Root 身份、新 Shell 进程永远不被拉起。落到下方启动流程处理。
            val alreadyRunning = moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()
            val rootResidual = alreadyRunning &&
                moe.shizuku.privileged.api.core.ShizukuManager.isRootServerRunning() &&
                Prefs.execIdentity == ShizukuManager.ExecIdentity.SHELL
            if (alreadyRunning && !rootResidual) {
                addOutputLine("服务已在运行，跳过重复启动")
                DiagnosticLog.append("[配对] 服务已在运行，自动继续跳过重复启动")
                setSuccess()
                return@launch
            }
            if (rootResidual) {
                DiagnosticLog.append("[配对] 命中旧 Root 残留服务，不跳过，继续走启动流程")
                addOutputLine("检测到旧 Root 身份服务仍在运行，继续尝试重启到目标身份...")
            }
            when (pairingPhase) {
                PairingPhase.ENABLE_WIRELESS -> {
                    _outputLines.value = emptyList()
                    _errorMessage.value = null
                    pairingPhase = PairingPhase.NONE
                    initializeSteps()
                    delay(300.milliseconds)
                    startProcess()
                }
                PairingPhase.PAIRING -> {
                    _outputLines.value = emptyList()
                    _errorMessage.value = null
                    // 修复：配对成功后立即停止 AdbPairingService 前台服务，
                    // 避免「已找到配对服务」通知常驻通知中心
                    runCatching { AdbPairingService.stop(context) }
                    // 不释放共享 mDNS：配对成功后连接端口可能轮换，继续监听连接服务
                    val currentSteps = _steps.value
                    val pairingIndex = currentSteps.indexOfFirst { it.title == "无线调试配对" }
                    if (pairingIndex >= 0) {
                        updateStep(pairingIndex, StepStatus.COMPLETED, "配对完成")
                    }
                    // 同步「检测配对状态」步骤（通知栏/重新配对路径可能仍显示"需要重新配对"）
                    val pairStatusIndex = currentSteps.indexOfFirst { it.title == "检测配对状态" }
                    if (pairStatusIndex >= 0) {
                        updateStep(pairStatusIndex, StepStatus.COMPLETED, "已配对")
                    }
                    // 90bj 修复：配对成功后，配对端口和连接端口是不同的端口。
                    // 配对时用的 pairing port 配对完成后就关闭了，需要重新读取连接端口。
                    // auto_pair.py 版：连接端口由 mDNS 持续监听（配对后可能轮换），
                    // detectPortWithFallback 等 mDNS 连接端口 → 系统属性兜底。
                    pairingPhase = PairingPhase.NONE
                    updateDetectedPort(0)  // 清空旧端口，重新检测
                    addOutputLine("配对成功，正在等待无线调试连接端口...")
                    delay(500)  // 等一下让系统更新端口
                    initializeSteps()
                    delay(300.milliseconds)
                    // freshlyPaired：本轮刚握手成功，验活瞬时未过不推翻配对结论、不退回配对页
                    detectPortWithFallback(freshlyPaired = true)
                }
                PairingPhase.NONE -> {
                    _outputLines.value = emptyList()
                    _errorMessage.value = null
                    initializeSteps()
                    delay(300.milliseconds)
                    startProcess()
                }
            }
        }
    }

    // ---------- in-app pairing code input ----------

    fun setPairCode(code: String) {
        // P2-1 修复：防御性过滤非数字并限长 6 位，
        // 保证配对码永远是纯数字串（杜绝跳框输入产生的空格/符号死码）
        val clean = code.filter { it.isDigit() }.take(6)
        _pairCode.value = clean
        if (clean.length == 6) {
            _pairError.value = null
            // 末尾追加模型：满 6 位自动提交配对，不再设确认按钮。
            // 配对码有时效，多一步操作就是多一次过期重来；防重入由 _pairingNow 兜底。
            if (!_pairingNow.value) {
                startPairingWithCode()
            }
        }
    }

    /**
     * Pair directly from the in-app inputs: 6-digit code (+ optional manual port).
     * auto_pair.py 时序版：端口来源 = 手动输入 > mDNS 已发现（弹窗出现时广播）；
     * 无候选端口时等待 mDNS 最多 5 秒，仍无则提示用户先点开配对弹窗，不盲扫。
     * On success the flow advances automatically to the ADB start steps.
     */
    /** 无障碍 / mDNS 端口回调自动触发的配对入口：标记自动源，握手起步走稳定延迟。 */
    private fun autoStartPairing() {
        autoTriggered = true
        startPairingWithCode()
    }

    fun startPairingWithCode() {
        val code = _pairCode.value.trim()
        if (code.length != 6 || !code.all { it.isDigit() }) {
            _pairError.value = "请输入 6 位数字配对码"
            return
        }
        // D6：互斥用 CAS 先占位再启动协程，避免"读后写"导致通知栏/页内双发配对；
        // 异常/失败一律 finally 释放，避免 _pairingNow 永久卡死。
        if (!pairingGuard.compareAndSet(false, true)) return

        _pairingNow.value = true
        _pairError.value = null

        // fix41：自动源判定在入口处固化。旧写法在 delay 块里把 autoTriggered 置 false，
        // 后面「握手发起：来源=」的埋点因此恒报「手动」，排障时看不出真实来源。
        val isAuto = autoTriggered
        autoTriggered = false
        // fix41：ADB 密钥构造（KeyStore 载入，首次配对还含 RSA2048 生成 + 证书签名）
        // 是握手前的同步重活，实测可占数百毫秒。让它与稳定窗口并行，不串在用户感知里。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                AdbKey(
                    PreferenceAdbKeyStore(context.getSharedPreferences("adb_key", Context.MODE_PRIVATE)),
                    "LinCore"
                )
            }
        }

        viewModelScope.launch {
            try {
                // 自动触发：留一小段稳定窗口让配对会话完成 accept，避免握手压在弹窗刚渲染、
                // 端口尚未就绪的窗口上被 ROM 判异常而收回弹窗；手动点击不延迟。
                // 前台服务在本窗口内并行启动，不再额外串一段。
                if (isAuto) {
                    _portStatus.value = "等待配对会话就绪…"
                    DiagnosticLog.append("[配对] 自动配对延迟 ${AUTO_PAIR_SETTLE_MS}ms 后握手，避开弹窗初始化窗口")
                    ensurePairingService()
                    delay(AUTO_PAIR_SETTLE_MS)
                } else {
                    ensurePairingService()
                }
                PairingStatusBus.update(
                    PairingStatus(PairingStage.CONNECTING, "正在发起配对", "正在连接配对服务端点")
                )
                val manualPort = _pairingPort.value.trim().toIntOrNull()
                var mdnsPort = mdnsPairPort.takeIf { it in 1..65535 } ?: MdnsDiscovery.pairPort

                // 弹窗刚出现时广播可能在途：无任何候选端口才等，拿到立即退出（D2：旧
                // return@repeat 不 break，恒定睡满 5 秒，配对码在空等里过期）。
                //
                // 【首次搜不到、取消重开才命中】的根因就在这一段：发现通道是常驻不重启的，
                // 首次订阅时若通道是哑的（组播未通 / Nsd 订阅被静默丢弃），后面会一直哑着，
                // 唯一的重建机会原是「引用归零」——也就是用户手动关掉弹窗再打开一次。
                // 现在改成程序自己动手：每等满一段就强制重建 Raw 通道，最多两轮，
                // 用户不必再关弹窗（关弹窗会换新配对码，等于白做一次）。
                if (mdnsPort !in 1..65535 && (manualPort == null || manualPort !in 1..65535)) {
                    _portStatus.value = "正在等待配对弹窗广播端口..."
                    var rebuildRound = 0
                    while (mdnsPort !in 1..65535) {
                        var waited = 0L
                        while (waited < PAIR_PORT_WAIT_MS) {
                            mdnsPort = mdnsPairPort.takeIf { it in 1..65535 } ?: MdnsDiscovery.pairPort
                            if (mdnsPort in 1..65535) break
                            delay(500)
                            waited += 500
                        }
                        if (mdnsPort in 1..65535) break
                        if (rebuildRound >= MAX_PAIR_DISCOVERY_REBUILD) break
                        rebuildRound++
                        _portStatus.value = "未收到配对广播，重建发现通道（第 $rebuildRound 次）..."
                        DiagnosticLog.append("[配对] 配对端口未命中，强制重建 Raw 通道 第 $rebuildRound 次")
                        MdnsDiscovery.forceRestartRaw("配对端口等待 ${PAIR_PORT_WAIT_MS}ms 超时")
                    }
                }
                val candidates = buildList<Int> {
                    // v5.1 构建修复：buildList 内显式 Int? 判空，避免智能转换
                    // 在 lambda 内失效导致 List<Int?> 类型不匹配
                    if (manualPort != null && manualPort in 1..65535) add(manualPort)
                    if (mdnsPort in 1..65535 && mdnsPort != manualPort) add(mdnsPort)
                }

                if (candidates.isEmpty()) {
                    _pairError.value = "尚未发现配对端口：请先在系统无线调试页点「使用配对码配对设备」，" +
                        "保持弹窗显示，App 会自动收到配对端口（无需手动抄端口），输满 6 位即自动配对。"
                    _portStatus.value = "等待配对弹窗广播端口..."
                    PairingStatusBus.update(
                        PairingStatus(PairingStage.CODE_WRITTEN, "等待配对端口", "已收到配对码，等待弹窗广播配对端口")
                    )
                    return@launch
                }

                PairingStatusBus.update(
                    PairingStatus(PairingStage.WORKING, "正在配对...", "正在向配对服务端口 ${candidates.first()} 发起配对请求")
                )
                addOutputLine("正在连接配对服务端口 ${candidates.first()} ...")
                // T3/#199 观测：握手发起时记录来源（自动/手动）、候选配对端口、连接端口就绪态、码长度，
                // 便于真机复现「进行中被退回码框」时区分是否自动源抢前 / 连接端口未就绪。不改握手时序。
                DiagnosticLog.append("[配对] 握手发起：来源=${if (isAuto) "自动" else "手动"}, 候选端口=$candidates, 连接端口=${latestMdnsConnectPort() ?: -1}, 码长度=${code.length}")
                var result = pairWithPorts(code, candidates)
                // fix41：稳定窗口从 1200ms 降到 400ms 后，「握手压早了」这一类失败由这里兜住——
                // 仅自动源、且失败属端口类（retryOnNewPort，码未被服务端消费）才同候选再试一次。
                // 码错（InvalidCode）不补试：码已失效，再发只会把真因埋掉。
                if (result != null && isAuto && retryOnNewPort) {
                    DiagnosticLog.append("[配对] 自动源首次握手未建立（$result），${AUTO_PAIR_FAST_RETRY_MS}ms 后同端口补试一次")
                    addOutputLine("首次握手未建立，补试一次…")
                    delay(AUTO_PAIR_FAST_RETRY_MS)
                    result = pairWithPorts(code, candidates)
                }

                if (result == null) {
                    addOutputLine("配对成功")
                    DiagnosticLog.append("[配对] 配对成功")
                    // 1.1.7 #203：页面链路成功同样落盘 pair_success，补 Service 通道之外的写盘缺口
                    persistPairSuccess()
                    ensurePairingService()
                    PairingStatusBus.update(
                        PairingStatus(PairingStage.SUCCESS, "配对成功", "配对成功，等待启动服务")
                    )
                    // 页面链路成功：同步收束页面步骤态，根除残留「需要配对」卡片。
                    markPairingResolved(true, null)
                    _pairCode.value = ""
                    // 分层重试状态重置：下次重新配对视为「首次」
                    hasPairAttempted = false
                    retryOnNewPort = false
                    connectRetryCount = 0
                    // 不停 AdbMdns——配对后连接端口可能轮换，继续监听
                    mdnsConnectPort = 0  // 清空旧值，等待 mDNS 重新广播
                    _portStatus.value = "配对成功，等待连接端口..."
                    continueAfterSetup()
                } else {
                    addOutputLine("错误：$result")
                    DiagnosticLog.append("[配对] $result")
                    ensurePairingService()
                    PairingStatusBus.update(
                        PairingStatus(PairingStage.FAILED, "配对失败", result ?: "配对失败")
                    )
                    markPairingResolved(false, result)
                    // 失败后整串清空：焦点仍留在隐藏输入层、键盘保持弹出，可直接敲下一组，
                    // 不必逐位退格。配对码过期重来是常态，不缓存失败输入。
                    _pairCode.value = ""
                }
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                DiagnosticLog.append("[配对] 异常 ${e::class.java.simpleName}: $msg")
                ensurePairingService()
                PairingStatusBus.update(
                    PairingStatus(PairingStage.FAILED, "配对失败", "配对异常：$msg")
                )
                markPairingResolved(false, "配对异常：$msg")
                addOutputLine("错误：配对异常 $msg")
            } finally {
                _pairingNow.value = false
                pairingGuard.set(false)
            }
        }
    }

    /**
     * 对候选端口逐个尝试 TLS+SPAKE2 配对（后台 IO）。
     * 成功返回 null 并记忆端口；配对码错误立即返回（换端口无用）；
     * 单端口超时/失败继续尝试下一个候选。
     * 分层重试（auto_pair.py 时序下的失败策略）：按异常类型决定失败后是否
     * 由「弹窗重开 + mDNS 新端口」自动重试——码错/超时不自动，端口类失败自动。
     */
    /** 1.1.7 #203：配对成功落盘标记，与 AdbPairingService.handleResult 同口径
     *  （pair_success=true + pair_success_time）。页面链路自动/手动配对成功也写盘，
     *  避免只走 ViewModel 通道时布尔键与时间戳缺失、晚进入读不到持久配对证据。 */
    private fun persistPairSuccess() {
        runCatching {
            context.getSharedPreferences("pair_state", Context.MODE_PRIVATE).edit()
                .putBoolean("pair_success", true)
                .putLong("pair_success_time", System.currentTimeMillis())
                .apply()
        }
    }

    private suspend fun pairWithPorts(code: String, ports: List<Int>): String? =
        withContext(Dispatchers.IO) {
            // D7：AdbKey 构造（KeyStore 载入 + RSA2048 生成/解密 + X509 签证书）是同步重活，
            // 必须留在 IO；旧实现构造在 withContext 外，跑在调用方主线程上。
            val key = AdbKey(
                PreferenceAdbKeyStore(context.getSharedPreferences("adb_key", Context.MODE_PRIVATE)),
                "LinCore"
            )
            val prefs = context.getSharedPreferences("pair_state", Context.MODE_PRIVATE)
            hasPairAttempted = true
            // 握手目标 IP：内存缓存优先，空白回读共享发现层快照（listener 错过首帧 /
            // 进程重建不漏 host，与端口兜底口径一致），仍缺失才退回回环。
            val pairHost = mdnsPairHost.ifBlank { MdnsDiscovery.pairHost }.ifBlank { "127.0.0.1" }
            var lastError: String? = null
            for (port in ports) {
                DiagnosticLog.append("[配对] 尝试端点 $pairHost:$port")
                val outcome = try {
                    AdbPairingClient(pairHost, port, code, key).use { it.start() }
                    prefs.edit().putInt("last_pairing_port", port).apply()
                    // v4.13：配对端口用完即销毁，不再回填输入框（避免用户误用旧端口重试）
                    _pairingPort.value = ""
                    return@withContext null
                } catch (e: Throwable) {
                    PairingOutcome.fromThrowable(e)
                }
                // 按结构化归类决定重试策略与提示文案
                retryOnNewPort = outcome.autoRetryOnNewPort
                lastError = outcome.displayMessage()
                DiagnosticLog.append("[配对] 端口 $port 失败: ${outcome.javaClass.simpleName} ${outcome.displayMessage()}")
                // 码错：换其它端口也无用，立即返回不再尝试
                if (outcome is PairingOutcome.InvalidCode) return@withContext lastError
            }
            lastError ?: "未能与配对服务建立连接"
        }

    // ---------- connect & start ----------

    /**
     * #230：进入直连启动前，清掉前置/配对阶段插入的临时步骤。
     * 刚覆盖安装或端口未就绪时，流程可能先走过「引导开启无线调试/授权本地网络/无线调试配对」
     * 分支并插卡；随后端口就绪直连成功，这些卡片若不撤回，会残留在完成时间线上，
     * 仍显示「需要您操作」与操作按钮。保留预置 8 步与非阻塞的「授权通知权限」。
     */
    private fun stripPreflightSteps() {
        val preflightTitles = setOf("开启无线调试", "授权本地网络", "无线调试配对")
        val kept = _steps.value.filterNot { it.title in preflightTitles }
        if (kept.size != _steps.value.size) {
            _steps.value = kept
        }
    }

    /**
     * 独立就绪观测（fix40）。
     *
     * 步骤状态原来只由 adb 连接回调（handleConnectSuccess）推进。一旦回调丢了
     * ——TCP 重试耗尽、端口轮换、adb 客户端提前退出——即使服务端其实已经起来了，
     * 页面也会一直停在「连接 ADB 服务：正在连接 / 连接失败」，也就是用户看到的
     * 「服务已启动，UI 还卡在连接 ADB 服务」。
     *
     * 这里挂一条与连接流程并行的轮询：只要 isRunningCompat() 为真就直接收口成成功，
     * 谁先到算谁的。只在「已经发起连接」之后武装，避免用户一进配对页、因为上个服务
     * 还活着被直接秒跳成功。
     */
    @Volatile private var readyWatchArmed = false

    /**
     * fix42 扩写：由「一次性的 180 秒轮询」改为「整个流程生命周期内常驻」的独立复核。
     *
     * 判据不再只看时间窗，而是看**页面本身的状态**：只要还有步骤处于 RUNNING，
     * 就说明 UI 认为「有事在做」，此时服务端如果其实已经就绪，就以服务端为准收口。
     * 步骤全是 PENDING（页面刚打开）时一律不动，避免秒跳成功。
     *
     * 两个方向都要有出口：
     *  - 服务已就绪 → 立刻 setSuccess()，不让 UI 停在「正在连接...」；
     *  - 服务确实没起来且「连接 ADB 服务」卡了 60 秒 → 落明确失败，
     *    不再是永久转圈（用户至少能看到一句可操作的原因并重试）。
     * 后者只在 binder 阶段尚未开始时生效，避免打断 waitForService 的合法等待。
     */
    private fun armServiceReadyWatcher() {
        if (readyWatchArmed) return
        readyWatchArmed = true
        viewModelScope.launch(Dispatchers.IO) {
            var runningTicks = 0
            while (!_isCompleted.value) {
                delay(READY_WATCH_TICK_MS)
                if (_isCompleted.value) return@launch
                val steps = _steps.value
                if (steps.none { it.status == StepStatus.RUNNING }) {
                    runningTicks = 0
                    continue
                }
                runningTicks++
                val ready = runCatching {
                    moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()
                }.getOrDefault(false)
                if (ready) {
                    addOutputLine("检测到服务端已在运行，直接收口")
                    DiagnosticLog.append("[配对] 独立复核：服务端已就绪，收口步骤（连接回调可能未返回）")
                    setSuccess()
                    return@launch
                }
                val connectStep = steps.firstOrNull { it.title == "连接 ADB 服务" }
                val binderStep = steps.firstOrNull { it.title == "等待 Binder 响应" }
                val binderStarted = binderStep != null &&
                    (binderStep.status == StepStatus.RUNNING || binderStep.status == StepStatus.COMPLETED)
                if (runningTicks >= CONNECT_GIVEUP_TICKS &&
                    connectStep?.status == StepStatus.RUNNING && !binderStarted
                ) {
                    DiagnosticLog.append("[配对] 独立复核：连接 ADB 服务 ${CONNECT_GIVEUP_TICKS * READY_WATCH_TICK_MS / 1000}s 无进展且服务端未就绪，判失败")
                    val idx = steps.indexOfFirst { it.title == "连接 ADB 服务" }
                    setError(
                        Exception("连接 ADB 服务超时：${CONNECT_GIVEUP_TICKS * READY_WATCH_TICK_MS / 1000} 秒内未建立连接，且服务端未运行。请确认系统「无线调试」仍处于开启状态后重试。"),
                        if (idx >= 0) idx else 0
                    )
                    return@launch
                }
            }
        }
    }

    private fun startAdbSteps() {
        armServiceReadyWatcher()
        stripPreflightSteps()
        val connectIndex = _steps.value.indexOfFirst { it.title == "连接 ADB 服务" }
        if (connectIndex >= 0) {
            updateStep(connectIndex, StepStatus.RUNNING, "正在连接...")
        }
        startAdbConnection("127.0.0.1", detectedPort)
    }

    private fun startAdbConnection(host: String, port: Int) {
        // v5.3：连接端口取最新值——无线调试动态端口可能在配对后轮换
        // （实测 36859→45013），锁定旧端口会 ECONNREFUSED 死循环
        val usePort = latestMdnsConnectPort() ?: port
        addOutputLine("Connecting to $host:$usePort...")
        // 保存端口到 boot_auto，供首页「启动」按钮复用
        context.getSharedPreferences("boot_auto", android.content.Context.MODE_PRIVATE)
            .edit().putInt("last_adb_port", usePort).apply()
        val tcpMode = Prefs.tcpMode
        val tcpPort = Prefs.tcpPort

        // #222：ADB(Shell uid 2000) 直连启动前先判旧 Root(uid 0) 残留。旧 Root 进程
        // Shell 无权 SIGKILL，native starter 遇 EPERM 直接 fatal(can't kill)；#221 只覆盖了
        // Binder 脚本重启（restartViaScript）路径，本直连路径此前漏判。已 root → 先经本地
        // su 通道清除残留并重启，不再把 Shell starter 喂给旧 Root 进程；无 root → 拦截引导。
        viewModelScope.launch {
            val rootResidual = ShizukuManager.isRootServerRunning() &&
                Prefs.execIdentity == ShizukuManager.ExecIdentity.SHELL
            if (rootResidual) {
                val staleRootPids = ShizukuManager.probeRootServerPids()
                val pidText = staleRootPids.joinToString(", ").ifEmpty { "未知" }
                val blockIndex = _steps.value.indexOfFirst { it.title == "连接 ADB 服务" }
                    .let { if (it >= 0) it else _currentStepIndex.value }
                if (ShizukuManager.isRooted()) {
                    addOutputLine("检测到旧 Root 残留服务 PID: $pidText，Shell 通道无权停止；已检测到 su，改用 Root(su) 通道清除并重启...")
                    DiagnosticLog.append("[ADB] #222 旧 Root 残留 pid=$pidText，改走 su 通道清除重启，不再发 Shell starter")
                    val suOut = ShizukuManager.startService(context)
                    addOutputLine(suOut)
                    val ready = ShizukuManager.waitForLinBinder(12_000) || ShizukuManager.isRunningCompat()
                    if (ready) {
                        setSuccess()
                    } else {
                        setError(Exception("经 Root 通道重启后服务 Binder 仍未就绪，请查看启动日志"), blockIndex)
                    }
                    return@launch
                }
                DiagnosticLog.append("[ADB] #130 拦截 Root 残留 pid=$pidText，未发送 Shell 启动命令")
                val blocked = "检测到上次 Root 身份残留服务（PID $pidText），当前 Shell 身份无权停止它。请重启手机后再以 Shell 启动，或临时授予 Root 后停止旧服务，再重启本应用服务。"
                _errorMessage.value = blocked
                setError(Exception(blocked), blockIndex)
                return@launch
            }

            helper.startShizukuViaAdb(
                ctx = context,
                host = host,
                port = usePort,
                coroutineScope = viewModelScope,
                onOutput = { output ->
                    addOutputLine(output)
                    handleOutput(output)
                },
                onError = { error -> handleConnectError(error) },
                onSuccess = { handleConnectSuccess() },
                tcpMode = tcpMode,
                tcpPort = tcpPort,
                useSu = Prefs.wirelessSu
            )
        }
    }

    private fun handleOutput(output: String) {
        viewModelScope.launch(Dispatchers.Main) {
            val steps = _steps.value
            val connectIndex = steps.indexOfFirst { it.title == "连接 ADB 服务" }
            val verifyIndex = steps.indexOfFirst { it.title == "验证连接状态" }
            val checkIndex = steps.indexOfFirst { it.title == "检查现有服务" }
            val startIndex = steps.indexOfFirst { it.title == "启动服务进程" }
            val binderIndex = steps.indexOfFirst { it.title == "等待 Binder 响应" }

            when {
                output.contains("检查权限: ADB") || output.contains("检查权限: Root")
                    || output.contains("info: start.sh begin") || output.contains("connected") -> {
                    if (connectIndex >= 0 && steps[connectIndex].status != StepStatus.COMPLETED) {
                        updateStep(connectIndex, StepStatus.COMPLETED, "连接成功")
                    }
                    if (verifyIndex >= 0 && steps[verifyIndex].status != StepStatus.COMPLETED) {
                        updateStep(verifyIndex, StepStatus.COMPLETED, "验证通过")
                    }
                }
                output.contains("info: attempt to copy") || output.contains("info: exec")
                    || output.contains("检查现有服务") || output.contains("未发现现有服务")
                    || output.contains("终止现有服务") -> {
                    if (connectIndex >= 0 && steps[connectIndex].status != StepStatus.COMPLETED) {
                        updateStep(connectIndex, StepStatus.COMPLETED, "连接成功")
                    }
                    if (verifyIndex >= 0 && steps[verifyIndex].status != StepStatus.COMPLETED) {
                        updateStep(verifyIndex, StepStatus.COMPLETED, "验证通过")
                    }
                    if (checkIndex >= 0 && steps[checkIndex].status != StepStatus.COMPLETED) {
                        updateStep(checkIndex, StepStatus.COMPLETED, "完成")
                    }
                    if (startIndex >= 0 && steps[startIndex].status != StepStatus.RUNNING) {
                        updateStep(startIndex, StepStatus.RUNNING, "正在启动...")
                    }
                }
                output.contains("启动服务进程") -> {
                    if (startIndex >= 0 && steps[startIndex].status != StepStatus.RUNNING) {
                        updateStep(startIndex, StepStatus.RUNNING, "正在启动...")
                    }
                }
                // v5.1：liblin.so（native 启动器）输出匹配——官方 starter.cpp 改编版
                // 输出 "info: lin_server pid is %d"（fork 出服务进程）与
                // "info: lin_starter exit with 0"（启动器正常退出）；旧匹配只认
                // start.sh 时代的 "shizuku_starter exit with 0"，v5.0 换启动器后
                // 步骤停在 PENDING 不推进（图 1 实测：三步全"等待"）。
                output.contains("lin_server pid is") -> {
                    if (startIndex >= 0 && steps[startIndex].status != StepStatus.COMPLETED) {
                        updateStep(startIndex, StepStatus.COMPLETED, "进程已创建")
                    }
                    if (binderIndex >= 0 &&
                        steps[binderIndex].status != StepStatus.RUNNING &&
                        steps[binderIndex].status != StepStatus.COMPLETED
                    ) {
                        updateStep(binderIndex, StepStatus.RUNNING, "等待响应")
                        waitForService()
                    }
                }
                output.contains("shizuku_starter exit with 0") || output.contains("lin_starter exit with 0")
                    || output.contains("lin_starter 正常退出")
                    || output.contains("正常退出（退出码 0）")
                    || output.contains("启动成功") -> {
                    if (startIndex >= 0 && steps[startIndex].status != StepStatus.COMPLETED) {
                        updateStep(startIndex, StepStatus.COMPLETED, "完成")
                    }
                    if (binderIndex >= 0 &&
                        steps[binderIndex].status != StepStatus.RUNNING &&
                        steps[binderIndex].status != StepStatus.COMPLETED
                    ) {
                        updateStep(binderIndex, StepStatus.RUNNING, "等待响应")
                        waitForService()
                    }
                }
            }

            output.lines().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("错误：")) {
                    setError(Exception(trimmed.substringAfter("错误：").trim()), _currentStepIndex.value)
                }
            }
        }
    }

    private fun handleConnectSuccess() {
        viewModelScope.launch(Dispatchers.Main) {
            connectRetryCount = 0
            val steps = _steps.value
            val connectIndex = steps.indexOfFirst { it.title == "连接 ADB 服务" }
            val verifyIndex = steps.indexOfFirst { it.title == "验证连接状态" }
            val checkIndex = steps.indexOfFirst { it.title == "检查现有服务" }
            val startIndex = steps.indexOfFirst { it.title == "启动服务进程" }
            val binderIndex = steps.indexOfFirst { it.title == "等待 Binder 响应" }

            if (connectIndex >= 0 && steps[connectIndex].status != StepStatus.COMPLETED) {
                updateStep(connectIndex, StepStatus.COMPLETED, "连接成功")
            }
            if (verifyIndex >= 0 && steps[verifyIndex].status != StepStatus.COMPLETED) {
                updateStep(verifyIndex, StepStatus.COMPLETED, "验证通过")
            }
            if (checkIndex >= 0 && steps[checkIndex].status != StepStatus.COMPLETED) {
                updateStep(checkIndex, StepStatus.COMPLETED, "完成")
            }
            if (startIndex >= 0 && steps[startIndex].status != StepStatus.COMPLETED) {
                updateStep(startIndex, StepStatus.COMPLETED, "完成")
            }
            if (binderIndex >= 0 &&
                steps[binderIndex].status != StepStatus.RUNNING &&
                steps[binderIndex].status != StepStatus.COMPLETED
            ) {
                updateStep(binderIndex, StepStatus.RUNNING, "等待响应")
                waitForService()
            }
        }
    }

    private fun handleConnectError(error: Throwable) {
        if (_isCompleted.value) return
        addOutputLine("错误：${error.message}")
        viewModelScope.launch(Dispatchers.Main) {
            // 90bj 修复：连接失败不应该标记配对步骤为错误——配对已经成功了，
            // 连接超时只是 adb 服务还没就绪或端口变化，不需要重新配对。
            // 之前的逻辑：连接失败就把"无线调试配对"标记为 ERROR，导致用户看到
            // "配对失败或已失效"，但实际上配对已经成功了，只是连接超时。
            val needsRetry = error is SSLException ||
                error is ConnectException ||
                error is SocketTimeoutException ||
                error is EOFException ||
                error is java.net.SocketException

            val connectIndex = _steps.value.indexOfFirst { it.title == "连接 ADB 服务" }
            // D8：重试上限 MAX_CONNECT_RETRY；旧实现无计数，端口失效时每 2 秒打一次 TLS，
            // 永远不落失败态。超限或拿不到新端口 → 落失败态，给用户重新配对/重试入口。
            if (needsRetry && connectRetryCount < MAX_CONNECT_RETRY) {
                connectRetryCount++
                // 连接失败：标记连接步骤为错误，提供重试，不影响配对状态
                if (connectIndex >= 0) {
                    updateStep(connectIndex, StepStatus.ERROR,
                        "连接失败：${error.message ?: "端口不可用"}，第 $connectRetryCount/$MAX_CONNECT_RETRY 次重试...")
                }
                // 不清除配对成功状态，不提示重新配对
                // 延迟 2 秒后自动重试连接（adb 服务可能需要时间就绪）
                viewModelScope.launch {
                    delay(2000)
                    if (_isCompleted.value) return@launch
                    // v5.3：重试前刷新连接端口——动态端口可能已轮换（实测
                    // 36859→45013），锁定旧端口会无限 ECONNREFUSED
                    val freshPort = latestMdnsConnectPort()
                        ?: runCatching { EnvironmentUtils.getAdbTcpPort() }
                            .getOrNull()?.takeIf { it in 1..65535 }
                        ?: detectedPort
                    if (freshPort in 1..65535) {
                        addOutputLine("正在重试连接 $freshPort...")
                        startAdbConnection("127.0.0.1", freshPort)
                    } else {
                        connectRetryCount = 0
                        setError(
                            Exception("连接端口已失效，且未发现新的无线调试端口，请重新开启无线调试或重新配对"),
                            if (connectIndex >= 0) connectIndex else _currentStepIndex.value
                        )
                    }
                }
            } else {
                connectRetryCount = 0
                setError(error, if (connectIndex >= 0) connectIndex else _currentStepIndex.value)
            }
        }
    }

    // ---------- wait for binder ----------

    private fun waitForService() {
        // 90bf：轮询改 IO 协程——此前在主线程每 500ms 同步 Binder ping（isRunningCompat）
        // + 每 1.5s requestBinderForNonProviderProcess + linServerProcessAlive 同步 exec，
        // 服务端启动瞬间高负载（模块重启/Binder 全量补发/FileObserver 风暴）时每个调用
        // 变慢，主线程被反复阻塞超过 5s → 系统弹「LinCore 应用无响应（等待/继续）」。
        // setSuccess/setError 内部自带 viewModelScope.launch 回主线程，从 IO 调用安全。
        viewModelScope.launch(Dispatchers.IO) {
            val binderIndex = _steps.value.indexOfFirst { it.title == "等待 Binder 响应" }
            var binderReceived = false
            val listener = object : Shizuku.OnBinderReceivedListener {
                override fun onBinderReceived() {
                    if (!binderReceived) {
                        binderReceived = true
                        Shizuku.removeBinderReceivedListener(this)
                        setSuccess()
                    }
                }
            }
            Shizuku.addBinderReceivedListener(listener)

            if (moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()) {
                binderReceived = true
                Shizuku.removeBinderReceivedListener(listener)
                setSuccess()
                return@launch
            }

            // 90as：服务端 app_process（Lin_server）已启动但主进程未桥接 Binder 时，
            // 只被动等监听/轮询永远等不到（Lin/Shizuku 单例仍为 null）→ 15s 必超时误报。
            // 先主动拉一次，再在轮询中周期重拉（服务端 Binder 注册是异步的，注册后再拉才成功）。
            runCatching {
                lin.LinProvider.requestBinderForNonProviderProcess(context)
            }

            val maxWaitTime = 45_000L
            val checkInterval = 500L
            var elapsed = 0L
            var lastPullAt = 0L
            while (elapsed < maxWaitTime && !binderReceived) {
                delay(checkInterval.milliseconds)
                elapsed += checkInterval

                if (!binderReceived && moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()) {
                    binderReceived = true
                    Shizuku.removeBinderReceivedListener(listener)
                    setSuccess()
                    return@launch
                }

                if (hasErrorInOutput()) {
                    Shizuku.removeBinderReceivedListener(listener)
                    setError(Exception(getLastErrorMessage()), if (binderIndex >= 0) binderIndex else _currentStepIndex.value)
                    return@launch
                }

                // 周期主动拉取：服务端 Binder 注册完成后下一次拉取立即桥接成功
                if (elapsed - lastPullAt >= 1500) {
                    lastPullAt = elapsed
                    runCatching {
                        lin.LinProvider.requestBinderForNonProviderProcess(context)
                    }
                }
            }

            if (!binderReceived) {
                // 90ba：服务进程已存在但 Binder 未桥接（典型：provider 进程被系统
                // 杀掉重建后 Binder 丢失）→ 不立即报超时：再给 15 秒等服务端
                // Binder 心跳重发（LinService.startBinderResendLoop 每 15s 一次）
                // + 主动拉取，仍失败才报错并给出可操作提示。
                if (linServerProcessAlive()) {
                    val graceDeadline = System.currentTimeMillis() + 15_000L
                    while (System.currentTimeMillis() < graceDeadline && !binderReceived) {
                        delay(checkInterval.milliseconds)
                        if (!binderReceived && moe.shizuku.privileged.api.core.ShizukuManager.isRunningCompat()) {
                            binderReceived = true
                            break
                        }
                        runCatching {
                            lin.LinProvider.requestBinderForNonProviderProcess(context)
                        }
                    }
                }
                if (!binderReceived) {
                    Shizuku.removeBinderReceivedListener(listener)
                    val msg = if (linServerProcessAlive()) {
                        "服务进程已运行但 Binder 桥接暂未就绪，请重试或稍后再试（无需重新配对）"
                    } else {
                        "等待服务启动超时"
                    }
                    setError(Exception(msg), if (binderIndex >= 0) binderIndex else _currentStepIndex.value)
                } else {
                    Shizuku.removeBinderReceivedListener(listener)
                    setSuccess()
                }
            }
        }
    }

    /** 90ba：检测 Lin_server 服务进程是否存活（进程在但 Binder 未桥接的判据）。 */
    private fun linServerProcessAlive(): Boolean = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "pidof Lin_server 2>/dev/null || echo ''"))
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        out.isNotEmpty()
    }.getOrDefault(false)

    private fun hasErrorInOutput(): Boolean = _outputLines.value.any {
        it.contains("错误：") || it.contains("Error:") ||
            it.contains("Exception") || it.contains("FATAL") || it.contains("fatal:")
    }

    private fun getLastErrorMessage(): String {
        val errorLines = _outputLines.value.filter {
            it.contains("错误：") || it.contains("Error:")
        }
        return if (errorLines.isNotEmpty()) {
            errorLines.last()
                .substringAfter("错误：")
                .substringAfter("Error:")
                .trim()
        } else {
            "启动失败，请查看日志"
        }
    }

    fun retry() {
        viewModelScope.launch {
            // D5：重试必须复位自续锁、阶段与尝试标记，否则配对成功后不再自动继续
            // （旧实现只清 UI，autoContinueLock/hasPairAttempted/retryOnNewPort 残留）。
            _outputLines.value = emptyList()
            _errorMessage.value = null
            _isCompleted.value = false
            autoContinueLock.set(false)
            pairingGuard.set(false)
            pairingPhase = PairingPhase.NONE
            hasPairAttempted = false
            retryOnNewPort = false
            connectRetryCount = 0
            initializeSteps()
            delay(500.milliseconds)
            startProcess()
        }
    }

    // ---------- re-pair / re-start after success ----------

    /** 重置配对/启动全状态（供「重新配对」「重新启动」复用）。 */
    private fun resetState() {
        updateDetectedPort(0)
        // 1.1.2（重新配对失效修复）：mDNS 发现必须一起重置。
        // 之前只清 UI 状态，发现实例还活着，重新配对时不会重新订阅，
        // 表现为「重新配对后不再自动搜索配对服务」；mdnsPairPort 同样会残留，
        // 于是先拿上一次的旧端口去配对（日志里连续 40787 / 43857 / 33273 三次尝试）。
        releaseMdnsDiscovery()
        mdnsPairPort = 0
        // D4：连接端口快照与自续锁/重试标记必须一起复位——旧实现只清 UI 状态，
        // 第一次配对成功后 autoContinueLock=true、mdnsConnectPort 残留，第二次配对成功
        // 三条自续通道全被 CAS 短路，必须杀进程才能继续。
        mdnsConnectPort = 0
        // host 与端口同源复位：否则端口已清、旧局域网 IP 残留，下一轮握手可能打到旧地址。
        mdnsPairHost = "127.0.0.1"
        mdnsConnectHost = "127.0.0.1"
        autoContinueLock.set(false)
        pairingGuard.set(false)
        hasPairAttempted = false
        retryOnNewPort = false
        connectRetryCount = 0
        // 配对成功时 AdbPairingService 会被 stop（通知撤掉），重新配对要重新拉起来，
        // 否则通知栏收配对码这条通道再也不会出现。
        runCatching { AdbPairingService.stop(context) }
        pairingPhase = PairingPhase.NONE
        _steps.value = emptyList()
        _outputLines.value = emptyList()
        _pairError.value = null
        _pairCode.value = ""
        _pairingPort.value = ""
        _portStatus.value = ""
        _pairingNow.value = false
        // 阶段总线复位：重新配对时清掉上一轮成功/失败残留，通知回到搜索态。
        PairingStatusBus.update(
            PairingStatus(PairingStage.SEARCHING, "正在搜索配对服务", "")
        )
        _errorMessage.value = null
        _isCompleted.value = false
        _currentStepIndex.value = 0
        // fix42：就绪复核 job 在收口/判超时后会退出，重置流程时重新武装，
        // 否则「重试 / 重新启动」这一轮不再有独立复核，又退回只靠回调推进。
        readyWatchArmed = false
    }

    /** 服务已启动后重新执行完整启动流程（重新检测 → 连接 → 启动）。 */
    fun restartService() {
        viewModelScope.launch {
            resetState()
            initializeSteps()
            delay(300.milliseconds)
            startProcess()
        }
    }

    /** 90bc：「重新启动」改为直接执行 start.sh（先启后停，重启服务端进程），
     *  输出实时流入启动日志区；完成后刷新服务状态并广播 UI 联动。 */
    fun restartViaScript() {
        viewModelScope.launch {
            _errorMessage.value = null
            _outputLines.value = emptyList()
            _isCompleted.value = false
            // 90bc+：重新启动只跑脚本，用与脚本实际步骤一致的三步展示。
            // 之前不重置步骤，会沿用上一次无线调试流程残留的 9 个绿色步骤，
            // 出现「9/9 全部完成 + 启动失败」或「9/9 + 脚本执行超时」的自相矛盾界面。
            val localSteps = mutableListOf(
                step("执行启动脚本", Icons.Filled.RocketLaunch, "正在重启服务端进程..."),
                step("等待 Binder 响应", Icons.Filled.Refresh, "等待服务端就绪"),
                step("启动完成", Icons.Filled.Check, "等待完成")
            )
            localSteps[0] = localSteps[0].copy(status = StepStatus.RUNNING)
            _steps.value = localSteps
            _currentStepIndex.value = 0

            addOutputLine("执行启动脚本（先启后停，重启服务端进程）...")

            // #130/#221：旧服务若以 Root(uid 0) 残留，而本次不以 Root 通道重启，Shell(2000) 身份
            // 无权 SIGKILL 它；直接走 native starter 只会在底层吐英文 fatal(exit 9 / EPERM)，
            // 经旧 Root Binder 下发 Shell 包装命令也会被 wrapForIdentity 拒绝（262 文案）。
            // 主判据读 Binder 上报 uid（isRootServerRunning，比 ps 列解析可靠）；probe 仅补 PID 展示。
            val rootResidual = ShizukuManager.isRootServerRunning() &&
                Prefs.execIdentity == ShizukuManager.ExecIdentity.SHELL
            val rooted = ShizukuManager.isRooted()
            val staleRootPids = if (rootResidual) ShizukuManager.probeRootServerPids() else emptyList()

            // 旧 Root 残留且无 su：Shell 身份无权停止，拦截并指引。
            if (rootResidual && !rooted) {
                val pidText = staleRootPids.joinToString(", ").ifEmpty { "未知" }
                addOutputLine("检测到 Root 身份残留服务 PID: $pidText")
                val blockedSteps = _steps.value.toMutableList()
                if (blockedSteps.size >= 1) blockedSteps[0] = blockedSteps[0].copy(status = StepStatus.ERROR, description = "存在 Root 残留服务")
                if (blockedSteps.size >= 2) blockedSteps[1] = blockedSteps[1].copy(status = StepStatus.ERROR, description = "Shell 身份无法停止")
                if (blockedSteps.size >= 3) blockedSteps[2] = blockedSteps[2].copy(status = StepStatus.ERROR, description = "需重启设备或临时授 Root")
                _steps.value = blockedSteps
                _errorMessage.value = "检测到上次 Root 身份残留服务（PID $pidText），当前 Shell 身份无权停止它。请重启手机后再以 Shell 启动，或临时授予 Root 后停止旧服务，再重启本应用服务。"
                DiagnosticLog.append("[重启] #130 拦截 Root 残留 pid=$pidText，未执行启动命令")
                return@launch
            }

            // #234：有 su 一律走独立 su 通道。旧 Binder 通道在旧 Lin_server 进程内 fork sh→starter，
            // starter SIGKILL 旧服务端（父进程/进程组）后，执行上下文与 stdout 通道随旧进程一并销毁，
            // 新 app_process 无法可靠 detach 注册 Binder（表现为脚本退出码 0 但 12s 内 Binder 未就绪）；
            // su 会话独立于旧进程树，先启后停不被连坐。降权对齐旧服务端实际身份，避免 Shell 服务被拉成 Root。
            if (rooted) {
                if (rootResidual) {
                    val pidText = staleRootPids.joinToString(", ").ifEmpty { "未知" }
                    addOutputLine("检测到旧 Root 残留服务 PID: $pidText，Shell 通道无权停止；已检测到 su，改用 Root(su) 通道清除并重启...")
                    DiagnosticLog.append("[重启] #221 旧 Root 残留 pid=$pidText，改走 su 通道清除重启")
                } else {
                    addOutputLine("已检测到 su，自重启走独立 Root 通道，避免旧进程树被杀连坐...")
                }
                val suOut = ShizukuManager.startService(
                    context,
                    downgradeToShell = ShizukuManager.serverIdentity() == ShizukuManager.ExecIdentity.SHELL
                )
                addOutputLine(suOut)
                val ready = ShizukuManager.waitForLinBinder(12_000) || ShizukuManager.isRunningCompat()
                if (ready) {
                    setSuccess()
                } else {
                    val failIndex = _steps.value.indexOfFirst { it.title == "等待 Binder 响应" }
                        .let { if (it >= 0) it else _currentStepIndex.value }
                    setError(Exception("经 Root 通道重启后服务 Binder 仍未就绪，请查看启动日志"), failIndex)
                }
                return@launch
            }

            // 无 su：退回旧 Binder 脚本通道尽力执行（受 EPERM/进程树限制，由结果判据兜底）。

            val cmd = Starter.getSdcardCommand(context)
            val scriptOutput = StringBuilder()
            // #231：自重启脚本是经当前存活服务端 Binder 下发替换自身进程，必须跟随服务端
            // 实际身份执行（Root 服务→ROOT，Shell 服务→SHELL），不能套用「命令执行身份」偏好。
            // 偏好选 Root 而服务端跑在 Shell 时，按 Root 包装会被 wrapForIdentity 拒绝，
            // 脚本根本没执行就判 Binder 等待失败。
            val result = ShizukuManager.runCommandStreamingEx(
                cmd,
                identity = ShizukuManager.serverIdentity(),
                onLine = { line, isErr ->
                    scriptOutput.appendLine(line)
                    addOutputLine(if (isErr) "[错误] $line" else line)
                },
                timeoutMs = 45_000
            )
            if (!result.finished) {
                // 45 秒没有新输出不等于失败：脚本可能正在等旧进程退出/新进程 fork，
                // 服务端是否可用由下面的 Binder 探测说了算，这里只作提示。
                addOutputLine("脚本 45 秒无新输出，继续等待服务端 Binder 就绪...")
            } else {
                addOutputLine("脚本执行完成（退出码 ${result.exitCode ?: 0}）")
            }
            runCatching { ShizukuManager.notifyServiceStateChanged(context) }

            val outText = scriptOutput.toString()
            // #128：本次重启是否成功以「脚本退出码 + 输出失败标志」为准；旧服务仍存活
            // 只能说明服务未中断，不能把本次未拉起新进程判成成功（此前 exit 127/1 仍被
            // isRunningCompat() 兜底成全绿，与日志红字失败自相矛盾）。
            val failedByExitCode = result.finished && result.exitCode != null && result.exitCode != 0
            val failedByOutput = listOf(
                "启动失败", "START-FAILED", "Permission denied", "权限不足",
                "SELinux", "fatal:", "错误："
            ).any { outText.contains(it) }
            val scriptFailed = failedByExitCode || failedByOutput
            // #130：native starter 杀不掉旧 root 服务时退 exit 9(EXIT_FATAL_KILL)，回显 can't kill / EPERM。
            val killBlocked = result.exitCode == 9 ||
                outText.contains("can't kill", ignoreCase = true) ||
                outText.contains("EPERM", ignoreCase = true)

            val currentSteps = _steps.value.toMutableList()
            if (currentSteps.size >= 2) {
                currentSteps[0] = currentSteps[0].copy(status = StepStatus.COMPLETED, description = "完成")
                currentSteps[1] = currentSteps[1].copy(status = StepStatus.RUNNING, description = "等待响应")
                _steps.value = currentSteps
            }

            if (scriptFailed) {
                // 脚本明确失败：不被旧服务存活兜底成全绿，置错误态并保留现场日志。
                val stepsNow = _steps.value.toMutableList()
                if (stepsNow.size >= 2) {
                    stepsNow[1] = stepsNow[1].copy(status = StepStatus.ERROR, description = "本次启动未成功")
                }
                if (stepsNow.size >= 3) {
                    stepsNow[2] = stepsNow[2].copy(status = StepStatus.ERROR, description = "启动未完成")
                }
                _steps.value = stepsNow
                val lastLine = outText.trim().lines().lastOrNull { it.isNotBlank() }
                    ?: "脚本退出码 ${result.exitCode ?: "未知"}"
                if (killBlocked) {
                    _errorMessage.value = "旧服务以 Root 身份运行，当前 Shell 身份无法停止它（kill 被 EPERM 拒绝）。请重启手机后再以 Shell 启动，或临时授予 Root 后停止旧服务，再重启本应用服务。"
                    DiagnosticLog.append("[重启] #130 kill 被拒 exit=${result.exitCode}, out=${lastLine.take(120)}")
                } else {
                    _errorMessage.value = "本次启动未确认拉起新服务进程（${lastLine.take(120)}）；旧服务若仍在则未受影响，请查看启动日志"
                    DiagnosticLog.append("[重启] 脚本失败 exit=${result.exitCode}, reason=${lastLine.take(120)}")
                }
                return@launch
            }

            // 脚本只验证「进程出现过」，而 Lin_server 的 binder 是 app_process 起 JVM
            // 之后才 publish 的（实测 1~8 秒）。脚本退出码 0 时立刻 isRunningCompat()
            // 必然拿到 false，之前就是这样误报「服务未就绪」。
            val ready = ShizukuManager.waitForLinBinder(12_000) || ShizukuManager.isRunningCompat()
            if (ready) {
                setSuccess()
            } else {
                val stepsNow = _steps.value.toMutableList()
                if (stepsNow.size >= 2) {
                    stepsNow[1] = stepsNow[1].copy(status = StepStatus.ERROR, description = "Binder 未就绪")
                    _steps.value = stepsNow
                }
                _errorMessage.value = "服务脚本已执行，但服务端 Binder 12 秒内未就绪，请查看启动日志"
            }
        }
    }

    /**
     * 清除本地残留的配对成功标记。标记只代表密钥曾授权过，不代表当前端口/实例可达；
     * 旧授权或端口失效后若不清，下次进页仍会被判「已配对」走直连等待，反复卡住。
     */
    private fun clearStalePairFlag(reason: String) {
        runCatching {
            context.getSharedPreferences("pair_state", Context.MODE_PRIVATE)
                .edit()
                .remove("pair_success")
                .remove("pair_success_time")
                .remove("last_pairing_port")
                .apply()
        }
        DiagnosticLog.append("[配对] $reason，已清除残留 pair_success 标记")
    }

    /** 服务已启动后重新配对（强制走配对流程，适用于换设备/换电脑/配对失效）。 */
    fun repairPairing() {
        viewModelScope.launch {
            // 用户主动重新配对时清除持久配对标记（配对证据以最新配对结果为准）
            clearStalePairFlag("用户主动重新配对")
            resetState()
            initializeSteps()
            delay(300.milliseconds)
            startDetection(forcePairing = true)
        }
    }

    override fun onCleared() {
        super.onCleared()
        runCatching { context.unregisterReceiver(pairSuccessReceiver) }
        runCatching { context.unregisterReceiver(autoPairCodeReceiver) }
        busStatusHandle?.invoke(); busStatusHandle = null
        // v4.5：配对页销毁 → 释放共享 mDNS 发现引用（防泄漏）
        releaseMdnsDiscovery()
        // 修复：配对页销毁时停止 AdbPairingService 前台服务，
        // 避免「已找到配对服务」通知常驻通知中心
        runCatching { AdbPairingService.stop(context) }
    }
}
