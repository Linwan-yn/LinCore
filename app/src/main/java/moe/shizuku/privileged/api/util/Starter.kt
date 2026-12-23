package moe.shizuku.privileged.api.util

import android.content.Context
import java.io.File
import moe.shizuku.privileged.api.R
import moe.shizuku.privileged.api.core.DiagnosticLog

object Starter {

    /**
     * 启动命令（重启 / root / 守护 / 配对 / 无线调试通道共用）。
     *
     * #139 定性：外部 `start.sh` 落在 `/storage/emulated/0/Android/data/<pkg>/`，Android 11+
     * 分区存储对其他 uid（含 Shell uid 2000）在 FUSE/挂载/SELinux 层隔离；App 视图看到的
     * DAC 755 在 shell 进程视图不生效，`chmod 755 exit=0` 也解除不了隔离 → shell 读不到脚本，
     * 报 `sh: …/start.sh: Permission denied`（exit 127）。同机实证：`/data/app/<pkg>/lib/…`
     * 下的内嵌素材不在隔离范围，shell 可读可执行，三次 native 命令均成功拉起服务。
     *
     * 因此执行链路默认直接使用内嵌自包含命令（native `liblin.so --apk=` 优先，app_process
     * 长命令兜底），不引用外部脚本；外部脚本仍由 [writeSdcardFiles] 刷新，仅供首页卡片展示与
     * 手动复制参考（见 [getSdcardScriptCommand]）。
     *
     * 选定分支后把「走 native / app_process 兜底」与最终命令行写入诊断日志，覆盖 root、重启、
     * 守护、配对、无线调试全部通道（其余通道此前不落命令行，真机无法判别分支）。执行身份由各
     * 通道外层决定——无线调试 / 终端为 Shell(uid 2000)，Root 通道经 `su`，降权选项再经
     * `setpriv` / `su 2000` 切到 Shell(2000)。
     */
    private var lastLoggedCmd: String? = null
    private var lastLoggedAt: Long = 0L

    fun getSdcardCommand(context: Context): String {
        // 刷新外部脚本：仅用于卡片展示 / 手动参考，不参与本次执行链路。
        runCatching { writeSdcardFiles(context) }

        val native = nativeStarterCommand(context)
        val branch: String
        val launch: String
        if (native != null) {
            branch = "内嵌 native(liblin.so)"
            launch = native
        } else {
            branch = "内嵌 app_process 兜底"
            launch = fallbackCommand(context)
        }
        val cmd = "$launch; ${adbGrantSuffix(context)}"

        // 一条启动链路里 getSdcardCommand() 会被调用两次（预演展示 + 真正执行下发），
        // 间隔只有几百毫秒，日志就成了「分支/最终命令」双份。同命令 2s 内只留一份。
        val now = System.currentTimeMillis()
        val dup = cmd == lastLoggedCmd && now - lastLoggedAt < 2_000
        lastLoggedCmd = cmd
        lastLoggedAt = now
        if (!dup) {
            val script = scriptPath(context)
            DiagnosticLog.append(
                "[启动链路] 分支=$branch, nativeSo=${native != null}, 外部脚本(仅展示)=$script"
            )
            DiagnosticLog.append("[启动链路] 最终命令: $cmd")
        }
        return cmd
    }

    /**
     * 无线调试（adb shell）启动命令：与 [getSdcardCommand] 同一内嵌命令。
     * 这里不带 `adb shell ` 前缀——调用方已在 adb shell 会话内执行（`client.shellCommand`）。
     */
    fun getAdbShellCommand(context: Context): String = getSdcardCommand(context)

    /**
     * 首页卡片展示 / 手动复制命令（本地 shell 形式）。仅展示纯脚本路径命令；App 内各启动通道
     * 走 [getSdcardCommand]（内嵌命令），不受此静态展示命令限制。
     */
    fun getSdcardScriptCommand(context: Context): String = "sh ${scriptPath(context)}"

