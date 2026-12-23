package moe.shizuku.privileged.api.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.core.ShizukuManager
import moe.shizuku.privileged.api.util.WirelessDebugController

/**
 * 权限管理（二级页）。
 *
 * 原来这五项平铺在设置页「权限与身份」下面，占掉首屏一大块；合并成一张入口卡后，
 * 设置页只留「执行身份」，权限的授予状态统一放到这一页处理。
 *
 * 状态一律以真实权限复读为准，不做「点了就当成功」：
 *  - 修改系统设置权限 → Settings.System.canWrite
 *  - 附近设备权限 → NEARBY_WIFI_DEVICES 运行时权限
 *  - 获取应用列表 → 实际枚举到的应用数
 *  - WRITE_SECURE_SETTINGS → WirelessDebugController.hasWriteSecureSettings
 *  - 禁用系统优化开关 → settings get secure system_opt_enable 回读
 */
@Composable
fun PermissionsScreen(onBack: () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var writeSettingsGranted by remember { mutableStateOf(Settings.System.canWrite(ctx)) }
    var nearbyWifiGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var writeSecureSettingsGranted by remember {
        mutableStateOf(WirelessDebugController.hasWriteSecureSettings(ctx))
    }
    var sysOptVisible by remember { mutableStateOf<Boolean?>(null) }
    var sysOptErr by remember { mutableStateOf<String?>(null) }

    // 从系统授权页返回：三个运行时/系统权限都要重读，否则开关停在旧状态
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                writeSettingsGranted = Settings.System.canWrite(ctx)
                nearbyWifiGranted =
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                    PackageManager.PERMISSION_GRANTED
                writeSecureSettingsGranted = WirelessDebugController.hasWriteSecureSettings(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 服务已在运行但权限还没拿到（服务在装新版前就已启动）：自动补一次授权
    LaunchedEffect(Unit) {
        if (!writeSecureSettingsGranted) {
            repeat(6) {
                val ok = withContext(Dispatchers.IO) {
                    ShizukuManager.isRunningCompat() && ShizukuManager.ensureWriteSecureSettings(ctx)
                }
                if (ok) {
                    writeSecureSettingsGranted = true
                    Toast.makeText(ctx, "已自动授予 WRITE_SECURE_SETTINGS", Toast.LENGTH_SHORT).show()
                    return@LaunchedEffect
                }
                delay(2000)
            }
        }
    }

    LaunchedEffect(Unit) {
        val (v, e) = readSysOptSetting()
        sysOptVisible = v
        sysOptErr = e
    }

    val installedCount = remember {
        runCatching { ctx.packageManager.getInstalledApplications(0).size }.getOrDefault(-1)
    }
    val pkgListOk = installedCount > 3 || installedCount == -1

    fun openAppDetails() {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + ctx.packageName))
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        // 顶栏：圆形返回 + 标题胶囊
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
                Text("权限管理", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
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
            PermToggle(
                title = "修改系统设置权限",
                subtitle = if (writeSettingsGranted) "已授权" else "未授权：前往授予权限",
                checked = writeSettingsGranted,
                icon = Icons.Filled.Tune,
                onCheckedChange = {
                    runCatching {
                        ctx.startActivity(
                            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                                .setData(Uri.parse("package:" + ctx.packageName))
                        )
                    }
                }
            )

            PermToggle(
                title = "附近设备权限",
                subtitle = if (nearbyWifiGranted) "已授权"
                else "未授权：Android 13+ 配对需要，点击授权",
                checked = nearbyWifiGranted,
                icon = Icons.Filled.Wifi,
                onCheckedChange = { openAppDetails() }
            )

            PermToggle(
                title = "获取应用列表",
                subtitle = if (pkgListOk)
                    "已授权：可枚举 ${if (installedCount < 0) "全部" else "$installedCount 个"}应用"
                else "受限：系统仅返回 $installedCount 个，请关闭隐私保护后重试",
                checked = pkgListOk,
                icon = Icons.Filled.Android,
                onCheckedChange = { openAppDetails() }
            )

            PermToggle(
                title = "WRITE_SECURE_SETTINGS 权限",
                subtitle = if (writeSecureSettingsGranted) "已授予：可控制系统开关"
                else "未授予：关闭后无法控制部分系统开关",
                checked = writeSecureSettingsGranted,
                icon = Icons.Filled.Lock,
                onCheckedChange = { wantGrant ->
                    scope.launch(Dispatchers.IO) {
                        val ok = if (wantGrant) {
                            ShizukuManager.ensureWriteSecureSettings(ctx)
                        } else {
                            ShizukuManager.revokeWriteSecureSettings(ctx)
                        }
                        // 状态以真实权限复读为准：撤销失败但实际已撤销、授予成功但复检未通过，
                        // 用返回值反推都会把开关显示成反的。
                        val actual = WirelessDebugController.hasWriteSecureSettings(ctx)
                        withContext(Dispatchers.Main) {
                            writeSecureSettingsGranted = actual
                            if (actual != wantGrant) {
                                val hint = ShizukuManager.lastSecureGrantHint
                                    ?: "未知原因，请查看诊断日志"
                                Toast.makeText(
                                    ctx,
                                    (if (wantGrant) "授权失败：" else "撤销失败：") + hint,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            )

            PermToggle(
                title = "显示「禁用系统优化」开关",
                subtitle = when {
                    sysOptVisible == true -> "已显示：在开发者选项中可见"
                    sysOptVisible == false -> "已隐藏：开发者选项中不可见"
                    sysOptErr != null -> "读取失败：$sysOptErr"
                    else -> "正在读取..."
                },
                checked = sysOptVisible == true,
                icon = Icons.Filled.Tune,
                onCheckedChange = { wantShow ->
                    scope.launch(Dispatchers.IO) {
                        sysOptErr = null
                        val putOut = runCatching {
                            ShizukuManager.runCommand(
                                "settings put secure system_opt_enable ${if (wantShow) 1 else 0} 2>&1",
                                Prefs.execIdentity
                            )
                        }.getOrElse { "Exception: ${it.message ?: it.javaClass.simpleName}" }.trim()
                        Thread.sleep(250)
                        // 以回读为准：settings put 无报错不等于落库成功（SELinux/只读 key 会静默失败）
                        val (now, readErr) = readSysOptSetting()
                        withContext(Dispatchers.Main) {
                            when {
                                now == wantShow -> {
                                    sysOptVisible = now
                                    sysOptErr = null
                                    Toast.makeText(
                                        ctx,
                                        if (wantShow) "已显示「禁用系统优化」开关" else "已隐藏「禁用系统优化」开关",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                                else -> {
                                    val reason = readErr ?: ShizukuManager.classifyCommandFailure(putOut)
                                    sysOptErr = reason
                                    Toast.makeText(ctx, "设置失败：$reason", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                }
            )

            Text(
                "这几项是「授权入口」，不是功能开关：点开关会跳到系统的授权页或直接调用服务端授权，" +
                    "回来时状态按系统真实结果重新读取。",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}

@Composable
private fun PermToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        ),
        modifier = if (enabled) Modifier else Modifier.alpha(0.5f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        icon, null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    color = if (enabled) Color.Unspecified
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                )
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    lineHeight = 17.sp
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Switch(
                checked = checked && enabled,
                enabled = enabled,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.primary,
                    checkedTrackColor = MaterialTheme.colorScheme.primaryContainer
                )
            )
        }
    }
}

private suspend fun readSysOptSetting(): Pair<Boolean?, String?> = withContext(Dispatchers.IO) {
    runCatching {
        val raw = ShizukuManager
            .runCommand("settings get secure system_opt_enable 2>&1", Prefs.execIdentity).trim()
        when (raw) {
            "1" -> true to null
            "0", "null", "" -> false to null
            else -> null to ShizukuManager.classifyCommandFailure(raw)
        }
    }.getOrElse {
        null to "命令未能执行：${it.message ?: it.javaClass.simpleName}"
    }
}
