package moe.shizuku.privileged.api.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.privileged.api.ui.theme.LinShizukuTheme
import moe.shizuku.privileged.api.util.ActivityTransitions
import lin.manager.LinManagerProvider

/**
 * 服务端日志页：展示 LinCore 服务端通过 provider 回传的日志（Verbose/Debug/Info/Warn/Error 全级别），
 * 逐条条目视图（Tag + 时间 + 消息），支持搜索过滤、级别筛选、复制与清空。
 */
class ServerLogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LinShizukuTheme {
                ServerLogScreen(onBack = {
                    ActivityTransitions.finishWithAnimation(this)
                })
            }
        }
    }
}

/** 日志级别筛选：六级标签（Verbose/Debug/Info/Warn/Error/Fatal），与 logcat 级别口径一致 */
private val LEVEL_NAMES = listOf("Verbose", "Debug", "Info", "Warn", "Error", "Fatal")
private val LEVEL_COLORS = listOf(
    Color(0xFF9E9E9E), // Verbose 灰
    Color(0xFF4CAF50), // Debug 绿
    Color(0xFF2196F3), // Info 蓝
    Color(0xFFFF9800), // Warn 橙
    Color(0xFFE91E63), // Error 粉
    Color(0xFFD50000)  // Fatal 深红
)

/** 日志行解析：MM-dd HH:mm:ss.SSS X/Tag: message */
private val LOG_LINE_RE =
    Regex("""^(\d{2}-\d{2} \d{2}:\d{2}:\d{2})\.\d{3} ([VDIWEF])/([^:]+): (.*)$""")

private fun levelIndexOf(raw: String): Int = when (LOG_LINE_RE.find(raw)?.groupValues?.get(2)) {
    "V" -> 0
    "D" -> 1
    "I" -> 2
    "W" -> 3
    "E" -> 4
    "F" -> 5
    else -> -1
}

/** 逐条日志条目：Tag + 时间 + 消息 */
private data class LogItem(
    val raw: String,
    val time: String,
    val level: Int,
    val tag: String,
    val message: String
)

private fun parseItem(raw: String): LogItem {
    val m = LOG_LINE_RE.find(raw)
    if (m != null) {
        return LogItem(
            raw = raw,
            time = m.groupValues[1].substring(6), // 仅 HH:mm:ss
            level = when (m.groupValues[2]) {
                "V" -> 0; "D" -> 1; "I" -> 2; "W" -> 3; "E" -> 4; else -> 5
            },
            tag = m.groupValues[3],
            message = m.groupValues[4]
        )
    }
    return LogItem(raw, "", -1, "", raw)
}

/** 轻量取 Tag：只认 `MM-dd HH:mm:ss.SSS L/Tag: msg` 结构，避免续行被误当 Tag。 */
private fun tagOf(raw: String): String {
    if (raw.length < 24) return ""
    val lv = raw.getOrNull(19) ?: return ""
    if (lv !in "VDIWEF") return ""
    if (raw.getOrNull(20) != '/') return ""
    val colon = raw.indexOf(": ", 21)
    if (colon <= 21) return ""
    return raw.substring(21, colon).trim()
}

/** 统计日志里出现过的 Tag 及条数，按条数降序——供 Tag 分类筛选使用。 */
private fun collectTags(lines: List<String>): List<Pair<String, Int>> =
    lines.mapNotNull { tagOf(it).takeIf { t -> t.isNotEmpty() } }
        .groupingBy { it }.eachCount()
        .entries.sortedByDescending { it.value }
        .map { it.key to it.value }

/**
 * 级别判定以前缀解析结果为准：E 才算错误、W 才算警告；V/D/I 不被关键词抬级。
 * 仅当前缀无法解析（level == -1，纯文本续行）时才回退到 LogDiagnostics 关键词兜底，
 * 避免含 DeadObjectException/失败/超时 等字样的 WARN/Info 行被误顶成错误。
 */
private fun isErrItem(item: LogItem): Boolean = when (item.level) {
    4, 5 -> true
    3, 2, 1, 0 -> false
    else -> moe.shizuku.privileged.api.core.LogDiagnostics.isErrLine(item.message)
}

