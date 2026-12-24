package lin.server.userservice

import android.app.ActivityThread
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextHidden
import android.content.IContentProvider
import android.ddm.DdmHandleAppName
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.UserHandle
import android.os.UserHandleHidden
import android.util.Log
import com.lin.api.BinderContainer
import dev.rikka.tools.refine.Refine
import rikka.hidden.compat.ActivityManagerApis
import lin.server.ServerConstants
import lin.server.api.IContentProviderUtils
import lin.server.util.UserHandleCompat.PER_USER_RANGE
import kotlin.system.exitProcess

object UserServiceStarter {
    private const val TAG = "LinUserServiceStarter"
    private const val EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER"
    private const val EXTRA_CLIENT_BINDER = "moe.shizuku.privileged.api.intent.extra.CLIENT_BINDER"

    // v6（MT 授权超时修复）：UserServiceStarter 是独立 app_process 进程，其 android.util.Log
    // 只进 logcat（普通用户抓不到）。把关键步骤/失败原因同步落盘到
    // /data/local/tmp/LinCore/Lin/log/Lin_user_service.log，
    // 用于定位 MT 管理器 Dhizuku server（用户服务）启动失败的确切环节。
    private fun logFile(msg: String) {
        val line = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date()) + " " + msg + "\n"
        // v7：双写。Lin_user_service.log 历史上被 root 实例改成过 root:644，
        // 一旦当前身份写不进，整条启动链路就只剩 stderr 那两行（PID 之后全黑）。
        // stderr.log 恒为 shell:666 可写，所以关键步骤必须同时落到这里。
        runCatching { lin.server.util.Logger.appendToUserServiceStderr(msg) }
        try {
            val f = java.io.File("/data/local/tmp/LinCore/Lin/log/Lin_user_service.log")
            f.parentFile?.mkdirs()
            // v7（MT 授权超时修复·诊断失效）：旧实例以 root 启动时留下的文件是
            // root:root 644，当前 shell(2000) 身份 append 会抛 EACCES，而这里原本
            // catch 全吞 —— 表现为日志 mtime 永远停在旧日期、看起来像"进程没起来"。
            // 实测 12-19 之后一直没写入就是这个原因。删不掉就 chmod，都不行再退回 stderr。
            if (f.exists() && !f.canWrite()) {
                if (!f.delete()) runCatching { f.setWritable(true, false) }
            }
            if (f.exists() && f.length() > 100 * 1024) f.delete()
            if (f.exists() && !f.canWrite()) {
                lin.server.util.Logger.appendToUserServiceStderr("[用户服务日志不可写] $msg")
                return
            }
            f.appendText(line)
        } catch (t: Throwable) {
            // 落盘失败时至少留在 stderr，不让诊断线索彻底消失
            runCatching {
                lin.server.util.Logger.appendToUserServiceStderr("[用户服务日志写入失败] $msg: ${t.message}")
            }
        }
    }

    private fun logFile(tag: String, msg: String, tr: Throwable?) {
        logFile(msg + (if (tr != null) "\n" + Log.getStackTraceString(tr) else ""))
    }

    @Suppress("FieldCanBeLocal")
    private var stellarBinder: IBinder? = null
    private var clientBinder: IBinder? = null

    @JvmStatic
    fun main(args: Array<String>) {
        // 写启动标记到 stderr.log
        lin.server.util.Logger.appendToUserServiceStderr("=== UserServiceStarter 启动 ===")
        lin.server.util.Logger.appendToUserServiceStderr("PID=${android.os.Process.myPid()}, UID=${android.os.Process.myUid()}")

        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }

        installCrashGuard()

        var token: String? = null
        var packageName: String? = null
        var className: String? = null
        var uid: Int = -1
        var serviceMode: Int = UserServiceConstants.MODE_ONE_TIME
        var verificationToken: String? = null
        var debugName: String? = null

        for (arg in args) {
            when {
                arg.startsWith("--token=") ->
                    token = arg.substringAfter("--token=").trim('\'')
                arg.startsWith("--package=") ->
                    packageName = arg.substringAfter("--package=").trim('\'')
                arg.startsWith("--class=") ->
                    className = arg.substringAfter("--class=").trim('\'')
                arg.startsWith("--uid=") ->
                    uid = arg.substringAfter("--uid=").toIntOrNull() ?: -1
                arg.startsWith("--mode=") ->
                    serviceMode = arg.substringAfter("--mode=").toIntOrNull()
                        ?: UserServiceConstants.MODE_ONE_TIME
                arg.startsWith("--verification-token=") ->
                    verificationToken = arg.substringAfter("--verification-token=").trim('\'')
                arg.startsWith("--debug-name=") ->
                    debugName = arg.substringAfter("--debug-name=").trim('\'')
            }
        }

        if (token == null || packageName == null || className == null || uid == -1) {
            Log.e(TAG, "缺少必需参数")
            logFile("缺少必需参数: token=$token package=$packageName class=$className uid=$uid")
            exitProcess(1)
        }

        val userId = uid / PER_USER_RANGE

        Log.i(TAG, "启动 UserService: package=$packageName, class=$className, uid=$uid, userId=$userId")
        logFile("UserServiceStarter 启动: package=$packageName, class=$className, uid=$uid, userId=$userId, mode=$serviceMode")

        val userBinder = createUserService(packageName, className, userId, debugName)
        if (userBinder == null) {
            Log.e(TAG, "创建 UserService 实例失败")
            logFile("创建 UserService 实例失败（见上方异常）")
            exitProcess(1)
        }

        val serviceBinder = UserServiceBinder(userBinder)
        Log.i(TAG, "已创建 UserServiceBinder 包装")
        logFile("已创建 UserServiceBinder 包装: class=$className")

        if (!sendBinderToServer(serviceBinder, token, packageName, className, uid, serviceMode, verificationToken ?: "")) {
            Log.e(TAG, "发送 Binder 到服务器失败")
            logFile("发送 Binder 到服务器失败")
            exitProcess(1)
        }

        Log.i(TAG, "UserService 启动成功")
        logFile("UserService 启动成功: class=$className")

        Looper.loop()

        Log.i(TAG, "UserService 退出")
        exitProcess(0)
    }

    /**
     * 1.1.9.3-fix15：宿主 App 的后台协程崩在 UserService 进程里时，不要连进程一起杀掉。
     *
     * 现场（AppOpsNext 1.8.0 / Android 17 / API 37）：
     *   Application.onCreate 抛 IllegalStateException: ApplicationSharedMemory not initialized
     *   （WindowManagerGlobal.getWindowManagerService -> KeyguardManager -> SystemServiceRegistry，
     *     app_process 进程没有 ActivityThread 正常启动时建的那份 ApplicationSharedMemory）
     *   → 宿主的 WorkManager 默认初始化没跑
     *   → 它的 NewAppPolicyCoordinator 仍在 Dispatchers.Default 上跑，调 WorkManager.getInstance()
     *   → IllegalStateException 未捕获 → RuntimeInit 默认处理 → SIGKILL 整个 UserService 进程
     *   → 客户端 onServiceConnected 里 binder.pingBinder() 立刻 false（"empty or dead binder"）
     *
     * 进程活着的价值远大于那一个后台协程：binder 通道、AppOps 读写全在这个进程里，
     * 崩一次客户端就整轮连不上，还要等僵尸重建。所以后台线程的未捕获异常只留痕、不退出；
     * 主线程崩溃仍然退出，因为 Looper 已经废了，留着只会挂更难看。
     */
    private fun installCrashGuard() {
        val mainThread = Looper.getMainLooper().thread
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val message = "${throwable.javaClass.name}: ${throwable.message}"
            if (thread === mainThread) {
                logFile("主线程未捕获异常，进程退出: $message")
                Log.e(TAG, "主线程未捕获异常", throwable)
                android.os.Process.killProcess(android.os.Process.myPid())
            } else {
                logFile(
                    "CrashGuard",
                    "后台线程未捕获异常（已吞掉，进程继续）: thread=${thread.name}, $message",
                    throwable
                )
                Log.e(TAG, "后台线程未捕获异常（已吞掉，进程继续）: thread=${thread.name}", throwable)
            }
        }
    }

    /**
     * 补齐 LoadedApk / ActivityThread 上可能为 null 的 mInstrumentation。
     *
     * 只填空字段，不覆盖已有实例；任何一步反射失败都静默跳过——调用方仍有 catch 回退，
     * 所以这里失败不会让创建流程更糟。
     */
    /**
     * #280：`ActivityThread.systemMain()` 走的是 system 分支，不会创建 `mBoundApplication`，
     * 而 `ActivityThread.currentProcessName()` 的实现是
     * `am != null && am.mBoundApplication != null ? am.mBoundApplication.processName : null`，
     * 于是 `Process.myProcessName()` 在本进程恒为 null。这一条同时炸两条路：
     *
     *  - 平台 `LoadedApk.makeApplicationInner` 拿 `Process.myProcessName()` 去查
     *    `ApplicationInfo.getCustomApplicationClassNameForProcess(null)`，
     *    ROM 版这里对 null 引用调 equals（栈固定 LoadedApk.java:1780，message 是 Object.equals）；
     *  - 目标包 Application 自身构造时对进程名 requireNonNull，直接抛
     *    「getProcessName(...) must not be null」（launch56 手工挂载就是死在这）。
     *
     * 补一个只带 processName 的 AppBindData，进程名就有值，两条路一起通。
     */
    private fun ensureProcessName(activityThread: ActivityThread, name: String) {
        runCatching {
            val field = ActivityThread::class.java.getDeclaredField("mBoundApplication")
            field.isAccessible = true
            if (field.get(activityThread) != null) return
            val dataClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val data = dataClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            dataClass.getDeclaredField("processName").apply { isAccessible = true }.set(data, name)
            field.set(activityThread, data)
            logFile("已补齐进程名: mBoundApplication.processName=$name")
        }.onFailure {
            logFile("补齐进程名失败（忽略，继续原流程）: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 手工挂载目标包的 Application。
     *
     * #279 背景：栈已定性 —— NPE 抛出点固定在 `LoadedApk.makeApplicationInner(LoadedApk.java:1780)`，
     * 第 2 帧就是 `makeApplication`，没有更深的调用，且 message 是 `Object.equals on null`，
     * 说明是 ROM 那段代码内部对 null 引用调 equals，与传入的 Instrumentation 无关。
     * 我们能控制的入参只有 loadedApk 和 instrumentation，绕不开该段代码，所以这条路直接不走。
     *
     * 步骤与平台等价：newInstance → `Application.attach(Context)`（设 mBase / mLoadedApk）
     * → `onCreate()`（平台在 ActivityThread.addApplication 里调）→ 回填 mInitialApplication。
     * 任一步失败返回 null，由调用方回退平台路径 / Context。
     */
    private fun attachApplicationManually(
        context: Context,
        activityThread: ActivityThread
    ): Application? = runCatching {
        val appClassName = context.applicationInfo?.className?.takeIf { it.isNotBlank() }
            ?: "android.app.Application"
        val appClass = context.classLoader.loadClass(appClassName)
        val app = try {
            appClass.getDeclaredConstructor().newInstance() as Application
        } catch (_: NoSuchMethodException) {
            appClass.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }
                .newInstance(context) as Application
        }

        Application::class.java
            .getDeclaredMethod("attach", Context::class.java)
            .apply { isAccessible = true }
            .invoke(app, context)

        // v12（autojs6 App.onCreate 必抛 NPE 的真根因）：
        // ContextImpl.getApplicationContext() 走的是 mPackageInfo.getApplication()，
        // 也就是 LoadedApk.mApplication —— 正常进程里该字段由 LoadedApk.makeApplication()
        // 在 makeApplicationInner 里赋值。我们绕开了平台 makeApplicationInner，
        // 这个字段就一直是 null，于是 autojs6 的 AbstractAutoJs.<init>:63 里
        // Objects.requireNonNull(context.getApplicationContext()) 必然 NPE，
        // App.onCreate 永远只做一半。attach 之后、onCreate 之前把它补上。
        bindAppToLoadedApk(context, app)

        runCatching {
            Application::class.java.getDeclaredMethod("onCreate")
                .apply { isAccessible = true }
                .invoke(app)
        }.onFailure { raw ->
            // InvocationTargetException 的 message 永远是 null，真正抛的异常在 cause 里。
            // 以前只记外层 → 日志只有一行「InvocationTargetException: null」，等于没信息。
            val cause = raw.cause ?: raw
            val top = cause.stackTrace
                .take(4)
                .joinToString(" | ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            // 同时把「App 对象自身可读性」打出来：若 resources / applicationInfo 已可读，
            // 说明 Context 构造没问题，异常是应用自己的初始化逻辑抛的（如 autojs6）。
            val probe = runCatching {
                val r = app.resources
                val info = app.applicationInfo
                "res=${r != null}, appInfo=${info?.packageName}, uid=${info?.uid}"
            }.getOrElse { "probe失败: ${it.javaClass.simpleName}: ${it.message}" }
            // 分类提示：shell 身份跑宿主 Application.onCreate 时，凡是要读写
            // /data/user/0/<宿主包> 的初始化（DB、prefs、缓存目录）必然 EACCES。
            // 这是身份边界，不是 LinCore 的绑定失败，日志里直接讲清楚，免得再被当成本项目 bug 排查。
            val hint = when {
                cause.javaClass.name.contains("SQLite", ignoreCase = true) ->
                    " | 归属: 宿主侧身份边界（UserService 以 shell 运行，/data/user/0/${app.applicationInfo?.packageName} 不可达），不影响 LinCore 绑定"
                cause is NullPointerException ->
                    " | 归属: 宿主 onCreate 自身空指针，见下方现场探测"
                else -> ""
            }
            logFile(
                "Application.onCreate 未调用: ${cause.javaClass.name}: ${cause.message}" +
                    (if (top.isNotEmpty()) " @ $top" else "") + hint
            )
            logFile("Application.onCreate 现场: $probe")
        }.onSuccess {
            logFile("Application.onCreate 已调用成功: ${app.javaClass.name}")
        }

        runCatching {
            val field = activityThread.javaClass.getDeclaredField("mInitialApplication")
            field.isAccessible = true
            field.set(activityThread, app)
        }

        app
    }.onFailure {
        val cause = it.cause ?: it
        val traceTop = cause.stackTraceToString()
            .lineSequence()
            .filter { line -> line.trimStart().startsWith("at ") }
            .take(5)
            .joinToString(" | ")
        logFile("手工挂载 Application 失败: ${cause.javaClass.simpleName}: ${cause.message}")
        logFile("手工挂载失败栈首 5 帧: $traceTop")
    }.getOrNull()

    /**
     * v12：把刚 attach 的 Application 回填进 LoadedApk.mApplication。
     *
     * ContextImpl.getApplicationContext() → mPackageInfo.getApplication() → LoadedApk.mApplication。
     * 该字段平时由 LoadedApk.makeApplication() 赋值；我们绕过平台入口自己挂 Application，
     * 不补这一手，任何在 Application.onCreate 里调 getApplicationContext() 的应用
     * （autojs6 的 AbstractAutoJs 就是）都会拿到 null。
     */
    private fun bindAppToLoadedApk(context: Context, app: Application) {
        runCatching {
            val implClass = Class.forName("android.app.ContextImpl")
            val impl = implClass
                .getDeclaredMethod("getImpl", Context::class.java)
                .apply { isAccessible = true }
                .invoke(null, context) ?: return@runCatching
            val loadedApk = implClass
                .getDeclaredField("mPackageInfo")
                .apply { isAccessible = true }
                .get(impl) ?: return@runCatching
            loadedApk.javaClass
                .getDeclaredField("mApplication")
                .apply { isAccessible = true }
                .set(loadedApk, app)
            logFile("[ctx] 已回填 LoadedApk.mApplication（getApplicationContext 可用）")
        }.onFailure {
            logFile("[ctx] 回填 LoadedApk.mApplication 失败: ${describe(it)}")
        }
    }

    private fun ensureInstrumentation(loadedApk: Any, activityThread: ActivityThread) {
        runCatching {
            val field = loadedApk.javaClass.getDeclaredField("mInstrumentation")
            field.isAccessible = true
            if (field.get(loadedApk) == null) field.set(loadedApk, Instrumentation())
        }
        runCatching {
            val field = activityThread.javaClass.getDeclaredField("mInstrumentation")
            field.isAccessible = true
            if (field.get(activityThread) == null) {
                val inst = Instrumentation()
                // basicInit 是隐藏方法，用于把 Instrumentation 绑到当前 ActivityThread；
                // ROM 上没有该方法时跳过，字段本身填上就足以避开 NPE。
                runCatching {
                    Instrumentation::class.java
                        .getDeclaredMethod("basicInit", ActivityThread::class.java)
                        .apply { isAccessible = true }
                        .invoke(inst, activityThread)
                }
                field.set(activityThread, inst)
                logFile("已为 ActivityThread 补齐空 Instrumentation（避开 makeApplication NPE）")
            }
        }
    }

    /**
     * v9：不经过 ActivityThread.mPackages 的 Context 构造。
     *
     * 以 root 启动的 app_process 进程里，`systemMain()` 的 mPackages 只有 android 包，
     * `createPackageContextAsUser` 查不到目标包时不会返回 null，而是在
     * `ActivityThread.getPackageInfo` 里对 null 的 ApplicationInfo 取 uid 直接 NPE。
     *
     * v9 相对 v8 的三处修正：
     *  1. 改调 public 的 `getPackageInfoNoCheck(ai, compat)`，v8 用的三参
     *     `getPackageInfo(ai, compat, flags)` 是 private 且 Android 17 上内部会再 NPE；
     *  2. 逐行打点，任何一步失败都落 stderr（v8 只打了一层 InvocationTargetException，cause 全丢）；
     *  3. 兼容 `ContextImpl.createAppContext` 不存在时改试 `createAppContext(ActivityThread, LoadedApk)` 的变体。
     */
    private fun createAppContextManually(
        activityThread: ActivityThread,
        packageName: String,
        flags: Int
    ): Context? {
        val ai = runCatching {
            activityThread.systemContext.packageManager.getApplicationInfo(packageName, 0)
        }.onFailure {
            logFile("[ctx] getApplicationInfo 抛异常: ${describe(it)}")
        }.getOrNull()
        if (ai == null) {
            logFile("[ctx] getApplicationInfo 返回 null: $packageName")
            return null
        }
        logFile("[ctx] ApplicationInfo 就绪: uid=${ai.uid}, sourceDir=${ai.sourceDir}")

        val compatClass = runCatching { Class.forName("android.content.res.CompatibilityInfo") }
            .onFailure { logFile("[ctx] 找不到 CompatibilityInfo: ${describe(it)}") }
            .getOrNull() ?: return null
        val defaultCompat = runCatching {
            compatClass.getField("DEFAULT_COMPATIBILITY_INFO").get(null)
        }.onFailure { logFile("[ctx] 取 DEFAULT_COMPATIBILITY_INFO 失败: ${describe(it)}") }
            .getOrNull() ?: return null

        // public API，签名在各版本最稳：getPackageInfoNoCheck(ApplicationInfo, CompatibilityInfo)
        val loadedApk = runCatching {
            val m = ActivityThread::class.java.getMethod(
                "getPackageInfoNoCheck",
                android.content.pm.ApplicationInfo::class.java,
                compatClass
            )
            m.isAccessible = true
            m.invoke(activityThread, ai, defaultCompat)
        }.onFailure { logFile("[ctx] getPackageInfoNoCheck 失败: ${describe(it)}") }
            .getOrNull() ?: return null
        logFile("[ctx] LoadedApk 就绪: ${loadedApk.javaClass.name}")

        // v10：回填 mBoundApplication.appInfo。
        // ensureProcessName 只填了 processName，appInfo 仍是 null；而
        // ContextImpl.createAppContext -> LoadedApk 构造链会调
        // ActivityThread.currentPackageName()，该方法直接读 appInfo.packageName，
        // 于是 NPE（真机 06:11:41 已复现，三个包全撞同一条）。
        // 本进程就是替目标包跑 UserService，让 currentPackageName() 返回目标包名才是语义正确的。
        runCatching {
            val bindField = ActivityThread::class.java.getDeclaredField("mBoundApplication")
            bindField.isAccessible = true
            val bindData = bindField.get(activityThread)
            if (bindData != null) {
                bindData.javaClass.getDeclaredField("appInfo")
                    .apply { isAccessible = true }
                    .set(bindData, ai)
                logFile("[ctx] 已回填 mBoundApplication.appInfo=${ai.packageName}")
            }
        }.onFailure {
            logFile("[ctx] 回填 appInfo 失败: ${describe(it)}")
        }

        val ctx = runCatching {
            val m = Class.forName("android.app.ContextImpl").getDeclaredMethod(
                "createAppContext",
                ActivityThread::class.java,
                Class.forName("android.app.LoadedApk")
            )
            m.isAccessible = true
            m.invoke(null, activityThread, loadedApk) as? Context
        }.onFailure { logFile("[ctx] createAppContext 失败: ${describe(it)}") }
            .getOrNull()

        if (ctx != null) {
            logFile("[ctx] 手动构造 Context 成功: $packageName")
        }
        return ctx
    }

    /** v9 兜底：Context 全废时只造 ClassLoader，够 UserService 无参构造用。 */
    private fun buildPathClassLoader(activityThread: ActivityThread, packageName: String): ClassLoader? {
        return runCatching {
            val pm = activityThread.systemContext.packageManager
            val ai = pm.getApplicationInfo(packageName, 0) ?: return null
            val dexPath = buildString {
                append(ai.sourceDir)
                ai.splitSourceDirs?.forEach { append(java.io.File.pathSeparator).append(it) }
            }
            val loader = dalvik.system.PathClassLoader(
                dexPath,
                ai.nativeLibraryDir,
                java.lang.ClassLoader.getSystemClassLoader()
            )
            logFile("[ctx] 降级 ClassLoader 就绪: $dexPath")
            loader
        }.onFailure { logFile("[ctx] 降级 ClassLoader 失败: ${describe(it)}") }
            .getOrNull()
    }

    /** 把 InvocationTargetException 的内层异常也展开出来。 */
    private fun describe(t: Throwable): String {
        val sb = StringBuilder()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 4) {
            if (depth > 0) sb.append(" <- ")
            sb.append(cur.javaClass.simpleName).append(": ").append(cur.message)
            val next = when (cur) {
                is java.lang.reflect.InvocationTargetException -> cur.targetException
                else -> cur.cause
            }
            cur = if (next === cur) null else next
            depth++
        }
        return sb.toString()
    }

    /**
     * v11：提前把 mBoundApplication.appInfo 填成目标包的 ApplicationInfo。
     *
     * ActivityThread.getPackageInfo(ApplicationInfo, CompatibilityInfo, int) 会直接读
     * appInfo.uid；app_process 起出来的 ActivityThread 里该字段是 null，于是
     * systemContext.createPackageContextAsUser 必抛 NPE，只能退到手动构造 Context。
     * 本函数在调用平台 API 之前把它填好，让平台路径可用。
     */
    private fun primeBoundAppInfo(activityThread: ActivityThread, packageName: String, userId: Int) {
        runCatching {
            val bindField = ActivityThread::class.java.getDeclaredField("mBoundApplication")
            bindField.isAccessible = true
            val bindData = bindField.get(activityThread) ?: return@runCatching
            val infoField = bindData.javaClass.getDeclaredField("appInfo")
            infoField.isAccessible = true
            if (infoField.get(bindData) != null) return@runCatching
            val ai = activityThread.systemContext.packageManager
                .getApplicationInfo(packageName, 0) ?: return@runCatching
            infoField.set(bindData, ai)
            logFile("[ctx] 预回填 mBoundApplication.appInfo=$packageName（供 createPackageContextAsUser）")
        }.onFailure {
            logFile("[ctx] 预回填 appInfo 失败: ${describe(it)}")
        }
    }

    private fun createUserService(packageName: String, className: String, userId: Int, debugName: String?): IBinder? {
        Log.i(TAG, "创建 UserService: $packageName/$className")
        logFile("开始创建 UserService 实例: $packageName/$className")

        return try {
            val activityThread = ActivityThread.systemMain()
            val systemContext = activityThread.systemContext
            val processDebugName = debugName ?: "$packageName:user_service"
            DdmHandleAppName.setAppName(processDebugName, userId)
            ensureProcessName(activityThread, processDebugName)
            val userHandle: UserHandle = Refine.unsafeCast(
                UserHandleHidden.of(userId)
            )
            // v8（MT 授权超时修复·root 身份必崩）：服务端以 root(UID=0) 运行时，
            // systemContext.createPackageContextAsUser 内部走
            // ContextImpl.createPackageContextAsUser -> ActivityThread.getPackageInfo，
            // 而 systemMain 出来的 ActivityThread.mPackages 里没有目标包，
            // 该重载拿到 null 的 ApplicationInfo 后直接读 aInfo.uid 抛 NPE
            // （真机 61 次启动全部同一栈：ActivityThread.java:3787 <- :3777 <- ContextImpl.java:2970）。
            // shell(2000) 身份下不会走到这一步，所以历史上看不到。改为失败即回退到
            // 「PackageManager 取 ApplicationInfo + getPackageInfoNoCheck 构造 LoadedApk +
            //  ContextImpl.createAppContext」——全程不查 mPackages，与身份无关。
            val contextFlags = Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
            // v11（autojs6 UserService 每 31 秒重建）：createPackageContextAsUser 之前就要
            // 把 mBoundApplication.appInfo 填上。原来只有「失败回退」那条路才回填，于是这条
            // 平台 API 在 root 身份下每轮必在 ActivityThread.getPackageInfo 处读 null 的
            // ApplicationInfo.uid 抛 NPE，永久退化成手动构造的 Context；而手动 Context 又让
            // autojs6 的 App.onCreate 抛 InvocationTargetException。顺序调过来，平台 API 才有
            // 机会直接走通，拿到系统亲手构造的 Context（LoadedApk/resources/opPackageName 齐全）。
            primeBoundAppInfo(activityThread, packageName, userId)
            val context: Context? = try {
                Refine.unsafeCast<ContextHidden>(systemContext).createPackageContextAsUser(
                    packageName, contextFlags, userHandle
                )
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                logFile("createPackageContextAsUser 失败（${cause.javaClass.simpleName}: ${cause.message}），改走手动构造 Context")
                createAppContextManually(activityThread, packageName, contextFlags)
            }
            if (context != null) {
                logFile(
                    "Context 就绪: $packageName（进程 uid=${android.os.Process.myUid()}，" +
                        "包 uid=${context.applicationInfo?.uid}）"
                )
            } else {
                // v9：Context 两条路都废时不再直接崩。UserService 真正需要的是
                // 目标包的 ClassLoader；Application 挂载可以整体跳过，
                // 目标服务类无参构造即可（Shizuku 系 UserService 都满足）。
                logFile("Context 不可用，降级为纯 ClassLoader 加载（不挂 Application）")
            }
            var application: Application? = null

            // #279：栈已定性 —— 抛出点固定是 android.app.LoadedApk.makeApplicationInner
            // (LoadedApk.java:1780)，且 message 是「Object.equals on null」，说明是 ROM 那段
            // 代码内部对 null 引用调 equals（第 2 帧就是 makeApplication，没有更深的调用），
            // 与传进去的 Instrumentation 无关（launch54 补字段无效已证，launch55 落栈已定型）。
            // 我们能控制的只有 loadedApk 与 instrumentation 两个入参，这条 RN 代码绕不开，
            // 所以改为主路径手工挂载：newInstance + Application.attach(Context) + onCreate()，
            // 与平台 makeApplication 的行为等价，但不经过那段代码，NPE 从源头不再产生。
            if (context != null) {
                application = attachApplicationManually(context, activityThread)
            }

            if (application != null) {
                Log.i(TAG, "Application 已挂载: ${application.javaClass.name}")
                logFile("Application 已挂载: ${application.javaClass.name}（绕过平台 makeApplicationInner，不走 NPE 分支）")
            } else if (context != null) {
                // 手工挂载失败才退回平台路径：多数机型仍走正统实现，且能覆盖 ROM 自定义行为。
                try {
                    val mPackageInfo = context::class.java.getDeclaredField("mPackageInfo")
                    mPackageInfo.isAccessible = true
                    val loadedApk = mPackageInfo.get(context)
                    ensureInstrumentation(loadedApk, activityThread)

                    val makeApplication = loadedApk.javaClass.getDeclaredMethod(
                        "makeApplication",
                        Boolean::class.javaPrimitiveType,
                        Instrumentation::class.java
                    )
                    application = makeApplication.invoke(loadedApk, true, null) as Application

                    val mInitialApplication = activityThread.javaClass.getDeclaredField("mInitialApplication")
                    mInitialApplication.isAccessible = true
                    mInitialApplication.set(activityThread, application)
                    Log.i(TAG, "Application 平台路径创建成功: ${application.javaClass.name}")
                } catch (e: Exception) {
                    // 两条路都失败时才回退到旧的 Context 方案
                    // 参见 RikkaApps/Shizuku Issue #1171 和 RikkaApps/Shizuku-API PR #299
                    val cause = e.cause ?: e
                    val reason = "${cause.javaClass.simpleName}: ${cause.message}"
                    val traceTop = cause.stackTraceToString()
                        .lineSequence()
                        .filter { it.trimStart().startsWith("at ") }
                        .take(6)
                        .joinToString(" | ")
                    Log.i(TAG, "目标包 Application 未创建，按设计走 Context 路径: $reason")
                    logFile("Application 未创建，走 Context 路径（$reason）")
                    logFile("Application 失败栈首 6 帧: $traceTop")
                    application = null
                }
            }

            val classLoader = when {
                application != null -> application.classLoader
                context != null -> context.classLoader
                else -> buildPathClassLoader(activityThread, packageName)
            } ?: throw IllegalStateException("无法为目标包构造 ClassLoader: $packageName")
            val serviceClass = classLoader.loadClass(className)
            logFile("类加载成功: $className，classLoader=${classLoader.javaClass.name}")

            val instance = try {
                val constructorWithContext = serviceClass.getConstructor(Context::class.java)
                val arg = application ?: context
                if (arg != null) constructorWithContext.newInstance(arg)
                else serviceClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            } catch (_: NoSuchMethodException) {
                val constructor = serviceClass.getDeclaredConstructor()
                constructor.isAccessible = true
                constructor.newInstance()
            }

            if (instance is IBinder) {
                Log.i(TAG, "UserService 实例创建成功: $className")
                logFile("UserService 实例创建成功: $className")
                instance
            } else {
                Log.e(TAG, "服务类不是 Binder 的子类: ${instance.javaClass.name}")
                logFile("服务类不是 Binder 的子类: ${instance.javaClass.name}")
                null
            }
        } catch (e: Throwable) {
            Log.e(TAG, "创建 UserService 失败", e)
            logFile(TAG, "创建 UserService 失败", e)
            null
        }
    }

    private fun sendBinderToServer(
        serviceBinder: IBinder,
        token: String,
        packageName: String,
        className: String,
        uid: Int,
        serviceMode: Int,
        verificationToken: String
    ): Boolean {
        val providerName = "${ServerConstants.MANAGER_APPLICATION_ID}.lin"
        Log.i(TAG, "连接到 Provider: $providerName (客户端包名: $packageName)")
        logFile("连接到 Provider: $providerName")

        val userId = 0
        var provider: IContentProvider? = null
        
        // 创建一个专属的 Binder Token 作为连接标识
        val connectionToken = android.os.Binder()

        return try {
            // 传入 connectionToken，让系统精确记录这次连接
            provider = ActivityManagerApis.getContentProviderExternal(
                providerName, userId, connectionToken, providerName
            )

            if (provider == null) {
                Log.e(TAG, "Provider 为 null")
                logFile("Provider 为 null: $providerName")
                return false
            }

            if (!provider.asBinder().pingBinder()) {
                Log.e(TAG, "Provider 已死亡")
                logFile("Provider 已死亡: $providerName")
                return false
            }

            val extra = Bundle().apply {
                putParcelable(EXTRA_BINDER, BinderContainer(serviceBinder))
                putString(UserServiceConstants.OPT_TOKEN, token)
                putString(UserServiceConstants.OPT_PACKAGE_NAME, packageName)
                putString(UserServiceConstants.OPT_CLASS_NAME, className)
                putInt(UserServiceConstants.OPT_UID, uid)
                putInt(UserServiceConstants.OPT_PID, android.os.Process.myPid())
                putString(UserServiceConstants.OPT_VERIFICATION_TOKEN, verificationToken)
            }

            val reply = IContentProviderUtils.callCompat(
                provider, null, providerName, "sendUserService", null, extra
            )

            if (reply != null) {
                reply.classLoader = BinderContainer::class.java.classLoader
                // 本进程 classpath 是 Lin_safe.apk 副本，服务端与管理器是已安装的 base.apk。
                // 三者若不是同一版 dex，BinderContainer 的类名会漂移，这里解析会抛
                // BadParcelableException。以前异常直接穿出，只留一行看不懂的栈；现在把
                // 对端写入的类名（在异常 message 里）落到用户服务日志。
                val container = try {
                    reply.getParcelable<BinderContainer>(EXTRA_BINDER)
                } catch (t: Throwable) {
                    logFile("解析服务端回传 Binder 失败（对端写入类=${t.message}），本进程 classpath=${System.getProperty("java.class.path")}")
                    Log.e(TAG, "解析服务端回传 Binder 失败", t)
                    return false
                }

                if (container?.binder != null && container.binder!!.pingBinder()) {
                    stellarBinder = container.binder
                    stellarBinder!!.linkToDeath({
                        Log.i(TAG, "Lin 服务器已死亡，用户服务退出...")
                        logFile("Lin 服务器已死亡，用户服务退出")
                        // V3-1（1.1.2 保活根治）：服务端死亡事件立即上报 Manager——
                        // Provider call 会拉起主进程（被清后系统随 call 重建），Manager 收到后
                        // 写诊断日志 + Root 自动恢复，不依赖 :guard 进程存活。失败不影响退出。
                        runCatching {
                            val pn = "${ServerConstants.MANAGER_APPLICATION_ID}.lin"
                            val p = ActivityManagerApis.getContentProviderExternal(
                                pn, 0, android.os.Binder(), pn
                            )
                            if (p != null && p.asBinder().pingBinder()) {
                                IContentProviderUtils.callCompat(
                                    p, null, pn, "notifyServerDied", "userService:${packageName}", Bundle()
                                )
                                logFile("已上报服务端死亡事件给 Manager")
                            }
                        }
                        exitProcess(0)
                    }, 0)

                    val clientContainer = try {
                        reply.getParcelable<BinderContainer>(EXTRA_CLIENT_BINDER)
                    } catch (t: Throwable) {
                        logFile("解析客户端 Binder 失败（对端写入类=${t.message}）")
                        Log.e(TAG, "解析客户端 Binder 失败", t)
                        null
                    }
                    if (clientContainer?.binder != null && clientContainer.binder!!.pingBinder()) {
                        clientBinder = clientContainer.binder
                        if (serviceMode == UserServiceConstants.MODE_ONE_TIME) {
                            clientBinder!!.linkToDeath({
                                Log.i(TAG, "客户端 App 已退出，一次性模式，服务退出...")
                                logFile("客户端 App 已退出（一次性模式），本 UserService 进程退出 pid=${android.os.Process.myPid()}")
                                exitProcess(0)
                            }, 0)
                            Log.i(TAG, "已设置客户端死亡监听（一次性模式）")
                        }
                    }

                    logFile("发送 Binder 到服务器成功: provider=$providerName")
                    return true
                }

                logFile("reply 中无有效 Binder（container=${container?.binder != null}）")
            } else {
                logFile("callCompat sendUserService 返回 null")
            }

            false
        } catch (e: Exception) {
            Log.e(TAG, "发送 Binder 到服务器失败", e)
            logFile(TAG, "发送 Binder 到服务器失败", e)
            false
        } finally {
            provider?.let {
                try {
                    // 使用与获取时完全相同的 connectionToken 注销，彻底切断系统底层的关联牵连
                    ActivityManagerApis.removeContentProviderExternal(providerName, connectionToken)
                } catch (e: Exception) {
                    Log.w(TAG, "removeContentProviderExternal 失败", e)
                }
            }
        }
    }
}
