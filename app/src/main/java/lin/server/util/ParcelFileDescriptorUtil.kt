package lin.server.util

import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

object ParcelFileDescriptorUtil {

    private val LOGGER = Logger("PipeTransfer")

    /** 1.1.9.3-fix21：每个 pipe 一个全局自增号，日志里靠它把「哪条流」和「进程」对上。 */
    private val SEQ = AtomicInteger(0)

    @Throws(IOException::class)
    fun pipeFrom(inputStream: InputStream, label: String = "stream"): ParcelFileDescriptor? {
        val pipe = ParcelFileDescriptor.createPipe()
        val readSide = pipe[0]
        val writeSide = pipe[1]

        val seq = SEQ.incrementAndGet()
        LOGGER.i("pipeFrom #%d(%s): 建 pipe, readFd=%d writeFd=%d", seq, label, readSide.fd, writeSide.fd)
        TransferThread(inputStream, ParcelFileDescriptor.AutoCloseOutputStream(writeSide), "pipe#%d/%s".format(seq, label))
            .start()

        return readSide
    }

    @Throws(IOException::class)
    fun pipeTo(
        outputStream: OutputStream,
        label: String = "stream",
        threadRef: ((Thread) -> Unit)? = null
    ): ParcelFileDescriptor? {
        val pipe = ParcelFileDescriptor.createPipe()
        val readSide = pipe[0]
        val writeSide = pipe[1]

        val seq = SEQ.incrementAndGet()
        LOGGER.i("pipeTo #%d(%s): 建 pipe, readFd=%d writeFd=%d", seq, label, readSide.fd, writeSide.fd)
        val thread = TransferThread(
            ParcelFileDescriptor.AutoCloseInputStream(readSide),
            outputStream,
            "pipe#%d/%s".format(seq, label)
        )
        // 1.1.9.3-fix24：把传播线程交给调用方。
        // destroy() 里如果直接 close(outputStream)，正在从客户端 pipe 往进程 stdin 搬数据的
        // 这根线程会被打断，命令只送进去一截（表现为 stdin 共 0 或十几字节 + Stream Closed），
        // 于是 `settings put` 根本没执行、随后的 `settings get` 读到旧值。
        // 调用方需要能 join 它，等数据搬完再收尾。
        threadRef?.invoke(thread)
        thread.start()

        return writeSide
    }

    class TransferThread(
        val mIn: InputStream,
        val mOut: OutputStream,
        private val mLabel: String = "pipe"
    ) : Thread("ParcelFileDescriptor Transfer Thread") {
        init {
            isDaemon = true
        }

        override fun run() {
            val buf = ByteArray(8192)
            var len: Int
            var total = 0L
            var cause: Throwable? = null

            try {
                while ((mIn.read(buf).also { len = it }) > 0) {
                    mOut.write(buf, 0, len)
                    mOut.flush()
                    total += len
                }
            } catch (e: IOException) {
                cause = e
                Log.e("TransferThread", "传输线程错误: " + Log.getStackTraceString(e))
            } finally {
                // 1.1.9.3-fix21：这条是「写后校验读到空」的判据。
                // 客户端报「实际=<空字符串>」时，只有两种可能且只能靠字节数区分：
                //   total=0  → 这条流真的没数据（进程没输出 / 读到的是已被读空的旧 pipe）
                //   total>0  → 数据发出去了，客户端没拿到或没解析，责任在客户端侧
                // 顺带记录异常，pipe 中途断掉也会在这里露出来。
                LOGGER.i(
                    "%s: 传输结束, 共 %d 字节%s",
                    mLabel, total, if (cause == null) "" else "（异常: ${cause.javaClass.simpleName}: ${cause.message}）"
                )
                runCatching { mIn.close() }
                runCatching { mOut.close() }
            }
        }
    }
}
