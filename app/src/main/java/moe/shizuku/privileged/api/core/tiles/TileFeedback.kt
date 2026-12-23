package moe.shizuku.privileged.api.core.tiles

import moe.shizuku.privileged.api.R
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import moe.shizuku.privileged.api.MainActivity
import moe.shizuku.privileged.api.core.DiagnosticLog
import moe.shizuku.privileged.api.core.Prefs

/**
 * #266 控制中心磁贴结果反馈层。
 *
 * 反馈口径（用户确认）：
 * - 总开关 [Prefs.tileFeedbackEnabled] 关闭 → 静默，仅刷新磁贴状态。
 * - 自动分流：成功且回显简短 → Toast；失败或回显较长 → 通知栏（可展开全文，点击回 App）。
 *
 * 判定失败的特征与模块入口动作口径一致（权限拒绝/缺失/报错关键词）。
 */
object TileFeedback {

    private const val CHANNEL_ID = "tile_feedback"
    private const val NOTIF_ID_BASE = 5200

    /** 失败特征：权限拒绝、文件/脚本缺失、显式报错。命中即按失败反馈。 */
    private val DENIED_REGEX = Regex(
        "Permission Denial|Permission denied|SecurityException|not exported|EPERM|" +
            "Operation not permitted|权限不足|不存在|未找到|未生成|缺少|执行失败|" +
            "Error:|fatal:|can't kill|No such file",
        RegexOption.IGNORE_CASE
    )

    /** 短回显阈值：单行且不超过该长度走 Toast，否则走通知。 */
    private const val SHORT_MAX_CHARS = 40

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "磁贴反馈",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "控制中心磁贴执行结果回显"
                setShowBadge(false)
            }
            ctx.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(ch)
        }
    }

    /** 判定输出：Pair(是否成功, 截断后的回显摘要)。 */
    fun judge(output: String): Pair<Boolean, String> {
        val o = output.trim()
        return when {
            o.isBlank() -> true to "无回显"
            DENIED_REGEX.containsMatchIn(o) -> false to o.take(200)
            else -> true to o.take(200)
        }
    }

    /**
     * 反馈入口。
     *
     * @param slot 磁贴槽位（用于区分通知 id，便于原地更新）
     * @param title 磁贴/脚本名，用于反馈文案
     * @param output 命令执行回显（stdout+stderr）
     */
    fun show(ctx: Context, slot: Int, title: String, output: String) {
        runCatching {
            if (!Prefs.isReady || !Prefs.tileFeedbackEnabled) return@runCatching
            val (ok, detail) = judge(output)
            ensureChannel(ctx)
            val brief = detail.ifBlank { if (ok) "无回显" else "报错" }
            val short = brief.length <= SHORT_MAX_CHARS && brief.lines().size <= 1
            if (ok && short) {
                toast(ctx, "「$title」执行成功" + if (brief == "无回显") "" else ": $brief")
            } else {
                notify(ctx, slot, title, ok, brief)
            }
            DiagnosticLog.append("[磁贴] 槽位$slot「$title」→ ${if (ok) "成功" else "失败"}: ${brief.take(80)}")
        }.onFailure {
            DiagnosticLog.append("[磁贴] 反馈异常: ${it.message}")
        }
    }

    private fun toast(ctx: Context, msg: String) {
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    }

    private fun notify(ctx: Context, slot: Int, title: String, ok: Boolean, detail: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            ctx,
            slot,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val contentTitle = "「$title」" + if (ok) "执行成功" else "执行报错"
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(ctx)
        }
        nm.notify(
            NOTIF_ID_BASE + slot,
            builder
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(contentTitle)
                .setContentText(detail)
                .setStyle(Notification.BigTextStyle().bigText(detail))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setPriority(Notification.PRIORITY_LOW)
                .build()
        )
    }
}
