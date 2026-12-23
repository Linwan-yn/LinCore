package moe.shizuku.privileged.api.core

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * #247 进程级电量曲线采样器。
 *
 * 旧实现：采样协程挂在电池页 Composable 的 `LaunchedEffect(Unit)` 里，一旦切走 Tab、
 * 离开页面或应用退到后台，组合离开协程即被取消，曲线不再记点——表现为「只要
 * LinCore 不在当前页面就不计点」。
 *
 * 修复：采样上提到进程级单例，由 `Application.onCreate` 启动，与界面组合生命周期解耦；
 * 只要本进程存活（切到其他页面、退到后台），就继续按固定间隔把电量百分点追加到
 * [Prefs.batterySamples] 持久化。电池页只负责从 Prefs 回填展示，不再写盘，避免双写。
 *
 * 边界：进程被系统回收/杀死后采样随之停止，这属保活范畴，不由本采样器保证；
 * 样本按近 24h TTL 清理，持久化有宽松点数兜底，图表展示侧再做等距抽稀。
 */
object BatterySampler {
    private const val TAG = "BatterySampler"
    private const val POLL_INTERVAL_MS = 5_000L

    @Volatile private var started = false
    @Volatile private var appContext: Context? = null

    /** 进程入口启动一次；幂等。仅主进程写盘，避免 :guard 等附属进程重复追加。 */
    fun start(ctx: Context) {
        if (started) return
        if (!isMainProcess(ctx)) return
        started = true
        appContext = ctx.applicationContext
        GlobalScope.launch(Dispatchers.IO) {
            Log.d(TAG, "进程级电量采样已启动（主进程）")
            while (true) {
                runCatching { sampleOnce() }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun sampleOnce() {
        val ctx = appContext ?: return
        val (percent, charging) = readSnapshot(ctx)
        if (percent !in 0..100) return
        val cur = Prefs.batterySamples.toMutableList()
        cur.add(BatterySample(System.currentTimeMillis(), percent.toFloat(), charging))
        Prefs.batterySamples = cur
    }

    /** 读当前电量百分点与是否充电态；固件不返回电量时返回 -1。 */
    private fun readSnapshot(ctx: Context): Pair<Int, Boolean> {
        var percent = -1
        var charging = false
        runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            intent?.let {
                val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    percent = (level * 100f / scale).toInt().coerceIn(0, 100)
                }
                val status = it.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                val plugged = it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                charging = plugged != 0 ||
                    status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            }
        }
        return percent to charging
    }

    /** 当前进程是否为主进程（包名）；取不到进程名时按非主进程处理，避免附属进程重复写盘。 */
    private fun isMainProcess(ctx: Context): Boolean = try {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.runningAppProcesses?.find { it.pid == Process.myPid() }?.processName
        }
        name != null && name == ctx.packageName
    } catch (_: Throwable) {
        false
    }
}
