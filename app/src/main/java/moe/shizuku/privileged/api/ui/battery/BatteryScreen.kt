package moe.shizuku.privileged.api.ui.battery

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ShowChart
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Calendar
import moe.shizuku.privileged.api.core.AppTriggerService
import moe.shizuku.privileged.api.core.BatterySample
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.ui.apps.AppsScreen
import moe.shizuku.privileged.api.ui.widget.GlassCard

/**
 * 电池页宿主：顶栏双子 Tab。
 *  - 电量概览：电量/充电状态/运行时长/温度、本机采样电量曲线、今日应用使用时长排行；
 *  - 优化管理：电池优化白名单全应用管理（[AppsScreen]，特权通道读写，原样嵌入）。
 */
@Composable
fun BatteryScreen() {
    // 与模块页 modulesTab 同一套口径：回到上次停留的 Tab，切页/重进应用都保留。
    // 指定入口不再走参数——设置页「电池优化管理」改为进入前写 Prefs.batteryTab = 1。
    // 原因：底部导航「电池」和设置页入口共用 NavTarget.APPS，从 pages 侧传 initialTab
    // 无法区分来源，只能写死一个值，记忆就永远失效了。
    var tab by remember { mutableIntStateOf(Prefs.batteryTab.coerceIn(0, 1)) }
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        // 顶栏分段胶囊 Tab（与模块页同一套口径：浅色轨道 + 选中主题色胶囊）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            SegmentTab(Modifier.weight(1f), "电量概览", tab == 0) { tab = 0; Prefs.batteryTab = 0 }
            SegmentTab(Modifier.weight(1f), "优化管理", tab == 1) { tab = 1; Prefs.batteryTab = 1 }
        }

        Spacer(modifier = Modifier.height(14.dp))

        when (tab) {
            0 -> BatteryOverviewTab(scrollState)
            else -> AppsScreen()
        }
    }
}

// ===================== 电量概览 =====================

/** 本机可读到的电池快照。 */
private data class BatteryInfo(
    val percent: Int,
    val status: Int,
    val plugged: Int,
    val temperatureC: Float?
)

/** 应用使用时长排行行（按前台使用时长，非系统耗电百分比——后者不对外开放）。 */
private data class UsageRow(val label: String, val pkg: String, val fgMs: Long, val icon: Drawable?)

private const val POLL_INTERVAL_MS = 5_000L
/** 图表绘制点数上限：长跨度样本先等距抽稀到该量级，保证折线平滑、不糊不卡；不影响持久化与时间跨度。 */
private const val DRAW_SAMPLE_LIMIT = 420
/** 颜色分段的最短点数：短于一格的色段并入前段，消除单点宽橘色闪段造成的视觉毛刺。 */
private const val MIN_SEG_POINTS = 2

/** 充电强调亮绿；放电沿用主题主色蓝；高耗电真橘黄。 */
private val ChargeGreen = Color(0xFF34C759)
private val DrainBlue = Color(0xFFA8C7FA)
private val HighDrainOrange = Color(0xFFFF9800)

/** 单采样窗口（5s）电量降幅达到该百分点即判为高耗电段。 */
private const val HIGH_DRAIN_DROP = 2f

private fun isCharging(info: BatteryInfo): Boolean =
    info.status == BatteryManager.BATTERY_STATUS_CHARGING ||
        info.status == BatteryManager.BATTERY_STATUS_FULL

