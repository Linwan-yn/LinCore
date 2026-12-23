package lin.server.service.process

import com.lin.server.IRemoteProcess
import com.lin.server.IRemotePtyProcess
import rikka.rish.RishConfig
import rikka.rish.RishConstants
import rikka.rish.RishHost
import lin.server.bootstrap.ServerBootstrap
import lin.server.ClientManager
import lin.server.api.RemoteProcessHolder
import lin.server.api.RemotePtyProcessHolder
import lin.server.shizuku.ShizukuApiConstants
import lin.server.util.Logger
import java.io.File
import java.io.IOException

class ProcessManager(
    private val clientManager: ClientManager
) {
    companion object {
        private val LOGGER = Logger("ProcessManager")
    }

    fun newProcess(
        uid: Int,
        pid: Int,
        cmd: Array<String?>,
        env: Array<String?>?,
        dir: String?
    ): IRemoteProcess {
        LOGGER.d(
            "newProcess: uid=$uid, cmd=${cmd.contentToString()}, env=${env.contentToString()}, dir=$dir"
        )

        // 自重启专用通道（无 Root + 旧服务端仍存活时的唯一可靠重启路径）：
        // cmd[0] == "--lin-self-restart" 表示这是服务端给自己换血。
        // 与普通 newProcess 的唯一区别是 **不绑定管理器进程的生死**——
        // 普通路径会把 App 的 binder 挂到 linkToDeath 上（所有者一死就 destroy 子进程），
        // 但新服务端必须比 App 活得久：用户划掉应用、系统回收管理器进程时，
        // 服务端不能跟着消失，否则等于「重启一次服务，退出应用后服务就没了」。
        // 识别不靠自定义标记：旧版本服务端不认识标记，带标记会让它把标记当命令名执行、直接失败。
        // 改成按命令内容判断——起一个名为 Lin_server 的 lin.server.LinService，就是「给自己换血」。
        // 这样同一份 App 在旧服务端上也能正常触发首次自重启，新服务端此后会自动走脱绑分支。
        val marked = cmd.firstOrNull() == "--lin-self-restart"
        val looksLikeSelfRestart = marked || (
            cmd.size > 2 && cmd[0] == "setsid" &&
                cmd.any { it?.contains("--nice-name=Lin_server") == true } &&
                cmd.any { it?.contains("lin.server.LinService") == true }
            )
        if (looksLikeSelfRestart) {
            val real: Array<String> =
                (if (marked) cmd.drop(1).toTypedArray() else cmd).filterNotNull().toTypedArray()
            LOGGER.i("自重启：拉起新服务端 %s", real.contentToString())
            val p = try {
                Runtime.getRuntime().exec(real, env, if (dir != null) File(dir) else null)
            } catch (e: IOException) {
                throw IllegalStateException(e.message)
            }
            // token=null：不注册死亡回调
            return RemoteProcessHolder(p, null)
        }

        val process: Process = try {
            Runtime.getRuntime().exec(cmd, env, if (dir != null) File(dir) else null)
        } catch (e: IOException) {
            throw IllegalStateException(e.message)
        }

        val clientRecord = clientManager.findClient(uid, pid)
        val token = clientRecord?.client?.asBinder()

        return RemoteProcessHolder(process, token)
    }

    fun newPtyProcess(
        uid: Int,
        pid: Int,
        cmd: Array<String?>,
        env: Array<String?>?,
        dir: String?
    ): IRemotePtyProcess {
        ServerBootstrap.managerApplicationInfo?.nativeLibraryDir?.let {
            RishConfig.setLibraryPath(it)
        }
        RishConfig.init(ShizukuApiConstants.BINDER_DESCRIPTOR, 30000)
        val tty = (RishConstants.ATTY_IN or RishConstants.ATTY_OUT or RishConstants.ATTY_ERR).toByte()
        val host = RishHost(cmd.filterNotNull().toTypedArray(), env?.filterNotNull()?.toTypedArray(), dir ?: "", tty, null, null, null)
        host.start()
        val token = clientManager.findClient(uid, pid)?.client?.asBinder()
        return RemotePtyProcessHolder(host, token)
    }
}
