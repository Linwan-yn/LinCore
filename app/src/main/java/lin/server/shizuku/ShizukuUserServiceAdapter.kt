package lin.server.shizuku

import android.content.ComponentName
import android.os.Bundle
import android.os.IBinder
import com.lin.server.IUserServiceCallback
import moe.shizuku.server.IShizukuServiceConnection
import lin.server.userservice.UserServiceConstants
import lin.server.userservice.UserServiceManager
import lin.server.util.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class ShizukuUserServiceAdapter(
    private val userServiceManager: UserServiceManager
) {
    companion object {
        private val LOGGER = Logger("ShizukuUserServiceAdapter")
    }

    private val records = ConcurrentHashMap<String, ShizukuUserServiceRecord>()

    private val tokenToKey = ConcurrentHashMap<String, String>()

    /** 同 key 的 addUserService 请求/成功日志节流（60 秒一次），防轮询型应用刷屏。 */
    private val addLogAt = ConcurrentHashMap<String, Long>()

    /**
     * 1.1.9.3：每次 addUserService 新建实例时递增，保证 launchId 全局唯一；
     * 写进 record 与 callback，迟到回调必须先用它对账，不一致即丢弃，
     * 不允许「上一轮的死亡通知」作用到这一轮刚 attach 的客户端。
     */
    private val launchSeq = AtomicLong(0L)

    /** 每个 key 当前生效的 launchId。跨 key 不能共用全局序号，否则 A 的迟到失败会被 B 的新一轮误吞。 */
    private val latestLaunch = ConcurrentHashMap<String, Long>()

    fun addUserService(
        conn: IShizukuServiceConnection,
        options: Bundle,
        callingUid: Int,
        callingPid: Int
    ): Int {
        val componentName = options.getParcelable<ComponentName>(ShizukuApiConstants.UserServiceArgs.COMPONENT)
            ?: throw IllegalArgumentException("component is null")

        val packageName = componentName.packageName
        val className = componentName.className
        val tag = options.getString(ShizukuApiConstants.UserServiceArgs.TAG)
        val versionCode = options.getInt(ShizukuApiConstants.UserServiceArgs.VERSION_CODE, 1)
        val daemon = options.getBoolean(ShizukuApiConstants.UserServiceArgs.DAEMON, true)
        val debug = options.getBoolean(ShizukuApiConstants.UserServiceArgs.DEBUGGABLE, false)
        val use32Bit = options.getBoolean(ShizukuApiConstants.UserServiceArgs.USE_32_BIT, false)
        val noCreate = options.getBoolean(ShizukuApiConstants.UserServiceArgs.NO_CREATE, false)
        val processNameSuffix = options.getString(ShizukuApiConstants.UserServiceArgs.PROCESS_NAME) ?: "p"

        val key = "$packageName:${tag ?: className}"
        // 轮询型应用（autojs6 实测每 10 秒一次）会把这两行刷成小时级噪音，
        // 同 key 60 秒内只记一次；新建实例时的完整信息由 UserServiceManager 侧保留。
        val logNow = System.currentTimeMillis()
        val lastLog = addLogAt[key]
        val shouldLog = lastLog == null || logNow - lastLog > 60_000L
        if (shouldLog) {
            addLogAt[key] = logNow
            LOGGER.i("addUserService: key=$key, daemon=$daemon, noCreate=$noCreate")
        }

        val existingRecord = records[key]

        if (noCreate) {
            val binder = existingRecord?.serviceBinder
            if (binder == null || !binder.pingBinder()) {
                return -1
            }
            existingRecord.callbacks.register(conn)
            // 1.1.9.3-fix16：这里原本是同步 conn.connected(binder)。
            // 客户端是在 bindUserService() 返回之后才把 bound 置 true，
            // 同步回调会赶在 bound=false 的窗口里被客户端一句 `if (!bound) return` 丢掉，
            // 之后服务端再无第二次通知 —— AppOpsNext 表现为 12 秒 BIND_TIMED_OUT。
            existingRecord.replayConnected(conn, binder)
            return 0
        }

        if (existingRecord != null) {
            existingRecord.touch()
            // AutoJS6 每次 bind 传进来的都是同一个 ShizukuServiceConnection binder。
            // RemoteCallbackList.register 对已注册对象抛 IllegalArgumentException("Object already registered")，
            // 这个异常会原样经 AIDL 回给客户端（Shizuku.bindUserService 只 catch RemoteException），
            // 客户端把这次 bind 当失败、等满 10 秒超时 —— 这正是 20074ms 的直接来源。
            try {
                existingRecord.callbacks.register(conn)
            } catch (t: Throwable) {
                // 「register while broadcast」时本轮广播理会不到这个 conn，下面单独补一次 connected。
                if (t !is IllegalArgumentException || t.message?.contains("already registered") != true) {
                    LOGGER.w(t, "addUserService 复用注册回调失败: key=%s", key)
                }
            }
            existingRecord.registerOwner(conn.asBinder())
            val binder = existingRecord.serviceBinder
            if (binder != null && binder.pingBinder()) {
                // 1.1.9.3-fix16：复用快路径必须异步投递。
                // 取证：07:33:04.122 入口 → 07:33:04.124 返回 result=0，全程 2ms，
                // 中间没有任何「广播 connected」；客户端随后在 08.950/10.266/11.402/11.980
                // 连着重试四次都是 1ms 返回 0，最后 17.205 客户端死亡 —— 一次都没送达。
                // 新建路径要 600ms 以上进程才 attach，广播天然晚到，所以只有这条路径踩。
                existingRecord.replayConnected(conn, binder)
                return 0
            }
            // 记录还在，只是进程尚未 attach 完。这时必须复用这条正在启动的记录：
            // 若继续往下走会再起一个进程、把这条记录 superseded 掉，客户端反而永远等不到当前这轮。
            // 1.1.9.3-fix12：但「启动中」必须有上限。UserService 一旦 no-host-attached 自杀
            // （AutoJS6 30 秒），serviceBinder 会一直是 null，若仍无条件 return 0，
            // 这条死记录就被永久复用、进程再也不会重启。超过 30 秒判定僵尸，清掉后重建。
            if (existingRecord.isStartingExpired()) {
                LOGGER.w(
                    "addUserService: 启动中记录已超 %d ms 仍未 attach，判定僵尸并重建: key=%s, token=%s",
                    ShizukuUserServiceRecord.STARTING_TIMEOUT_MS, key, existingRecord.stellarToken
                )
                records.remove(key, existingRecord)
                tokenToKey.remove(existingRecord.stellarToken)
                runCatching { userServiceManager.stopUserService(existingRecord.stellarToken) }
                // 不 return，落到下面新建记录 + 重新启动进程的分支
            } else {
                LOGGER.i("addUserService: 复用启动中的记录: key=%s, 等 attach 后广播", key)
                return 0
            }
        }

        val stellarArgs = Bundle().apply {
            putString(UserServiceConstants.ARG_PACKAGE_NAME, packageName)
            putString(UserServiceConstants.ARG_CLASS_NAME, className)
            putString(UserServiceConstants.ARG_PROCESS_NAME_SUFFIX, processNameSuffix)
            putBoolean(UserServiceConstants.ARG_DEBUG, debug)
            putBoolean(UserServiceConstants.ARG_USE_32_BIT, use32Bit)
            putLong(UserServiceConstants.ARG_VERSION_CODE, versionCode.toLong())
            putInt(
                UserServiceConstants.ARG_SERVICE_MODE,
                if (daemon) UserServiceConstants.MODE_DAEMON else UserServiceConstants.MODE_ONE_TIME
            )
            putString(UserServiceConstants.ARG_VERIFICATION_TOKEN, "")
        }

        // launchId 必须先于 startUserService 生成：回调可能在 startUserService
        // 返回之前就从另一个线程打进来，只有提前定好号码才能对上账。
        val launchId = launchSeq.incrementAndGet()
        latestLaunch[key] = launchId
        val stellarCallback = createLinCallback(key, launchId, conn, daemon)

        val stellarToken = userServiceManager.startUserService(
            callingUid, callingPid, stellarArgs, stellarCallback
        )

        if (stellarToken == null) {
            LOGGER.w("Lin startUserService 返回 null")
            return -1
        }

        // 1.1.9.3：不再 getOrPut。旧记录连同它的旧 token 一起退役，
        // 只保留「新 token → key」这一条映射，避免上一轮的 token 还能索引到新记录。
        val record = ShizukuUserServiceRecord(key, stellarToken, daemon, launchId)
        val superseded = records.put(key, record)
        if (superseded != null) {
            superseded.onSuperseded()
            if (superseded.stellarToken != stellarToken) {
                tokenToKey.remove(superseded.stellarToken)
                LOGGER.i(
                    "旧记录退役: key=%s, 旧token=%s, 新token=%s",
                    key, superseded.stellarToken, stellarToken
                )
            }
        }

        // RemoteCallbackList.register 在别的线程正 broadcast 时会抛
        // IllegalStateException("register while broadcast")，这个异常会原样回给客户端
        // （Shizuku.bindUserService 只 catch RemoteException），必须在这里吞掉。
        val registered = try {
            record.callbacks.register(conn)
        } catch (t: Throwable) {
            LOGGER.w(t, "addUserService 注册回调失败: key=%s, launch=%d", key, launchId)
            false
        }
        record.registerOwner(conn.asBinder())
        // 诊断：register 返回 false 意味着 conn 的 binder 在注册时已经死了（linkToDeath 抛 RemoteException），
        // 之后 connected 永远发不出去。
        LOGGER.i(
            "addUserService 回调注册: key=%s, launch=%d, 结果=%s",
            key, launchId, registered
        )
        tokenToKey[stellarToken] = key

        if (shouldLog) {
            LOGGER.i("addUserService 成功: key=$key, stellarToken=$stellarToken, launch=$launchId")
        }
        return 0
    }

    fun removeUserService(
        conn: IShizukuServiceConnection?,
        options: Bundle
    ): Int {
        val componentName = options.getParcelable<ComponentName>(ShizukuApiConstants.UserServiceArgs.COMPONENT)
            ?: throw IllegalArgumentException("component is null")

        val packageName = componentName.packageName
        val className = componentName.className
        val tag = options.getString(ShizukuApiConstants.UserServiceArgs.TAG)
        val remove = options.getBoolean(ShizukuApiConstants.UserServiceArgs.REMOVE, true)

        val key = "$packageName:${tag ?: className}"

        LOGGER.i("removeUserService: key=$key, remove=$remove, conn=${if (conn == null) "null" else "present"}")

        val record = records[key] ?: return 1

        // 归属校验只在客户端显式带了 conn 时才有意义。
        // 官方 Shizuku-API 的 unbindUserService(remove = true) 传的就是 null（源码注释 unused），
        // 这时语义是「按 key 移除这一轮」，不能因为拿不到 conn 就拒绝。
        val connBinder = conn?.asBinder()
        if (connBinder != null && !record.isOwner(connBinder)) {
            LOGGER.i(
                "removeUserService 忽略过期请求: key=%s, launch=%d（conn 不属于本记录）",
                key, record.launchId
            )
            return 1
        }

        if (remove) {
            // 1.1.9.3-fix8：unbind 时既不删记录也不停进程。
            //
            // 客户端 REBIND 是「先 unbind(remove=true) 再 bind」，两步之间只有几毫秒。
            // 只要这里杀掉 UserService，它的 binder 就会在客户端刚 addConnection 之后死亡，
            // 触发客户端 linkToDeath -> died() -> connections.clear() + dead 永不复位，
            // 紧接着服务端广播的 connected 就落在空集合上（AutoJS6 20 秒超时即此）。
            //
            // 保留活记录后，客户端下一次 addUserService 会命中本方法开头的「已有活记录」快路径，
            // 用同一个 binder 秒回 connected，全程没有进程切换，也就没有 died 可发。
            // 真正没人复用的情况由下面的闲置线程在 60 秒后清掉。
            LOGGER.i(
                "removeUserService: 保留记录等待复用: key=%s, token=%s",
                key, record.stellarToken
            )
            val tokenToStop = record.stellarToken
            Thread {
                try {
                    Thread.sleep(60_000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (records[key] !== record) {
                    LOGGER.i("闲置清理：记录已被新一轮接管，跳过停止: key=%s", key)
                    return@Thread
                }
                val idle = System.currentTimeMillis() - record.lastUsedAt
                if (idle < 55_000L) {
                    LOGGER.i("闲置清理：%d ms 前仍被复用，跳过停止: key=%s", idle, key)
                    return@Thread
                }
                records.remove(key, record)
                tokenToKey.remove(tokenToStop)
                LOGGER.i("闲置清理：60 秒无人复用，停止 UserService: key=%s, token=%s", key, tokenToStop)
                userServiceManager.stopUserService(tokenToStop)
            }.apply {
                isDaemon = true
                name = "LinIdleCleanup-$tokenToStop"
            }.start()
        } else {
            if (conn != null) {
                record.callbacks.unregister(conn)
                record.unregisterOwner(conn.asBinder())
            }
        }

        return 0
    }

    fun onLinServiceAttached(stellarToken: String, binder: IBinder) {
        val key = tokenToKey[stellarToken] ?: run {
            LOGGER.d("onLinServiceAttached: 未找到 token=$stellarToken 对应的记录 (可能是 Lin 原生服务)")
            return
        }

        val record = records[key] ?: run {
            LOGGER.w("onLinServiceAttached: 未找到 key=$key 对应的记录")
            return
        }

        // 迟到 attach：该 token 已经被新一轮启动取代，绝不能把 binder 挂到新记录上。
        if (record.stellarToken != stellarToken) {
            LOGGER.i(
                "onLinServiceAttached: token=%s 已被取代（当前=%s），丢弃本次 attach",
                stellarToken, record.stellarToken
            )
            tokenToKey.remove(stellarToken)
            return
        }

        LOGGER.i("onLinServiceAttached: key=$key, launch=${record.launchId}")
        record.onServiceConnected(binder)
    }

    fun onLinServiceDisconnected(stellarToken: String) {
        val key = tokenToKey[stellarToken] ?: return
        val record = records[key] ?: run {
            tokenToKey.remove(stellarToken)
            return
        }

        // 1.1.9.3 核心：不是当前 token 的断开，一律只清映射，不动记录。
        // 旧实现在这里直接 record.onServiceDisconnected()，会把新一轮的记录广播成 died。
        if (record.stellarToken != stellarToken) {
            LOGGER.i(
                "onLinServiceDisconnected: token=%s 是旧记录（当前=%s），忽略",
                stellarToken, record.stellarToken
            )
            tokenToKey.remove(stellarToken)
            return
        }

        LOGGER.i("onLinServiceDisconnected: key=$key, launch=${record.launchId}")
        record.onServiceDisconnected()

        if (!record.daemon) {
            records.remove(key, record)
            tokenToKey.remove(stellarToken)
        }
    }

    private fun createLinCallback(
        key: String,
        launchId: Long,
        conn: IShizukuServiceConnection,
        daemon: Boolean
    ): IUserServiceCallback.Stub {
        // 取当前记录并核对 launchId；返回 null 表示这次回调属于已被取代的旧轮次。
        fun current(): ShizukuUserServiceRecord? {
            val record = records[key] ?: return null
            return if (record.belongsTo(launchId)) record else null
        }

        return object : IUserServiceCallback.Stub() {
            override fun onServiceConnected(service: IBinder, verificationToken: String?) {
                val record = current()
                if (record == null) {
                    LOGGER.d("Lin onServiceConnected: key=$key launch=$launchId 已过期，忽略")
                    return
                }
                LOGGER.i("Lin onServiceConnected: key=$key, launch=$launchId")
                record.onServiceConnected(service)
            }

            override fun onServiceDisconnected() {
                val record = current()
                if (record == null) {
                    LOGGER.d("Lin onServiceDisconnected: key=$key launch=$launchId 已过期，忽略")
                    return
                }
                LOGGER.i("Lin onServiceDisconnected: key=$key, launch=$launchId")
                record.onServiceDisconnected()
            }

            override fun onServiceStartFailed(errorCode: Int, message: String?) {
                LOGGER.w("Lin onServiceStartFailed: key=$key, launch=$launchId, code=$errorCode, msg=$message")
                // 只有「最新一轮」的启动失败才该把客户端判死。用 per-key 的 latestLaunch 对账而不是查 records：
                // 失败发生在 record 落库之前，records[key] 可能还是上一轮的记录，按它判断会吞掉本次失败，
                // 客户端就一直等下去。已被后续轮次取代的失败回调则直接丢弃。
                if (latestLaunch[key] != launchId) return
                try {
                    conn.died()
                } catch (e: Exception) {
                    LOGGER.w(e, "通知服务启动失败")
                }
            }
        }
    }
}