    /** 外部 start.sh 绝对路径；外部目录不可用时回退固定前缀。 */
    fun scriptPath(context: Context): String {
        return sdcardScriptFile(context)?.absolutePath
            ?: "/storage/emulated/0/Android/data/${context.packageName}/start.sh"
    }

    /** 外部 start.sh 文件（与 [writeSdcardFiles] 同一目录）；外部目录不可用时返回 null。 */
    private fun sdcardScriptFile(context: Context): File? = try {
        val dir = context.getExternalFilesDir(null)?.parentFile ?: return null
        File(dir, "start.sh")
    } catch (_: Throwable) {
        null
    }

    /** native 启动器命令；liblin.so 不可用时返回 null。APK 缺省可由 starter 从 /proc/self/exe 反推。 */
    private fun nativeStarterCommand(context: Context): String? = try {
        val starterFile = File(context.applicationInfo.nativeLibraryDir, "liblin.so")
        if (!starterFile.exists()) return null
        val apk = context.applicationInfo.sourceDir ?: ""
        if (apk.isNotEmpty()) "$starterFile --apk=$apk" else starterFile.absolutePath
    } catch (_: Throwable) {
        null
    }

    /** 生成/刷新 Android/data/lin.core/start.sh，并放开权限。 */
    fun writeSdcardFiles(context: Context): Boolean {
        val baseApk = runCatching { context.applicationInfo.sourceDir }.getOrNull()
        return try {
            val content = buildScriptContent(context)
            if (content == null) {
                DiagnosticLog.append("[启动脚本] 脚本内容生成失败（sourceDir 为空或模板读取异常），start.sh 未刷新")
                return false
            }
            val filesDir = runCatching { context.getExternalFilesDir(null) }.getOrNull()
            if (filesDir == null) {
                DiagnosticLog.append("[启动脚本] 外部专属目录不可用(getExternalFilesDir=null)，start.sh 未刷新")
                return false
            }
            val dir = filesDir.parentFile
            if (dir == null) {
                DiagnosticLog.append("[启动脚本] 外部目录 parentFile 为空，start.sh 未刷新")
                return false
            }
            if (!dir.exists() && !dir.mkdirs()) {
                DiagnosticLog.append("[启动脚本] 目录创建失败: $dir")
                return false
            }
            val sh = File(dir, "start.sh")
            // 内容一致直接跳过：getSdcardCommand() 在一条启动链路里会被调用多次
            // （首页展示 / ADB 通道 / 启动前刷新），每次都 delete+write+chmod 会产生
            // 4 次无谓 IO，并把 mtime 刷成新值，日志里也留下多条重复行。
            if (sh.exists() && runCatching { sh.readText() }.getOrNull() == content) {
                return true
            }
            // 旧文件可能属主/权限不同（曾被 root/shell 创建）直接 truncate 覆盖被拒；
            // 先删除再新建，绕过对已存在只读/异主文件的覆盖写。
            if (sh.exists()) {
                val canWrite = runCatching { sh.canWrite() }.getOrDefault(false)
                // 先取 mtime 再删：旧实现 delete 之后才读，文件已不存在必然返回 0，
                // 日志里长期是 mtime=0，无法据此判断上一份脚本是什么时候写的。
                val mtimeMs = runCatching { sh.lastModified() }.getOrNull() ?: 0L
                val mtimeText = if (mtimeMs > 0)
                    java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
                        .format(java.util.Date(mtimeMs)) else "0"
                val deleted = sh.delete()
                DiagnosticLog.append("[启动脚本] 旧脚本 exists=true, canWrite=$canWrite, delete=$deleted, mtime=$mtimeText")
            }
            sh.writeText(content)
            // 回读校验：脚本里必须带当前安装包 base.apk 路径；否则说明写入的仍是旧副本/路径不一致。
            val readBack = runCatching { sh.readText() }.getOrNull()
            if (baseApk != null && (readBack == null || !readBack.contains(baseApk))) {
                DiagnosticLog.append("[启动脚本] 回读校验不一致：脚本未包含当前 APK 路径 $baseApk")
            }
            // #139：脚本仅用于卡片展示 / 手动参考，执行链路已改走内嵌命令（见 getSdcardCommand）。
            // 这里 chmod 755 并回读权限位留痕：Android 11+ 分区存储隔离不由 DAC 权限位解除，
            // stat 结果仅用于核对脚本在 App 视图下的属主/权限，供真机回归比对，不作为执行前置条件。
            try {
                val chmodProc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "chmod 755 \"$dir\" \"$sh\""))
                val chmodExit = chmodProc.waitFor()
                val lsProc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "ls -ld \"$dir\" \"$sh\" 2>/dev/null"))
                val lsOut = lsProc.inputStream.bufferedReader().readText().trim().replace(Regex("\\s+"), " ")
                // Android 11+ 的 /storage/emulated 走 FUSE，不承载 Unix 执行位：
                // chmod 返回 0 但 canExecute 恒为 false。这是文件系统语义，不是权限失败；
                // 脚本执行链也不依赖该位（走 shell 解释执行）。这里把话说明白，
                // 避免日志里每次启动都出现一条看着像错误的行。
                val fuserNote =
                    if (!sh.canExecute() && sh.canRead()) "（FUSE 无执行位，非故障）" else ""
                DiagnosticLog.append(
                    "[启动脚本] 权限留痕 chmod exit=$chmodExit, canRead=${sh.canRead()}, " +
                        "canExecute=${sh.canExecute()}$fuserNote, stat=$lsOut"
                )
            } catch (e: Throwable) {
                DiagnosticLog.append("[启动脚本] chmod/stat 异常: ${e::class.java.simpleName}: ${e.message}")
            }
            true
        } catch (e: Throwable) {
            DiagnosticLog.append("[启动脚本] 写 start.sh 异常: ${e::class.java.simpleName}: ${e.message}")
            false
        }
    }

    /** 生成脚本内容：模板 + 本应用 base.apk 路径。 */
    private fun buildScriptContent(context: Context): String? {
        return try {
            val baseApk = context.applicationInfo.sourceDir
            if (baseApk.isEmpty()) return null
            // P2-10：静态引用 R.raw.start（原 getIdentifier 动态引用在 shrinkResources 下会被误删，
            // 且省去一次运行时资源查找）
            val input = context.resources.openRawResource(R.raw.start)
            val template = input.bufferedReader().readText()
            input.close()
            template.replace("%%%APK_PATH%%%", baseApk)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 授权命令片段（绝对路径 pm，避免 app_process/shell 环境 PATH 差异）。
     * 包名必须取运行时 packageName：1.1.9.2 起 applicationId 已切到 lin.core，
     * 写死旧包名会让 pm grant 报「Unknown package」，WRITE_SECURE_SETTINGS 永远授不上。
     */
    private fun adbGrantSuffix(context: Context): String =
        "/system/bin/pm grant " + context.packageName +
            " android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1"

    /** 兜底：native starter 不可用时的内嵌 app_process 长命令；apk 材料不足时回显失败。 */
    private fun fallbackCommand(context: Context): String {
        return try {
            val baseApk = context.applicationInfo.sourceDir
            if (baseApk.isEmpty()) {
                // #129：拿不到 base.apk 且 native starter 不可用时，不回退外部 /sdcard/start.sh，
                // 直接回显 START-FAILED，避免引用一条不可控的外部脚本路径。
                return "echo START-FAILED"
            }
            // 与 res/raw/start.sh 同语义（那边是可读注释版，这里是压缩成单行的执行版）。
            // 1.1.9.2 起修正的四点，都是真机踩出来的：
            //  ① launch.log 用 >> 追加，不再用 > 覆盖。服务端 Java 侧和 native starter 都按 O_APPEND
            //    写这个文件，命令里一覆盖，历史启动记录（构建指纹、启动时刻）就没了，
            //    serverApkDrift 的时间判据随之失效。
            //  ② 进程枚举改 ps -A -o PID,NAME + awk 按 comm 精确匹配。原 pgrep -f "a|b" 是模糊匹配，
            //    会命中命令行里带这个串的宿主进程；pgrep -x 在部分 toybox 上不支持 -x。
            //  ③ 旧 PID 列表统一用空格分隔拼接。原实现 OLD 是 shell 变量拼接，多 PID 时含换行，
            //    `case " $OLD " in *" $p "*)` 匹配不到第二个起的旧进程，导致旧实例残留、被误算成新进程。
            //  ④ 出现后等 1 秒做二次校验。app_process 可能起来又立刻退出，pgrep 会捕捉到这个瞬时窗口，
            //    直接报成功就是假成功。等待窗口也从 2 秒放宽到 12 秒（JVM 冷启实测 4 秒左右）。
            // 另加 mkdir 锁：首页重启、配对完成、进程守护并发触发时不再互杀新实例。
            "R=/data/local/tmp/LinCore; L=\$R/Lin/log; F=\$L/Lin_server_launch.log; " +
                "mkdir -p \$L && chmod 0777 \$R \$R/Lin \$L; " +
                "APK=\"$baseApk\"; " +
                "[ -f \"\$APK\" ] || APK=\$(pm path lin.core 2>/dev/null | grep '/base.apk$' | head -1 | cut -d: -f2); " +
                "[ -f \"\$APK\" ] || APK=\$(find /data/app -maxdepth 4 -name base.apk -path '*lin.core*' 2>/dev/null | head -1); " +
                "if [ ! -f \"\$APK\" ]; then echo START-FAILED:no-apk; exit 1; fi; " +
                "LK=\$R/.start.lock; " +
                "if ! mkdir \$LK 2>/dev/null; then " +
                "A=\$((\$(date +%s)-\$(stat -c %Y \$LK 2>/dev/null || echo 0))); " +
                "if [ \$A -ge 0 ] && [ \$A -lt 90 ]; then echo ALREADY-STARTING; exit 0; fi; " +
                "rmdir \$LK 2>/dev/null; mkdir \$LK 2>/dev/null || { echo START-FAILED:lock; exit 1; }; fi; " +
                "LIST='\$1 ~ /^[0-9]+\$/ && (\$2==\"Lin_server\"||\$2==\"Stellar_server\"){printf \"%s \",\$1}'; " +
                "OLD=\$(ps -A -o PID,NAME 2>/dev/null | awk \"\$LIST\"); " +
                "echo \"=== fallback 拉起 \$(date '+%m-%d %H:%M:%S.000') uid=\$(id -u) apk=\$APK ===\" >> \$F; " +
                "CLASSPATH=\$APK setsid nohup app_process -Djava.class.path=\$APK /system/bin " +
                "--nice-name=Lin_server lin.server.LinService >>\$F 2>&1 & " +
                "N=\"\"; i=0; while [ \$i -lt 30 ]; do i=\$((i+1)); sleep 0.4; " +
                "for p in \$(ps -A -o PID,NAME 2>/dev/null | awk \"\$LIST\"); do " +
                "case \" \$OLD \" in *\" \$p \"*) continue;; esac; kill -0 \$p 2>/dev/null && N=\"\$N \$p\"; done; " +
                "[ -n \"\$N\" ] && break; done; " +
                "if [ -n \"\$N\" ]; then sleep 1; A2=\"\"; " +
                "for p in \$N; do kill -0 \$p 2>/dev/null && A2=\"\$A2 \$p\"; done; N=\"\$A2\"; fi; " +
                "if [ -n \"\$N\" ]; then " +
                "for p in \$OLD; do case \" \$N \" in *\" \$p \"*) ;; *) kill -9 \$p 2>/dev/null;; esac; done; " +
                "rmdir \$LK 2>/dev/null; " +
                "echo \"启动成功：Lin_server 服务正在运行（新 PID:\$N）\"; echo RUNNING-OK; " +
                "else rmdir \$LK 2>/dev/null; echo START-FAILED; tail -n 15 \$F 2>/dev/null; fi"
        } catch (_: Throwable) {
            "echo START-FAILED"
        }
    }
}
