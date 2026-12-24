package lin.server.shizuku

import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.lin.server.IRemoteProcess as ILinRemoteProcess
import lin.server.util.Logger
import moe.shizuku.server.IRemoteProcess as IShizukuRemoteProcess

class LinRemoteProcessAdapter(
    private val linProcess: ILinRemoteProcess
) : IShizukuRemoteProcess.Stub() {

    /** 1.1.9.3-fix21：第几次 newProcess 建出来的，日志里靠它和 `newProcess:` 行一一对齐。 */
    private val seq: Int = SEQ.incrementAndGet()

    /**
     * 1.1.9.3-fix17：把 onTransact 里的异常写回 reply，别让客户端把「异常」读成「null」。
     *
     * 事实链（AppOpsNext 1.8.0 安装 native daemon 时）：
     *  07:47:47.827 ShizukuServiceIntercept.newProcess: uid=11826,
     *               cmd=[/system/bin/sh, -c, ... cat > .../appopsnextd.tmp && mv -f ...]
     *  07:47:47.930 AutoCloseOutputStream.<init>(ParcelFileDescriptor.java:1068) NPE on null
     *               at RemoteProcessHandle.stdin_delegate (RemoteProcessHandle.kt:20)
     * 结果那个 appopsnextd 是 0 字节（ls 实测），因为 cat 收到的是 EOF。
     *
     * AIDL 生成的 Stub.onTransact 不做异常兜底；一旦 pipeFrom/pipeTo 抛 IOException，
     * 异常会直接冒出 onTransact，Binder.execTransact 的兜底只打印不写 reply。
     * 客户端 readException() 在空 reply 上读到 0 = 「没有异常」，
     * readInt() 又读到 0 = 「PFD 是 null」，于是服务端的真实异常被彻底吞掉，
     * 客户端只看到一句 NPE，排查只能靠猜。这里手动按 Parcel 的异常格式回写。
     */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // 1.1.9.3-fix22：记录客户端到底按什么顺序调了哪些方法。
        // 1.1.9.3-fix23：取流类（1/2/3）不打——一次操作就 30 行，快速连点时日志会压垮 IO；
        // 只有 exitValue/destroy/alive/waitForTimeout（5..8）这类决定收尾时机的方法才留痕。
        if (code in 5..8) {
            LOGGER.i("rp#%d onTransact code=%d(%s)", seq, code, CODE_NAMES[code] ?: "?")
        }
        return try {
            val handled = super.onTransact(code, data, reply, flags)
            if (!handled) {
                LOGGER.e("onTransact 未识别的事务码: code=%d（descriptor=%s）", code, IShizukuRemoteProcess.DESCRIPTOR)
            }
            handled
        } catch (t: Throwable) {
            LOGGER.e(t, "onTransact 抛异常: code=%d（descriptor=%s）", code, IShizukuRemoteProcess.DESCRIPTOR)
            if (reply != null) {
                runCatching {
                    reply.setDataPosition(0)
                    // 1.1.9.3-fix19：这里原来写的是 -1，是错的。
                    // Parcel.readException() 有固定的码表，-1 恰好是 SecurityException 的专用码：
                    //   -1 → SecurityException        -3 → IllegalArgumentException
                    //   -2 → BadParcelableException   -5 → IllegalStateException
                    // 写 -1 会把服务端任何异常（包括 exitValue 的 IllegalThreadStateException）
                    // 在客户端伪装成「权限不足」。玄戒工具箱就是这么被误判的：
                    // 它调 exitValue 拿到 SecurityException，报告成「写入前读取失败」，
                    // 实际命令已经跑通、值也读到了。
                    // 改用 -5（IllegalStateException），异常来源不再被伪装成权限问题。
                    reply.writeInt(-5)
                    reply.writeString(
                        "LinCore 远端进程调用失败(code=$code): ${t.javaClass.simpleName}: ${t.message}"
                    )
                    reply.setDataPosition(0)
                }
            }
            true
        }
    }

    override fun getOutputStream(): ParcelFileDescriptor? =
        trace("getOutputStream") { linProcess.outputStream }

    override fun getInputStream(): ParcelFileDescriptor? =
        trace("getInputStream") { linProcess.inputStream }

    override fun getErrorStream(): ParcelFileDescriptor? =
        trace("getErrorStream") { linProcess.errorStream }

    override fun waitFor(): Int = linProcess.waitFor()

    /**
     * 1.1.9.3-fix20：进程未退出时返回 0，与官方 Shizuku 的客户端可观测行为一致。
     *
     * 演进过程（三次都栽在同一个点上，记清楚）：
     *   fix17  catch 后 writeInt(-1) → 客户端 readException 读 -1 = SecurityException，
     *          玄戒把「还没退出」误读成「没权限」。
     *   fix19  改成返回 -1（Process 语义里「尚未退出」的惯用值）→ 不再抛异常，
     *          玄戒也确实读到了 stdout（报告写「输出长度=1」，即 "0"），
     *          但它拿 exitCode != 0 直接判命令失败，值被丢弃。
     *   fix20  返回 0。
     *
     * 为什么 0 才是对的：真 Shizuku 的 RemoteProcessHolder.exitValue() 直接调
     * process.exitValue()，未退出会抛 IllegalThreadStateException；这条异常冒出
     * Stub.onTransact 后，Binder.execTransact 的兜底 catch 只打印、不写 reply，
     * 客户端 readInt() 在空 reply 上读到的就是 0。
     * 也就是说官方客户端从来就分不清「未退出」和「退出码 0」，它一直拿到的就是 0。
     * 我们返回 0，是复刻官方可观测行为，而不是撒一个新谎。
     *
     * 客户端若真要知道进程是否还活着，走的是 alive()（code=7），不受这里影响。
     */
    override fun exitValue(): Int = try {
        linProcess.exitValue()
    } catch (e: IllegalThreadStateException) {
        LOGGER.i("rp#%d exitValue: 进程尚未退出，按官方行为返回 0", seq)
        0
    }

    override fun destroy() = linProcess.destroy()

    @Throws(RemoteException::class)
    override fun alive(): Boolean = linProcess.alive()

    @Throws(RemoteException::class)
    override fun waitForTimeout(timeout: Long, unitName: String?): Boolean =
        linProcess.waitForTimeout(timeout, unitName)

    /**
     * 三个取流方法各自留一行：拿到没有、是不是 null。
     * 上一轮的 NPE 只能证明「客户端拿到 null」，证明不了是服务端返回的 null
     * 还是异常被 Binder 吞成了 null，这两行日志就是分界线。
     */
    private inline fun trace(name: String, block: () -> ParcelFileDescriptor?): ParcelFileDescriptor? {
        return try {
            val fd = block()
            LOGGER.i("%s: %s", name, if (fd == null) "返回 null（底层 pipe 未建立）" else "ok, fd=${fd.fd}")
            fd
        } catch (t: Throwable) {
            LOGGER.e(t, "%s 抛异常", name)
            throw t
        }
    }

    companion object {
        private val LOGGER = Logger("LinRemoteProcess")
        /** 1.1.9.3-fix21：与 `newProcess:` 日志的先后顺序一一对应。 */
        private val SEQ = java.util.concurrent.atomic.AtomicInteger(0)

        /** 事务码 → 方法名，日志里直接可读。 */
        private val CODE_NAMES = mapOf(
            1 to "getOutputStream",
            2 to "getInputStream",
            3 to "getErrorStream",
            4 to "waitFor",
            5 to "exitValue",
            6 to "destroy",
            7 to "alive",
            8 to "waitForTimeout",
            android.os.IBinder.INTERFACE_TRANSACTION to "INTERFACE"
        )
    }
}
