package moe.shizuku.privileged.api.core

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 统一诊断日志：只写应用专属外部目录 `<externalFilesDir>/日志.log` 一份。
 *
 * 设计约定：
 *  - 不依赖「所有文件访问」权限，也不写公共存储根目录 /storage/emulated/0/日志.log；
 *  - 首选目录 App 是 owner，任意可写，无需额外授权；
 *  - **不再回落内部私有目录** `filesDir/日志.log`：两份日志会把同一条时间轴劈开，
 *    排障要在两个路径各看一次再自己对时间。外部暂不可用时先放内存缓冲，拿到目录后补写；
 *  - [primaryDir] / [internalDir] 必须在 Application.onCreate 初始化，覆盖主进程、:guard、
 *    开机自启等所有上下文，避免日志在非主界面进程被丢弃。
 *
 * [internalDir] 现在只用于一件事：启动时把历史版本遗留在内部的那份日志并入外部
 * （见 [mergeInternalIntoExternal]），不再作为写入目标。
 *
 * 性能：热路径减载——SimpleDateFormat 复用单例（临界区内使用，线程安全）；
 * 超限检查由 bufferedReader 计数，行数超限才重写文件。
 */
object DiagnosticLog {

    private const val FILE_NAME = "日志.log"
    private const val MAX_LINES = 3000
    private const val TAG = "DiagnosticLog"
    private val lock = Any()

    /** 外部目录暂不可用（开机自启早期、外部存储挂载中）时的内存缓冲。
     *  只写外部一份，所以不落内部文件；拿到目录后整体补写。进程被杀会丢这部分，可接受。 */
    private val pending = ArrayDeque<String>()
    private const val MAX_PENDING = 800

    /** 首选目录（外部专属 files/）。 */
    private var primaryDir: File? = null

    /** 内部私有 files/ —— 仅作为历史残留的合并来源，不再写入。 */
    private var internalDir: File? = null

    /** 格式化器单例；仅在 [lock] 临界区内使用，线程安全。 */
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    /** 设首选目录（外部专属）；兼容旧调用点。目录就绪时补写缓冲。 */
    fun setFallbackDir(dir: File?) {
        synchronized(lock) {
            primaryDir = dir
            val primary = fileOf(dir)
            if (primary != null) flushPending(primary)
        }
    }

    /** 设内部目录（仅作为历史残留的合并来源，非写入目标）。 */
    fun setInternalFallback(dir: File?) {
        internalDir = dir
    }

    private fun fileOf(dir: File?): File? = dir?.let { File(it, FILE_NAME) }

    /**
     * 把内部私有目录残留的日志并入外部专属日志，成功后删除内部那份。
     *
     * 背景：历史版本在外部目录不可写时会回落写 `filesDir/日志.log`，日志于是被劈成两份，
     * 排障要在两个路径各看一次、还要自己对时间轴。现在 [append] 只写外部，这里负责把
     * 老版本留下的那份一次性并进来，之后内部不再产生新文件。
     *
     * 多进程安全：内部文件先原子 rename 成 `.merging` 抢占，只有 rename 成功的一方负责合并，
     * `:guard` 等其它进程 rename 失败直接跳过，不会重复写入。进程中途被杀留下的
     * `.merging` 会在下次启动时被当作源继续处理，不丢内容。
     */
    fun mergeInternalIntoExternal() {
        synchronized(lock) {
            val primary = fileOf(primaryDir) ?: return
            val internal = fileOf(internalDir) ?: return
            if (internal.canonicalPathOrNull() == primary.canonicalPathOrNull()) return

            val staged = File(internal.parentFile, "$FILE_NAME.merging")
            val source: File = when {
                staged.exists() -> staged                       // 上次合并中途被杀，接着做
                !internal.exists() -> return
                internal.renameTo(staged) -> staged             // 抢占成功，由本进程合并
                else -> return                                  // 别的进程已接管
            }

            try {
                if (source.length() <= 0L) {
                    source.delete()
                    return
                }
                val internalText = source.readText()
                primary.parentFile?.mkdirs()
                // 内部日志来自「外部不可写」的时段，时间上更早，拼在最前面。
                val existing = if (primary.exists()) primary.readText() else ""
                val lines = (internalText + existing).split("\n").filter { it.isNotEmpty() }
                val kept = if (lines.size > MAX_LINES) lines.takeLast(MAX_LINES) else lines
                primary.writeText(kept.joinToString("\n") + if (kept.isEmpty()) "" else "\n")
                source.delete()
                Log.i(TAG, "内部日志已并入外部：${kept.size} 行 -> ${primary.absolutePath}")
            } catch (e: Throwable) {
                // 写外部失败：回滚，保证内部日志不丢，下次启动再试。
                runCatching { source.renameTo(internal) }
                Log.w(TAG, "内部日志合并失败，已回滚：${e.javaClass.simpleName}")
            }
        }
    }

    private fun File.canonicalPathOrNull(): String? =
        runCatching { canonicalPath }.getOrNull()

    /**
     * 追加一行（带时间戳），只写外部专属目录一份。
     * 外部目录尚未就绪或当前不可写时进内存缓冲，下次可写时整体补写。
     */
    fun append(line: String) {
        val time = timeFormat.format(Date())
        val content = "$time $line\n"
        synchronized(lock) {
            val primary = fileOf(primaryDir)
            if (primary != null) {
                // 先把积压的缓冲补写进去，再写当前行，保证顺序。
                if (flushPending(primary) && tryWrite(primary, content)) return
            }
            enqueue(content)
            Log.w(TAG, "诊断日志暂存内存（外部目录不可用）：${line.take(60)}")
        }
    }

    private fun enqueue(content: String) {
        if (pending.size >= MAX_PENDING) pending.removeFirst()
        pending.addLast(content)
    }

    /** 把缓冲整体写入；成功清空返回 true，失败保留内容和顺序返回 false。 */
    private fun flushPending(primary: File): Boolean {
        if (pending.isEmpty()) return true
        val text = pending.joinToString("")
        return if (tryWrite(primary, text)) {
            pending.clear()
            true
        } else false
    }

    /**
     * 向指定文件追加一行；成功返回 true，任何异常返回 false（不抛给外层调用方）。
     * 行数超 [MAX_LINES] 才重写截断。
     */
    private fun tryWrite(target: File, content: String): Boolean {
        return try {
            target.parentFile?.mkdirs()
            if (target.exists() && target.length() > 0) {
                var lineCount = 0
                target.bufferedReader().use { r ->
                    while (r.readLine() != null) lineCount++
                }
                if (lineCount > MAX_LINES) {
                    target.writeText(target.readLines().takeLast(MAX_LINES).joinToString("\n") + "\n")
                }
            }
            target.appendText(content)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
