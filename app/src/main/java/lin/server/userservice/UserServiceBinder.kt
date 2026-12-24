package lin.server.userservice

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log

class UserServiceBinder(
    private val userBinder: IBinder
) : Binder() {

    companion object {
        private const val TAG = "UserServiceBinder"
        private val LOGGER = lin.server.util.Logger("UserServiceBinder")

        // Binder 的三个系统事务码（避免直接引用 @UnsupportedAppUsage 常量）
        private const val CODE_INTERFACE = 0x5f4e5446 // "_NTF"
        private const val CODE_PING = 0x5f4e5449      // "_NTI"
        private const val CODE_DUMP = 0x5f504d50      // "_PMP"
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return when (code) {
            UserServiceConstants.TRANSACTION_DESTROY -> {
                handleDestroy(reply)
                true
            }
            UserServiceConstants.TRANSACTION_IS_ALIVE -> {
                handleIsAlive(reply)
                true
            }
            UserServiceConstants.TRANSACTION_GET_UID -> {
                handleGetUid(reply)
                true
            }
            UserServiceConstants.TRANSACTION_GET_PID -> {
                handleGetPid(reply)
                true
            }
            else -> {
                // 1.1.9.3-fix6 取证：这里是客户端 -> UserService 的唯一入口。
                // 客户端（Shizuku API 的 ShizukuServiceConnection）收到 connected 后，
                // 第一件事就是 IUserService.asInterface(binder).attachHost(mHostToken)。
                // 如果客户端真的收到了 connected，这条日志一定会出现（AutoJS6 的 attachHost 是 code 1）。
                // 反过来，一条都没有 = 客户端从未收到 connected，问题在广播投递侧。
                Log.i(TAG, "转发 transact: code=$code, flags=$flags, reply=${reply != null}")
                // 1.1.9.3-fix13：把 code 翻成人话，并带上真正的调用方 uid/pid。
                // 这是全链路最后一个未知：binder 通道明明是通的（conn pingBinder=true、
                // 有 transact 进来），但客户端一条 onServiceConnected 都没有。
                // callingPid 能一刀切开两种情况：
                //   10396/16259（AutoJS6 脚本进程）→ 客户端确实拿到了 binder，问题在它 wrapper 内部
                //   2000/服务端自身            → 只有我们自己取 descriptor，客户端从未碰过这个 binder
                val codeName = when (code) {
                    CODE_INTERFACE -> "INTERFACE"
                    CODE_PING -> "PING"
                    CODE_DUMP -> "DUMP"
                    1 -> "attachHost"
                    else -> code.toString()
                }
                Log.i(TAG, "转发 transact: code=$code, flags=$flags, reply=${reply != null}")
                LOGGER.i(
                    "转发 transact: code=%d(%s), flags=%d, reply=%s, callingUid=%d, callingPid=%d",
                    code, codeName, flags, reply != null,
                    runCatching { Binder.getCallingUid() }.getOrDefault(-1),
                    runCatching { Binder.getCallingPid() }.getOrDefault(-1)
                )
                data.setDataPosition(0)
                userBinder.transact(code, data, reply, flags)
            }
        }
    }

    private fun handleDestroy(reply: Parcel?) {
        reply?.writeNoException()
        Thread {
            Thread.sleep(100)
            System.exit(0)
        }.start()
    }

    private fun handleIsAlive(reply: Parcel?): Boolean {
        reply?.writeNoException()
        reply?.writeInt(1)
        return true
    }

    private fun handleGetUid(reply: Parcel?) {
        reply?.writeNoException()
        reply?.writeInt(android.os.Process.myUid())
    }

    private fun handleGetPid(reply: Parcel?) {
        reply?.writeNoException()
        reply?.writeInt(android.os.Process.myPid())
    }

    override fun pingBinder(): Boolean = userBinder.pingBinder()

    override fun isBinderAlive(): Boolean = userBinder.isBinderAlive
}
