package moe.shizuku.privileged.api.core

import android.content.Context
import android.provider.Settings

/**
 * 无障碍保护器。
 *
 * 解决的问题：ColorOS / 澎湃OS / 各家省电策略会在息屏、内存紧张、刚启动时把无障碍服务
 * 从系统启用列表里摘掉或直接强杀实例。一旦掉线，依赖无障碍的自动配对、开机唤醒全部失效，
 * 而用户从界面上看不出发生了什么。
 *
 * 分工：
 *  - 本对象负责「系统开关层」——[Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES] 里的启用列表；
 *  - [LinAccessibilityService] 负责「实例层」——服务进程是否真的被系统绑定（isRunning）。
 *
 * 回写采用追加模式：只把本服务补进列表，绝不动用户手动启用的其他无障碍服务。
 * 写完必须回读校验——没有 WRITE_SECURE_SETTINGS 时 putString 会抛异常，部分 ROM 则静默忽略，
 * 两种情况都不能给用户一个假的「已保护」。
 */
object AccessibilityGuard {

    /** 一次巡检的结果。 */
    enum class Result {
        /** 本服务已在启用列表里，无需动作。 */
        ALREADY_OK,

        /** 列表里原本没有，本次已补回。 */
        RESTORED,

        /** 写不进去——缺少 WRITE_SECURE_SETTINGS（需先成功激活一次服务端）。 */
        NO_PERMISSION
    }

    private const val A11Y_ENABLED = "accessibility_enabled"

    fun serviceName(ctx: Context): String = LinAccessibilityService.serviceName(ctx)

    /** 只读：本服务是否在系统启用列表里（不代表实例在线）。 */
    fun isEnabledInSettings(ctx: Context): Boolean = LinAccessibilityService.isEnabledInSettings(ctx)

    /** 实例是否在线（系统已绑定并运行）。 */
    fun isRunning(): Boolean = LinAccessibilityService.isRunning

    /**
     * 一次巡检 + 按需回写。
     *
     * 调用频率建议：前台保活 15s、进程守护 2min、进 App 时一次。每次都是纯 Settings 读写，成本极低。
     */
    fun ensure(ctx: Context): Result {
        val name = serviceName(ctx)
        val current = runCatching {
            Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull() ?: ""
        val services = current.split(":")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" }
            .toMutableSet()

        if (services.contains(name)) {
            // 已在列表：顺手清掉上一次残留的权限失败标记，避免界面一直提示缺权限。
            if (Prefs.a11yNoPermission) Prefs.a11yNoPermission = false
            return Result.ALREADY_OK
        }

        services.add(name)
        val written = runCatching {
            Settings.Secure.putString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                services.joinToString(":")
            )
            Settings.Secure.putString(ctx.contentResolver, A11Y_ENABLED, "1")
        }.isSuccess

        // 回读校验：写成功 ≠ 生效。没有写权限时抛 SecurityException，个别 ROM 静默忽略，都要拦住。
        val applied = written && isEnabledInSettings(ctx)
        if (!applied) {
            Prefs.a11yNoPermission = true
            DiagnosticLog.append("[无障碍保护] 回写失败：缺少 WRITE_SECURE_SETTINGS，需先成功激活一次服务端")
            return Result.NO_PERMISSION
        }

        Prefs.a11yNoPermission = false
        Prefs.a11yRestoreCount = Prefs.a11yRestoreCount + 1
        Prefs.a11yLastRestoreAt = System.currentTimeMillis()
        DiagnosticLog.append(
            "[无障碍保护] 检测到无障碍被系统关闭，已自动恢复（累计 ${Prefs.a11yRestoreCount} 次）"
        )
        return Result.RESTORED
    }
}
