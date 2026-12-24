package lin.server.userservice

import android.os.IBinder
import android.os.IBinder.DeathRecipient
import android.os.Parcel
import com.lin.server.IUserServiceCallback
import lin.server.util.Logger

class UserServiceRecord(
    val token: String,
    val callingUid: Int,
    val callingPid: Int,
    val packageName: String,
    val className: String,
    val processNameSuffix: String,
    val versionCode: Long,
    val serviceMode: Int,
    val verificationToken: String,
    val callback: IUserServiceCallback?,
    private val onRemove: (UserServiceRecord) -> Unit
) {
    companion object {
        private val LOGGER = Logger("UserServiceRecord")
    }

    var serviceBinder: IBinder? = null
        private set

    var servicePid: Int = -1
        private set

    var started: Boolean = false

    /** v7（MT 授权超时修复·僵尸复用）：进程拉起时刻。用于判断「started 但从未 attach」
     *  的记录是否已超时——超时后必须重建，否则该 key 会被永久复用到死。 */
    var startedAt: Long = 0L

    private var removed: Boolean = false

    val isConnected: Boolean
        get() = serviceBinder?.pingBinder() == true

    private var deathRecipient: DeathRecipient? = null

    fun onServiceAttached(binder: IBinder, pid: Int) {
        serviceBinder = binder
        servicePid = pid

        deathRecipient = DeathRecipient {
            LOGGER.i("UserService 已死亡: token=%s, package=%s, class=%s",
                token, packageName, className)
            onServiceDied()
        }

        try {
            binder.linkToDeath(deathRecipient!!, 0)
        } catch (e: Exception) {
            LOGGER.w(e, "链接死亡监听失败")
        }

        try {
            callback?.onServiceConnected(binder, verificationToken)
        } catch (e: Exception) {
            LOGGER.w(e, "通知服务连接失败")
        }
    }

    private fun onServiceDied() {
        removed = true
        deathRecipient?.let { serviceBinder?.unlinkToDeath(it, 0) }
        try {
            callback?.onServiceDisconnected()
        } catch (e: Exception) {
            LOGGER.w(e, "通知服务断开失败")
        }
        onRemove(this)
    }

    fun removeSelf(silent: Boolean = false) {
        if (removed) {
            LOGGER.d("服务已被移除，跳过: token=%s", token)
            return
        }
        removed = true

        LOGGER.i("停止服务: %s", className)

        // v7（MT 授权超时修复·僵尸回收）：binder 为 null 说明客户端从未 attach，
        // 上面那套 destroy() 发不出去，但进程是真的被拉起过（started=true）。
        // 不按 PID 兜底杀掉，僵尸 app_process 会一直挂着，且下次复用它的记录也救不回来。
        if (serviceBinder == null) killOrphanProcess()

        serviceBinder?.let { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                // 1.1.9.3-fix10：对齐官方 UserServiceRecord.destroy()，DESTROY 用 oneway 发出。
                // 原来 flags=0 是同步 transact，会一直等对端 onTransact 返回；对端若是被冻住的
                // 进程或 AIDL 未实现该 code，这里就把调用方（可能是 AIDL 线程）长时间挂住。
                binder.transact(UserServiceConstants.TRANSACTION_DESTROY, data, null, android.os.IBinder.FLAG_ONEWAY)
                LOGGER.i("已发出服务内置 destroy()")
            } catch (e: Exception) {
                LOGGER.w(e, "调用服务 destroy() 失败")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        deathRecipient?.let { recipient ->
            serviceBinder?.unlinkToDeath(recipient, 0)
        }

        if (!silent) {
            try {
                callback?.onServiceDisconnected()
            } catch (e: Exception) {
                LOGGER.w(e, "通知服务断开失败")
            }
        }

        onRemove(this)
    }

    fun getKey(): String {
        return "$packageName:$className:$processNameSuffix"
    }

    /**
     * v7：回收从未 attach 就废弃的 UserService 进程。
     * 判据三重校验，避免误杀：
     * 1) cmdline 含本记录 className（各应用混淆名不同，天然隔离）
     * 2) cmdline 含 UserServiceStarter（确认是用户服务进程，不是同名业务进程）
     * 3) PPID 是本服务端进程，或已被 reparent 到 init(1)
     */
    private fun killOrphanProcess() {
        val myPid = android.os.Process.myPid()
        runCatching {
            java.io.File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val cmd = runCatching {
                    java.io.File(dir, "cmdline").readBytes()
                        .toString(Charsets.UTF_8).replace('\u0000', ' ').trim()
                }.getOrNull() ?: return@forEach
                if (!cmd.contains(className) || !cmd.contains("UserServiceStarter")) return@forEach
                val stat = runCatching { java.io.File(dir, "stat").readText() }.getOrNull() ?: return@forEach
                val ppid = stat.substringAfter(") ").split(' ').getOrNull(1)?.toIntOrNull() ?: -1
                if (ppid != myPid && ppid != 1) return@forEach
                LOGGER.w("回收未附加的 UserService 进程: pid=%d, ppid=%d, class=%s", pid, ppid, className)
                runCatching { android.os.Process.killProcess(pid) }
            }
        }.onFailure { LOGGER.w(it, "回收僵尸 UserService 进程失败") }
    }
}
