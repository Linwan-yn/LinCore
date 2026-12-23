package moe.shizuku.privileged.api.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * GitHub Release 检查工具：支持直连 + 国内代理兜底，能检测预发布版本。
 * 内置下载器，不依赖系统 DownloadManager。
 * 下载到应用专属外部目录，避免 Scoped Storage 权限问题。
 */
object UpdateChecker {

    /**
     * 数值化版本比较（70 轮）：a > b 返回 1，a < b 返回 -1，相等返回 0。
     * 用于「云端 tag vs 本地版本」，避免仅做「!=」比较导致本地比云端新时误报更新。
     */
    fun compareVersion(a: String, b: String): Int {
        // 云端 tag 形如 v1.1.8，本地 versionName 是 1.1.9.1；
        // 不去 v 前缀时 "v1" 会被 toIntOrNull 判成 0，导致 v1.x 永远小于 1.x、检测不到更新
        fun norm(s: String) = s.trim()
            .removePrefix("v").removePrefix("V")
            .split(".")
            .map { it.toIntOrNull() ?: 0 }
        val pa = norm(a)
        val pb = norm(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    data class ReleaseInfo(
        val tag: String,
        val publishedAt: String,
        val htmlUrl: String,
        val apkUrl: String,
        val body: String = "",
        /** APK 附件累计下载量（GitHub assets download_count；源码包不计入）。 */
        val downloadCount: Int = 0
    )

    @Volatile
    var progress: Int = -1
        private set

    @Volatile
    var isDownloading: Boolean = false
        private set

    @Volatile
    var downloadFailed: Boolean = false

    @Volatile
    var downloadCompleted: Boolean = false

    @Volatile
    var errorMessage: String = ""
        private set

    @Volatile
    var installedFile: File? = null

    /** 下载中断标志：前台服务销毁或用户取消时置 true，读写循环见旗即退。 */
    @Volatile
    var cancelRequested = false
        private set

    /**
     * 更新源仓库，按优先级排列：
     * - LinCore      ：1.1.9.2 起的发布仓库
     * - Lin-Shizuku  ：1.1.9.1 及以前的历史仓库
     * 两个仓库都要查并合并，否则改名后历史版本记录会整段消失。
     */
    private val updateRepos = listOf("Linwan-yn/LinCore", "Linwan-yn/Lin-Shizuku")

    /** 直连 + 5 个 GitHub 代理（国内直连 api.github.com 常被限流或超时） */
    private val apiMirrors = listOf(
        "",
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://mirror.ghproxy.com/",
        "https://ghps.cc/",
        "https://gh.api.99988866.xyz/"
    )

    private fun endpointsFor(repo: String): List<String> =
        apiMirrors.map { prefix -> prefix + "https://api.github.com/repos/" + repo + "/releases?per_page=30" }

    /** 拉取两个仓库的全部历史版本（非 draft、含 APK 附件），按版本号倒序。 */
    fun fetchReleases(): List<ReleaseInfo> {
        val merged = LinkedHashMap<String, ReleaseInfo>()
        var lastError: Exception? = null
        for (repo in updateRepos) {
            for (endpoint in endpointsFor(repo)) {
                try {
                    val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        requestMethod = "GET"
                        setRequestProperty("Accept", "application/vnd.github.v3+json")
                        setRequestProperty("User-Agent", "LinCore-App")
                    }
                    val code = conn.responseCode
                    val body = if (code in 200..299) conn.inputStream.bufferedReader().readText()
                    else conn.errorStream?.bufferedReader()?.readText() ?: ""
                    conn.disconnect()
                    if (code !in 200..299 || body.isBlank()) continue
                    val arr = JSONArray(body)
                    // 200 + 空数组 = 该仓库还没发过 release（新建的 LinCore 就是这种），换下一个仓库
                    if (arr.length() == 0) break
                    for (i in 0 until arr.length()) {
                        val json = arr.getJSONObject(i)
                        if (json.optBoolean("draft", false)) continue
                        val tag = json.optString("tag_name", "")
                        val pub = json.optString("published_at", "")
                        val html = json.optString(
                            "html_url",
                            "https://github.com/" + repo + "/releases/latest"
                        )
                        var apkUrl = ""
                        var dlCount = 0
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            for (j in 0 until assets.length()) {
                                val a = assets.getJSONObject(j)
                                if (a.optString("name", "").endsWith(".apk")) {
                                    if (apkUrl.isBlank()) apkUrl = a.optString("browser_download_url", "")
                                    dlCount += a.optInt("download_count", 0)
                                }
                            }
                        }
                        if (tag.isNotBlank() && apkUrl.isNotBlank()) {
                            merged[tag] = ReleaseInfo(tag, pub, html, apkUrl, json.optString("body", ""), dlCount)
                        }
                    }
                    break // 该仓库已拿到数据，不再试其它镜像
                } catch (e: Exception) {
                    lastError = e
                }
            }
        }
        if (merged.isEmpty()) throw lastError ?: RuntimeException("所有更新源均不可用")
        return merged.values.sortedWith(Comparator { a, b ->
            val c = compareVersion(b.tag, a.tag)
            if (c != 0) c else b.publishedAt.compareTo(a.publishedAt)
        })
    }

