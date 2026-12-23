package moe.shizuku.privileged.api.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import moe.shizuku.privileged.api.core.ShizukuManager
import java.util.Locale

/**
 * 系统屏幕设置（二级页）：
 *  ① 动画缩放：animator / transition / window 三个系统动画时长，连续滑杆，应用后对所有应用生效
 *  ② 分辨率与 DPI：wm size / wm density，改错了可以用「重置」回物理值
 *
 * 两块都要特权（服务端或 su），没有可用通道时只在卡片里给红字，不做假成功。
 */
@Composable
fun SystemDisplayScreen(onBack: () -> Unit = {}) {
    val scope = rememberCoroutineScope()

    // —— 动画缩放 ——
    var animator by remember { mutableStateOf(1f) }
    var transition by remember { mutableStateOf(1f) }
    var windowScale by remember { mutableStateOf(1f) }
    var animBusy by remember { mutableStateOf(false) }
    var animMsg by remember { mutableStateOf<String?>(null) }

    // —— 分辨率 / DPI ——
    var widthText by remember { mutableStateOf("") }
    var heightText by remember { mutableStateOf("") }
    var densityText by remember { mutableStateOf("") }
    var dispBusy by remember { mutableStateOf(false) }
    var dispMsg by remember { mutableStateOf<String?>(null) }
    var currentSize by remember { mutableStateOf("读取中…") }
    var currentDensity by remember { mutableStateOf("读取中…") }

    suspend fun reloadAnim() {
        val out = ShizukuManager.runPrivilegedCommand(
            "settings get global animator_duration_scale; " +
                "settings get global transition_animation_scale; " +
                "settings get global window_animation_scale"
        )
        val nums = out.lines().mapNotNull { it.trim().toFloatOrNull() }
        if (nums.size >= 3) {
            animator = nums[0]
            transition = nums[1]
            windowScale = nums[2]
            animMsg = null
        } else if (out.isNotBlank()) {
            animMsg = "读取失败：${out.trim().take(90)}"
        }
    }

    suspend fun reloadDisplay() {
        val out = ShizukuManager.runPrivilegedCommand("wm size; wm density")
        val size = parseWmSize(out)
        val density = parseWmDensity(out)
        if (size != null) {
            widthText = size.first.toString()
            heightText = size.second.toString()
            val hasOverride = out.contains("Override size")
            currentSize = "${size.first}×${size.second}" + if (hasOverride) "（已覆盖）" else "（物理）"
        } else if (out.isNotBlank()) {
            dispMsg = "读取失败：${out.trim().take(90)}"
        }
        if (density != null) {
            densityText = density.toString()
            val hasOverride = out.contains("Override density")
            currentDensity = "$density" + if (hasOverride) "（已覆盖）" else "（物理）"
        }
    }

    LaunchedEffect(Unit) {
        reloadAnim()
        reloadDisplay()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .imePadding()
    ) {
        // 顶栏：圆形返回 + 标题胶囊（与其他二级页一致）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        CircleShape
                    )
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Filled.ArrowBack, "返回", modifier = Modifier.size(20.dp))
            }
            Spacer(modifier = Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        RoundedCornerShape(50)
                    )
                    .padding(horizontal = 18.dp, vertical = 9.dp)
            ) {
                Text("系统屏幕设置", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 110.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // ===== 卡片 1：动画缩放 =====
            DisplayCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("动画缩放", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.weight(1f))
                    if (animBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "系统的三项动画时长。写 global 设置，所有应用都会跟着变；1.00× 是原始速度，可调到 6.00× 慢放。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 16.sp
                )

                ScaleSlider("动画时长缩放", animator) { animator = it }
                ScaleSlider("过渡动画缩放", transition) { transition = it }
                ScaleSlider("窗口动画缩放", windowScale) { windowScale = it }

                animMsg?.let {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        it,
                        fontSize = 12.sp,
                        color = if (it.startsWith("已应用")) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                        lineHeight = 16.sp
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            animMsg = null
                            scope.launch { reloadAnim() }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !animBusy
                    ) { Text("取消") }
                    Button(
                        onClick = {
                            if (animBusy) return@Button
                            animBusy = true
                            animMsg = null
                            scope.launch {
                                val out = ShizukuManager.runPrivilegedCommand(
                                    "settings put global animator_duration_scale ${fmt(animator)}; " +
                                        "settings put global transition_animation_scale ${fmt(transition)}; " +
                                        "settings put global window_animation_scale ${fmt(windowScale)}; echo done"
                                )
                                animMsg = when {
                                    out.contains("SHIZUKU_NO_PRIVILEGE") || out.contains("Permission Denial") ->
                                        "执行失败：当前没有可用的特权通道（服务未运行且无 root）"
                                    !out.contains("done") -> "执行失败：${out.trim().take(90)}"
                                    else -> "已应用：${fmt(animator)}× / ${fmt(transition)}× / ${fmt(windowScale)}×"
                                }
                                animBusy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !animBusy
                    ) { Text("应用") }
                }
            }

            // ===== 卡片 2：分辨率与 DPI =====
            DisplayCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("分辨率与 DPI", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.weight(1f))
                    if (dispBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "当前 $currentSize · DPI $currentDensity。改完立即生效，个别应用需要重开；不合适的用「重置」回物理值。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 16.sp
                )

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = widthText,
                    onValueChange = { widthText = it.filter(Char::isDigit).take(4) },
                    label = { Text("分辨率宽度 (px)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = heightText,
                    onValueChange = { heightText = it.filter(Char::isDigit).take(4) },
                    label = { Text("分辨率高度 (px)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = densityText,
                    onValueChange = { densityText = it.filter(Char::isDigit).take(4) },
                    label = { Text("屏幕密度 (dpi)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                dispMsg?.let {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        it,
                        fontSize = 12.sp,
                        color = if (it.startsWith("已应用") || it.startsWith("已重置"))
                        MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        lineHeight = 16.sp
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                OutlinedButton(
                    onClick = {
                        if (dispBusy) return@OutlinedButton
                        dispBusy = true
                        dispMsg = null
                        scope.launch {
                            val out = ShizukuManager.runPrivilegedCommand(
                                "wm size reset; wm density reset; echo done"
                            )
                            dispBusy = false
                            dispMsg = if (out.contains("done")) "已重置为物理分辨率" else "重置失败：${out.trim().take(90)}"
                            reloadDisplay()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !dispBusy,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) { Text("重置") }

                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = {
                            dispMsg = null
                            scope.launch { reloadDisplay() }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !dispBusy
                    ) { Text("取消") }
                    Button(
                        onClick = {
                            if (dispBusy) return@Button
                            val w = widthText.toIntOrNull()
                            val h = heightText.toIntOrNull()
                            val d = densityText.toIntOrNull()
                            if (w == null || h == null || d == null) {
                                dispMsg = "请填写完整的宽、高与 DPI"
                                return@Button
                            }
                            if (w !in 200..5000 || h !in 200..5000) {
                                dispMsg = "分辨率超出安全范围（200~5000 px）"
                                return@Button
                            }
                            if (d !in 100..1000) {
                                dispMsg = "DPI 超出安全范围（100~1000）"
                                return@Button
                            }
                            dispBusy = true
                            dispMsg = null
                            scope.launch {
                                val out = ShizukuManager.runPrivilegedCommand(
                                    "wm size ${w}x${h}; wm density $d; echo done"
                                )
                                dispBusy = false
                                dispMsg = when {
                                    out.contains("SHIZUKU_NO_PRIVILEGE") || out.contains("Permission Denial") ->
                                        "执行失败：当前没有可用的特权通道（服务未运行且无 root）"
                                    !out.contains("done") -> "执行失败：${out.trim().take(90)}"
                                    else -> "已应用：${w}×${h} · $d dpi"
                                }
                                reloadDisplay()
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !dispBusy
                    ) { Text("应用") }
                }
            }

            Text(
                "分辨率和 DPI 改的是系统 wm 覆盖值，不是这台设备的硬件规格。" +
                    "如果画面出现黑边或触控错位，回到这里点「重置」即可恢复。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}

@Composable
private fun DisplayCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScaleSlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Column(modifier = Modifier.padding(top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 14.sp)
            Spacer(modifier = Modifier.weight(1f))
            Text(
                "${fmt(value)}×",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        // MD3 新版滑块默认是「thumb 处把轨道切成两段 + 竖条 thumb」，
        // 在 0~6 的长轨道上看着像三截断开的胶囊。这里整套换成旧版观感：
        // 一条完整药丸轨道 + 白色圆点 thumb，进度段按比例填充。
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = 0f..6f,
            thumb = {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .shadow(3.dp, CircleShape)
                        .background(Color.White, CircleShape)
                )
            },
            track = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(9.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth((value / 6f).coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

private fun parseWmSize(out: String): Pair<Int, Int>? {
    val over = Regex("Override size:\\s*(\\d+)x(\\d+)").find(out)
    val phys = Regex("Physical size:\\s*(\\d+)x(\\d+)").find(out)
    val m = over ?: phys ?: return null
    val w = m.groupValues[1].toIntOrNull() ?: return null
    val h = m.groupValues[2].toIntOrNull() ?: return null
    return w to h
}

private fun parseWmDensity(out: String): Int? {
    val over = Regex("Override density:\\s*(\\d+)").find(out)
    val phys = Regex("Physical density:\\s*(\\d+)").find(out)
    return (over ?: phys)?.groupValues?.get(1)?.toIntOrNull()
}
