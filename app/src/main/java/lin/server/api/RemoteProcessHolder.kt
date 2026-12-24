package lin.server.api

import android.os.IBinder
import android.os.IBinder.DeathRecipient
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.lin.server.IRemoteProcess
import lin.server.util.Logger
import lin.server.util.ParcelFileDescriptorUtil
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

class RemoteProcessHolder(
    private val process: Process, token: IBinder?
) : IRemoteProcess.Stub() {
    private var `in`: ParcelFileDescriptor? = null

    private var out: ParcelFileDescriptor? = null

    /**
     * 1.1.9.3-fix23：err 每次调用都新建 pipe（与官方一致，多个 TransferThread 抢同一个
     * errorStream 的行为不改），但服务端拿到的 readSide 必须留下来以便收尾关闭。
     *
     * 之前这些 PFD 从不关闭：`in`/`out` 各一个、每次 getErrorStream 一个，
     * 每个进程至少漏 3 个 fd。快速连续点击开关时进程数几十上百地涨，
     * fd 逼近上限后 createPipe 会失败，表现出来就是「有时候操作失败」。
     */
    private val errStreams = CopyOnWriteArrayList<ParcelFileDescriptor>()

    /**
     * 1.1.9.3-fix21：进程 pid，日志里用来判断「是不是同一个进程被二次取流」。
     * Android 的 java.lang.Process 没有 pid()（那是 Java 9 的 API，Android 未实现），
     * 只能从 ProcessImpl.toString() 的 "Process[pid=1234, hasExited=false]" 里抠。
     */
    private val pid: Long = runCatching {
        Regex("pid=(\\d+)").find(process.toString())?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }.getOrDefault(-1L)

    /** 各类流被取了几次。>1 就说明客户端在复用，而这正是「第二次读到空」的成因。 */
    private var inCalls = 0
    private var outCalls = 0
    private var errCalls = 0

    /** destroy 可能被客户端和 DeathRecipient 同时调，只允许一条收尾线程。 */
    private val destroyStarted = AtomicBoolean(false)

    /** stdin 的传播线程：负责把客户端写进来的字节搬进进程 stdin。收尾前必须等它。 */
    @Volatile
    private var stdinThread: Thread? = null

    init {
        if (token != null) {
            try {
                val deathRecipient = DeathRecipient {
                    try {
                        if (alive()) {
                            destroy()
                            LOGGER.i("因为所有者已死亡，销毁进程")
                        }
                    } catch (e: Throwable) {
                        LOGGER.w(e, "销毁进程失败")
                    }
                }
                token.linkToDeath(deathRecipient, 0)
            } catch (e: Throwable) {
                LOGGER.w(e, "linkToDeath 失败")
            }
        }
    }

    override fun getOutputStream(): ParcelFileDescriptor? {
        outCalls++
        val reused = out != null
        if (out == null) {
            out = try {
                ParcelFileDescriptorUtil.pipeTo(process.outputStream, "pid=$pid/stdin") { t ->
                    stdinThread = t
                }
            } catch (e: IOException) {
                // 1.1.9.3-fix17：这条以前是静默的，客户端只会看到「PFD 是 null」。
                LOGGER.e(e, "getOutputStream: pipeTo 失败")
                throw IllegalStateException(e.message, e)
            }
        }
        LOGGER.i("getOutputStream: pid=%d 第 %d 次调用, %s", pid, outCalls, if (reused) "复用缓存 pipe" else "新建 pipe")
        return out
    }

    override fun getInputStream(): ParcelFileDescriptor? {
        inCalls++
        val reused = `in` != null
        if (`in` == null) {
            `in` = try {
                ParcelFileDescriptorUtil.pipeFrom(process.inputStream, "pid=$pid/stdout")
            } catch (e: IOException) {
                LOGGER.e(e, "getInputStream: pipeFrom 失败")
                throw IllegalStateException(e.message, e)
            }
        }
        // 1.1.9.3-fix21：这一行是「写后校验读到空」的关键判据。
        // 「第 2 次调用 + 复用缓存 pipe」= 客户端在同一进程上重复取流，
        // 而 stdout 早在第一次读时就被 TransferThread 消费到 EOF 了，
        // 第二次拿到的必然是同一个已读空的 pipe，读出来就是空字符串。
        LOGGER.i("getInputStream: pid=%d 第 %d 次调用, %s", pid, inCalls, if (reused) "复用缓存 pipe" else "新建 pipe")
        return `in`
    }

    override fun getErrorStream(): ParcelFileDescriptor? {
        errCalls++
        LOGGER.i("getErrorStream: pid=%d 第 %d 次调用（每次新建 pipe）", pid, errCalls)
        return try {
            ParcelFileDescriptorUtil.pipeFrom(process.errorStream, "pid=$pid/stderr").also {
                // 只登记不提前关闭：提前关掉旧的 readSide 会让客户端手上那份立刻 EOF，
                // stderr 会被截断。统一在收尾时释放。
                if (it != null) errStreams.add(it)
            }
        } catch (e: IOException) {
            LOGGER.e(e, "getErrorStream: pipeFrom 失败")
            throw IllegalStateException(e.message, e)
        }
    }

    override fun waitFor(): Int = try {
        LOGGER.i("waitFor: pid=%d 开始等待", pid)
        val code = process.waitFor()
        LOGGER.i("waitFor: pid=%d 已退出, code=%d", pid, code)
        code
    } catch (e: InterruptedException) {
        throw IllegalStateException(e)
    }

    override fun exitValue(): Int = process.exitValue()

    /**
     * 1.1.9.3-fix22 / fix23：destroy 优雅收尾。
     *
     * fix22 的事实链（玄戒工具箱 com.xuanjiecjd.app，08:50:36 pid=13466）：
     *   stdin 37 字节正常写完（`settings get global hide_gesture_line`）
     *   2ms 后 stdout/stderr 同时抛
     *   InterruptedIOException: read interrupted by close() on another thread
     *   → 共 0 字节
     * 「close() on another thread」是 ProcessImpl.destroy() 关流的特征，
     * 说明客户端写完命令后立刻调了 destroy()（调用序固定为
     * getInputStream → getErrorStream → getOutputStream → exitValue → destroy，
     * 从不调 waitFor）。而 `settings` 是 app_process 起的进程，冷启动就要 100ms 以上，
     * 2ms 时连 Java 都没起来，输出自然 0 字节。
     *
     * fix22 先用「固定 600ms 窗口」兜住单次操作，但快速连续点击时仍偶发失败：
     * 连点会同时拉起多个 `settings`，它们被 SettingsProvider 串行排队，
     * 单个进程 600ms 内跑不完，照样被强杀。
     *
     * fix23 不再押固定时长，改成等进程自己退出：
     *   1. 关 stdin，`sh` 收到 EOF 会把排队命令跑完再退
     *   2. 每 20ms 轮询 exitValue()，进程一退出立刻收尾（正常情况下 100~400ms 就结束）
     *   3. 只有超过 GRACE_MS 还没退（长任务，如 logcat）才真正 destroy 兜底
     *   4. 收尾时释放 in / out / err，堵住 fd 泄漏
     *
     * fix24（连点偶发「目标=1；实际=0」）：
     * fix23 里 `process.outputStream.close()` 是在收尾线程**外面**立即执行的。
     * 此时 pipeTo 的 TransferThread 可能还没把客户端写进来的命令搬进 sh 的 stdin
     * （旧日志里出现过 `stdin: 共 0 字节（IOException: Stream Closed）`），
     * `settings put` 等于没执行，紧跟着的 `settings get` 读到旧值 0，
     * 客户端报「写后状态不一致」。连点只是把这个竞争放大成必现的偶发。
     * 现在改成：先 join 传播线程，等命令真正送到；线程已自己结束（客户端关了写端、
     * TransferThread 的 finally 关掉了 stdin）就不重复关，只有它还活着才兜底 close。
     */
    override fun destroy() {
        if (!destroyStarted.compareAndSet(false, true)) {
            LOGGER.i("destroy: pid=%d 重复请求，收尾进行中", pid)
            return
        }
        LOGGER.i("destroy: pid=%d 请求销毁，进入优雅收尾（等进程自己退出，最多 %dms）", pid, GRACE_MS)
        Thread {
            // 1) 等命令真正送进 sh。客户端通常已经写完并关了写端，这根线程会自己结束；
            //    300ms 是给高负载下的余量，正常情况下 1~2ms 就 join 返回。
            val t = stdinThread
            var stdinClosed = false
            if (t != null) {
                try {
                    t.join(300)
                } catch (_: InterruptedException) {
                }
                stdinClosed = !t.isAlive
            }
            if (!stdinClosed) {
                // 线程还活着 = 客户端没关写端，或者数据还没搬完。兜底关掉 stdin 让 sh 收到 EOF。
                runCatching { process.outputStream.close() }
                LOGGER.i("destroy: pid=%d stdin 传播线程未结束，已兜底关闭 stdin", pid)
            } else {
                LOGGER.i("destroy: pid=%d stdin 已由传播线程正常关闭", pid)
            }

            // 2) 等进程自己退出
            val start = System.currentTimeMillis()
            var exited = false
            while (System.currentTimeMillis() - start < GRACE_MS) {
                try {
                    process.exitValue()
                    exited = true
                    break
                } catch (e: IllegalThreadStateException) {
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        break
                    }
                } catch (t: Throwable) {
                    break
                }
            }
            val cost = System.currentTimeMillis() - start
            if (exited) {
                LOGGER.i("destroy: pid=%d 已自行退出（%dms），未强杀", pid, cost)
            } else {
                runCatching { process.destroy() }
                LOGGER.i("destroy: pid=%d 超 %dms 未退出，已强制终止", pid, cost)
            }
            releaseStreams()
        }.apply {
            name = "LinProcessDestroy"
            isDaemon = true
        }.start()
    }

    /**
     * 1.1.9.3-fix23：释放服务端持有的全部 PFD。
     * 客户端手上是 Binder 传递时内核 dup 出去的独立 fd，这里关闭只是减引用计数，
     * 不影响客户端继续读已经拿到的 stdout / stderr。
     */
    private fun releaseStreams() {
        val closed = errStreams.size + (if (`in` != null) 1 else 0) + (if (out != null) 1 else 0)
        runCatching { `in`?.close() }
        runCatching { out?.close() }
        errStreams.forEach { runCatching { it.close() } }
        errStreams.clear()
        `in` = null
        out = null
        LOGGER.i("releaseStreams: pid=%d 释放 %d 个句柄", pid, closed)
    }

    override fun alive(): Boolean = try {
        exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    @Throws(RemoteException::class)
    override fun waitForTimeout(timeout: Long, unitName: String?): Boolean {
        val unit = TimeUnit.valueOf(unitName!!)
        val startTime = System.nanoTime()
        var rem = unit.toNanos(timeout)

        do {
            try {
                exitValue()
                return true
            } catch (ex: IllegalThreadStateException) {
                if (rem > 0) {
                    try {
                        Thread.sleep(
                            min(TimeUnit.NANOSECONDS.toMillis(rem) + 1, 100)
                        )
                    } catch (e: InterruptedException) {
                        throw IllegalStateException()
                    }
                }
            }
            rem = unit.toNanos(timeout) - (System.nanoTime() - startTime)
        } while (rem > 0)
        return false
    }

    companion object {
        private val LOGGER = Logger("RemoteProcessHolder")

        /**
         * 优雅收尾上限。`settings get/put` 冷启动 100~300ms；快速连点时多个 app_process
         * 被 SettingsProvider 串行化，观测到 1~2s 量级。4000ms 留足余量，
         * 又不会让 logcat 这类长任务在客户端 destroy 后活太久。
         */
        private const val GRACE_MS = 4000L
    }
}
