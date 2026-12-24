package lin.server.shizuku

import android.os.IBinder
import android.os.Parcel
import android.os.RemoteCallbackList
import java.util.Collections
import java.util.IdentityHashMap
import moe.shizuku.server.IShizukuServiceConnection
import lin.server.util.Logger

/**
 * adapter 层「一个 key 的一次启动」的连接簿记。
 *
 * 1.1.9.3：record 必须与**本次启动**绑定，不能按 key 复用。
 * 旧实现里 records[key] 在多次 startUserService 之间被 getOrPut 复用，
 * 于是上一轮 token 的死亡回调迟到时，拿到的是新一轮的 record，
 * 把刚 attach 上的客户端广播成 died——正是 AutoJS6 每 53 ms 断连、
 * 30 秒 attach 超时自杀的成因。
 */
class ShizukuUserServiceRecord(
    val key: String,
    val stellarToken: String,
    val daemon: Boolean,
    /** 本次启动的唯一序号（进程内自增）：迟到的旧回调用它和当前记录对账。 */
    val launchId: Long
) {
    companion object {
        private val LOGGER = Logger("ShizukuUserServiceRecord")

        /**
         * 启动超时：与 AutoJS6 的 UserServiceLifecycle.ATTACH_TIMEOUT_MILLIS（30 秒）
         * 和官方 UserServiceManager 的 setStartingTimeout(30s) 同一量级。
         */
        const val STARTING_TIMEOUT_MS = 30_000L

        /** IShizukuServiceConnection.aidl 的方法序号（与官方逐字一致） */
        private const val CODE_CONNECTED = 1
        private const val CODE_DIED = 2
    }

    val callbacks = RemoteCallbackList<IShizukuServiceConnection>()

    /**
     * 1.1.9.3：注册过本记录的客户端连接（按 binder 身份比较）。
     *
     * removeUserService 是跨进程 AIDL 调用，客户端「先 unbind 再 bind」时，
     * unbind 的 remove 会迟到 300~600 ms。它只带 key（packageName:className），
     * 而这个 key 每一轮都完全一样，于是迟到请求找不到旧记录，
     * 只会命中**刚刚建好、刚刚 attach 上**的新记录，把它删掉并广播 died，
     * 客户端于是连 onServiceConnected 都收不到（AutoJS6 的 30 秒自杀即此）。
     * 所以 remove 必须先证明这个 conn 确实注册在本记录上，否则一律视为过期请求。
     */
    private val owners: MutableSet<IBinder> =
        Collections.newSetFromMap(IdentityHashMap<IBinder, Boolean>())

    /**
     * 1.1.9.3：真正收到过 connected 的连接。
     *
     * 客户端（Shizuku API 的 ShizukuServiceConnection）收到 died 会把 dead 置 true、
     * 清空 connections 并从缓存里移除，且 dead 永不复位。如果一条连接在**还没收到
     * 第一个 connected** 时就吃到 died，它后面即使 connected 到了也无人接收，
     * 客户端只能干等 10 秒超时再 rebind。所以死亡广播必须只发给确实 attach 成功过的连接。
     */
    private val attached: MutableSet<IBinder> =
        Collections.newSetFromMap(IdentityHashMap<IBinder, Boolean>())

    fun registerOwner(binder: IBinder) {
        owners.add(binder)
    }

    /** 该连接是否注册在本记录上。IdentityHashMap 保证同一 BinderProxy 实例按身份比较。 */
    fun isOwner(binder: IBinder): Boolean = owners.contains(binder)

    fun unregisterOwner(binder: IBinder) {
        owners.remove(binder)
    }

    var serviceBinder: IBinder? = null
        private set

    /**
     * 1.1.9.3-fix8：最近一次被 addUserService 命中（新建或复用）的时间。
     *
     * 客户端 rebind 是「先 unbind(remove=true) 再 bind」，两步之间没有间隔。
     * 旧实现收到 unbind 就把记录删掉并停进程，于是客户端下一次 bind 只能重新拉起一个新进程：
     * 旧进程死亡 -> 客户端 linkToDeath -> died() -> connections.clear() + dead 永不复位，
     * 新一轮的 connected 落在空集合上，客户端永远等不到 onServiceConnected。
     * 现在 unbind 只做登记、不停进程，让下一次 bind 命中 adapter 的「已有活记录」快路径，
     * 用同一个 binder 秒回 connected，全程没有进程切换，也就没有 died 去毒化客户端。
     * 真正没人复用时由闲置清理停掉。
     */
    @Volatile
    var lastUsedAt: Long = System.currentTimeMillis()
        private set

    fun touch() {
        lastUsedAt = System.currentTimeMillis()
    }

    /**
     * 1.1.9.3-fix12：区分「正在启动」与「已经死了」。
     *
     * `serviceBinder == null` 有两种含义：进程正在启动、或进程死了/从未成功 attach。
     * fix9 把两者都当成「启动中」直接复用并 return 0，于是 UserService 一旦自杀
     * （AutoJS6 的 no-host-attached 30 秒自杀），这条记录就永远停在 serviceBinder=null，
     * 之后每次 addUserService 都命中复用分支，进程再也不会被重新拉起 ——
     * 实测 05:21:33 死亡后一直卡到 05:30，8 分钟一次都没重启，客户端每轮只能等满 10 秒。
     *
     * 官方用 `starting` 标志 + `setStartingTimeout(30s)` 兜底，超时 removeSelf。
     * 这里等价实现：起始时间只在创建时写一次，复用（touch）不改它；一旦成功 attach 过，
     * 就不再按启动超时处理（进程重启由 died 单独处理）。
     */
    @Volatile
    var startingAt: Long = System.currentTimeMillis()
        private set

    @Volatile
    private var attachedOnce = false

    fun markAttached() {
        attachedOnce = true
    }

    fun isStartingExpired(): Boolean {
        // 曾经 attach 成功、现在 serviceBinder 又空了 —— 进程已经死过（died），
        // 记录必须立刻重建，不能等启动超时。
        if (attachedOnce) return true
        return System.currentTimeMillis() - startingAt > STARTING_TIMEOUT_MS
    }

    /** 该记录是否属于 launchId 标识的那一轮启动。 */
    fun belongsTo(id: Long): Boolean = launchId == id

    /** 串行化 RemoteCallbackList 的 begin/finishBroadcast，见 broadcast 注释。 */
    private val broadcastLock = Any()

    /**
     * 已经广播过 connected 的 binder。
     *
     * attach 有两条腿：UserServiceManager.attachUserService 和
     * ShizukuServiceIntercept.onUserServiceAttached 会各调一次 onServiceConnected，
     * 同一 binder 就会广播两次、再起两个补发线程。这里按 binder 身份去重。
     */
    @Volatile
    private var connectedBinder: IBinder? = null

    @Volatile
    private var retryStarted = false

    fun onServiceConnected(binder: IBinder) {
        val first = synchronized(broadcastLock) {
            val isFirst = connectedBinder !== binder
            if (isFirst) connectedBinder = binder
            serviceBinder = binder
            markAttached()
            isFirst
        }
        if (!first) {
            LOGGER.i("onServiceConnected 重复通知，跳过广播: key=%s, launch=%d", key, launchId)
            return
        }
        // 诊断：客户端 onServiceConnected 里第一件事就是 binder.pingBinder()，
        // 为 false 会打 "invalid binder for ... received" 并直接丢弃。
        // 这里在发出去之前先自检，把 service binder 的真实状态和 descriptor 留痕。
        LOGGER.i(
            "onServiceConnected 发出前自检: key=%s, launch=%d, binder=%s, ping=%s, descriptor=%s",
            key, launchId,
            Integer.toHexString(System.identityHashCode(binder)),
            runCatching { binder.pingBinder() }.getOrElse { "抛异常: $it" },
            runCatching { binder.interfaceDescriptor }.getOrNull()
        )
        broadcast("connected", markAttached = true) { conn ->
            deliver(conn, CODE_CONNECTED, binder) { it.connected(binder) }
        }
        // 补发一次：客户端（Shizuku API 的 ShizukuServiceConnection）在上一轮 UserService
        // 进程退出时会通过 linkToDeath 收到 died，把 connections 清空，而 dead 永不复位。
        // 客户端「先 unbind 再 bind」几乎没有间隔，第一次 connected 很容易正好落在这个空窗里。
        // 250ms 后若本记录仍持有同一个 binder，说明这一轮没有被取代，再发一次让客户端有机会接到。
        if (retryStarted) return
        retryStarted = true

        // 1.1.9.3-fix11（取证）：广播后 3 秒把客户端 logcat 摘进服务端日志。
        // 客户端收到 connected 会打 `onServiceConnected: <className>`；ping 失败会打
        // `invalid binder for ... received`；bind 失败会打 stacktrace。
        // 这三条以前只存在于 logcat，服务端日志看不到，只能推断「客户端到底收没收到」。
        Thread {
            try {
                Thread.sleep(3_000)
            } catch (_: InterruptedException) {
                return@Thread
            }
            lin.server.util.ClientLogDump.dump("connected 广播后 key=$key launch=$launchId")
        }.apply {
            isDaemon = true
            name = "LinClientLogDump-$launchId"
        }.start()

        Thread {
            try {
                Thread.sleep(250)
                if (serviceBinder !== binder) return@Thread
                broadcast("connected(补发)", markAttached = true) { conn ->
                    deliver(conn, CODE_CONNECTED, binder) { it.connected(binder) }
                }
            } catch (t: Throwable) {
                // 子线程未捕获异常会触发 RuntimeInit 的默认处理，直接杀掉整个 server 进程。
                LOGGER.w(t, "connected 补发线程异常（已吞掉，避免杀进程）: key=%s, launch=%d", key, launchId)
            }
        }.apply {
            isDaemon = true
            name = "LinConnectedRetry-$launchId"
        }.start()
    }

    /**
     * 1.1.9.3-fix16：复用已有 binder 时，把 connected 挪到本次 binder 事务返回之后再投递。
     *
     * 事实链（AppOpsNext 07:27:51 与 07:33:04 两轮完全一致）：
     * 客户端主进程重启后重新 bindUserService，服务端命中「记录已存在 + binder ping=true」快路径，
     * 就在 addUserService 这个 Binder 事务的调用栈里同步回调 conn.connected(binder)，2ms 返回 0。
     * 而客户端（PrivilegedServiceClient）是在 bindUserService() 返回之后才置 bound=true，
     * 收到 onServiceConnected 时 bound 仍是 false，一句 `if (!bound) return` 把回调静默丢掉；
     * 服务端此后不再发第二次，客户端 12 秒后判 BIND_TIMED_OUT。
     *
     * 新建路径不受影响：进程要 600ms 以上才 attach，广播天然晚到。
     * 所以只改复用路径，并复用 fix14 那套手写 Parcel 的投递手法。
     */
    fun replayConnected(conn: IShizukuServiceConnection, binder: IBinder, delayMs: Long = 150) {
        val connBinder = runCatching { conn.asBinder() }.getOrNull()
        if (connBinder != null) {
            synchronized(broadcastLock) { attached.add(connBinder) }
        }
        Thread {
            try {
                Thread.sleep(delayMs)
                // 这一轮已被新进程取代就别再投旧 binder，否则客户端拿到的是个马上要死的引用。
                if (serviceBinder !== binder) {
                    LOGGER.i("replayConnected 跳过：binder 已被替换, key=%s, launch=%d", key, launchId)
                    return@Thread
                }
                deliver(conn, CODE_CONNECTED, binder) { it.connected(binder) }
            } catch (t: Throwable) {
                LOGGER.w(t, "replayConnected 投递异常（已吞掉）: key=%s, launch=%d", key, launchId)
            }
        }.apply {
            isDaemon = true
            name = "LinReplayConnected-$launchId"
        }.start()
    }

    fun onServiceDisconnected() {
        serviceBinder = null
        broadcast("died", skipUnattached = true) { conn ->
            deliver(conn, CODE_DIED, null) { it.died() }
        }
    }

    /**
     * 被新一轮启动取代：只摘掉 binder，不向客户端广播 died。
     * 新记录随后会广播 connected，客户端不需要中间的断开态。
     * 旧记录上的连接直接摘掉，避免它们永远挂在服务端的回调表里。
     */
    fun onSuperseded() {
        serviceBinder = null
        detachAll()
    }

    /** 把本记录的连接全部从回调表摘掉，不触发任何客户端回调。 */
    private fun detachAll() {
        synchronized(broadcastLock) {
            val list = ArrayList<IShizukuServiceConnection>()
            try {
                val count = callbacks.beginBroadcast()
                try {
                    for (i in 0 until count) {
                        runCatching { list.add(callbacks.getBroadcastItem(i)) }
                    }
                } finally {
                    runCatching { callbacks.finishBroadcast() }
                }
            } catch (t: Throwable) {
                LOGGER.w(t, "detachAll 进入广播失败: key=%s, launch=%d", key, launchId)
            }
            list.forEach { runCatching { callbacks.unregister(it) } }
            attached.clear()
            owners.clear()
        }
    }

    /**
     * @param markAttached 本轮广播成功后把参与项记为「已 attach」（connected 专用）
     * @param skipUnattached 跳过从未收到过 connected 的连接并直接摘掉（died 专用）
     *
     * 1.1.9.3-fix5：整段加锁 + 全包 Throwable。
     *
     * RemoteCallbackList 的 beginBroadcast 不可重入，两个线程同时进会抛
     * IllegalStateException("beginBroadcast() called while already in a broadcast")。
     * 这个异常如果从子线程冒出去，会走 RuntimeInit 的默认未捕获异常处理，
     * 直接杀掉整个 server 进程——现象就是「Lin 服务静默消失、所有客户端 binder died、
     * Lin_server_launch.log 里没有 exit 记录」，fix4 的补发线程正是这么把服务端搞崩的
     * （04:04:18.639 / 04:05:10.166 / 04:05:29.130 三次都紧跟在补发广播之后）。
     */
    /**
     * 1.1.9.3-fix14：绕开 AIDL proxy 的 descriptor 约束直接投递。
     *
     * 事实链：服务端广播 connected、conn binder pingBinder=true、却始终没有任何反向 transact
     * 从客户端过来（fix13 实测 callingUid=2000/callingPid=29855，即服务端自己取 descriptor）。
     * 唯一能把「广播成功 + 客户端毫无反应」解释通的机制是 descriptor 不匹配：
     * 我们这份 AIDL 固定写 moe.shizuku.server.IShizukuServiceConnection，
     * 而客户端（AutoJS6 内嵌的 Shizuku-API）可能用 rikka.shizuku.server 或别的包名。
     * oneway 调用在客户端 Stub 的 enforceInterface 抛异常时不会回传任何错误，直接被丢掉。
     *
     * 所以这里改成手写 Parcel：descriptor 直接取客户端 binder 自己声明的那个，
     * 方法序号沿用 AIDL 的 1/2。取不到 descriptor（本地 binder）时回退原来的 AIDL 调用。
     */
    private fun deliver(
        conn: IShizukuServiceConnection,
        code: Int,
        binder: IBinder?,
        fallback: (IShizukuServiceConnection) -> Unit
    ) {
        val target = runCatching { conn.asBinder() }.getOrNull()
        if (target == null) {
            fallback(conn)
            return
        }
        val descriptor = runCatching { target.interfaceDescriptor }.getOrNull()
        LOGGER.i(
            "投递 %s: conn=%s, clientDescriptor=%s",
            if (code == CODE_CONNECTED) "connected" else "died",
            Integer.toHexString(System.identityHashCode(target)),
            descriptor
        )
        if (descriptor == null || !transactRaw(target, code, descriptor, binder)) {
            fallback(conn)
        }
    }

    private fun transactRaw(target: IBinder, code: Int, descriptor: String, binder: IBinder?): Boolean {
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(descriptor)
            if (binder != null) data.writeStrongBinder(binder)
            target.transact(code, data, null, IBinder.FLAG_ONEWAY)
            true
        } catch (t: Throwable) {
            LOGGER.w(t, "transactRaw 失败: code=%d, descriptor=%s", code, descriptor)
            false
        } finally {
            data.recycle()
        }
    }

    private fun broadcast(
        action: String,
        markAttached: Boolean = false,
        skipUnattached: Boolean = false,
        block: (IShizukuServiceConnection) -> Unit
    ) {
        synchronized(broadcastLock) {
            val count = try {
                callbacks.beginBroadcast()
            } catch (t: Throwable) {
                LOGGER.w(t, "广播 %s 进入失败，跳过本轮: key=%s, launch=%d", action, key, launchId)
                return
            }
            // 诊断：count=0 表示 conn 根本没注册进这一轮的 record（register 失败或记录被替换过），
            // 此时 connected 一个字节都发不出去，客户端只能干等 30 秒看门狗。
            LOGGER.i("广播 %s: key=%s, launch=%d, 接收者=%d", action, key, launchId, count)
            val skipped = ArrayList<IShizukuServiceConnection>()
            try {
                for (i in 0 until count) {
                    try {
                        val item = callbacks.getBroadcastItem(i)
                        val connBinder = item.asBinder()
                        LOGGER.i(
                            "广播 %s 第 %d/%d 项: binderAlive=%s",
                            action, i + 1, count, runCatching { connBinder.pingBinder() }.getOrDefault(false)
                        )
                        if (skipUnattached && !attached.contains(connBinder)) {
                            LOGGER.i("广播 %s 跳过未 attach 的连接: 第 %d/%d 项", action, i + 1, count)
                            skipped.add(item)
                            continue
                        }
                        if (markAttached) {
                            attached.add(connBinder)
                        }
                        block(item)
                    } catch (t: Throwable) {
                        LOGGER.w(t, "广播 %s 第 %d/%d 项失败", action, i + 1, count)
                    }
                }
            } finally {
                runCatching { callbacks.finishBroadcast() }
                // RemoteCallbackList 不允许在 broadcast 期间 register/unregister，统一挪到之后再摘。
                skipped.forEach { runCatching { callbacks.unregister(it) } }
            }
        }
    }
}
