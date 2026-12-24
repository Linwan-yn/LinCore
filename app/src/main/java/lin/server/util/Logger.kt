package lin.server.util

import android.os.Bundle
import android.os.IBinder
import android.util.Log
import rikka.hidden.compat.ActivityManagerApis
import lin.server.api.IContentProviderUtils
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

data class LogEntry(
    val timestamp: Long,
    val level: Int,
    val tag: String?,
    val message: String
) {
    fun getLevelName(): String = when (level) {
        Log.VERBOSE -> "V"
        Log.DEBUG -> "D"
        Log.INFO -> "I"
        Log.WARN -> "W"
        Log.ERROR -> "E"
        else -> "?"
    }

    fun format(): String {
        val dateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
        return "${dateFormat.format(Date(timestamp))} ${getLevelName()}/$tag: $message"
    }
}

class Logger(private val tag: String?) {

    companion object {
        private const val MAX_LOG_ENTRIES = 500
        private const val MAX_MESSAGE_LENGTH = 512
        private const val PROVIDER = "lin.core.lin"
        // 有界环形缓冲：写多读少的日志场景，ArrayDeque 避免 CopyOnWriteArrayList 每次写复制整个数组
        private val logBuffer = ArrayDeque<LogEntry>()
        // 攒批队列：日志高频时避免每条日志一次跨进程 Binder 事务（服务端 CPU 热点之一）
        private val pendingBatch = LinkedBlockingQueue<String>()
        private val flushThread = Thread({ flushLoop() }, "stellar-log-flush").apply {
            isDaemon = true
            start()
        }
        private var providerReady = false

        /** 单线程批量回传：每 150ms 把攒下的日志一次性通过 provider 传给 App 进程。 */
        private fun flushLoop() {
            while (true) {
                try {
                    Thread.sleep(150)
                    val batch = ArrayList<String>(64)
                    pendingBatch.drainTo(batch, 256)
                    if (batch.isNotEmpty()) {
                        callProviderBatch(batch)
                    }
                } catch (t: Throwable) {
                    // 守护线程：异常吞掉避免退出循环
                }
            }
        }

        fun initProvider() {
            providerReady = true
        }

        private fun callProviderBatch(lines: List<String>): Bundle? {
            val token: IBinder? = null
            var provider: android.content.IContentProvider? = null
            return try {
                provider = ActivityManagerApis.getContentProviderExternal(PROVIDER, 0, token, PROVIDER)
                    ?: return null
                val extras = Bundle().apply {
                    putStringArray("logs", lines.toTypedArray())
                }
                IContentProviderUtils.callCompat(provider, null, PROVIDER, "saveLogs", null, extras)
            } catch (_: Throwable) {
                null
            } finally {
                if (provider != null) {
                    try { ActivityManagerApis.removeContentProviderExternal(PROVIDER, token) } catch (_: Throwable) {}
                }
            }
        }

        @JvmStatic
        fun getLogsSince(sinceTimestamp: Long): List<String> =
            synchronized(logBuffer) {
                logBuffer.filter { it.timestamp >= sinceTimestamp }.map { it.format() }
            }

        @JvmStatic
        fun getLogs(): List<LogEntry> = synchronized(logBuffer) { logBuffer.toList() }

        @JvmStatic
        fun getLogsFormatted(): List<String> = synchronized(logBuffer) { logBuffer.map { it.format() } }

        @JvmStatic
        fun clearLogs() {
            synchronized(logBuffer) { logBuffer.clear() }
            pendingBatch.clear()
            if (!providerReady) return
            try {
                val token: IBinder? = null
                var provider: android.content.IContentProvider? = null
                try {
                    provider = ActivityManagerApis.getContentProviderExternal(PROVIDER, 0, token, PROVIDER)
                        ?: return
                    IContentProviderUtils.callCompat(provider, null, PROVIDER, "clearLogs", null, Bundle())
                } finally {
                    if (provider != null) {
                        try { ActivityManagerApis.removeContentProviderExternal(PROVIDER, token) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        @JvmStatic
        internal fun addLog(level: Int, tag: String?, message: String) {
            // 超长消息截断：防止超长日志（如大块输出）撑高服务端常驻内存
            val msg = if (message.length > MAX_MESSAGE_LENGTH) {
                message.substring(0, MAX_MESSAGE_LENGTH) + "…"
            } else message
            val entry = LogEntry(System.currentTimeMillis(), level, tag, msg)
            synchronized(logBuffer) {
                logBuffer.addLast(entry)
                while (logBuffer.size > MAX_LOG_ENTRIES) logBuffer.removeFirst()
            }
            // v5（MT 授权超时修复）：关键日志（I/W/E）同步落盘到
            // /data/local/tmp/LinCore/Lin/log/Lin_server_runtime.log，
            // 授权链路（权限请求/确认/通知客户端）均为 I 级，adb 直接 cat 即可
            // 定位卡点，不依赖管理器 UI 的日志导出。
            if (level >= Log.INFO) appendToRuntimeLog(entry.format())
            // 批量回传（不落盘本地文件，交由管理器侧诊断日志统一落盘）
            if (providerReady) pendingBatch.offer(entry.format())
        }

        /**
         * 确保日志文件对当前进程可写。旧实例（如以 root 启动）创建的文件可能是
         * root:root 644，当前 shell(2000) 实例只有 other 只读权限，append 会抛 EACCES。
         * 日志目录可写时直接 unlink 旧文件并以当前进程身份重建；删不掉则尝试放开写权限。
         * 返回 null 表示确实无法写入，调用方降级到 logcat 告警，不再静默吞掉。
         */
        private fun ensureWritableLogFile(f: java.io.File): java.io.File? {
            f.parentFile?.mkdirs()
            // 日志目录与文件一律放开到「任何服务端身份可写」。
            // root 起的服务端建的日志属主是 root（0644），之后无线调试通道以 shell(2000)
            // 接手同一个服务端时整条日志链会断：2026-12-22 10:35 实测 23780 每秒刷
            // `runtime 日志文件不可写`，launch.log / runtime.log 从 10:31 起一行没进，
            // 事后只剩 logcat 可查。
            // /data/local/tmp 本身是 0771 shell:shell，普通应用进不来，放开这一层不影响隔离。
            runCatching {
                f.parentFile?.let { d ->
                    d.setReadable(true, false)
                    d.setExecutable(true, false)
                    d.setWritable(true, false)
                }
            }
            if (!f.exists()) {
                runCatching { f.createNewFile() }
                runCatching {
                    f.setReadable(true, false)
                    f.setWritable(true, false)
                }
                return if (f.canWrite()) f else null
            }
            if (f.canWrite()) {
                // 已可写也补齐一次放开：本轮是 root 身份，正好把「下一轮 shell 身份要写」的坑填了
                runCatching {
                    f.setReadable(true, false)
                    f.setWritable(true, false)
                }
                return f
            }
            if (f.delete()) {
                runCatching { f.createNewFile() }
                runCatching { f.setWritable(true, false) }
                return if (f.canWrite()) f else null
            }
            runCatching { f.setWritable(true, false) }
            return if (f.canWrite()) f else null
        }

        /**
         * 原地收缩：保留尾部 [keepBytes]，不删除 inode。
         *
         * 为什么不能 `f.delete()`：native starter（liblin.so）在 exec app_process 前
         * 用 O_APPEND 把子进程的 stdout/stderr 指向同一个 launch.log。一旦 delete，
         * 那个 fd 仍指向已删除的 inode，服务端之后的崩溃栈、JVM 错误全部写进一个
         * 没有目录项的文件里，永久不可见；同时新建的同名文件与旧 fd 各写各的，
         * 日志会「突然变小然后停在某个大小」。
         * setLength(0) 复用同一 inode，O_APPEND 每次写前由内核 seek 到新末尾，两边都安全。
         */
        private fun truncateKeepTail(f: java.io.File, keepBytes: Long) {
            try {
                val len = f.length()
                if (len <= keepBytes) return
                java.io.RandomAccessFile(f, "rw").use { raf ->
                    val rawFrom = (len - keepBytes).coerceAtLeast(0L)
                    // v12（脏头修复）：按字节切会把多字节 UTF-8 字符劈成两半，新文件首字节
                    // 于是变成孤立的续字节（0x80..0xBF）。grep 在 UTF-8 locale 下遇到这种
                    // 非法序列会把**整个文件**判成 binary，取证脚本【9】段整段只输出
                    // 「Binary file ... matches」，服务端异常一行都看不到（v5.10 实测 203KB
                    // 的 Lin_server_runtime.log 首字节就是 0x8d，即「务」字的尾字节）。
                    // 这里向后对齐到下一个行首，保证收缩后的文件一定从行边界开始。
                    val from = alignToLineStart(raf, rawFrom, len)
                    val buf = ByteArray((len - from).toInt())
                    raf.seek(from)
                    raf.readFully(buf)
                    raf.setLength(0L)
                    raf.seek(0L)
                    raf.write(buf)
                }
            } catch (t: Throwable) {
                android.util.Log.w("Logger", "日志收缩失败(${f.name}): ${t.message}")
            }
        }

        /** 把 [from] 向后对齐到行首（`\n` 之后）。单行超过 8KB 或找不到换行时退回 [from]。 */
        private fun alignToLineStart(raf: java.io.RandomAccessFile, from: Long, len: Long): Long {
            if (from <= 0L) return 0L
            val one = ByteArray(1)
            raf.seek(from - 1L)
            raf.readFully(one)
            if (one[0] == '\n'.toByte()) return from
            raf.seek(from)
            var p = from
            val limit = minOf(len, from + 8192L)
            while (p < limit) {
                raf.readFully(one)
                if (one[0] == '\n'.toByte()) return p + 1L
                p++
            }
            return from
        }

        /** 已做过脏头检查的文件路径（每进程每文件只查一次，1 字节 pread 也不该每行做）。 */
        private val headHealed: MutableSet<String> =
            java.util.Collections.synchronizedSet(java.util.HashSet<String>())

        /** 一条完整日志行的时间戳开头：`MM-dd HH:mm:ss.SSS `。launch/stderr 后面直接跟正文。 */
        private val TS_PREFIX = Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d\\d\\d ")

        private fun indexOfNewline(buf: ByteArray, from: Int): Int {
            var i = from
            while (i < buf.size) {
                if (buf[i] == '\n'.toByte()) return i
                i++
            }
            return -1
        }

        /**
         * 修复「文件头不在行首」的历史脏头。两种形态都要管：
         *
         * 1. 首字节 0x80..0xBF（孤立 UTF-8 续字节）——截断点落在汉字中间，grep 会把
         *    **整个文件**判成 binary，取证脚本【9】段只输出「Binary file ... matches」。
         * 2. 首字节是普通 ASCII——截断点落在 ASCII 边界，不触发 binary，但首行是半句，
         *    例如 `utojs.autojs6:...`，前面少了 `12-21 08:41:xx.xxx I/UserServiceRecord: 清理残留: org.a`。
         *    只查首字节的办法认不出这种，必须按「首行是否以时间戳开头」判断。
         *
         * 做法：首行不是完整日志行时，一直丢到第一个「行首 + 时间戳」的位置；一段残缺的
         * 异常栈会被整段丢掉，保证文件从一个完整条目开始。找不到任何时间戳行则原样保留
         * （防止格式变更把整份日志清空）。重建复用同一 inode——不 delete，否则 native
         * starter 用 O_APPEND 持有的旧 fd 会指向已删除 inode（见 truncateKeepTail 注释）。
         */
        private fun healBrokenHead(f: java.io.File) {
            if (!headHealed.add(f.path)) return
            try {
                val len = f.length()
                if (!f.exists() || len < 2L) return
                // 热路径只读前 4KB：绝大多数情况下首行完整，不必把 200KB 全读进来
                val probeLen = minOf(len, 4096L).toInt()
                val probe = ByteArray(probeLen)
                java.io.RandomAccessFile(f, "r").use { it.readFully(probe) }
                val probeEol = indexOfNewline(probe, 0)
                if (probeEol < 0) {
                    android.util.Log.w("Logger", "日志前 4KB 无换行，跳过脏头检查: ${f.name}")
                    return
                }
                if (TS_PREFIX.containsMatchIn(String(probe, 0, probeEol, Charsets.UTF_8))) return

                // 首行已经不完整，读全文件定位第一个完整行
                val buf = ByteArray(len.toInt())
                java.io.RandomAccessFile(f, "r").use {
                    it.seek(0L)
                    it.readFully(buf)
                }
                var keepAt = -1
                var p = probeEol + 1
                while (p in 1 until buf.size) {
                    val eol = indexOfNewline(buf, p)
                    val lineEnd = if (eol < 0) buf.size else eol
                    if (TS_PREFIX.containsMatchIn(String(buf, p, lineEnd - p, Charsets.UTF_8))) {
                        keepAt = p
                        break
                    }
                    if (eol < 0) break
                    p = eol + 1
                }
                if (keepAt < 0) {
                    android.util.Log.w("Logger", "日志脏头但找不到完整时间戳行，原样保留: ${f.name}")
                    return
                }
                val keep = buf.copyOfRange(keepAt, buf.size)
                java.io.RandomAccessFile(f, "rw").use { raf ->
                    raf.setLength(0L)
                    raf.seek(0L)
                    raf.write(keep)
                }
                android.util.Log.w(
                    "Logger",
                    "已修复日志脏头（首字节 0x${Integer.toHexString(buf[0].toInt() and 0xFF)}，丢弃 ${keepAt} B 距首行不完整的前缀）: ${f.name}"
                )
            } catch (t: Throwable) {
                android.util.Log.w("Logger", "脏头修复失败(${f.name}): ${t.message}")
            }
        }

        /** 追加服务端运行日志到文件（1MB 内循环截断，不可写时降级到 logcat 告警）。 */
        private fun appendToRuntimeLog(line: String) {
            try {
                val f = ensureWritableLogFile(
                    java.io.File("/data/local/tmp/LinCore/Lin/log/Lin_server_runtime.log")
                ) ?: run {
                    Log.e("Logger", "runtime 日志文件不可写: $line")
                    return
                }
                healBrokenHead(f)
                // 收到 800KB 再收缩，留出余量，避免每写几行就进一次收缩。
                // 原阈值 200KB/160KB 在连点压测下约 20 秒就轮转一次：实测一轮约 588 次命令，
                // 报告只剩尾部 94 次，pipe 编号跨度 #1907~#2182 只对应 91 个进程，
                // 与真实压测次数严重不匹配，newProcess/releaseStreams 配平计数因此失真。
                if (f.exists() && f.length() > 1024 * 1024) {
                    truncateKeepTail(f, 800L * 1024)
                }
                f.appendText(line + "\n")
            } catch (t: Throwable) {
                Log.e("Logger", "runtime 日志写入失败: ${t.message}")
            }
        }

        /** 追加启动日志到 launch.log（按次追加，200KB 内循环截断）。 */
        @JvmStatic
        fun appendToLaunchLog(line: String) {
            try {
                val f = ensureWritableLogFile(
                    java.io.File("/data/local/tmp/LinCore/Lin/log/Lin_server_launch.log")
                ) ?: run {
                    Log.e("Logger", "launch 日志文件不可写: $line")
                    return
                }
                healBrokenHead(f)
                // 此前只追加不设上限：从 11-25 累积到 12-20 已 47KB，且每次启动都追加，
                // 加上 exit stack（一次 ~350B）会长期单向增长。与 runtime 日志同口径截断。
                if (f.exists() && f.length() > 200 * 1024) {
                    truncateKeepTail(f, 160L * 1024)
                }
                val dateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
                f.appendText("${dateFormat.format(Date())} $line\n")
            } catch (t: Throwable) {
                Log.e("Logger", "launch 日志写入失败: ${t.message}")
            }
        }

        /** 追加 UserService stderr 日志（100KB 内循环截断）。 */
        @JvmStatic
        fun appendToUserServiceStderr(line: String) {
            try {
                val f = ensureWritableLogFile(
                    java.io.File("/data/local/tmp/LinCore/Lin/log/Lin_user_service_stderr.log")
                ) ?: run {
                    Log.e("Logger", "user_service stderr 日志文件不可写: $line")
                    return
                }
                healBrokenHead(f)
                if (f.exists() && f.length() > 100 * 1024) {
                    truncateKeepTail(f, 80L * 1024)
                }
                val dateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
                f.appendText("${dateFormat.format(Date())} $line\n")
            } catch (t: Throwable) {
                Log.e("Logger", "user_service stderr 日志写入失败: ${t.message}")
            }
        }
    }

    fun v(msg: String) = println(Log.VERBOSE, msg)
    fun v(fmt: String, vararg args: Any?) = println(Log.VERBOSE, String.format(Locale.ENGLISH, fmt, *args))
    fun v(msg: String?, tr: Throwable?) = println(Log.VERBOSE, msg + '\n' + Log.getStackTraceString(tr))

    fun d(msg: String) = println(Log.DEBUG, msg)
    fun d(fmt: String, vararg args: Any?) = println(Log.DEBUG, String.format(Locale.ENGLISH, fmt, *args))
    fun d(msg: String?, tr: Throwable?) = println(Log.DEBUG, msg + '\n' + Log.getStackTraceString(tr))

    fun i(msg: String) = println(Log.INFO, msg)
    fun i(fmt: String, vararg args: Any?) = println(Log.INFO, String.format(Locale.ENGLISH, fmt, *args))
    fun i(msg: String?, tr: Throwable?) = println(Log.INFO, msg + '\n' + Log.getStackTraceString(tr))

    fun w(msg: String) = println(Log.WARN, msg)
    fun w(fmt: String, vararg args: Any?) = println(Log.WARN, String.format(Locale.ENGLISH, fmt, *args))
    fun w(tr: Throwable?, fmt: String, vararg args: Any?) = println(Log.WARN, String.format(Locale.ENGLISH, fmt, *args) + '\n' + Log.getStackTraceString(tr))
    fun w(msg: String?, tr: Throwable?) = println(Log.WARN, msg + '\n' + Log.getStackTraceString(tr))

    fun e(msg: String) = println(Log.ERROR, msg)
    fun e(fmt: String, vararg args: Any?) = println(Log.ERROR, String.format(Locale.ENGLISH, fmt, *args))
    fun e(msg: String?, tr: Throwable?) = println(Log.ERROR, msg + '\n' + Log.getStackTraceString(tr))
    fun e(tr: Throwable?, fmt: String, vararg args: Any?) = println(Log.ERROR, String.format(Locale.ENGLISH, fmt, *args) + '\n' + Log.getStackTraceString(tr))

    fun println(priority: Int, msg: String): Int {
        addLog(priority, tag, msg)
        return Log.println(priority, tag, msg)
    }
}