@Composable
private fun BatteryOverviewTab(scrollState: androidx.compose.foundation.ScrollState) {
    val ctx = LocalContext.current
    var info by remember { mutableStateOf(readBattery(ctx)) }
    // 采样点持久化到 Prefs：切走页面 / 重进应用后历史曲线不丢，进入即回填续画。
    // #247 写盘由进程级 BatterySampler 负责（切页/后台进程存活仍记点）；本页只回填展示，不重复写盘。
    val samples = remember { mutableStateListOf<BatterySample>().apply { addAll(Prefs.batterySamples) } }
    var uptimeMs by remember { mutableStateOf(SystemClock.elapsedRealtime()) }

    // 前台可见期间轻量轮询：刷新快照与曲线展示；采样追加不依赖本协程，离开组合不影响后台记点。
    LaunchedEffect(Unit) {
        while (true) {
            info = readBattery(ctx)
            uptimeMs = SystemClock.elapsedRealtime()
            val stored = Prefs.batterySamples
            samples.clear()
            samples.addAll(stored)
            delay(POLL_INTERVAL_MS)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(bottom = 72.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())
    ) {
        // 大卡片：剩余电量 + 充电状态
        val charging = isCharging(info)
        val accent = if (charging) ChargeGreen else DrainBlue
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            "${info.percent}",
                            fontSize = 40.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "%",
                            fontSize = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (charging) {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier
                                    .size(18.dp)
                                    .padding(end = 6.dp)
                            )
                        }
                        Text(
                            statusText(info),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = accent
                        )
                    }
                    Text(
                        if (info.plugged != 0) "已接电源 · 剩余电量 ${info.percent}%"
                        else "未接电源 · 剩余电量 ${info.percent}%",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = if (charging) Icons.Filled.BatteryChargingFull else Icons.Filled.BatteryFull,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(40.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // 三小格：充电状态 / 运行时长 / 温度
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MiniStat(
                modifier = Modifier.weight(1f),
                title = "充电状态",
                value = statusText(info)
            )
            MiniStat(
                modifier = Modifier.weight(1f),
                title = "运行时长",
                value = formatElapsed(uptimeMs)
            )
            MiniStat(
                modifier = Modifier.weight(1f),
                title = "温度",
                value = info.temperatureC?.let { "%.1f℃".format(it) } ?: "—"
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // 电量曲线：进程级采样记录（切页/后台进程存活仍记点）
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.ShowChart,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(18.dp)
                        .padding(end = 8.dp)
                )
                Text("使用时长（电量曲线）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            Spacer(modifier = Modifier.height(10.dp))
            BatteryCurveChart(samples)
            Spacer(modifier = Modifier.height(8.dp))
            // 图例：蓝=耗电，橘黄=高耗电，绿=充电；圆点/文字本色常显，当前状态实心高亮
            val highDrain = isHighDrain(samples)
            Row(verticalAlignment = Alignment.CenterVertically) {
                LegendDot(DrainBlue, active = !charging && !highDrain)
                Spacer(Modifier.width(6.dp))
                Text("耗电", fontSize = 12.sp, color = DrainBlue)
                Spacer(Modifier.width(16.dp))
                LegendDot(HighDrainOrange, active = !charging && highDrain)
                Spacer(Modifier.width(6.dp))
                Text("高耗电", fontSize = 12.sp, color = HighDrainOrange)
                Spacer(Modifier.width(16.dp))
                LegendDot(ChargeGreen, active = charging)
                Spacer(Modifier.width(6.dp))
                Text("充电", fontSize = 12.sp, color = ChargeGreen)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "固件不返回历史电量曲线；应用运行期间每 5 秒采样一次（切到其他页面或退到后台仍记点），近 24 小时样本跨页面 / 重启保留，超过 24 小时自动清理。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 16.sp
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        UsageRankingCard(ctx)
    }
}

@Composable
private fun MiniStat(modifier: Modifier = Modifier, title: String, value: String) {
    GlassCard(modifier = modifier) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                value,
                fontSize = if (value.length >= 8) 13.sp else 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

/** 应用使用时长排行：需「使用情况访问权限」；未授权给引导入口，不伪造耗电占比。 */
@Composable
private fun UsageRankingCard(ctx: Context) {
    val hasUsage = AppTriggerService.hasUsageAccess(ctx)
    var rows by remember { mutableStateOf<List<UsageRow>>(emptyList()) }

    LaunchedEffect(hasUsage) {
        rows = if (hasUsage) withContext(Dispatchers.Default) { loadUsageRows(ctx) } else emptyList()
    }

    GlassCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("应用使用时长（今日）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            Text(
                "按前台时长排序",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(10.dp))

        if (!hasUsage) {
            Text(
                "需要「使用情况访问权限」才能统计各应用使用时长；系统级耗电占比不对外开放。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            androidx.compose.material3.OutlinedButton(
                onClick = {
                    runCatching { ctx.startActivity(AppTriggerService.usageAccessSettingsIntent(ctx)) }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("前往授权使用情况访问") }
            return@GlassCard
        }

        if (rows.isEmpty()) {
            Text(
                "今日暂无前台使用记录",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return@GlassCard
        }

        val total = rows.sumOf { it.fgMs }.coerceAtLeast(1L)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { row ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center
                    ) {
                        val bitmap = row.icon?.toFixedBitmap(96)
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.size(28.dp)
                            )
                        } else {
                            Text(
                                row.label.firstOrNull()?.toString() ?: "?",
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(row.label, fontSize = 14.sp, maxLines = 1, fontWeight = FontWeight.Medium)
                        Text(row.pkg, fontSize = 11.sp, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        formatDuration(row.fgMs),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // 时长占比细条
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(row.fgMs.toFloat() / total.toFloat().coerceAtLeast(1f))
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }
}

// ===================== 数据读取与工具 =====================

private fun readBattery(ctx: Context): BatteryInfo {
    var percent = -1
    var status = BatteryManager.BATTERY_STATUS_UNKNOWN
    var plugged = 0
    var temperatureC: Float? = null
    runCatching {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        intent?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                percent = (level * 100f / scale).toInt().coerceIn(0, 100)
            }
            status = it.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            plugged = it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val t = it.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (t != Int.MIN_VALUE) temperatureC = t / 10f
        }
    }
    return BatteryInfo(percent, status, plugged, temperatureC)
}

private fun statusText(info: BatteryInfo): String = when (info.status) {
    BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
    BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
    BatteryManager.BATTERY_STATUS_FULL -> "已充满"
    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电"
    else -> if (info.plugged != 0) "已接电源" else "未知"
}

private fun loadUsageRows(ctx: Context): List<UsageRow> {
    val pm = ctx.packageManager
    val um = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    val start = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val stats = runCatching {
        um.queryUsageStats(UsageStatsManager.INTERVAL_BEST, start, System.currentTimeMillis())
    }.getOrNull() ?: return emptyList()
    return stats.filter { it.totalTimeInForeground > 0 }
        .sortedByDescending { it.totalTimeInForeground }
        .take(8)
        .map { us ->
            val appInfo = runCatching { pm.getApplicationInfo(us.packageName, 0) }.getOrNull()
            val label = runCatching { appInfo?.loadLabel(pm)?.toString() }.getOrNull() ?: us.packageName
            val icon = runCatching { appInfo?.loadIcon(pm) }.getOrNull()
            UsageRow(label, us.packageName, us.totalTimeInForeground, icon)
        }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = (ms / 1_000).coerceAtLeast(0L)
    val h = totalSec / 3_600
    val m = (totalSec % 3_600) / 60
    val s = totalSec % 60
    return "%d:%02d:%02d".format(h, m, s)
}

private fun formatDuration(ms: Long): String {
    val h = ms / 3_600_000
    val m = (ms % 3_600_000) / 60_000
    return when {
        h > 0 -> "%d时%02d分".format(h, m)
        m > 0 -> "%d分".format(m)
        else -> "1分钟以内"
    }
}

/** 应用图标 Drawable 转 Bitmap：固有尺寸为 0 时回退固定尺寸；失败返回 null。 */
private fun Drawable.toFixedBitmap(sizePx: Int): Bitmap? {
    return runCatching {
        val width = if (intrinsicWidth > 0) intrinsicWidth else sizePx
        val height = if (intrinsicHeight > 0) intrinsicHeight else sizePx
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        setBounds(0, 0, width, height)
        draw(canvas)
        bitmap
    }.getOrNull()
}

/** 分段 Tab 项（与模块页同口径：选中主题色胶囊 + 加粗主题色文字）。 */
@Composable
private fun SegmentTab(
    modifier: Modifier = Modifier,
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                else androidx.compose.ui.graphics.Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 14.sp,
            maxLines = 1,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 图例圆点：当前状态高亮，另一项降透明。 */
@Composable
private fun LegendDot(color: Color, active: Boolean) {
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (active) color else color.copy(alpha = 0.55f))
    )
}

private fun startLabel(epoch: Long): String {
    if (epoch == 0L) return "—"
    val cal = Calendar.getInstance().apply { timeInMillis = epoch }
    return "%02d:%02d".format(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
}

/** 单段电量趋势配色：充电态亮绿；近三段累计降幅达阈值判高耗电橘黄；其余普通耗电蓝。 */
private fun pointColor(samples: List<BatterySample>, i: Int): Color {
    val cur = samples[i]
    if (cur.plugged) return ChargeGreen
    val from = (i - 2).coerceAtLeast(0)
    // 充放电状态切换点不做耗电判定，避免插拔瞬间被误标成高耗电
    if (samples[from].plugged != cur.plugged) return DrainBlue
    val span = i - from
    if (span <= 0) return DrainBlue
    val drop = samples[from].percent - cur.percent
    return if (drop >= HIGH_DRAIN_DROP) HighDrainOrange else DrainBlue
}

/** 等距抽稀：样本数超过上限时按步长均匀取样，保留首点与末点，整体趋势不丢。 */
private fun downsampleSamples(list: List<BatterySample>, cap: Int): List<BatterySample> {
    if (list.size <= cap || cap <= 0) return list
    val step = list.size.toDouble() / cap
    val out = ArrayList<BatterySample>(cap + 1)
    var i = 0.0
    while (i < list.size) {
        out.add(list[i.toInt()])
        i += step
    }
    if (out.last().epoch != list.last().epoch) out.add(list.last())
    return out
}

/**
 * 补齐时间断层：相邻两点时间差超过「中位间隔 × 3」（且至少 60s）时，在区间内等距
 * 线性插值补点。
 *
 * 现场表现是曲线中途出现一段很长的斜线或视觉断裂——进程被系统回收、息屏省电期间
 * 采样停止，恢复后首个点与上一个点相隔几十分钟，按真实时间映射就横跨大半张图。
 * 这里只补绘制用的中间点，持久化样本不动。
 */
private fun fillTimeGaps(list: List<BatterySample>): List<BatterySample> {
    if (list.size < 3) return list
    val gaps = (1 until list.size).map { list[it].epoch - list[it - 1].epoch }.sorted()
    val median = gaps[gaps.size / 2].coerceAtLeast(1L)
    val threshold = (median * 3).coerceAtLeast(60_000L)
    val out = ArrayList<BatterySample>(list.size)
    for (i in list.indices) {
        out.add(list[i])
        if (i == list.size - 1) break
        val a = list[i]
        val b = list[i + 1]
        val dt = b.epoch - a.epoch
        if (dt <= threshold) continue
        val steps = (dt / median).toInt().coerceIn(2, 24)
        for (k in 1 until steps) {
            val f = k / steps.toFloat()
            out.add(
                BatterySample(
                    epoch = a.epoch + dt * k / steps,
                    percent = a.percent + (b.percent - a.percent) * f,
                    plugged = a.plugged && b.plugged
                )
            )
        }
    }
    return out
}

/**
 * 曲线绘制前的样本预处理：抽稀 → 补齐时间断层 → 去乒乓 → 限幅滑动平均。
 *
 * 1) **断点**：采样中断后相邻点跨度过大，横跨整幅图，观感上像断了一截；[fillTimeGaps]
 *    在区间内线性补点，让曲线连续过渡。
 * 2) **癞（毛刺）**：电量是 1% 量化值，靠近阈值时会 49/50/49 来回跳，直接连线就是锯齿。
 *    先做去乒乓（A-B-A 抖动把中间点拉平），再做 5 点加权滑动平均；端点保留原值，
 *    避免起止点偏离真实电量。
 * 3) **限幅**：平滑后再压一次单步跳变（不超过原始最大单步的 1.5 倍），防止平滑把
 *    真实的掉电拐点搬走、或者把尖峰抹成假平台。
 */
private fun prepareCurveSamples(raw: List<BatterySample>, cap: Int): List<BatterySample> {
    val thinned = downsampleSamples(raw, cap)
    if (thinned.size < 3) return thinned
    val filled = fillTimeGaps(thinned)
    if (filled.size < 3) return filled

    val src = FloatArray(filled.size) { filled[it].percent }
    val smooth = src.copyOf()

    // 去乒乓：p[i] 与 p[i-2] 相同、且中间点只差 1% → 中间点拉回，消除 A-B-A 抖动
    for (i in 2 until src.size) {
        if (src[i] == src[i - 2] && kotlin.math.abs(src[i] - src[i - 1]) == 1f) {
            src[i - 1] = src[i]
        }
    }

    // 5 点加权滑动平均（[0.1, 0.2, 0.4, 0.2, 0.1]），两端各两点保持原值
    val w = floatArrayOf(0.1f, 0.2f, 0.4f, 0.2f, 0.1f)
    for (i in 2 until src.size - 2) {
        var acc = 0f
        for (k in -2..2) acc += src[i + k] * w[k + 2]
        smooth[i] = acc
    }

    // 单步限幅
    var maxStep = 0f
    for (i in 1 until src.size) {
        val d = kotlin.math.abs(src[i] - src[i - 1])
        if (d > maxStep) maxStep = d
    }
    val limit = (maxStep * 1.5f).coerceAtLeast(1f)
    for (i in 1 until smooth.size) {
        val d = smooth[i] - smooth[i - 1]
        if (kotlin.math.abs(d) > limit) {
            smooth[i] = smooth[i - 1] + limit * kotlin.math.sign(d)
        }
    }

    return filled.mapIndexed { i, s -> s.copy(percent = smooth[i]) }
}

/** 最近一个采样窗口是否高耗电（末段降幅达到阈值且非充电态）。 */
private fun isHighDrain(samples: List<BatterySample>): Boolean {
    if (samples.size < 2) return false
    val prev = samples[samples.size - 2]
    val cur = samples.last()
    return !cur.plugged && prev.percent - cur.percent >= HIGH_DRAIN_DROP
}

/** 电量曲线：固定 0–100 纵轴，横轴按采样时间映射，平滑连续折线 + 线下渐变填充，按充电/耗电/高耗电分段着色。 */
@Composable
private fun BatteryCurveChart(rawSamples: List<BatterySample>) {
    // 长跨度样本先等距抽稀到绘制上限：保留趋势与首末点，避免点过密导致折线发糊、重组卡顿。
    val samples = prepareCurveSamples(rawSamples, DRAW_SAMPLE_LIMIT)
    val gridColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.15f)
    val ticks = listOf(0f, 25f, 50f, 75f, 100f)
    // 时间基线提到顶层：画布与横轴刻度共用；空样本退化为 0
    val t0 = samples.firstOrNull()?.epoch ?: 0L
    val t1 = samples.lastOrNull()?.epoch ?: t0
    val spanT = (t1 - t0).coerceAtLeast(1L)
    Row {
        // 纵轴百分比刻度（固定 0–100，自上而下）
        Column(
            modifier = Modifier
                .width(34.dp)
                .height(140.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            ticks.sortedDescending().forEach { v ->
                Text("${v.toInt()}%", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Canvas(modifier = Modifier.weight(1f).height(140.dp)) {
            val w = size.width
            val h = size.height
            fun yOf(v: Float): Float = h - (v.coerceIn(0f, 100f) / 100f) * h
            // 横向网格线（固定五档）
            ticks.forEach { v ->
                drawLine(gridColor, Offset(0f, yOf(v)), Offset(w, yOf(v)), strokeWidth = 1.dp.toPx())
            }
            if (samples.isEmpty()) {
                drawLine(
                    DrainBlue.copy(alpha = 0.3f),
                    Offset(0f, h * 0.5f),
                    Offset(w, h * 0.5f),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                return@Canvas
            }
            val n = samples.size
            if (n < 2) {
                val y = yOf(samples.last().percent)
                drawLine(
                    DrainBlue.copy(alpha = 0.4f),
                    Offset(0f, y),
                    Offset(w, y),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawCircle(DrainBlue, radius = 4.dp.toPx(), center = Offset(w, y))
                return@Canvas
            }

            // 横轴按真实时间戳映射；时间跨度为 0 时退化为等距
            fun xOf(i: Int, epoch: Long): Float =
                if (t1 == t0) w * i / (n - 1) else w * (epoch - t0) / spanT.toFloat()

            val xs = List(n) { xOf(it, samples[it].epoch) }
            val ys = List(n) { yOf(samples[it].percent) }

            // 逐点配色（3 点跨度斜率，抗单点噪声），连续同色切段
            val segColor = List(n) { i -> pointColor(samples, i) }
            val rawSegments = mutableListOf<Pair<Int, Int>>()
            var left = 0
            for (i in 1..n) {
                if (i == n || segColor[i] != segColor[left]) {
                    rawSegments.add(left to i - 1)
                    left = i
                }
            }
            // 兜底合并：短于 MIN_SEG_POINTS 的色段并入前一段。
            // 单个采样点就变色（尤其高耗电橘黄只闪一个点）是「癞」感的重要来源，
            // 视觉上一道橘色细缝比曲线本身更刺眼。
            val segments = mutableListOf<Pair<Int, Int>>()
            for (seg in rawSegments) {
                if (segments.isNotEmpty() && seg.second - seg.first + 1 < MIN_SEG_POINTS) {
                    segments[segments.size - 1] = segments.last().first to seg.second
                } else {
                    segments.add(seg)
                }
            }

            // 中点二次贝塞尔平滑一段折线
            fun smoothPath(a: Int, b: Int): Path {
                val p = Path()
                p.moveTo(xs[a], ys[a])
                if (b - a == 1) {
                    p.lineTo(xs[b], ys[b])
                } else {
                    var i = a
                    while (i < b) {
                        val j = i + 1
                        val xc = (xs[i] + xs[j]) / 2f
                        val yc = (ys[i] + ys[j]) / 2f
                        p.quadraticBezierTo(xs[i], ys[i], xc, yc)
                        i = j
                    }
                    p.lineTo(xs[b], ys[b])
                }
                return p
            }

            // 填充整条曲线一次（不再逐段闭合）：逐段填充会在每个色段边界留下一条
            // 竖直的透明接缝，整图看过去像曲线被切成几截——这是「断点」观感的主因。
            val wholeLine = smoothPath(0, n - 1)
            val wholeFill = Path().apply {
                addPath(wholeLine, Offset.Zero)
                lineTo(xs[n - 1], h)
                lineTo(xs[0], h)
                close()
            }
            drawPath(
                wholeFill,
                brush = Brush.verticalGradient(
                    colors = listOf(DrainBlue.copy(alpha = 0.18f), DrainBlue.copy(alpha = 0f))
                )
            )
            // 描边分段着色：每段向前多取一个点起笔，相邻段重叠一点，切换处无缝隙
            for ((a, b) in segments) {
                val color = segColor[b]
                val from = if (a > 0) a - 1 else a
                drawPath(
                    smoothPath(from, b),
                    color = color,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
            // 终点圆点：按末段状态着色
            val lastColor = pointColor(samples, n - 1)
            drawCircle(lastColor, radius = 4.dp.toPx(), center = Offset(xs[n - 1], ys[n - 1]))
        }
    }
    // 横轴起止时间（首点 + 两个均分时刻 + 现在）
    Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(
            startLabel(t0),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            startLabel(t0 + spanT / 3),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            startLabel(t0 + spanT * 2 / 3),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text("现在", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
