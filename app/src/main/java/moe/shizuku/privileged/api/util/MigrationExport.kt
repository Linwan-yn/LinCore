package moe.shizuku.privileged.api.util

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 1.1.9.1 过渡版专用：把当前包名下的用户数据导出一份迁移备份。
 *
 * 背景：1.1.9.2 起 applicationId 由 moe.shizuku.privileged.api 切到 lin.core。
 * Android 卸载旧包时会连带删除 /data/data/<pkg> 与 Android/data/<pkg>，
 * 模块、脚本、授权记录、设置、日志会一起消失，所以必须在旧包里先导出，
 * 再由新版的导入通道还原。
 *
 * 导出口径（只取用户资产，不取可重建的缓存）：
 *   internal/shared_prefs  设置、授权记录、更新检查状态
 *   internal/files         模块目录 lin-modules、自定义脚本、安全 APK 等
 *   internal/databases     数据库（若有）
 *   external/              外部专属目录：日志.log、lin-scripts
 * 排除 apks（更新下载的安装包，可重新下载）。
 */
object MigrationExport {

    /** 下载目录下的子目录名 */
    const val FOLDER = "LinCore迁移备份"

    data class Result(
        val ok: Boolean,
        /** 面向用户展示的位置 */
        val displayPath: String,
        val message: String,
        val fileCount: Long = 0
    )

    /**
     * 执行导出。会阻塞 IO，调用方需放到后台线程。
     * 优先写公共下载目录（Android 10+ 走 MediaStore，不需要存储权限），
     * 失败时回落到应用外部专属目录，保证至少能落一份。
     */
    fun exportAll(context: Context): Result {
        val app = context.applicationContext
        val version = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull() ?: "unknown"
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val name = "LinCore-迁移备份-$version-$stamp.zip"

        var fileCount = 0L
        val writer: (OutputStream) -> Unit = { raw ->
            ZipOutputStream(raw).use { zip ->
                val dataDir = File(app.dataDir.absolutePath)
                fileCount += addTree(zip, File(dataDir, "shared_prefs"), "internal/shared_prefs")
                fileCount += addTree(zip, File(dataDir, "files"), "internal/files") { it.name == "apks" }
                fileCount += addTree(zip, File(dataDir, "databases"), "internal/databases")
                val extRoot = app.getExternalFilesDir(null)?.parentFile
                if (extRoot != null) {
                    fileCount += addTree(zip, extRoot, "external") { it.name == "apks" }
                }
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(
                    buildManifest(
                        packageName = app.packageName,
                        versionName = version,
                        exportedAt = System.currentTimeMillis(),
                        fileCount = fileCount
                    ).toByteArray(Charsets.UTF_8)
                )
                zip.closeEntry()
            }
        }

        val toDownloads = runCatching { writeToDownloads(app, name, writer) }
        toDownloads.getOrNull()?.let {
            return Result(true, "Download/$FOLDER/$name", "已导出", fileCount)
        }

        val fallback = runCatching { writeToAppDir(app, name, writer) }
        fallback.getOrNull()?.let {
            return Result(true, it.absolutePath, "已导出（公共下载目录不可写，已存到应用目录）", fileCount)
        }

        val err = fallback.exceptionOrNull() ?: toDownloads.exceptionOrNull()
        return Result(false, "", "导出失败：${err?.javaClass?.simpleName ?: "未知错误"}", fileCount)
    }

    /** Android 10+ 走 MediaStore.Downloads，免存储权限；低版本写公共下载目录。 */
    private fun writeToDownloads(context: Context, name: String, writer: (OutputStream) -> Unit): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在下载目录创建文件")
            try {
                resolver.openOutputStream(uri)?.use(writer) ?: throw IOException("下载目录不可写")
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            return uri.toString()
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建下载目录")
        File(dir, name).outputStream().use(writer)
        return name
    }

    private fun writeToAppDir(context: Context, name: String, writer: (OutputStream) -> Unit): File {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "migration-backup")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建备份目录")
        val f = File(dir, name)
        f.outputStream().use(writer)
        return f
    }

    private fun addTree(
        zip: ZipOutputStream,
        dir: File,
        entryRoot: String,
        skipDir: (File) -> Boolean = { false }
    ): Long {
        if (!dir.exists() || !dir.isDirectory) return 0L
        var n = 0L
        dir.listFiles()?.forEach { f ->
            if (skipDir(f)) return@forEach
            val entry = "$entryRoot/${f.name}"
            if (f.isDirectory) {
                n += addTree(zip, f, entry, skipDir)
            } else {
                // 单个文件读失败（权限/符号链接/被占用）不影响整包
                val ok = runCatching {
                    f.inputStream().use { input ->
                        zip.putNextEntry(ZipEntry(entry))
                        input.copyTo(zip)
                        zip.closeEntry()
                    }
                }.isSuccess
                if (ok) n++
            }
        }
        return n
    }

    private fun buildManifest(
        packageName: String,
        versionName: String,
        exportedAt: Long,
        fileCount: Long
    ): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(exportedAt))
        return buildString {
            append("{\n")
            append("  \"app\": \"LinCore\",\n")
            append("  \"fromPackage\": \"").append(packageName).append("\",\n")
            append("  \"toPackage\": \"lin.core\",\n")
            append("  \"versionName\": \"").append(versionName).append("\",\n")
            append("  \"exportedAt\": \"").append(time).append("\",\n")
            append("  \"exportedAtMillis\": ").append(exportedAt).append(",\n")
            append("  \"fileCount\": ").append(fileCount).append(",\n")
            append("  \"layout\": [\"internal/shared_prefs\", \"internal/files\", \"internal/databases\", \"external\"]\n")
            append("}\n")
        }
    }
}
