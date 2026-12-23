package moe.shizuku.privileged.api.util

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 1.1.9.2（lin.core）导入通道：把 1.1.9.1 过渡版导出的迁移备份还原到新包。
 *
 * 备份位置：Download/LinCore迁移备份 目录下的 zip（MediaStore 写入的公共下载目录）。
 * 结构约定（由 MigrationExport 生成）：
 *   internal/shared_prefs/...  -> /data/user/0/lin.core/shared_prefs/...
 *   internal/files/...         -> /data/user/0/lin.core/files/...
 *   internal/databases/...     -> /data/user/0/lin.core/databases/...
 *   external/...               -> /storage/emulated/0/Android/data/lin.core/...
 *
 * 读取策略：旧包通过 MediaStore 写入的文件跨应用不可直读（分区存储），
 * 先按 MediaStore 记录尝试打开；抛 SecurityException 时返回 needPick，
 * 由界面回退到系统文件选择器（SAF）。
 */
object MigrationImport {

    const val FOLDER = MigrationExport.FOLDER

    data class BackupInfo(
        val uri: Uri,
        val name: String,
        val size: Long,
        val addedAtMillis: Long,
        /** true = 来自 MediaStore 记录，跨包直读可能被拒 */
        val fromMediaStore: Boolean
    )

    data class ImportResult(
        val ok: Boolean,
        val needPick: Boolean = false,
        val fileCount: Long = 0,
        val message: String = ""
    )

    /** 查 Download/LinCore迁移备份 下最新的一份 zip；没有返回 null。 */
    fun findLatestBackup(context: Context): BackupInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_ADDED
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND " +
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%$FOLDER%", "%.zip")
            runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    "${MediaStore.Downloads.DATE_ADDED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: ""
                        val size = c.getLong(2)
                        val added = c.getLong(3) * 1000L
                        if (name.isNotBlank() && size > 0) {
                            return BackupInfo(
                                ContentUris.withAppendedId(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, id
                                ),
                                name, size, added, true
                            )
                        }
                    }
                }
            }
        }
        // 低版本或 MediaStore 无记录时走文件路径（Android 10 以下可直接读公共目录）
        runCatching {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                FOLDER
            )
            val latest = dir.listFiles { f -> f.isFile && f.name.endsWith(".zip", true) }
                ?.maxByOrNull { it.lastModified() }
            if (latest != null) {
                return BackupInfo(
                    Uri.fromFile(latest), latest.name, latest.length(),
                    latest.lastModified(), false
                )
            }
        }
        return null
    }

    /** 执行还原。会阻塞 IO，调用方放到后台线程。 */
    fun importFrom(context: Context, uri: Uri): ImportResult {
        return try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return ImportResult(false, message = "无法打开备份文件")
            input.use { raw ->
                ZipInputStream(raw).use { zip ->
                    var count = 0L
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.name ?: run { zip.closeEntry(); continue }
                        if (entry.isDirectory || name == "manifest.json") {
                            zip.closeEntry()
                            continue
                        }
                        val target = resolveTarget(context, name)
                        if (target != null && withinSandbox(context, target)) {
                            runCatching {
                                target.parentFile?.mkdirs()
                                target.outputStream().use { out -> zip.copyTo(out) }
                            }.onSuccess { count++ }
                        }
                        zip.closeEntry()
                    }
                    ImportResult(true, fileCount = count)
                }
            }
        } catch (e: SecurityException) {
            // 跨应用读公共下载目录被拒，交给 SAF 让用户显式授权
            ImportResult(false, needPick = true, message = "需要你手动选择备份文件")
        } catch (e: Throwable) {
            ImportResult(false, message = "迁移失败：${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun resolveTarget(context: Context, entry: String): File? {
        val dataDir = context.dataDir
        val filesDir = context.filesDir
        val extRoot = runCatching { context.getExternalFilesDir(null)?.parentFile }.getOrNull()
        return when {
            entry.startsWith("internal/shared_prefs/") ->
                File(dataDir, "shared_prefs/" + entry.removePrefix("internal/shared_prefs/"))
            entry.startsWith("internal/files/") ->
                File(filesDir, entry.removePrefix("internal/files/"))
            entry.startsWith("internal/databases/") ->
                File(dataDir, "databases/" + entry.removePrefix("internal/databases/"))
            entry.startsWith("external/") -> extRoot?.let { File(it, entry.removePrefix("external/")) }
            else -> null
        }
    }

    /** Zip Slip 防护：解出的真实路径必须落在应用自己的沙盒根内。 */
    private fun withinSandbox(context: Context, target: File): Boolean {
        val canonical = runCatching { target.canonicalPath }.getOrNull() ?: return false
        val roots = listOfNotNull(
            runCatching { context.dataDir.canonicalPath }.getOrNull(),
            runCatching { context.getExternalFilesDir(null)?.parentFile?.canonicalPath }.getOrNull()
        )
        return roots.any { canonical.startsWith("$it/") }
    }

    /** 本地是否已经有旧数据（有模块目录就认为已迁移过，避免覆盖）。 */
    fun hasLocalData(context: Context): Boolean =
        File(context.filesDir, "lin-modules").exists() &&
            (File(context.filesDir, "lin-modules").list()?.isNotEmpty() == true)
}