private fun isWarnItem(item: LogItem): Boolean = when (item.level) {
    3 -> true
    5, 4, 2, 1, 0 -> false
    else -> moe.shizuku.privileged.api.core.LogDiagnostics.isWarnLine(item.message)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerLogScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var logs by remember { mutableStateOf<List<String>>(emptyList()) }
    var keyword by remember { mutableStateOf("") }
    // 六级筛选：默认全部打开，点击标签切换（至少保留一个选中）
    var selected by remember { mutableStateOf(List(LEVEL_NAMES.size) { true }) }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    fun refresh() {
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                try {
                    // 截断保护：只保留最近 5000 条，防止服务长跑后日志无限增长拖垮解析与渲染
                    LinManagerProvider.snapshotLogs().takeLast(5000)
                } catch (_: Throwable) { null } // 快照失败（如服务端断开）返回 null，保留现有日志不崩溃
            }
            if (snapshot != null) logs = snapshot
        }
    }

    LaunchedEffect(Unit) { refresh() }
    // 3 秒轮询：服务运行期间日志持续产生，页面自动跟上
    DisposableEffect(Unit) {
        val job = scope.launch {
            while (true) {
                delay(3000)
                refresh()
            }
        }
        onDispose { job.cancel() }
    }

    // Tag 分类：空集＝不过滤；多选时取并集
    var selectedTags by remember { mutableStateOf(setOf<String>()) }
    val allTags = remember(logs) { collectTags(logs) }

    // 过滤：级别 + Tag + 关键字
    val filteredRaw = remember(logs, keyword, selected, selectedTags) {
        logs.filter { raw ->
            val lv = levelIndexOf(raw)
            val keepLevel = lv == -1 || (lv in selected.indices && selected[lv])
            val keepTag = selectedTags.isEmpty() || tagOf(raw) in selectedTags
            val keepKeyword = keyword.isBlank() || raw.contains(keyword, ignoreCase = true)
            keepLevel && keepTag && keepKeyword
        }
    }
    val items = remember(filteredRaw) { filteredRaw.map { parseItem(it) } }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text("服务日志", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                actions = {
                    IconButton(onClick = {
                        // 72 轮：joinToString 与剪贴板写入都移到 IO 线程，防止全量复制时 UI 线程 ANR
                        val count = filteredRaw.size
                        if (count == 0) {
                            Toast.makeText(ctx, "没有可复制的日志", Toast.LENGTH_SHORT).show()
                        } else {
                            scope.launch {
                                val text = withContext(Dispatchers.IO) {
                                    filteredRaw.joinToString("\n")
                                }
                                withContext(Dispatchers.IO) {
                                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("服务日志", text))
                                }
                                Toast.makeText(ctx, "已复制 $count 条日志", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) { Icon(Icons.Filled.ContentCopy, "复制") }
                    IconButton(onClick = {
                        LinManagerProvider.clearSnapshotLogs()
                        refresh()
                        Toast.makeText(ctx, "日志已清空", Toast.LENGTH_SHORT).show()
                    }) { Icon(Icons.Filled.Delete, "清空") }
                    IconButton(onClick = { refresh() }) {
                        Icon(Icons.Filled.Refresh, "刷新")
                    }
                },
                scrollBehavior = scrollBehavior
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // 搜索框
            OutlinedTextField(
                value = keyword,
                onValueChange = { keyword = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text("搜索日志...", fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                shape = RoundedCornerShape(20.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                )
            )
            // 级别筛选标签：开启＝级别色填充胶囊，关闭＝灰色描边胶囊；
            // 等宽胶囊填满整行，间隔 4dp；背景/描边需覆盖 padding 区域（background 在 padding 前），否则胶囊退化成细长方形
            // 级别筛选：六档此前等宽挤在一行（每档 55dp），Verbose/Fatal 这类长名会被压到贴边；
            // 改为横向滚动的自适应胶囊，并在最左加「全部」总开关（对应 logcat 阅读器的 ALL）。
            val allLevelsOn = selected.all { it }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val allShape = RoundedCornerShape(50)
                Box(
                    modifier = Modifier
                        .clickable { selected = List(LEVEL_NAMES.size) { true } }
                        .background(
                            if (allLevelsOn) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                            allShape
                        )
                        .border(
                            1.dp,
                            if (allLevelsOn) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
                            allShape
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "全部",
                        fontSize = 12.sp,
                        fontWeight = if (allLevelsOn) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (allLevelsOn) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
                LEVEL_NAMES.forEachIndexed { index, name ->
                    val active = selected[index]
                    val color = LEVEL_COLORS[index]
                    val shape = RoundedCornerShape(50)
                    Box(
                        modifier = Modifier
                            .clickable {
                                if (selected.count { it } > 1 || !active) {
                                    selected = selected.toMutableList().also { it[index] = !it[index] }
                                }
                            }
                            .background(
                                if (active) color
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                shape
                            )
                            .border(
                                1.dp,
                                if (active) color
                                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
                                shape
                            )
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            name,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) Color.White
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            }
            // Tag 分类：按日志来源过滤（ClientManager / LinService / ConfigManager …），
            // 出现过的 Tag 会随日志变化实时重排；不选任何 Tag 表示不过滤。
            if (allTags.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val allTagShape = RoundedCornerShape(50)
                    val noTagSelected = selectedTags.isEmpty()
                    Box(
                        modifier = Modifier
                            .clickable { selectedTags = emptySet() }
                            .background(
                                if (noTagSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                allTagShape
                            )
                            .border(
                                1.dp,
                                if (noTagSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
                                allTagShape
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            "全部来源",
                            fontSize = 11.sp,
                            fontWeight = if (noTagSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (noTagSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    allTags.forEach { (tag, count) ->
                        val active = tag in selectedTags
                        val chipShape = RoundedCornerShape(50)
                        Box(
                            modifier = Modifier
                                .clickable {
                                    selectedTags = if (active) selectedTags - tag else selectedTags + tag
                                }
                                .background(
                                    if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                    chipShape
                                )
                                .border(
                                    1.dp,
                                    if (active) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
                                    chipShape
                                )
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                "$tag $count",
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            // 筛选结果统计：错误 / 警告条数（基于当前级别与关键字筛选）
            // 统计拆成错误 / 警告 / 致命三档：Fatal 此前没有独立计数，会被并进错误里看不出严重度
            val (errCnt, warnCnt, fatalCnt) = remember(items) {
                var e = 0
                var w = 0
                var f = 0
                items.forEach { it ->
                    if (it.level == 5) f++
                    else if (isErrItem(it)) e++
                    else if (isWarnItem(it)) w++
                }
                Triple(e, w, f)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "错误 $errCnt 条",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (errCnt > 0) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.size(16.dp))
                Text(
                    "警告 $warnCnt 条",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (warnCnt > 0) Color(0xFFFFB74D) else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (fatalCnt > 0) {
                    Spacer(modifier = Modifier.size(16.dp))
                    Text(
                        "致命 $fatalCnt 条",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFD50000)
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            // 日志条目列表 / 空状态
            if (items.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        Icons.Filled.Search,
                        null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(56.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "暂无日志",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "日志将在服务运行时显示",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
            } else {
                // 72 轮修复：原 key={ it.raw } 用完整日志行做 key，服务端日志大量重复行
                // （UID idle/sendBinder/客户端计数等文本完全相同）→ 重复 key 在滑动重组时抛异常闪退。
                // 改用 itemsIndexed 以 index 为唯一 key（日志行无状态，index key 安全且稳定）。
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(items) { _, item ->
                        LogRow(item)
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )
                    }
                }
            }
        }
    }
}

/** 单条日志：第一行 Tag（左，级别色）+ 时间（右），第二行消息全文（错误行红色高亮 + ⚠ 前缀） */
@Composable
private fun LogRow(item: LogItem) {
    val isErr = isErrItem(item)
    val isWarn = !isErr && isWarnItem(item)
    val msgColor = when {
        isErr -> Color(0xFFFF5252)
        isWarn -> Color(0xFFFFB74D)
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val tagColor = if (item.level in 0..4) LEVEL_COLORS[item.level]
            else MaterialTheme.colorScheme.onSurfaceVariant
            Text(
                item.tag,
                color = tagColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.size(8.dp))
            Text(
                item.time,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            (if (isErr) "⚠ " else "") + item.message,
            color = msgColor,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}