    /** 最新版本 = fetchReleases 的第一个（已按版本号倒序）。 */
    fun fetchLatest(): ReleaseInfo =
        fetchReleases().firstOrNull() ?: throw RuntimeException("仓库暂无可用版本")

    /** 应用专属下载目录 */
    private fun getDownloadDir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "apks").apply { mkdirs() }

    // P1-2 修复：校验 APK 签名与当前已安装版本一致。
    // 任何代理/镜像都是中间人，仅校验 PK 头（2 字节）无法防投毒；
    // 签名一致才是"官方同源"的可信证据，不一致直接拒绝安装。
    @Suppress("DEPRECATION")
    private fun verifyApkSignature(context: Context, file: File): Boolean {
        return try {
            val pm = context.packageManager
            val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                ?: return false
            val installedSigs = installed.signatures?.map { it.toByteArray().sha256() } ?: return false
            if (installedSigs.isEmpty()) return false
            val archive = pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNATURES)
                ?: return false
            val archiveSigs = archive.signatures?.map { it.toByteArray().sha256() } ?: return false
            archiveSigs.any { it in installedSigs }
        } catch (_: Throwable) {
            false
        }
    }

    private fun ByteArray.sha256(): String {
        return try {
            MessageDigest.getInstance("SHA-256").digest(this)
                .joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            ""
        }
    }

    /** 检查本地是否已有该版本的 APK（应用专属目录，始终可读） */
    fun checkExistingApk(context: Context, apkUrl: String): File? {
        val fileName = apkUrl.substringAfterLast('/').substringBefore('?').ifBlank { return null }
        val file = File(getDownloadDir(context), fileName)
        if (!file.exists() || file.length() < 100_000) return null
        return try {
            file.inputStream().use {
                val b1 = it.read()
                val b2 = it.read()
                if (b1 == 0x50 && b2 == 0x4B && verifyApkSignature(context, file)) file else null
            }
        } catch (_: Exception) { null }
    }

    /**
     * 下载并校验更新包。
     *
     * 1.1.9.3：从 Activity 改成 Context —— 下载改由前台服务 [moe.shizuku.privileged.api.core.UpdateDownloadService]
     * 承载，页面退出、App 切后台都不再打断传输（原来绑在 rememberCoroutineScope 上，
     * 离开「软件更新」页协程就被取消，这就是后台下载断开的直接原因）。
     * onProgress 供宿主推通知进度；cancelRequested 供 onDestroy 时中断。
     */
    suspend fun downloadAndInstall(
        context: Context,
        apkUrl: String,
        tag: String,
        onProgress: (percent: Int, downloaded: Long, total: Long) -> Unit = { _, _, _ -> },
        onSuccess: () -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        cancelRequested = false
        downloadFailed = false
        downloadCompleted = false
        installedFile = null
        errorMessage = ""
        val urls = listOf(
            apkUrl, // P1-2 修复：官方 GitHub 直连优先，代理仅作兜底
            "https://gh-proxy.com/$apkUrl",
            "https://ghproxy.net/$apkUrl",
            "https://mirror.ghproxy.com/$apkUrl",
            "https://ghps.cc/$apkUrl",
            "https://gh.api.99988866.xyz/$apkUrl"
        ).filter { it.startsWith("https://") } // P1-2 修复：仅允许 HTTPS，杜绝明文投毒
        val downloadDir = getDownloadDir(context)
        val fileName = apkUrl.substringAfterLast('/').substringBefore('?').ifBlank { "lin-shizuku-update.apk" }
        val file = File(downloadDir, fileName)

        for (downloadUrl in urls) {
            if (cancelRequested) break
            try {
                isDownloading = true
                downloadFailed = false
                progress = -2
                if (file.exists()) file.delete()

                val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 20_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                    setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
                    instanceFollowRedirects = true
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    errorMessage = "HTTP $code: $downloadUrl"
                    conn.disconnect()
                    continue
                }
                progress = 0
                val total = conn.contentLengthLong
                var downloaded = 0L
                var aborted = false
                val tmpFile = File(downloadDir, "$fileName.tmp")
                if (tmpFile.exists()) tmpFile.delete()
                conn.inputStream.use { input ->
                    tmpFile.outputStream().use { output ->
                        val buf = ByteArray(8192)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            if (cancelRequested) { aborted = true; break }
                            output.write(buf, 0, n)
                            downloaded += n
                            val pct = if (total > 0) ((downloaded * 100) / total).toInt() else -1
                            if (total > 0) progress = pct
                            onProgress(pct, downloaded, total)
                        }
                    }
                }
                conn.disconnect()
                if (aborted) {
                    if (tmpFile.exists()) tmpFile.delete()
                    isDownloading = false
                    progress = -1
                    downloadFailed = true
                    errorMessage = "已取消"
                    return@withContext false
                }
                if (tmpFile.exists() && tmpFile.length() > 100_000) {
                    val validApk = try {
                        tmpFile.inputStream().use {
                            val b1 = it.read()
                            val b2 = it.read()
                            b1 == 0x50 && b2 == 0x4B
                        }
                    } catch (_: Exception) { false }
                    if (!validApk) {
                        errorMessage = "下载的文件不是有效的 APK"
                        if (tmpFile.exists()) tmpFile.delete()
                        continue
                    }
                    // P1-2 修复：签名完整性校验——与已安装版本签名一致才允许安装。
                    // 校验失败说明文件被劫持/投毒（非官方同源），直接终止，不再尝试其他代理。
                    if (!verifyApkSignature(context, tmpFile)) {
                        errorMessage = "下载的 APK 签名与当前版本不一致，已拒绝安装（可能被劫持/投毒）"
                        if (tmpFile.exists()) tmpFile.delete()
                        isDownloading = false
                        progress = -1
                        downloadFailed = true
                        return@withContext false
                    }
                    if (file.exists()) file.delete()
                    tmpFile.renameTo(file)
                    installedFile = file
                    downloadCompleted = true
                    isDownloading = false
                    progress = -1
                    onSuccess()
                    return@withContext true
                } else {
                    errorMessage = "文件过小 (${tmpFile.length()} bytes): $downloadUrl"
                    if (tmpFile.exists()) tmpFile.delete()
                }
            } catch (e: Exception) {
                errorMessage = e.javaClass.simpleName + ": " + (e.message ?: "")
                continue
            }
        }
        isDownloading = false
        progress = -1
        downloadFailed = true
        return@withContext false
    }

    /** 请求中断正在进行的下载（前台服务 onDestroy / 用户取消时调用）。 */
    fun cancelDownload() {
        cancelRequested = true
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun requestInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    private fun tryInstall(context: Context, file: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    /** 安装已下载的包。context 可以是 Activity，也可以是服务/应用上下文（内部已带 NEW_TASK）。 */
    fun installApk(context: Context): Boolean {
        val file = installedFile ?: return false
        if (!canInstallPackages(context)) {
            requestInstallPermission(context)
            return false
        }
        tryInstall(context, file)
        return true
    }
}
