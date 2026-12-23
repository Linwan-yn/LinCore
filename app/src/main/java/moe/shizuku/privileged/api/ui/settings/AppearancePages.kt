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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Brightness2
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import moe.shizuku.privileged.api.core.AppThemeState
import moe.shizuku.privileged.api.core.Prefs

/**
 * 界面外观的三个子页。
 *
 * 内容口径：只放 LinCore 真实具备的能力，AppShare 那套 42 色板 / 玻璃套装 / 折射与色散
 * 这类我们没有的不搬——搬过来就是一堆点不动的假开关。
 *  主题模式：夜间模式三态 + AMOLED 纯黑 + 系统动态取色（都是 Prefs 里已有的）
 *  玻璃效果：底部导航六档材质（glassMode）
 *  动画设置：LinCore 自身动效倍率（页面切换转场 + 底栏胶囊），不碰系统 animator_duration_scale
 */

/** 统一顶栏：圆形返回 + 标题胶囊，和配对页/电池页的观感保持一致。 */
@Composable
private fun AppearancePage(
    title: String,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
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
                    Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 110.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )
    }
}

/** 子页通用卡片。 */
@Composable
private fun AppearanceCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
}

/** 带图标 + 标题 + 副标题的一行，右侧放任意控件。 */
@Composable
private fun AppearanceRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    trailing: @Composable () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (enabled) 1f else 0.35f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon, null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = if (enabled) 1f else 0.4f),
                modifier = Modifier.size(21.dp)
            )
        }
        Spacer(modifier = Modifier.width(13.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.45f)
            )
            Text(
                subtitle,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.45f),
                lineHeight = 16.sp
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        trailing()
    }
}

// ==================== 主题模式 ====================

@Composable
fun ThemeModeScreen(onBack: () -> Unit = {}) {
    var darkOption by remember { mutableStateOf(Prefs.darkModeOption) }
    var amoledOn by remember { mutableStateOf(Prefs.amoled) }
    var monetOn by remember { mutableStateOf(Prefs.dynamicColor) }

    AppearancePage(title = "主题模式", onBack = onBack) {
        // 顶部状态卡：一句话说清现在是什么组合，不用挨个看下面开关。
        AppearanceCard {
            Text(
                "当前：${darkOption}" +
                    (if (amoledOn) " · AMOLED 纯黑" else "") +
                    (if (monetOn) " · 壁纸取色" else ""),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "夜间模式跟随系统时，系统切深浅色会立即同步",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(14.dp))
            // 三态分段：等价于原来的「跟随系统 / 总是关闭 / 总是开启」
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val items = listOf(
                    Triple("浅色", "总是关闭", Icons.Filled.WbSunny),
                    Triple("深色", "总是开启", Icons.Filled.DarkMode),
                    Triple("自动", "跟随系统", Icons.Filled.Contrast)
                )
                items.forEach { (label, value, icon) ->
                    val selected = darkOption == value
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer
                                else Color.Transparent
                            )
                            .clickable {
                                darkOption = value
                                Prefs.darkModeOption = value
                                AppThemeState.darkModeOption.value = value
                            }
                            .padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            icon, null,
                            modifier = Modifier.size(15.dp),
                            tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            label,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        val darkDisabled = darkOption == "总是关闭"
        AppearanceCard {
            AppearanceRow(
                icon = Icons.Filled.Brightness2,
                title = "Amoled 纯黑",
                subtitle = if (darkDisabled) "需先开启夜间模式" else "深色模式下用纯黑背景，省电且对比更强",
                enabled = !darkDisabled
            ) {
                Switch(
                    checked = amoledOn,
                    enabled = !darkDisabled,
                    onCheckedChange = {
                        amoledOn = it
                        Prefs.amoled = it
                        AppThemeState.amoled.value = it
                    }
                )
            }
        }

        AppearanceCard {
            AppearanceRow(
                icon = Icons.Filled.Palette,
                title = "使用系统主题颜色",
                subtitle = "Android 12+ 跟随壁纸动态取色"
            ) {
                Switch(
                    checked = monetOn,
                    onCheckedChange = {
                        monetOn = it
                        Prefs.dynamicColor = it
                        AppThemeState.dynamicColor.value = it
                    }
                )
            }
        }

        Text(
            "主题色板与玻璃套装属于外部应用的资源体系，LinCore 不做多套配色，" +
                "只用系统取色 + 固定的品牌蓝。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            lineHeight = 16.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}

// ==================== 玻璃效果 ====================

@Composable
fun GlassEffectScreen(onBack: () -> Unit = {}) {
    var mode by remember { mutableStateOf(Prefs.glassMode) }
    val options = listOf("普通", "穿透玻璃", "高斯模糊", "毛玻璃", "液态玻璃", "原生液态玻璃")
    val hints = listOf(
        "纯色底栏，最省电",
        "半透明底 + 细描边",
        "背景高斯模糊",
        "磨砂质感 + 折射",
        "高透光 + 边缘高光",
        "系统级液态渲染"
    )

    AppearancePage(title = "玻璃效果", onBack = onBack) {
        Text(
            "选择底部导航与悬浮控件的材质档位。越靠下越吃 GPU，低端机或省电模式下建议选前两档。",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 17.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        AppearanceCard {
            options.forEachIndexed { index, label ->
                val selected = index == mode
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            mode = index
                            Prefs.glassMode = index
                            AppThemeState.glassMode.value = index
                        }
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else Color.Transparent
                        )
                        .padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.BlurOn, null,
                        modifier = Modifier.size(18.dp),
                        tint = if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            label,
                            fontSize = 15.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            hints[index],
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                        if (selected) {
                            Icon(
                                Icons.Filled.Check, null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        Text(
            "透明度、模糊半径、折射高度这类逐项参数 LinCore 不开放：六档是按整机表现调好的预设，" +
                "拆成滑杆会让任意组合都能调出糊成一片的底栏。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            lineHeight = 16.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}

// ==================== 动画设置 ====================

@Composable
fun AnimationScreen(onBack: () -> Unit = {}) {
    var speed by remember { mutableStateOf(Prefs.animSpeed) }

    val levels = listOf(
        Triple(0f, "关闭", "不做过渡，切换瞬间完成"),
        Triple(0.5f, "0.5×", "快一倍"),
        Triple(0.75f, "0.75×", "略快"),
        Triple(1f, "1×（默认）", "标准：翻页 300ms、切 tab 240ms"),
        Triple(1.5f, "1.5×", "放慢，便于看转场细节")
    )

    AppearancePage(title = "动画设置", onBack = onBack) {
        AppearanceCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("LinCore 动效", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    if (speed <= 0f) "已关闭" else "${speed}×",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "控制本应用自己的过渡：页面推入/返回的滑动、底部 Tab 之间的淡入缩放、" +
                    "底部导航胶囊滑动。改完立即生效，点返回就能感受。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 16.sp
            )
            Spacer(modifier = Modifier.height(12.dp))
            levels.forEach { (value, label, hint) ->
                val selected = kotlin.math.abs(speed - value) < 0.01f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else Color.Transparent
                        )
                        .clickable {
                            speed = value
                            Prefs.animSpeed = value
                            AppThemeState.animSpeed.value = value
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            label,
                            fontSize = 15.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            hint,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                        if (selected) {
                            Icon(
                                Icons.Filled.Check, null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        Text(
            "这里的倍率只作用于 LinCore 自身，不写系统 animator_duration_scale，" +
                "所以不会影响其他应用，也不需要服务在运行。",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            lineHeight = 16.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
    }
}
