package moe.shizuku.privileged.api.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import moe.shizuku.privileged.api.R
import moe.shizuku.privileged.api.ui.settings.AboutActivity
import moe.shizuku.privileged.api.util.UpdateChecker

/**
 * 更新包下载的前台服务（1.1.9.3）。
 *
 * 之前下载挂在「软件更新」页的 rememberCoroutineScope 上：用户点下载后一切走 / 切后台、
 * 页面被回收，协程随之取消，正在写的 .tmp 半截留在盘上——表现就是「后台下载断开」。
 * 现在整条传输搬进前台服务：带一条常驻进度通知，系统按前台优先级对待，切页面、退到桌面、
 * 锁屏都继续跑；通知同时是用户能看到的进度条，不用回 App 才知道下到哪。
 *
 * 结束即自毁（START_NOT_STICKY）：不常驻、不接管保活逻辑。
 */
class UpdateDownloadService : Service() {

    companion object {
        private const val TAG = "UpdateDownload"
        private const val CHANNEL_ID = "lin_update_download"
        private const val NOTIFICATION_ID = 46
        private const val EXTRA_APK_URL = "apk_url"
        private const val EXTRA_TAG = "tag"

        /** 从任意上下文拉起下载（内部处理前台服务启动与失败回落）。 */
        fun start(ctx: Context, apkUrl: String, tag: String) {
            val intent = Intent(ctx, UpdateDownloadService::class.java)
                .putExtra(EXTRA_APK_URL, apkUrl)
                .putExtra(EXTRA_TAG, tag)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "startForegroundService failed, fallback startService", e)
                runCatching { ctx.startService(intent) }
            }
        }
    }

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var tag: String = ""
    private var lastPercent = Int.MIN_VALUE
    private var lastNotifyAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val apkUrl = intent?.getStringExtra(EXTRA_APK_URL)
        if (apkUrl.isNullOrBlank()) {
            // 空启动（系统重建等）不做任何事，立即退出，避免留下一条空通知
            stopSelf()
            return START_NOT_STICKY
        }
        // 已经在下载：重复点「下载」不该再起一条传输（两个写同一 .tmp 会互相破坏）
        if (job?.isActive == true) return START_NOT_STICKY
        tag = intent.getStringExtra(EXTRA_TAG) ?: ""
        // 必须在本方法返回前进入前台，否则 startForegroundService 会触发 ANR
        startForeground(NOTIFICATION_ID, buildProgressNotification("正在连接服务器…", 0, 0L, 0L, true))

        val s = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scope = it }
        job = s.launch {
            var ok = false
            try {
                ok = UpdateChecker.downloadAndInstall(
                    context = applicationContext,
                    apkUrl = apkUrl,
                    tag = tag,
                    onProgress = { percent, downloaded, total -> pushProgress(percent, downloaded, total) }
                )
            } catch (e: Throwable) {
                Log.w(TAG, "download failed", e)
            }
            finish(ok)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // 服务被系统回收 / 用户划掉任务时，别把半截文件留在盘上
        UpdateChecker.cancelDownload()
        job?.cancel()
        scope?.cancel()
        super.onDestroy()
    }

    private fun finish(ok: Boolean) {
        val manager = getSystemService(NotificationManager::class.java)
        if (ok && UpdateChecker.downloadCompleted) {
            manager.notify(NOTIFICATION_ID, buildResultNotification(true))
        } else {
            val reason = UpdateChecker.errorMessage.ifBlank { if (ok) "" else "下载中断" }
            manager.notify(NOTIFICATION_ID, buildResultNotification(false, reason))
        }
        // 通知留在栏里让用户点「安装 / 重试」，服务本身退出
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun pushProgress(percent: Int, downloaded: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        // 通知是跨进程事务，别每个 8KB 推一次：进度没变且距上次不足 400ms 就跳过
        if (percent == lastPercent && now - lastNotifyAt < 400L) return
        lastPercent = percent
        lastNotifyAt = now
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildProgressNotification(null, percent, downloaded, total, true))
    }

    private fun buildProgressNotification(
        textOverride: String?,
        percent: Int,
        downloaded: Long,
        total: Long,
        ongoing: Boolean
    ): Notification {
        val title = if (tag.isNotBlank()) "正在下载 Lin-Shizuku $tag" else "正在下载更新包"
        val text = textOverride ?: buildString {
            if (percent >= 0) append("$percent%") else append("正在连接服务器…")
            if (total > 0L) {
                if (isNotEmpty()) append(" · ")
                append("${human(downloaded)} / ${human(total)}")
            }
        }
        val builder = newBuilder().apply {
            setContentTitle(title)
            setContentText(text)
            setSmallIcon(R.drawable.ic_notification)
            setOngoing(ongoing)
            setOnlyAlertOnce(true)
            setContentIntent(openAboutPendingIntent())
            if (percent >= 0) setProgress(100, percent.coerceIn(0, 100), false) else setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun buildResultNotification(ok: Boolean, reason: String = ""): Notification {
        val builder = newBuilder().apply {
            setSmallIcon(R.drawable.ic_notification)
            setOngoing(false)
            setAutoCancel(true)
            setContentIntent(openAboutPendingIntent())
            if (ok) {
                setContentTitle("Lin-Shizuku $tag 下载完成")
                setContentText("点击打开软件更新页安装")
            } else {
                setContentTitle("更新包下载失败")
                setContentText(reason.ifBlank { "点击重试" }.take(80))
            }
        }
        return builder.build()
    }

    private fun openAboutPendingIntent(): PendingIntent {
        val intent = Intent(this, AboutActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun newBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID, "更新下载", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "下载软件更新包时的进度通知"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
