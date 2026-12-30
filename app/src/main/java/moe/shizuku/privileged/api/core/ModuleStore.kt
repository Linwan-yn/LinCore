package moe.shizuku.privileged.api.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipInputStream

/** 脚本条目（真实数据，来自 <MODULE_ROOT>/<id>/run.sh）。 */
data class ScriptItem(
    val id: String,
    val name: String,
    val author: String = "",
    val brand: String = "",
    val description: String = "",
    val isToggle: Boolean = false,
    val enabled: Boolean = false,
    val triggerBoot: Boolean = false,
    val triggerPackage: String = ""
)

/** Lin 模块条目（真实数据，来自 <MODULE_ROOT>/<id>/module.json）。 */
data class LinModuleItem(
    val id: String,
    val name: String,
    val description: String = "",
    val version: String = "",
    val author: String = "",
    val enabled: Boolean = false,
    val webui: String = "",
    val hasAction: Boolean = false,
    val hasService: Boolean = false,
    val lastResult: String = "",
    val sizeLabel: String = "—",
    /** module.prop / module.json 的 banner= 字段（模块横幅图，相对模块根目录）。 */
    val banner: String = "",
    /**
     * 静态扫描结论（能力分级，不是权限闸门）：
     * 0 = 只用 shell 就能跑；1 = 部分功能要 root（脚本自己有 HAS_ROOT 之类的跳过逻辑）；
     * 2 = 核心动作硬依赖 root（/dev/freezer、写 /sys、mount remount、insmod、zygisk…）。
     */
    val rootLevel: Int = 0
)

/** 安装结果（66 轮）：success=是否成功；log=完整逐步日志（含时间戳）；errorCode=错误码；errorText=错误摘要。 */
data class InstallResult(
    val success: Boolean,
    val log: String,
    val errorCode: Int = OpErrorCode.OK,
    val errorText: String = ""
)

/** 安装/执行错误码（失败弹窗展示「错误代码：N」，对齐模块管理器交互）。 */
object OpErrorCode {
    const val OK = 0
    const val UNZIP = 1           // 压缩包读取/解压失败
    const val METADATA = 2        // 模块元数据缺失或非法（缺 module.json/module.prop、无合法 id）
    const val MKDIR = 3           // 模块目录创建失败（shell 执行异常）
    const val WRITE = 4           // 模块文件写入失败（shell 执行异常）
    const val CHMOD = 5           // 权限设置失败
    const val OTHER = 6           // 其他异常
    const val SCRIPT_MISSING = 10 // 脚本/模块内容为空或不存在
    const val TIMEOUT = 11        // 执行超时
    const val EXEC_FAIL = 12      // 命令执行失败（退出码非 0）
}

/**
 * 模块页真实数据层：统一管理 Shell 脚本与 Lin 模块。
 *
 * 存储目录（Shizuku shell 天然可读写）：
 *   - 脚本：/data/local/tmp/LinCore/script/<脚本名>.sh（文件名即脚本名，中文友好）
 *   - 模块：/data/local/tmp/LinCore/module/<id>/（module.json + run.sh + webroot/）
 *
 * 所有文件操作均通过 Shizuku shell 完成（app 进程无法直接访问 /data/local/tmp）。
 */
object ModuleStore {

    const val MODULE_ROOT = "/data/local/tmp/LinCore/module"
    const val SCRIPT_ROOT = "/data/local/tmp/LinCore/script"
    // 90af：模块主存储迁到内部私有目录（可 exec、app 零特权写、服务未运行也能安装）。
    // 外部 /storage/emulated/0 为 noexec 挂载（模块含 busybox 等二进制无法执行），故不采用外部路径。
    const val MODULE_HOME = "/data/user/0/lin.core/files/lin-modules"

    /**
     * WebUI 虚拟域名（对标 KernelSU 的 mui.kernelsu.org）。
     * 页面从这个域加载，实际文件由 WebViewAssetLoader 从 app 缓存目录流式读出：
     * 不出网、不起本地服务、不占端口，但拿到了 https 安全上下文 —— fetch 同目录资源
     * 不再被 CORS 拦、localStorage 按单一 origin 存、crypto.subtle 可用。
     */
    const val WEBUI_HOST = "lin.webui"

    /** WebUI 缓存目录里的指纹文件名，用来判断模块内容有没有变。 */
    private const val STAMP_FILE = ".lin_webui_stamp"

    // ---------- 90ae：LinCore 自有存储路径（外部私有目录） ----------
    /**
     * 脚本存储目录：外部私有目录
     *   /storage/emulated/0/Android/data/lin.core/files/lin-scripts/
     * （90ae 采用；app 自有路径，零特权可写，不依赖 Shizuku/root 服务运行，
     *   文件对用户可见、便于管理/备份）。
     * 兼容读链：外部自有目录 → 内部 filesDir/lin-scripts（90ad 曾保存） → 老路径
     *   /data/local/tmp/LinCore/script（1.0.1~1.0.7 历史版本）。
     * 执行侧不受影响：模块页 / 终端页均「读内容→内联后台执行」，不依赖脚本文件路径。
     */
    private fun scriptStoreDir(ctx: Context): File {
        // getExternalFilesDir 为 /storage/emulated/0/Android/data/<pkg>/files
        val external = try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null }
        return external?.let { File(it, "lin-scripts") }
            ?: File(ctx.filesDir, "lin-scripts") // 外部不可用时兜底内部
    }

    private fun scriptStoreFile(ctx: Context, id: String): File =
        File(scriptStoreDir(ctx), "$id.sh")

    /** 90ad 曾使用的内部私有目录（兼容读，保证已保存脚本不丢）。 */
    private fun internalScriptFile(ctx: Context, id: String): File =
        File(File(ctx.filesDir, "lin-scripts"), "$id.sh")

    /** 统一读取：外部自有目录 → 内部目录（90ad）→ 老路径（1.0.1~1.0.7）兼容读。 */
    private fun readScriptContent(ctx: Context, id: String): String {
        for (f in listOf(scriptStoreFile(ctx, id), internalScriptFile(ctx, id))) {
            try { if (f.isFile) return f.readText() } catch (_: Throwable) {}
        }
        return sh("cat '$SCRIPT_ROOT/$id.sh' 2>/dev/null").trim()
    }

    /** 统一删除：外部 + 内部 + 老路径都清。 */
    private fun removeScriptFiles(ctx: Context, id: String) {
        try { scriptStoreFile(ctx, id).delete() } catch (_: Throwable) {}
        try { internalScriptFile(ctx, id).delete() } catch (_: Throwable) {}
        sh("rm -f '$SCRIPT_ROOT/$id.sh'")
    }

    /** 脚本文件名清洗：保留中文/括号/字母数字._-，其余转下划线（防 shell 注入）。 */
    private fun sanitizeScriptName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9_.\\-（）()\u4e00-\u9fa5]"), "_")
            .trim('_', ' ', '.')
            .ifBlank { "script" }

    /**
     * 模块在 shell 侧的可执行路径。
     *
     * 一律返回运行时副本目录（/data/local/tmp/LinCore/module/<id>）。App 私有目录
     * （/data/user/0/<pkg>/files/lin-modules/<id>）是 app_data_file、父目录 700，
     * shell 身份既穿不过目录也没有该 SELinux 类型的读权限 —— 把内部路径交给 shell 执行，
     * 得到的就是 `sh: cd: ...: Permission denied`（模块装得上、一点就废）。
     * 副本由 [syncModuleToRuntime] 在每次执行前镜像好；历史上就落在同一路径的模块天然兼容。
     */
    fun moduleShPath(id: String): String = "$MODULE_ROOT/$id"

    /** 模块运行时副本目录（shell 可见、可执行）；App 的私有目录只作为真相源。 */
    private fun moduleRunPath(id: String): String = "$MODULE_ROOT/$id"

    /**
     * 把 App 私有模块目录镜像到 shell 可访问的运行时目录。
     *
     * 为什么非搬不可：`/data/user/0/<pkg>/` 属 App（app_data_file / 700），shell 进不去；
     * `/data/local/tmp` 属 shell，App 也进不去（`File(...).isFile` 恒为 false）。
     * 两个 UID 互相看不见对方目录，唯一通道是服务端进程的 stdin —— 所以这里在 App 侧把目录
     * 打成 tar，走 stdin 交给 shell 侧 `tar -x` 解包。
     *
     * 用内容指纹短路：模块内容没变（stamp 一致）且副本里记着同一个指纹就直接跳过，
     * 避免每次开模块都搬几 MB。
     */
    private fun syncModuleToRuntime(ctx: Context, id: String): Boolean {
        val src = File(MODULE_HOME, id)
        if (!src.isDirectory) return false
        val dst = moduleRunPath(id)
        val stamp = runCatching { moduleDirStamp(ctx, id) }.getOrDefault("")
        if (stamp.isNotEmpty()) {
            val skip = sh("[ \"\$(cat '$dst/.lin_sync_stamp' 2>/dev/null)\" = '$stamp' ] && echo SYNC_SKIP")
            if (skip.contains("SYNC_SKIP")) return true
        }
        val tar = try {
            buildTar(src)
        } catch (e: Throwable) {
            DiagnosticLog.append("[模块同步] $id 打包失败: ${e.message}")
            return false
        }
        if (tar.isEmpty()) return false
        val out = runBlocking {
            ShizukuManager.runCommandWithStdin(
                "rm -rf '$dst' 2>/dev/null; mkdir -p '$dst' 2>/dev/null; " +
                    "tar -xf - -C '$dst' 2>/dev/null; echo TAR_EXIT=\$?; " +
                    "chmod -R 755 '$dst' 2>/dev/null; " +
                    "find '$dst' -type f -perm -u+x " +
                    "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; " +
                    (if (stamp.isNotEmpty()) "printf '%s' '$stamp' > '$dst/.lin_sync_stamp' 2>/dev/null; " else "") +
                    "echo SYNC_DONE",
                tar
            )
        }
        val ok = out.contains("TAR_EXIT=0") && out.contains("SYNC_DONE")
        DiagnosticLog.append("[模块同步] $id -> $dst: " + (if (ok) "ok ${tar.size}B" else "失败 " + out.takeLast(160)))
        return ok
    }

    /**
     * 极简 ustar 打包：只处理普通文件与目录，够把模块目录搬过去即可。
     *
     * 路径按 UTF-8 字节算长度；超过 100 字节用 ustar 的 prefix 字段拆开（前缀 ≤155、
     * 文件名 ≤100），仍放不下的跳过 —— 真出现就当该文件不参与运行时。
     */
    private fun buildTar(root: File): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun padTo512(size: Long) {
            val rem = (size % 512L).toInt()
            if (rem != 0) out.write(ByteArray(512 - rem))
        }
        fun octalField(value: Long, width: Int): ByteArray {
            val digits = java.lang.Long.toOctalString(value)
            val field = CharArray(width - 1) { '0' }
            val start = maxOf(0, (width - 1) - digits.length)
            digits.toCharArray().copyInto(field, start, 0, minOf(digits.length, width - 1))
            val arr = ByteArray(width)
            val bytes = String(field).toByteArray()
            bytes.copyInto(arr, 0, 0, minOf(bytes.size, width - 1))
            arr[width - 1] = 0
            return arr
        }
        fun putHeader(name: String, size: Long, mode: Int, isDir: Boolean, mtime: Long): Boolean {
            val full = name.toByteArray()
            var fileName = full
            var prefix = ByteArray(0)
            if (full.size > 100) {
                val cut = name.lastIndexOf('/')
                if (cut <= 0) return false
                prefix = name.substring(0, cut).toByteArray()
                fileName = name.substring(cut + 1).toByteArray()
                if (prefix.size > 155 || fileName.size > 100) return false
            }
            val h = ByteArray(512)
            fileName.copyInto(h, 0, 0, minOf(fileName.size, 100))
            octalField(mode.toLong(), 8).copyInto(h, 100)
            octalField(0, 8).copyInto(h, 108)
            octalField(0, 8).copyInto(h, 116)
            octalField(size, 12).copyInto(h, 124)
            octalField(mtime, 12).copyInto(h, 136)
            for (i in 148 until 156) h[i] = 0x20
            h[156] = if (isDir) '5'.code.toByte() else '0'.code.toByte()
            "ustar".toByteArray().copyInto(h, 257)
            h[262] = 0
            "00".toByteArray().copyInto(h, 263)
            "shell".toByteArray().copyInto(h, 265)
            "shell".toByteArray().copyInto(h, 297)
            prefix.copyInto(h, 345, 0, minOf(prefix.size, 155))
            var sum = 0
            for (b in h) sum += (b.toInt() and 0xFF)
            val chkBytes = (java.lang.String.format("%06o", sum) + "\u0000 ").toByteArray()
            chkBytes.copyInto(h, 148, 0, minOf(8, chkBytes.size))
            out.write(h)
            return true
        }
        fun walk(dir: File, rel: String) {
            val children = dir.listFiles() ?: return
            for (f in children.sortedBy { it.name }) {
                // 运行时标记与看门狗 pid 不进副本：它们属于目标侧，搬过去会污染下一次指纹判断
                if (f.name == ".lin_sync_stamp" || f.name == ".wd.pid") continue
                val r = if (rel.isEmpty()) f.name else "$rel/${f.name}"
                if (f.isDirectory) {
                    if (!putHeader("$r/", 0, 493, true, f.lastModified() / 1000)) continue
                    walk(f, r)
                } else if (f.isFile) {
                    val body = runCatching { f.readBytes() }.getOrNull() ?: continue
                    val mode = if (f.canExecute()) 493 else 420
                    if (!putHeader(r, body.size.toLong(), mode, false, f.lastModified() / 1000)) continue
                    out.write(body)
                    padTo512(body.size.toLong())
                }
            }
        }
        walk(root, "")
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    /**
     * 按 Magisk 规范后台拉起模块服务的命令文本（交给终端任务面板，或直接 sh 执行）。
     *
     * 入口查找顺序：运行时副本根的 service.sh / run.sh，再 `/data/local/tmp/<id>/` 下同名脚本
     * —— 后者是 Magisk 型模块的 customize.sh 自己部署的位置。**不能**在 App 侧用
     * `File(...).isFile` 判断：`/data/local/tmp` 属 shell，App 连 stat 都拿不到，判断恒为 false。
     */
    /**
     * 模块脚本的执行目录前缀（fix37）。
     *
     * 真·Magisk 模块的 customize.sh 会把运行期要用的东西铺进自己的 BASE
     * （`/data/local/tmp/<id>`：config / snapshot / scripts，以及它复制过去的 module.prop），
     * 并且以「BASE 里有没有 module.prop」作为解析 MODDIR 的依据
     * （见 game_optimizer customize.sh 的 v6.2.9 注释）。所以脚本必须**优先在 BASE 里跑**，
     * 只有 BASE 不存在时才回退运行时副本。否则模块会按「副本」自判成未部署：
     *   - 首页报「主服务未运行」（作者 6.7.60/61 明说过不要再从副本跑）；
     *   - 卸载时 uninstall.sh 在副本目录里找不到自己的配置快照，系统改动恢复不了。
     *
     * `/data/local/tmp` 属 shell、App 侧 stat 不到，只能在 shell 里判断。
     */
    private fun execDirExpr(id: String, varName: String = "D"): String =
        "$varName='$MODULE_ROOT/$id'; [ -d '/data/local/tmp/$id' ] && $varName='/data/local/tmp/$id'; "

    private fun startServiceCmd(id: String): String {
        val rt = moduleRunPath(id)
        return "export PATH=\"\$PATH:/data/adb/magisk:/data/adb/ksu/bin:/data/adb/ap/bin\"; " +
            "chmod -R 755 '$rt' 2>/dev/null; " +
            "find '$rt' -type f -perm -u+x -exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; " +
            execDirExpr(id) +
            "SVC=''; for p in \"\$D/service.sh\" \"\$D/run.sh\" '$rt/service.sh' '$rt/run.sh'; do " +
            "[ -f \"\$p\" ] && SVC=\"\$p\" && break; done; " +
            "if [ -z \"\$SVC\" ]; then echo 模块缺少可执行入口（没有 run.sh / service.sh / action.sh）; else " +
            "MD=\"\$(dirname \"\$SVC\")\"; cd \"\$MD\" 2>/dev/null; " +
            "(MODDIR=\"\$MD\" setsid sh \"\$SVC\" </dev/null >/dev/null 2>&1 &); " +
            "sleep 1; pgrep -f \"\$SVC\" >/dev/null 2>&1 && echo MODULE_STARTED || echo MODULE_NO_PROC; fi"
    }

    /**
     * 模块 WebUI 的执行上下文目录（给 ksu 桥的 `cd` 与脚本路径用）。
     *
     * 必须给运行时副本，不能给 App 私有目录：桥的每条命令都在服务端 shell 里跑
     * `cd '<dir>' && { ... }`，而 `/data/user/0/<pkg>/` 属 App、shell 进不去 ——
     * cd 直接 Permission denied，模块页面所有 exec / 自检 / 状态轮询全是「无输出」，
     * 首页就停在「未运行」。
     */
    fun moduleFileDir(ctx: Context, id: String): File = File(MODULE_ROOT, id)

    private fun sh(cmd: String): String = runBlocking { ShizukuManager.runCommand(cmd) }

    /**
     * 执行 Magisk / KernelSU 模块自带的 `customize.sh`。
     *
     * Magisk 安装器会给脚本注入 `MODPATH`、`ui_print`、`abort` 等环境，这里补齐同样的一套：
     *
     *  - `MODPATH` 指向模块当前目录（LinCore 私有 `files/lin-modules/<id>`），脚本据此复制文件；
     *  - `ui_print` / `abort` 用 shell 函数提供，脚本必须 `. ./customize.sh` 在同进程 source，
     *    另起 `sh customize.sh` 这两个函数传不进去；
     *  - `busybox` 桩：模块大量使用 `busybox ash xxx.sh`，而 Android 系统本身不带 busybox。
     *    优先软链真 busybox（Magisk / KernelSU / APatch），找不到就把 `busybox ash` 降级成
     *    `/system/bin/sh`、其它子命令转发给 toybox；
     *  - `getevent` 桩：这类模块的免责声明靠音量键确认，非交互环境下 `key_check` 会轮询
     *    600×0.1s 然后判成「音量下=取消安装」。桩直接回一个音量上事件，等于自动同意。
     */
    private fun runMagiskInstaller(id: String, dir: File): String {
        val stub = "/data/local/tmp/LinCore/.inst_stub"
        val cmd = buildString {
            append("STUB='$stub'; MODPATH='${dir.absolutePath}'; MODID='$id'; ")
            append("rm -rf \"\$STUB\"; mkdir -p \"\$STUB\"; ")
            // fix36：模块自己写死的部署根 /data/local/tmp/<id> 可能是历史遗留、属主不是 shell
            // （以前用 root 装过、或别的管理器装过），这时 customize.sh 的 mkdir/cp 全部
            // Permission denied，铺出来的只有空壳，WebUI 就报「脚本没有输出」「找不到
            // freezer_report.sh」，config 目录也写不进去（自检「配置可写」红）。
            // /data/local/tmp 属 shell 且无 sticky，所以 shell 能删掉别人留下的条目；
            // 先试 chmod（万一属主是自己），不行再整体重建，最后再 mkdir。
            append("DEP='/data/local/tmp/$id'; ")
            append("if [ -e \"\$DEP\" ] && [ ! -w \"\$DEP\" ]; then " +
                "chmod -R u+rwX \"\$DEP\" 2>/dev/null; fi; ")
            append("if [ -e \"\$DEP\" ] && [ ! -w \"\$DEP\" ]; then " +
                "echo \"DEP_NOT_WRITABLE, recreating\"; rm -rf \"\$DEP\" 2>/dev/null; fi; ")
            append("mkdir -p \"\$DEP\" 2>/dev/null; chmod 755 \"\$DEP\" 2>/dev/null; ")
            append("[ -w \"\$DEP\" ] && echo \"DEP_READY=1\" || echo \"DEP_READY=0\"; ")
            append("BB=''; ")
            append("for p in /data/adb/magisk/busybox /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox " +
                "/system/xbin/busybox /system/bin/busybox; do [ -x \"\$p\" ] && BB=\"\$p\" && break; done; ")
            append("if [ -n \"\$BB\" ]; then ln -sf \"\$BB\" \"\$STUB/busybox\"; else ")
            append("printf '%s\\n' '#!/system/bin/sh' 'c=\"\$1\"; shift' " +
                "'case \"\$c\" in ash|sh) exec /system/bin/sh \"\$@\";; \"\") exit 1;; " +
                "*) exec \"/system/bin/\$c\" \"\$@\";; esac' > \"\$STUB/busybox\"; ")
            append("fi; ")
            append("printf '%s\\n' '#!/system/bin/sh' " +
                "'echo \"/dev/input/event0: 0073 0001 00000001\"' 'sleep 0.05' > \"\$STUB/getevent\"; ")
            append("chmod 755 \"\$STUB/busybox\" \"\$STUB/getevent\"; ")
            append("export PATH=\"\$STUB:/data/adb/magisk:/data/adb/ksu/bin:/data/adb/ap/bin:\$PATH\"; ")
            append("ui_print() { echo \"\$1\"; }; ")
            append("abort() { echo \"!安装中止: \$1\"; exit 1; }; ")
            // 子 shell 包一层：customize.sh 里 abort 会 exit，不能把外层的 exit 码回显一起带走
            append("( cd \"\$MODPATH\" && . ./customize.sh ); echo MAGISK_INSTALL_EXIT=\$?; ")
            // customize.sh 只把 lib / modules / config 铺到 /data/local/tmp/<id>，不铺 scripts。
            // 而模块 WebUI 的脚本查找表是三个固定位置（/data/adb/modules/<id>/scripts、
            // AxManager plugins 目录、/data/local/tmp/<id>/scripts），三个都落空时首页就显示
            // 「未运行 / 脚本没有输出」、冻结决策与引擎后端全是「—」。这里补最后那个位置。
            append("if [ -d \"\$MODPATH/scripts\" ]; then ")
            append("cp -rf \"\$MODPATH/scripts\" \"/data/local/tmp/\$MODID/\" 2>/dev/null; ")
            append("chmod -R 755 \"/data/local/tmp/\$MODID/scripts\" 2>/dev/null; ")
            append("find \"/data/local/tmp/\$MODID/scripts\" -type f -perm -u+x " +
                "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; ")
            append("echo \"WEBUI_SCRIPTS=\$(ls /data/local/tmp/\$MODID/scripts 2>/dev/null | wc -l)\"; fi")
        }
        return runCatching { sh(cmd) }.getOrElse { "MAGISK_INSTALL_EXIT=1 ($it)" }
    }

    /**
     * 三层强删：App File → 服务端 sh → 本机 su。
     *
     * 旧版安装用 `chcon -R u:object_r:shell_exec:s0` 把整个模块目录改了类型，
     * 该类型下 untrusted_app 既不能写也不能删，`deleteRecursively()` 静默失败，
     * 随后写入旧文件就报 EACCES。三层里只要有一层删掉就能重装干净。
     */
    private fun forceRemoveDir(dir: File) {
        if (!dir.exists()) return
        runCatching { dir.deleteRecursively() }
        if (!dir.exists()) return
        runCatching { sh("rm -rf '${dir.absolutePath}' 2>/dev/null") }
        if (!dir.exists()) return
        runCatching { runBlocking { ShizukuManager.localSuRemove(dir.absolutePath) } }
    }

    private fun shOk(cmd: String): Boolean = sh(cmd).trim() == "1"

    // ---------- 开关状态持久化 ----------
    private const val PREFS = "module_states"

    // ---------- 开关状态变更进程内通知（#267-2） ----------
    // 磁贴在 TileService 内翻转后只写 PREFS，App 列表本地 State 不会自动刷新；
    // 这里用进程内监听器把 (id, on) 即时推到已订阅的 UI，避免只能等回前台全量 reload。
    private val enabledListeners = CopyOnWriteArrayList<(id: String, on: Boolean) -> Unit>()

    /** 订阅开关状态变更；返回解绑函数。回调在写入方线程触发，订阅方需自行切主线程。 */
    fun addEnabledListener(listener: (id: String, on: Boolean) -> Unit): () -> Unit {
        enabledListeners.add(listener)
        return { enabledListeners.remove(listener) }
    }

    private fun notifyEnabled(id: String, on: Boolean) {
        enabledListeners.forEach { runCatching { it(id, on) } }
    }

    fun isEnabled(ctx: Context, id: String): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(id, false)

    fun setEnabled(ctx: Context, id: String, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(id, on).apply()
        notifyEnabled(id, on)
    }

    fun clearEnabled(ctx: Context, id: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(id).apply()
        notifyEnabled(id, false)
    }

    // ---------- 模块更新检测（覆盖安装后默认关闭） ----------
    // 模块「定义文件」最新 mtime 变化 = 模块被更新/重装：停旧进程、清状态、开关重置为关闭，
    // 避免「开关残留开启但 monitor 仍是旧进程/已死」的脱节。
    // v49：stamp key 更换为内容指纹版，避免升级 App 时旧目录 mtime stamp 与新值不同而误重置。
    // v50：stamp 范围收窄为「模块定义文件」——只有 module.json/module.prop/run.sh/service.sh/
    //       stop.sh/uninstall.sh 参与指纹。覆盖安装/外部更新必然重写这些文件（保留「更新后默认关闭」），
    //       而模块运行写入的数据/状态/缓存/WebUI 动态文件不再参与，根治「开关打开一段时间后自己关闭」
    //       （48 轮靠排除后缀仍堵不完运行写入的任意后缀文件，50 轮回归根因）。
    private const val STAMP_PREFIX = "module_content_stamp_"

    private fun moduleDirStamp(ctx: Context, id: String): String {
        // 90af：内部自有路径模块用 app File 读 mtime（服务未运行也可检测）；老路径走 sh find
        val internal = File(ctx.filesDir, "lin-modules/$id")
        if (internal.isDirectory) {
            return runCatching {
                val names = setOf("module.json", "module.prop", "run.sh", "service.sh", "stop.sh", "uninstall.sh")
                internal.listFiles()
                    ?.filter { it.isFile && it.name in names }
                    ?.mapNotNull { it.lastModified() }
                    ?.maxOrNull()?.toString()
            }.getOrNull() ?: ""
        }
        return runCatching {
            sh(
                "find '$MODULE_ROOT/$id' -maxdepth 1 -type f " +
                    "\\( -name 'module.json' -o -name 'module.prop' -o -name 'run.sh' " +
                    "-o -name 'service.sh' -o -name 'stop.sh' -o -name 'uninstall.sh' \\) " +
                    "-exec stat -c %Y {} \\; 2>/dev/null | sort -nr | head -1"
            )
        }.getOrNull()?.trim() ?: ""
    }

    /**
     * 检测模块是否被更新/重装（定义文件 mtime 变化）。
     * 返回 true 表示已检测到更新并完成重置：停旧进程 + enabled=false + 清结果回显。
     * 首次记录（无历史 stamp）只登记不重置。
     */
    fun checkModuleUpdated(ctx: Context, id: String): Boolean {
        val stamp = moduleDirStamp(ctx, id)
        if (stamp.isBlank()) return false
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = prefs.getString(STAMP_PREFIX + id, "") ?: ""
        if (old.isEmpty()) {
            prefs.edit().putString(STAMP_PREFIX + id, stamp).apply()
            return false
        }
        if (old != stamp) {
            prefs.edit().putString(STAMP_PREFIX + id, stamp).apply()
            runCatching { stopModule(ctx, id) }      // 停旧 monitor（含 pkill 兜底 + 清 .pid）
            setEnabled(ctx, id, false)                // 更新后默认关闭
            clearModuleResult(ctx, id)
            return true
        }
        return false
    }

    /**
     * 模块页/引擎加载时统一检测：对全部已安装模块做更新检测。
     * 模块被重装/更新（定义文件 mtime 变化）→ 停旧进程 + 开关重置为关闭 + 清结果回显，
     * 保证「更新后默认关闭、用户手动打开才正常运行」。返回被重置的模块 id 摘要。
     * 82 轮：一次 sh 批量取全部模块 stamp（@@S:<id>=<stamp>），替代逐模块 find。
     */
    fun checkModulesUpdated(ctx: Context): String {
        if (!ShizukuManager.isRunningCompat()) return ""
        val raw = sh(
            "for d in '$MODULE_ROOT'/*/; do [ -d \"\$d\" ] || continue; " +
                "id=\$(basename \"\$d\"); " +
                "[ -f \"\$d/module.json\" -o -f \"\$d/module.prop\" ] || continue; " +
                // 90t：存量模块权限幂等修正——早期版本安装时非 .sh 文件被统一 644，
                // busybox 等内置二进制无执行位 → 运行报「busybox: inaccessible or not found」。
                // 90u：追加 chcon shell_exec——/data/local/tmp 默认 shell_data_file 类型在
                // SELinux enforcing 下禁止 shell 域 exec 原生 ELF（chmod 修不了），
                // 标为 shell_exec 后 shell 域可执行。失败静默（无权限时至少 chmod 生效）
                "chmod -R 755 \"\$d\" 2>/dev/null; " +
                // 只给可执行文件打 shell_exec：整棵 chcon -R 会把目录与 module.prop /
                // module.json 一起改成 shell_exec，App（untrusted_app）随后读不到元数据，
                // 模块明明在盘上却从列表消失，且删不掉、装不回去。
                "find \"\$d\" -type f -perm -u+x " +
                "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; " +
                "st=\$(find \"\$d\" -maxdepth 1 -type f " +
                "\\( -name 'module.json' -o -name 'module.prop' -o -name 'run.sh' " +
                "-o -name 'service.sh' -o -name 'stop.sh' -o -name 'uninstall.sh' \\) " +
                "-exec stat -c %Y {} \\; 2>/dev/null | sort -nr | head -1); " +
                "printf '@@S:%s=%s\\n' \"\$id\" \"\$st\"; done"
        )
        val reset = StringBuilder()
        // 新装模块在 /data/local/tmp/LinCore/module/<id> 有一份「运行时副本」，批量命令会把它
        // 也扫成一条 stamp；而内部目录那一份的 mtime 与副本不同。同一个 id 被两套路径各算一次
        // stamp，checkModuleUpdatedStamp 就会判成「内容变了」→ stopModule + 关开关：
        // 表现为「装完是关的」「打开开关一会儿自己又关回去」「进 WEBUI 显示未运行」。
        // 所以这里先拿到内部目录的 id 集合，批量结果里命中就跳过，统一交给下面的内部目录循环判定。
        val internalIds = File(ctx.filesDir, "lin-modules")
            .listFiles()?.filter { it.isDirectory }?.map { it.name }?.toHashSet() ?: HashSet()
        for (part in raw.split("@@S:").drop(1)) {
            val id = part.substringBefore('=').trim()
            val stamp = part.substringAfter('=').trim()
            if (id.isBlank()) continue
            if (id in internalIds) continue
            if (checkModuleUpdatedStamp(ctx, id, stamp)) {
                if (reset.isNotEmpty()) reset.append("；")
                reset.append(id)
            }
        }
        // 90af：内部自有路径模块（sh 批量命令扫不到）逐模块 File stamp 检测
        val home = File(ctx.filesDir, "lin-modules")
        if (home.isDirectory) {
            val done = reset.split("；").filter { it.isNotBlank() }.toHashSet()
            home.listFiles()?.filter { it.isDirectory }?.forEach { d ->
                val id = d.name
                if (id in done) return@forEach
                val stamp = moduleDirStamp(ctx, id)
                if (stamp.isNotBlank() && checkModuleUpdatedStamp(ctx, id, stamp)) {
                    if (reset.isNotEmpty()) reset.append("；")
                    reset.append(id)
                }
            }
        }
        return if (reset.isNotEmpty()) "已检测模块更新并重置为关闭: $reset" else ""
    }

    /** 82 轮：纯 SharedPreferences 比较 + 重置（无 shell 往返），供批量检测复用。 */
    private fun checkModuleUpdatedStamp(ctx: Context, id: String, stamp: String): Boolean {
        if (stamp.isBlank()) return false
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = prefs.getString(STAMP_PREFIX + id, "") ?: ""
        if (old.isEmpty()) {
            prefs.edit().putString(STAMP_PREFIX + id, stamp).apply()
            return false
        }
        if (old != stamp) {
            prefs.edit().putString(STAMP_PREFIX + id, stamp).apply()
            runCatching { stopModule(ctx, id) }      // 停旧 monitor（含 pkill 兜底 + 清 .pid）
            setEnabled(ctx, id, false)                // 更新后默认关闭
            clearModuleResult(ctx, id)
            return true
        }
        return false
    }

    // ---------- 模块执行结果回显（引擎 / 开关 / 运行 每次执行后写入） ----------
    private const val RESULT_PREFIX = "module_result_"

    fun saveModuleResult(ctx: Context, id: String, msg: String) {
        val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        val trimmed = msg.trim().replace('\n', ' ').take(200)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(RESULT_PREFIX + id, "$ts|$trimmed").apply()
    }

    fun getModuleResult(ctx: Context, id: String): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(RESULT_PREFIX + id, "") ?: ""

    /**
     * 90z 轮：读取模块运行时最新状态（实时，不依赖宿主操作记录）。
     * 优先日志文件（官方规范 .runtime/.log、实测风格 .monitor.log、兜底 .log），
     * 无日志再回退状态文件（.runtime/.state / .state）。
     * 返回格式与 lastResult 一致："时间戳|消息"；无可用文件时返回 ""。
     */
    fun moduleLiveState(ctx: Context, id: String): String {
        val d = moduleShPath(id)
        val out = sh(
            "d='$d'; for f in .runtime/.log .monitor.log .log .runtime/.state .state; do " +
                "if [ -s \"\$d/\$f\" ]; then tail -n 1 \"\$d/\$f\" 2>/dev/null; break; fi; done"
        ).trim()
        if (out.isEmpty()) return ""
        val m = Regex("""^\[(\d{4})-(\d{2})-(\d{2}) (\d{2}:\d{2}:\d{2})\] (.*)$""").find(out)
        return if (m != null) {
            val ts = "${m.groupValues[2]}-${m.groupValues[3]} ${m.groupValues[4]}"
            "$ts|${m.groupValues[5].trim().take(200)}"
        } else {
            "最近|${out.take(200)}"
        }
    }

    fun clearModuleResult(ctx: Context, id: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(RESULT_PREFIX + id).apply()
    }

    // ---------- 触发条件持久化 ----------
    private const val TRIGGER_BOOT_PREFIX = "trigger_boot_"
    private const val TRIGGER_PKG_PREFIX = "trigger_pkg_"

    fun getTriggerBoot(ctx: Context, id: String): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(TRIGGER_BOOT_PREFIX + id, false)

    fun setTriggerBoot(ctx: Context, id: String, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(TRIGGER_BOOT_PREFIX + id, on).apply()
    }

    fun getTriggerPackage(ctx: Context, id: String): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TRIGGER_PKG_PREFIX + id, "") ?: ""

    fun setTriggerPackage(ctx: Context, id: String, pkg: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(TRIGGER_PKG_PREFIX + id, pkg).apply()
    }

    /** 列出所有开机触发脚本 id。 */
    fun listBootTriggers(ctx: Context): List<String> {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.all.filter { (k, v) -> k.startsWith(TRIGGER_BOOT_PREFIX) && v == true }
            .map { it.key.removePrefix(TRIGGER_BOOT_PREFIX) }
    }

    /** 列出所有应用打开触发：id -> packageName。 */
    fun listPackageTriggers(ctx: Context): Map<String, String> {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.all.filter { (k, v) -> k.startsWith(TRIGGER_PKG_PREFIX) && (v as? String).isNullOrBlank().not() }
            .mapKeys { it.key.removePrefix(TRIGGER_PKG_PREFIX) }
            .mapValues { it.value as String }
    }

    // ---------- 元数据解析（字符串版，对齐 ScriptType 的 File 版） ----------
    private fun parseMetadataText(content: String): Map<String, String> {
        val meta = mutableMapOf<String, String>()
        var inMeta = false
        for (line in content.lines()) {
            val t = line.trim()
            if (t == "#---") {
                if (inMeta) break
                inMeta = true
                continue
            }
            if (inMeta && t.startsWith("#")) {
                val c = t.removePrefix("#").trim()
                val idx = c.indexOf(':')
                if (idx > 0) {
                    meta[c.substring(0, idx).trim()] = c.substring(idx + 1).trim()
                }
            }
        }
        return meta
    }

    private fun isToggleText(content: String): Boolean {
        val lines = content.lines()
        return lines.any { it.trim().equals("#on", ignoreCase = true) } &&
            lines.any { it.trim().equals("#off", ignoreCase = true) }
    }

    /** 提取 #on / #off 块。 */
    fun extractBlockText(content: String, on: Boolean): String {
        val lines = content.lines()
        val block = StringBuilder()
        var inBlock = false
        val marker = if (on) "#on" else "#off"
        val other = if (on) "#off" else "#on"
        for (line in lines) {
            val t = line.trim()
            if (t.equals(marker, ignoreCase = true)) { inBlock = true; continue }
            if (inBlock && t.equals(other, ignoreCase = true)) break
            if (inBlock) block.appendLine(line)
        }
        return if (block.isBlank()) content else block.toString()
    }

    /**
     * 全文是否真的带 `#on` 标记行。
     *
     * [extractBlockText] 在没有标记时会**回落成全文**，所以调用方不能用
     * `extractBlockText(...).isBlank()` 判断「有没有 #on 块」——那个条件永远不成立。
     * Magisk / KernelSU 模块的 service.sh 属于这种形态，误判会把整个 service.sh
     * 内联进 `sh -c` 执行：脚本按自身路径取模块目录（dirname 写法）此时只能拿到 "sh"，
     * 于是 source 相对 lib 路径全挂（真机日志 `sh: .: sh/lib/svc_identity.sh: No such file`）。
     */
    fun hasOnBlock(content: String): Boolean =
        content.lineSequence().any { it.trim().equals("#on", ignoreCase = true) }

    // ---------- Shell 脚本 ----------
    /**
     * 82 轮：批量读取全部脚本内容（base64 安全分隔，一次 sh 调用），替代「逐脚本 sh(cat)」。
     * 输出格式：@@F:<路径>\n<base64 内容>\n@@E\n
     */
    private const val BATCH_READ_SCRIPTS_CMD =
        "for f in '$SCRIPT_ROOT'/*.sh; do [ -f \"\$f\" ] || continue; " +
            "printf '@@F:%s\\n' \"\$f\"; base64 -w0 < \"\$f\" 2>/dev/null; printf '\\n@@E\\n'; done"

    /**
     * 迁移旧结构到 script/ 目录（幂等，listScripts 时执行）：
     * ① module/<id>/run.sh（无 module.json 的旧脚本）→ script/<名>.sh。
     * ② 脚本文件名与 #name 元数据不一致（早期中文被过滤成 script/script(N)）→ 重命名检查并入
     *    listScripts 的批量读取（82 轮：一次 sh 批量 mv，不再逐脚本 cat）。
     */
    private fun migrateLegacyModuleDirs(ctx: Context) {
        val out = sh("ls -d $MODULE_ROOT/*/ 2>/dev/null")
        for (d in out.lines().map { it.trim().removeSuffix("/") }.filter { it.startsWith("$MODULE_ROOT/") }) {
            val id = d.substringAfterLast('/')
            if (!shOk("test -f '$d/run.sh' && echo 1")) continue
            if (shOk("test -f '$d/module.json' && echo 1")) continue
            // Magisk/KernelSU 兼容：含 module.prop 的目录视为模块，不迁移
            if (shOk("test -f '$d/module.prop' && echo 1")) continue
            val content = sh("cat '$d/run.sh' 2>/dev/null")
            if (content.isBlank()) continue
            val meta = parseMetadataText(content)
            var name = sanitizeScriptName((meta["name"] ?: "").trim().ifBlank { id })
            var final = name
            var n = 1
            while (shOk("test -f '$SCRIPT_ROOT/$final.sh' && echo 1")) { n++; final = "$name($n)" }
            sh("mkdir -p '$SCRIPT_ROOT' && mv '$d/run.sh' '$SCRIPT_ROOT/$final.sh' 2>/dev/null && rm -rf '$d'")
            if (isEnabled(ctx, id)) { setEnabled(ctx, final, true); clearEnabled(ctx, id) }
        }
    }

    /** 82 轮：批量读取 + 单次解析全部脚本（含 #name 重命名检查，按需批量 mv）。 */
    fun listScripts(ctx: Context): List<ScriptItem> {
        migrateLegacyModuleDirs(ctx)
        val raw = sh(BATCH_READ_SCRIPTS_CMD)
        val items = ArrayList<ScriptItem>()
        val renameOps = ArrayList<Pair<String, String>>() // (fromPath, toPath)
        for (part in raw.split("@@F:").drop(1)) {
            val nl = part.indexOf('\n')
            if (nl <= 0) continue
            val path = part.substring(0, nl).trim()
            if (!path.startsWith("$SCRIPT_ROOT/") || !path.endsWith(".sh")) continue
            val end = part.indexOf("@@E", nl)
            if (end < 0) continue
            val b64 = part.substring(nl + 1, end).trim()
            if (b64.isBlank()) continue
            val content = try {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: Throwable) { continue }
            if (content.isBlank()) continue
            val id = path.substringAfterLast('/').removeSuffix(".sh")
            val meta = parseMetadataText(content)
            var finalId = id
            val nm = (meta["name"] ?: "").trim()
            if (nm.isNotBlank()) {
                val renamed = sanitizeScriptName(nm)
                if (renamed.isNotBlank() && renamed != id) {
                    finalId = renamed
                    renameOps.add(path to "$SCRIPT_ROOT/$renamed.sh")
                }
            }
            items.add(
                ScriptItem(
                    id = finalId,
                    name = meta["name"] ?: finalId,
                    author = meta["author"] ?: "",
                    brand = meta["brand"] ?: "",
                    description = meta["description"] ?: "",
                    isToggle = isToggleText(content),
                    enabled = isEnabled(ctx, id),
                    triggerBoot = getTriggerBoot(ctx, id),
                    triggerPackage = getTriggerPackage(ctx, id)
                )
            )
        }
        // 批量执行重命名（等价原 migrate 第二段：目标不存在才 mv；一次 sh 完成全部）
        if (renameOps.isNotEmpty()) {
            sh(
                renameOps.joinToString(" && ") { (from, to) -> "(test -f '$to' || mv '$from' '$to')" } +
                    "; echo RENAME_DONE"
            )
            for ((from, to) in renameOps) {
                val oldId = from.substringAfterLast('/').removeSuffix(".sh")
                val newId = to.substringAfterLast('/').removeSuffix(".sh")
                if (isEnabled(ctx, oldId)) { setEnabled(ctx, newId, true); clearEnabled(ctx, oldId) }
            }
        }
        // 90ae：追加自有路径（外部 / Android/data/.../files/lin-scripts + 内部 filesDir/lin-scripts）
        // 中的脚本——新版保存的脚本在此，同名去重（老路径优先）
        val existingIds = items.map { it.id }.toHashSet()
        val storeDirs = listOf(scriptStoreDir(ctx), File(ctx.filesDir, "lin-scripts"))
        try {
            for (dir in storeDirs) {
                if (!dir.isDirectory) continue
                dir.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".sh") }
                    ?.sortedBy { it.name.lowercase() }
                    ?.forEach { f ->
                        val id = f.name.removeSuffix(".sh")
                        if (id in existingIds) return@forEach // 已有同名，跳过
                        val content = try { f.readText() } catch (_: Throwable) { "" }
                        if (content.isBlank()) return@forEach
                        val meta = parseMetadataText(content)
                        items.add(
                            ScriptItem(
                                id = id,
                                name = meta["name"] ?: id,
                                author = meta["author"] ?: "",
                                brand = meta["brand"] ?: "",
                                description = meta["description"] ?: "",
                                isToggle = isToggleText(content),
                                enabled = isEnabled(ctx, id),
                                triggerBoot = getTriggerBoot(ctx, id),
                                triggerPackage = getTriggerPackage(ctx, id)
                            )
                        )
                        existingIds.add(id)
                    }
            }
        } catch (_: Throwable) {}
        return items.sortedBy { it.name.lowercase() }
    }

    fun deleteScript(ctx: Context, id: String) {
        removeScriptFiles(ctx, id)
        clearEnabled(ctx, id)
        // #266：删除脚本同时解绑其占用的控制中心磁贴槽位
        runCatching { Prefs.releaseTileSlotFor(id) }
    }

    /**
     * 从文件选择器导入 .sh 脚本：读取文件内容 → 写入 <SCRIPT_ROOT>/<名>.sh。
     * 文件名取自原文件名（保留中文）。返回 null=成功，否则错误/提示信息。
     */
    fun importScript(ctx: Context, uri: Uri): String? {
        val displayName = try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
            }
        } catch (_: Throwable) { null }
            ?: uri.lastPathSegment // 兜底：OpenDocument 的 content uri 常可从 lastPathSegment 取到文件名
            ?: "script.sh"
        val id = sanitizeScriptName(
            displayName.substringAfterLast('/').removeSuffix(".sh").removeSuffix(".SH")
        )
        // 同名已存在时不覆盖：自动追加序号改名（如 系统信息(1)、系统信息(2)...）
        var finalId = id
        var n = 1
        while (shOk("test -f '$SCRIPT_ROOT/$finalId.sh' && echo 1") ||
            scriptStoreFile(ctx, finalId).isFile ||
            internalScriptFile(ctx, finalId).isFile
        ) {
            n++
            finalId = "$id($n)"
        }
        val bytes = try {
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Throwable) { null }
            ?: return "读取文件失败"
        if (bytes.isEmpty()) return "文件内容为空"
        // 90ad：统一导入到自有路径（app 私有目录 File IO，无需特权/服务）
        return try {
            val dir = scriptStoreDir(ctx).apply { mkdirs() }
            scriptStoreFile(ctx, finalId).writeBytes(bytes)
            if (finalId != id) "脚本已导入（同名已存在，已保存为 $finalId）" else null
        } catch (e: Throwable) {
            "写入失败: ${e.message}"
        }
    }

    /** 脚本 on/off 块内容（开关型脚本）。 */
    fun toggleBlock(ctx: Context, id: String, on: Boolean): String {
        val content = readScriptContent(ctx, id)
        return if (content.isBlank()) "" else extractBlockText(content, on)
    }

    /** 90bf：模块脚本执行去重节流——服务恢复瞬间（管理器进程重启 / 服务端
     * attachApplication）会多次触发同一模块启动（如 joyse_jank_opt 12s 内跑两遍），
     * 造成 chmod/chcon/看门狗反复执行的高负载风暴。同一 id 10s 内重复调用直接跳过。 */
    private val lastRunAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val RUN_DEBOUNCE_MS = 10_000L

    /** 执行指定脚本（开机/应用触发用，非交互）。输出落盘滚动日志与统一日志（66 轮）。 */
    fun runScriptById(ctx: Context, id: String): String {
        val nowMs = System.currentTimeMillis()
        val last = lastRunAt[id]
        if (last != null && nowMs - last < RUN_DEBOUNCE_MS) {
            val msg = "脚本正在执行中（防重复触发，${(RUN_DEBOUNCE_MS - (nowMs - last)) / 1000}s 内请勿重复操作）"
            ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("!", "脚本执行 $id：$msg"))
            return msg
        }
        lastRunAt[id] = nowMs
        return try {
            val content = readScriptContent(ctx, id)
            if (content.isBlank()) {
                val msg = "脚本不存在: $id"
                ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("!", "脚本执行 $id：$msg"))
                DiagnosticLog.append("[脚本执行] $id: $msg")
                return msg
            }
            val block = if (isToggleText(content)) {
                // 开关型脚本：已开启则执行 on 块
                if (isEnabled(ctx, id)) extractBlockText(content, true) else ""
            } else {
                content
            }
            if (block.isBlank()) {
                val msg = "脚本为空"
                ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("!", "脚本执行 $id：$msg"))
                return msg
            }
            // 68 轮：按全局执行身份执行（跟随服务 / Shell(com.android.shell) / Root），日志标注身份
            val identity = Prefs.execIdentity
            val msg = runBlocking { ShizukuManager.runCommand(block, identity) }
            ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("──", "脚本执行 $id（身份: ${identity.label}）") + "\n" + msg.trim().take(2000))
            DiagnosticLog.append("[脚本执行] $id（${identity.short}）: ${msg.trim().take(100)}")
            msg
        } catch (e: Throwable) {
            val msg = "执行失败: ${e.message}"
            ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("!", "脚本执行 $id 失败：${e.message}"))
            DiagnosticLog.append("[脚本执行] $id 失败: ${e.message}")
            msg
        }
    }

    /** 读取脚本内容（自有路径 File 读 + 老路径 shell cat 兼容，见 [readScriptContent]）。 */
    fun scriptContent(ctx: Context, id: String): String =
        readScriptContent(ctx, id)

    /**
     * #266 轻量取单条脚本条目（供控制中心磁贴刷新用）。
     *
     * 不走 [listScripts] 的批量 shell 列目录 + base64 全量读：优先 File 直读，仅老路径兜底
     * `cat` 单文件；开关状态读 PREFS（零特权）。避免在磁贴主线程同步阻塞特权通道。
     * 脚本不存在/内容为空返回 null。
     */
    fun scriptBrief(ctx: Context, id: String): ScriptItem? {
        val content = runCatching { readScriptContent(ctx, id) }.getOrNull() ?: return null
        if (content.isBlank()) return null
        val meta = parseMetadataText(content)
        val name = (meta["name"] ?: "").trim().ifBlank { id }
        return ScriptItem(
            id = id,
            name = name,
            author = meta["author"] ?: "",
            brand = meta["brand"] ?: "",
            description = meta["description"] ?: "",
            isToggle = isToggleText(content),
            enabled = isEnabled(ctx, id)
        )
    }

    /**
     * 保存脚本（新建或编辑）。自动维护 #name 元数据；文件名=脚本名（中文友好）。
     * 90ad：统一保存到 LinCore 自有路径（app 私有 filesDir/lin-scripts，零特权可写，
     * 服务未运行也能保存，不再依赖 /data/local/tmp 特权目录）。
     * 返回：Result.success(最终脚本 id)（可能与入参不同，如重名加序号或改名）；
     * 失败：Result.failure(带具体原因)。
     */
    fun saveScript(ctx: Context, id: String, name: String, content: String): Result<String> {
        var finalId = sanitizeScriptName(name)
        // 重名去重：外部自有路径 + 内部路径 + 老路径均查重（仅当目标文件存在且不是正在编辑的自身时加序号）
        if (id != finalId) {
            var n = 1
            while (scriptStoreFile(ctx, finalId).isFile ||
                internalScriptFile(ctx, finalId).isFile ||
                shOk("test -f '$SCRIPT_ROOT/$finalId.sh' && echo 1")
            ) {
                n++
                finalId = "$finalId($n)"
            }
        }
        val final = if (content.contains("#name:")) {
            content.replace(Regex("#name:.*"), "#name: $name")
        } else {
            "#---\n#name: $name\n#---\n\n$content"
        }
        // 90ad：直接写自有路径（app 私有目录 File IO，无需任何特权/服务）
        return try {
            val dir = scriptStoreDir(ctx).apply { mkdirs() }
            if (!dir.isDirectory) return Result.failure(IllegalStateException("保存失败: 无法创建私有目录"))
            scriptStoreFile(ctx, finalId).writeText(final, Charsets.UTF_8)
            // 旧文件清理（改名场景：旧文件路径与新名不同才删，避免误删新内容）
            if (id.isNotBlank() && id != finalId) {
                removeScriptFiles(ctx, id)
                sh("rm -rf '$MODULE_ROOT/$id'")
            }
            if (isEnabled(ctx, id)) {
                setEnabled(ctx, finalId, true)
                clearEnabled(ctx, id)
            }
            Result.success(finalId)
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("保存失败: ${e.message}"))
        }
    }

    /**
     * 停止模块：开关关闭时调用，真正清理模块的后台进程、不允许其继续运行。
     * 90e 轮：改为统一执行 [stopScript] 完整停止序列（stop.sh → 看门狗 → .pid → pkill 兜底），
     * 修复「模块停用无效，进程依旧」——旧实现有 stop.sh 时只执行 stop.sh，stop.sh 不彻底时
     * worker/看门狗残留。
     */
    fun stopModule(ctx: Context, id: String): String {
        return try {
            sh(stopScript(ctx, id))
        } catch (e: Throwable) {
            "停止模块失败: ${e.message}"
        }
    }

    /** 90e 轮：模块完整停止脚本（stop.sh → 看门狗 → .pid → pkill 路径兜底）。
     *  修复「模块停用无效，进程依旧」：旧实现停用仅执行 stop.sh，stop.sh 不彻底时 worker
     *  残留；且看门狗 monitor 的 cmdline 含 [id] 字面量（防自匹配），普通路径正则匹配不到，
     *  monitor 永不退出。本序列递进清理：
     *   1) stop.sh（第一手段：精确停调度器、清理标志文件）；
     *   2) .wd.pid 精确杀看门狗（旧/新 monitor 均可靠；旧版从不删 .wd.pid，设备上必在）；
     *   3) tag 字符类 pkill 兜底看门狗（新 monitor 带无方括号 tag，见 [spawnModuleWatchdog]）；
     *   4) .pid 精确杀模块主进程；
     *   5) 路径字符类 pkill 兜底（stop.sh 只停主进程时残留 worker 一并清）。
     *  全程使用 [X] 拆分防自匹配（[j] 字符类只命中无方括号的路径/tag 文本，不会命中执行
     *  本脚本的 shell 自身 cmdline 中的 [j] 字面量），不引入转义正则（`\[j\]` 会匹配到
     *  执行 shell 自身 cmdline 中的普通模式文本导致命令中断）。 */
    private fun stopScript(ctx: Context, id: String): String {
        val f = id.firstOrNull() ?: 'x'
        val rest = id.drop(1)
        val dir = moduleShPath(id)
        return buildString {
            // 1) 模块自带 stop.sh（第一手段，精确停调度器/清理 pid/标志文件）；
            //    90f 轮：timeout 5 包裹，stop.sh 挂起（while 循环/等进程）自动跳过，不阻塞后续兜底
            //    90s 轮：subshell cd 到模块目录再执行——stop.sh 内相对路径依赖 CWD 为模块根目录
            append(execDirExpr(id))
            append("s=\"\$D/stop.sh\"; [ -f \"\$s\" ] || s='$dir/stop.sh'; " +
                "[ -f \"\$s\" ] && ( cd \"\$(dirname \"\$s\")\" && timeout 5 sh \"\$s\" 2>&1 ) || true; ")
            // 2) 看门狗：.wd.pid 精确杀（旧/新 monitor 均可靠）→ 3) tag 字符类 pkill 兜底（新 monitor）
            append("wd=\$(cat '$dir/.wd.pid' 2>/dev/null); ")
            append("case \"\$wd\" in ''|*[!0-9]*) : ;; *) kill \"\$wd\" 2>/dev/null;; esac; ")
            append("rm -f '$dir/.wd.pid'; ")
            append("pkill -f 'lin_shizuku_wd_[$f]$rest' 2>/dev/null; ")
            // 4) 模块 .pid 精确杀
            append("pid=\$(cat '$dir/.pid' 2>/dev/null); ")
            append("case \"\$pid\" in ''|*[!0-9]*) : ;; *) kill \"\$pid\" 2>/dev/null;; esac; ")
            append("rm -f '$dir/.pid'; ")
            // 5) pkill 路径兜底（[X] 拆分防自匹配）：stop.sh 只停主进程时残留 worker 一并清
            append("pkill -f '${moduleShPath(id)}/[$f]$rest' 2>/dev/null; ")
            // 6) Magisk/KernelSU 模块的进程实际跑在运行时目录（/data/local/tmp/<id>/service.sh），
            //    与模块目录是两个不同 cmdline，上面那条打不中，这里补一刀。
            append("pkill -f '/data/local/tmp/$id/service.sh' 2>/dev/null; ")
            append("echo \"已停止模块进程\"")
        }
    }

    // ---------- Lin 模块 ----------

    /**
     * 硬 root 依赖 —— 没有 uid 0 就**做不到**（不是探测、不是读，而是执行/写入）。
     *
     * 只收真正会失败的动作，避免把「读 /sys 看看」「mount | grep 判断」算进来：
     * 那些在 shell 下能跑，把它们算成 root 需求会让大部分模块都被误标。
     */
    private val ROOT_HARD_PATTERNS: List<Regex> = listOf(
        Regex("/dev/freezer"),
        Regex("cgroup\\.freeze"),
        Regex("sys/fs/cgroup/[^\\s\"']*\\s*>"),
        Regex(">\\s*\"?/sys/"),
        Regex(">\\s*\"?/dev/block"),
        Regex("mount\\s+(-o\\s*remount|--bind|-t\\s)"),
        Regex("\\b(insmod|rmmod|modprobe)\\b"),
        Regex("zygisk", RegexOption.IGNORE_CASE),
        Regex("magiskpolicy"),
        Regex("setenforce"),
        Regex("[|;&]\\s*su\\s")
    )

    /**
     * root 守卫：脚本自己判断了「没 root 就跳过」。
     *
     * 命中守卫的模块不是「装了白装」，而是**降级可用** —— game_optimizer 就是典型：
     * 全篇 HAS_ROOT 分支，config / appops / 触控能跑，只有冻结那块跳过。
     * 所以它必须和「纯 root 模块」分开显示，否则用户会误以为整个模块都用不了。
     */
    private val ROOT_GUARD_PATTERNS: List<Regex> = listOf(
        Regex("HAS_ROOT"),
        Regex("id\\s+-u"),
        Regex("\\bis_root\\b|\\bIS_ROOT\\b"),
        Regex("\\[\\[?\\s*\\$?\\(?id -u\\)?\\s*(==|=|-eq)\\s*0")
    )

    // 模块目录 mtime 变了才重算，避免每次列表刷新都重扫几十 KB 脚本
    private val needRootCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()

    /** 模块里参与判定的文本：入口脚本 + customize + scripts/ 下前 12 个。每个最多读 96KB。 */
    private fun collectScriptTexts(dir: File): List<String> {
        val files = ArrayList<File>()
        listOf(
            "module.prop", "service.sh", "run.sh", "action.sh",
            "customize.sh", "post-fs-data.sh", "uninstall.sh"
        ).forEach { n -> File(dir, n).takeIf { it.isFile }?.let { files.add(it) } }
        File(dir, "scripts").takeIf { it.isDirectory }?.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".sh") || it.name.endsWith(".prop")) }
            ?.take(12)?.forEach { files.add(it) }
        return files.mapNotNull { f ->
            runCatching {
                f.bufferedReader().use { br ->
                    val buf = CharArray(96 * 1024)
                    val n = br.read(buf)
                    if (n <= 0) null else String(buf, 0, n)
                }
            }.getOrNull()
        }
    }

    private fun detectRootLevel(id: String, dir: File): Int = runCatching {
        val stamp = dir.lastModified()
        needRootCache[id]?.let { if (it.first == stamp) return it.second }
        val texts = collectScriptTexts(dir)
        val hard = texts.any { t -> ROOT_HARD_PATTERNS.any { it.containsMatchIn(t) } }
        val level = when {
            !hard -> 0
            texts.any { t -> ROOT_GUARD_PATTERNS.any { it.containsMatchIn(t) } } -> 1
            else -> 2
        }
        needRootCache[id] = stamp to level
        level
    }.getOrDefault(0)

    /**
     * 运行环境预检：模块脚本依赖、但这台设备上不存在的命令。
     *
     * 典型是 `#!/system/bin/busybox ash` —— 系统本身不带 busybox，很多 Magisk 模块
     * 的入口脚本第一行就是它。安装侧已有桩兜底，但用户仍应知道「它原本要什么」。
     */
    fun missingCommands(): String {
        val want = listOf("nohup", "setsid", "flock", "curl", "wget", "jq", "bc", "sqlite3", "busybox")
        val cmd = buildString {
            append("miss=''; for c in ").append(want.joinToString(" ")).append("; do ")
            append("command -v \"\$c\" >/dev/null 2>&1 || miss=\"\$miss \$c\"; done; ")
            append("echo \"MISSING_CMD=\$miss\"")
        }
        return runCatching {
            val out = sh(cmd).trim()
            out.substringAfter("MISSING_CMD=", "").trim()
        }.getOrDefault("")
    }

    /** Magisk/KernelSU module.prop 键值解析（模块元数据兼容层）。 */
    private fun parseModuleProp(content: String): Map<String, String> {
        val map = HashMap<String, String>()
        content.lines().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                if (key.isNotEmpty()) map[key] = value
            }
        }
        return map
    }

    /** 82 轮：批量采集全部模块元数据（base64 分隔，一次 sh 调用），替代逐模块多次 sh()。
     *  输出格式：@@M:<id>\njson=1|0\nprop=1|0\nmetab64=<base64 元数据>\ntoggle=1|0\nwebui=<path>\nscript=1|0\nsize=<kb>\n@@E\n */
    private val BATCH_READ_MODULES_CMD = run {
        val root = MODULE_ROOT
        "for d in '$root'/*/; do [ -d \"\$d\" ] || continue; " +
            "id=\$(basename \"\$d\"); " +
            "[ -f \"\$d/module.json\" -o -f \"\$d/module.prop\" ] || continue; " +
            "printf '@@M:%s\\n' \"\$id\"; " +
            "if [ -f \"\$d/module.json\" ]; then printf 'json=1\\nprop=0\\nmetab64='; base64 -w0 < \"\$d/module.json\" 2>/dev/null; " +
            "else printf 'json=0\\nprop=1\\nmetab64='; base64 -w0 < \"\$d/module.prop\" 2>/dev/null; fi; printf '\\n'; " +
            "printf 'toggle='; grep -qiE '^[[:space:]]*#on[[:space:]]*$' \"\$d/run.sh\" 2>/dev/null && " +
            "grep -qiE '^[[:space:]]*#off[[:space:]]*$' \"\$d/run.sh\" 2>/dev/null && echo 1 || echo 0; " +
            "printf 'webui='; [ -f \"\$d/webroot/index.html\" ] && echo 'webroot/index.html' || echo ''; " +
            "printf 'script='; [ -f \"\$d/run.sh\" -o -f \"\$d/service.sh\" ] && echo 1 || echo 0; " +
            // 「运行」按钮的可用入口：run.sh / service.sh / action.sh 任一存在即可。
            // action.sh 是 Magisk 规范里的一次性操作脚本，旧版完全没认，
            // 只有 action.sh 的插件装进去后卡片上一个能点的按钮都没有。
            "printf 'action='; [ -f \"\$d/run.sh\" -o -f \"\$d/service.sh\" -o -f \"\$d/action.sh\" ] && echo 1 || echo 0; " +
            "printf 'size='; du -sk \"\$d\" 2>/dev/null | cut -f1; " +
            // 需不需要 root：老路径模块只能让 shell 自己 grep（App 进不去 /data/local/tmp）
            // 能力分级（老路径只能让 shell 自己判）：命中硬 root 动作后，再看有没有 HAS_ROOT 守卫
            "printf 'root='; if grep -qE '/dev/freezer|cgroup\\.freeze|>[[:space:]]*\"?/sys/|>[[:space:]]*\"?/dev/block|mount[[:space:]]+(-o[[:space:]]*remount|--bind|-t[[:space:]])|\\b(insmod|rmmod|modprobe)\\b|zygisk|magiskpolicy|setenforce' \"\$d\"/*.sh 2>/dev/null; then " +
            "grep -qE 'HAS_ROOT|id[[:space:]]+-u|is_root|IS_ROOT' \"\$d\"/*.sh 2>/dev/null && echo 1 || echo 2; " +
            "else echo 0; fi; " +
            "printf '@@E\\n'; done"
    }

    fun listModules(ctx: Context): List<LinModuleItem> {
        val result = ArrayList<LinModuleItem>()
        val seen = HashSet<String>()
        // 老路径（历史模块）：sh 批量扫描
        val raw = sh(BATCH_READ_MODULES_CMD)
        for (block in raw.split("@@M:").drop(1)) {
            val end = block.indexOf("@@E")
            if (end < 0) continue
            val body = block.substring(0, end).trim()
            if (body.isBlank()) continue
            val lines = body.lines()
            val id = lines.first().trim()
            if (id.isBlank()) continue
            var jsonMode = false
            var metaB64 = ""
            var toggle = false
            var webui = ""
            var hasScript = false
            var hasActionEntry = false
            var sizeKb = 0L
            var rootLevelFlag = 0
            for (line in lines.drop(1)) {
                when {
                    line.startsWith("json=") -> jsonMode = line.substringAfter('=').trim() == "1"
                    line.startsWith("metab64=") -> metaB64 = line.substringAfter('=').trim()
                    line.startsWith("toggle=") -> toggle = line.substringAfter('=').trim() == "1"
                    line.startsWith("webui=") -> webui = line.substringAfter('=').trim()
                    line.startsWith("script=") -> hasScript = line.substringAfter('=').trim() == "1"
                    line.startsWith("action=") -> hasActionEntry = line.substringAfter('=').trim() == "1"
                    line.startsWith("size=") -> sizeKb = line.substringAfter('=').trim().toLongOrNull() ?: 0L
                    line.startsWith("root=") -> rootLevelFlag = line.substringAfter('=').trim().toIntOrNull() ?: 0
                }
            }
            if (metaB64.isBlank()) continue
            val meta = try {
                String(Base64.decode(metaB64, Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: Throwable) { continue }
            if (meta.isBlank()) continue
            val json = if (jsonMode) {
                try { JSONObject(meta) } catch (_: Throwable) { continue } // 解析失败跳过该模块
            } else null
            val prop = if (json == null) parseModuleProp(meta) else emptyMap()
            val name = json?.optString("name")?.takeIf { it.isNotBlank() } ?: prop["name"] ?: id
            result.add(
                LinModuleItem(
                    id = json?.optString("id")?.takeIf { it.isNotBlank() } ?: prop["id"] ?: id,
                    name = name,
                    description = json?.optString("description") ?: prop["description"] ?: "",
                    version = json?.optString("version") ?: prop["version"] ?: "",
                    author = json?.optString("author") ?: prop["author"] ?: "",
                    enabled = isEnabled(ctx, id),
                    // 与原逻辑一致：json 模块 webui 只读 module.json 的 webui 字段；prop 模块回退 webroot/index.html
                    webui = if (json != null) json.optString("webui", "") else webui,
                    hasAction = if (json != null) json.optBoolean("action", false) else hasActionEntry,
                    hasService = if (json != null) json.optBoolean("service", false) || toggle else hasScript,
                    lastResult = getModuleResult(ctx, id),
                    sizeLabel = formatSize(sizeKb),
                    banner = json?.optString("banner", "")?.takeIf { it.isNotBlank() } ?: prop["banner"] ?: "",
                    rootLevel = rootLevelFlag
                )
            )
            seen.add(id)
        }
        // 90af：内部自有路径（新装模块）——app File 扫描，服务未运行也能列出
        scanInternalModules(ctx, result, seen)
        return result.sortedBy { it.name.lowercase() }
    }

    /** 90af：扫描内部自有目录 files/lin-modules/ 下的模块（零特权安装的模块在此）。
     *  老路径同名去重（老路径优先）；元数据/开关/WebUI/大小全部 app File 读取。 */
    private fun scanInternalModules(ctx: Context, result: MutableList<LinModuleItem>, seen: MutableSet<String>) {
        val home = File(ctx.filesDir, "lin-modules")
        if (!home.isDirectory) return
        var unreadable = 0
        home.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase() }?.forEach { d ->
            val id = d.name
            if (id in seen) return@forEach
            val jsonFile = File(d, "module.json")
            val propFile = File(d, "module.prop")
            // canRead() 在 SELinux 拒绝时返回 false：旧版执行/安装用 chcon -R 把目录
            // 改成了 shell_exec，元数据读不到 → 模块明明在盘上却从列表消失。
            if (jsonFile.isFile && !jsonFile.canRead()) unreadable++
            if (propFile.isFile && !propFile.canRead()) unreadable++
            val json = if (jsonFile.isFile) {
                try { JSONObject(jsonFile.readText()) } catch (_: Throwable) { null }
            } else null
            val prop = if (json == null && propFile.isFile) parseModuleProp(propFile.readText()) else emptyMap()
            if (json == null && prop.isEmpty()) return@forEach
            val runFile = File(d, "run.sh")
            val toggle = try {
                val c = runFile.readText()
                c.contains(Regex("^[ \t]*#on[ \t]*$", RegexOption.MULTILINE)) &&
                    c.contains(Regex("^[ \t]*#off[ \t]*$", RegexOption.MULTILINE))
            } catch (_: Throwable) { false }
            val webui = if (File(d, "webroot/index.html").isFile) "webroot/index.html" else ""
            // .deployed_service 是安装时由 shell 探测后留下的标记：Magisk 型模块的
            // service.sh 部署在 /data/local/tmp/<id>，App 看不到那个目录，只能靠标记认。
            val hasScript = runFile.isFile || File(d, "service.sh").isFile ||
                File(d, ".deployed_service").isFile
            // 「运行」按钮额外认 action.sh（Magisk 规范的一次性操作脚本）
            val hasActionScript = hasScript || File(d, "action.sh").isFile
            var sizeKb = 0L
            try {
                d.walkTopDown().filter { it.isFile }.forEach { sizeKb += it.length() }
                sizeKb /= 1024
            } catch (_: Throwable) {}
            result.add(
                LinModuleItem(
                    id = json?.optString("id")?.takeIf { it.isNotBlank() } ?: prop["id"] ?: id,
                    name = json?.optString("name")?.takeIf { it.isNotBlank() } ?: prop["name"] ?: id,
                    description = json?.optString("description") ?: prop["description"] ?: "",
                    version = json?.optString("version") ?: prop["version"] ?: "",
                    author = json?.optString("author") ?: prop["author"] ?: "",
                    enabled = isEnabled(ctx, id),
                    webui = if (json != null) json.optString("webui", "") else webui,
                    hasAction = if (json != null) json.optBoolean("action", false) else hasActionScript,
                    hasService = if (json != null) json.optBoolean("service", false) || toggle else hasScript,
                    lastResult = getModuleResult(ctx, id),
                    sizeLabel = formatSize(sizeKb),
                    banner = json?.optString("banner", "")?.takeIf { it.isNotBlank() } ?: prop["banner"] ?: "",
                    rootLevel = detectRootLevel(id, d)
                )
            )
            seen.add(id)
        }
        if (unreadable > 0) {
            // 只恢复默认 SELinux 上下文（不动 chmod 位），下一个加载周期模块就能重新出现。
            // 这是给已经被旧版 chcon -R 弄坏的设备做的自愈，不必重装模块。
            runCatching { sh("restorecon -R '${home.absolutePath}' 2>/dev/null") }
            DiagnosticLog.append("[模块] $unreadable 个元数据文件不可读（SELinux 上下文异常），已尝试 restorecon 恢复")
        }
    }

    /**
     * 读取模块横幅图（module.prop / module.json 的 `banner=`）。
     *
     * 两条来源：
     * 1. 内部自有路径（files/lin-modules/<id>/）——App 直接读文件；
     * 2. 老路径（/data/local/tmp/LinCore/module/<id>/）——App 读不到，让 shell 读成 base64
     *    再在 App 侧落一份缓存，之后都命中缓存。
     *
     * 上限 512 KB：module.prop 的 banner 是封面图，正常几十到两百 KB；
     * 超过这个量级基本是塞错了文件（比如整张截图），base64 走 Binder 还会顶到事务上限，
     * 直接放弃、让卡片退回纯文字版式，比崩一次好。
     */
    fun loadModuleBanner(ctx: Context, id: String, banner: String): Bitmap? {
        if (banner.isBlank()) return null
        // 只取文件名，挡住 banner=../../xxx 这类穿越写法
        val name = File(banner).name
        if (name.isBlank() || name == "." || name == "..") return null
        val cache = File(ctx.cacheDir, "banner_${id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }}_$name")
        if (cache.isFile && cache.length() > 0L) {
            return runCatching { BitmapFactory.decodeFile(cache.absolutePath) }.getOrNull()
        }
        val src = File(moduleShPath(id), name)
        if (src.isFile && src.canRead() && src.length() > 0L) {
            return runCatching { BitmapFactory.decodeFile(src.absolutePath) }.getOrNull()
        }
        val path = "${moduleShPath(id)}/$name"
        val size = runCatching { sh("stat -c %s '$path' 2>/dev/null").trim().toLongOrNull() }
            .getOrNull() ?: 0L
        if (size <= 0L || size > 512L * 1024L) return null
        val b64 = runCatching { sh("base64 -w0 '$path' 2>/dev/null") }
            .getOrNull()?.filterNot { it.isWhitespace() } ?: return null
        if (b64.length < 32) return null
        val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return null
        if (bytes.size > 512 * 1024) return null
        runCatching { cache.writeBytes(bytes) }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
    }

    fun deleteModule(ctx: Context, id: String) {
        // 卸载流程（90f 轮重构，修复「确认删除后模块仍在路径和列表」）：
        // 旧实现把 stop.sh → uninstall.sh → pkill → rm -rf 串在一条 sh 命令链里，而
        // runCommandInternal 用 waitFor() 无超时——stop.sh/uninstall.sh 一旦挂起
        // （while 循环 / 等待进程退出 / pkill 自杀执行链），rm -rf 永远不会执行，
        // 目录与模块列表残留。现在拆为两步：
        //   ① 独立快速杀进程（.wd.pid / .pid / pkill，不依赖模块脚本）；
        //      stop.sh / uninstall.sh 用 timeout 5 包裹尽力清理，挂起自动跳过；
        //   ② rm -rf 单独一条命令执行，无前置依赖，目录必删。
        val dir = moduleShPath(id)
        try {
            sh(
                buildString {
                    val f = id.firstOrNull() ?: 'x'
                    val rest = id.drop(1)
                    // 看门狗 / 模块主进程：先精确 kill，不依赖模块脚本
                    append("wd=\$(cat '$dir/.wd.pid' 2>/dev/null); ")
                    append("case \"\$wd\" in ''|*[!0-9]*) : ;; *) kill \"\$wd\" 2>/dev/null;; esac; ")
                    append("rm -f '$dir/.wd.pid'; ")
                    append("pkill -f 'lin_shizuku_wd_[$f]$rest' 2>/dev/null; ")
                    append("pid=\$(cat '$dir/.pid' 2>/dev/null); ")
                    append("case \"\$pid\" in ''|*[!0-9]*) : ;; *) kill \"\$pid\" 2>/dev/null;; esac; ")
                    append("rm -f '$dir/.pid'; ")
                    append("pkill -f '$dir/[$f]$rest' 2>/dev/null; ")
                    // 模块自带清理脚本：timeout 5 包裹，挂起自动跳过（绝不阻塞后续删除）
                    append(execDirExpr(id))
                    append("s=\"\$D/stop.sh\"; [ -f \"\$s\" ] || s='$dir/stop.sh'; " +
                        "[ -f \"\$s\" ] && ( cd \"\$(dirname \"\$s\")\" && timeout 5 sh \"\$s\" 2>&1 ) || true; ")
                    append("u=\"\$D/uninstall.sh\"; [ -f \"\$u\" ] || u='$dir/uninstall.sh'; " +
                        "[ -f \"\$u\" ] && ( cd \"\$(dirname \"\$u\")\" && timeout 5 sh \"\$u\" 2>&1 ) || true; ")
                    append("pkill -f '$dir/[$f]$rest' 2>/dev/null; true")
                }
            )
        } catch (_: Throwable) {}
        // ② 目录删除独立执行，不受上面任何脚本挂起/异常影响；老路径 + 内部自有路径都清
        try {
            // 运行时副本（$MODULE_ROOT/<id>）+ customize.sh 的部署目录（/data/local/tmp/<id>）
            sh("rm -rf '$MODULE_ROOT/$id' '/data/local/tmp/$id'")
        } catch (_: Throwable) {}
        try {
            // 旧版把模块目录 chcon 成 shell_exec，App 域删不掉（deleteRecursively 静默失败），
            // 卸载后目录仍在、模块重新出现。三层强删兜底。
            forceRemoveDir(File(ctx.filesDir, "lin-modules/$id"))
        } catch (_: Throwable) {}
        clearEnabled(ctx, id)
        clearModuleResult(ctx, id)
    }

    /**
     * 读模块根目录下的某个入口文件。
     *
     * 内部自有目录（files/lin-modules/<id>）是 App 自己的私有空间，直接 File 读即可，
     * 服务没连上也能判断「这个模块有没有入口」；老路径（/data/local/tmp/...）App 读不到，
     * 只能交给 shell。
     */
    private fun readModuleFile(id: String, name: String): String {
        // 固定读 App 私有目录（真相源）：App 直读不依赖服务端，服务没连上也能判断有没有入口。
        // 运行时副本在 /data/local/tmp，属 shell，App 连 stat 都拿不到，不能拿来读。
        val internal = File(MODULE_HOME, id)
        if (internal.isDirectory) {
            return runCatching {
                File(internal, name).takeIf { it.isFile }?.readText() ?: ""
            }.getOrDefault("")
        }
        // 老路径历史模块：目录属 shell，只能让 shell 读
        return sh("cat '$MODULE_ROOT/$id/$name' 2>/dev/null")
    }

    private fun moduleEntryText(id: String): Pair<String, String> {
        val dir = moduleShPath(id)
        val runPath = "$dir/run.sh"
        val run = readModuleFile(id, "run.sh")
        if (run.isNotBlank()) return run to runPath
        val svcPath = "$dir/service.sh"
        return readModuleFile(id, "service.sh") to svcPath
    }

    /**
     * 「运行」按钮要跑的脚本入口，顺序 run.sh → action.sh → service.sh。
     *
     * `action.sh` 是 Magisk / KernelSU 规范里「用户手动点操作」的一次性脚本；
     * `service.sh` 是开机常驻服务。以前这里只认 run.sh / service.sh，
     * 于是「只有 module.prop + action.sh」的插件装进去之后，卡片上既没有开关也没有
     * 运行按钮 —— 装得上、点什么都没反应，等于白装。
     */
    private fun actionEntryText(id: String): Pair<String, String> {
        val dir = moduleShPath(id)
        for (name in listOf("run.sh", "action.sh", "service.sh")) {
            val body = readModuleFile(id, name)
            if (body.isNotBlank()) return body to "$dir/$name"
        }
        return "" to ""
    }

    /**
     * 模块 action（卡片「执行」按钮）要跑的脚本。
     *
     * 关键：Magisk / KernelSU 模块的 service.sh、run.sh 头部普遍先取自身所在目录
     *   （把 `$0` 去掉文件名那一段当 `_sd`，取不到时退回 `.`），再 `. "$_sd/../lib/xxx.sh"`。
     * 也就是靠 `$0` 定位自己的目录。以前这里把脚本全文内联进 `sh -c`，`$0` 就变成 "sh"，
     * 取目录那一步拿到的也还是 "sh"，于是拼出 `sh/lib/svc_identity.sh` 这种路径，
     * 一按「执行」就报 `No such file or directory`。
     * 所以这类脚本只能以「文件」方式调用（$0 才是真实路径），和开关那边同口径。
     */
    fun moduleActionScript(ctx: Context, id: String): String {
        syncModuleToRuntime(ctx, id)
        val dir = moduleShPath(id)
        val (body, entryPath) = actionEntryText(id)
        if (body.isBlank()) {
            // 根目录没有入口脚本：Magisk 型模块由 customize.sh 把 service.sh 部署到
            // /data/local/tmp/<id>，那里也算入口。交给 shell 现找现起，找不到会回显中文提示。
            return startServiceCmd(id)
        }
        val prep = execDirExpr(id) + "chmod -R 755 '$dir' 2>/dev/null; " +
            // 只给可执行文件打 shell_exec：整棵树 -R 会把目录与元数据一起改成 shell_exec，
            // App 之后读不到 module.prop、删不掉目录 → 模块从列表消失
            "find '$dir' -type f -perm -u+x " +
            "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; "
        if (hasOnBlock(body)) {
            val block = extractBlockText(body, true)
            return prep + "cd \"\$D\" && $block"
        }
        // action.sh 是手动触发的一次性脚本：前台执行、把输出直接带回卡片。
        // 不能丢后台再 pgrep —— 跑完就退出的脚本必然被判成「未启动」。
        if (entryPath.endsWith("/action.sh")) {
            return prep + "cd \"\$D\" && MODDIR='$dir' sh '$entryPath' 2>&1"
        }
        // 无 #on 标记 = 开机常驻服务脚本：交给 startServiceCmd 统一找入口并后台拉起
        // （含 MODDIR 注入、PATH 补 Magisk/KernelSU bin、chcon、pgrep 回显）
        return startServiceCmd(id)
    }

    // ---------- 模块引擎（开关 = 状态 + 引擎统一执行） ----------

    /**
     * 应用单个模块开关状态（引擎统一入口，开关拨动与引擎恢复共用）：
     * on=true  → 执行 run.sh 的 #on 块（无 #on 则执行全文，用于启动模块服务）；
     * on=false → 停止模块（stopModule：stop.sh → .pid → pkill 兜底）。
     * 执行结果写入模块结果回显（卡片可见），并落盘滚动日志与统一诊断日志（66 轮）。
     */
    fun applyModuleState(ctx: Context, id: String, on: Boolean): String {
        val op = if (on) "开启" else "关闭"
        return try {
            val msg = if (on) {
                // 启用前先镜像到 shell 可见目录：App 私有目录 shell 进不去，不镜像的话
                // customize.sh / service.sh 一律 Permission denied，装了等于没装。
                syncModuleToRuntime(ctx, id)
                val script = moduleEntryText(id).first
                if (script.isBlank()) {
                    // 根目录没有 run.sh / service.sh：可能是只有 action.sh 的插件，也可能是
                    // customize.sh 把 service.sh 部署到 /data/local/tmp/<id> 的 Magisk 型模块。
                    // 统一交给 shell 现找现起，别在 App 侧猜（App 看不到 /data/local/tmp）。
                    val r = sh(startServiceCmd(id))
                    when {
                        r.contains("MODULE_STARTED") -> {
                            spawnModuleWatchdog(ctx, id)
                            "MODULE_STARTED"
                        }
                        actionEntryText(id).first.isNotBlank() -> "该模块只有 action.sh，请点「运行」执行"
                        else -> r.trim().ifBlank { "模块缺少可执行入口（没有 run.sh / service.sh / action.sh）" }
                    }
                } else {
                    if (!hasOnBlock(script)) {
                        // Magisk / KernelSU 兼容回退：这类模块的 service.sh 本身就是开机服务脚本，
                        // 不含 #on/#off 标记，语义上等价于「开启」。旧实现直接报「脚本缺少 #on 块」，
                        // 于是模块装得上、开关打得开，但从来没真正跑起来。
                        if (startMagiskStyleService(ctx, id)) "MODULE_STARTED" else "脚本缺少 #on 块"
                    } else {
                        val block = extractBlockText(script, true)
                        // 90s：先 cd 到模块目录再执行——脚本用相对路径（如 . ./lib/core.sh）时
                        // 依赖 CWD 为模块根目录，否则报 "No such file or directory"（退出码 1）
                        // 90u：执行前确保可执行环境（chmod 恢复执行位 + chcon shell_exec 允许
                        // SELinux enforcing 下 shell 域 exec 原生 ELF，如 busybox）
                        // 90af：目录可能是内部自有路径（新装）或老路径（历史模块），统一 moduleShPath
                        val dir = moduleShPath(id)
                        val r = sh(
                            "chmod -R 755 '$dir' 2>/dev/null; " +
                                // 只给可执行文件打 shell_exec：整棵树 chcon -R 会把目录与
                                // module.json / module.prop 一起改成 shell_exec，App（untrusted_app）
                                // 随后读不到元数据 → 模块从列表消失，且再也删不掉、装不进。
                                "find '$dir' -type f -perm -u+x " +
                                "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; " +
                                "cd '$dir' && $block"
                        )
                        // 85 轮：挂卸载自清理监控——LinCore 被卸载/强杀（进程全部消失）后，
                        // 自动 pkill 本模块目录残留进程，避免卸载后模块进程仍在后台运行
                        spawnModuleWatchdog(ctx, id)
                        r
                    }
                }
            } else {
                stopModule(ctx, id)
            }
            saveModuleResult(ctx, id, msg)
            ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("──", "开关$op $id") + "\n" + msg.trim().take(1500))
            DiagnosticLog.append("[模块$op] $id: ${msg.trim().take(100)}")
            msg
        } catch (e: Throwable) {
            val msg = "执行失败: ${e.message}"
            saveModuleResult(ctx, id, msg)
            ModuleLogs.appendAuto(ctx, id, ModuleLogs.line("!", "开关$op $id 失败：${e.message}"))
            DiagnosticLog.append("[模块$op] $id 失败: ${e.message}")
            msg
        }
    }

    /**
     * 85 轮：模块卸载自清理监控（watchdog）。
     * 模块进程是独立 shell 后台进程，卸载 LinCore 时系统不会给被卸载应用自身发
     * PACKAGE_REMOVED 广播，stopModule 无人调用 → 模块进程残留。这里在模块开启后挂一个
     * 后台 monitor：检测不到任何 LinCore 进程（卸载/强杀）连续 3 分钟后，
     * 自动 pkill 本模块目录下的残留进程，实现「卸载即最终清理」（3 分钟缓冲防升级误杀）。
     */
    private fun spawnModuleWatchdog(ctx: Context, id: String) {
        try {
            // [X] 拆分防自匹配：正则以字面量形式出现在 monitor 自身命令行中，pgrep/pkill 不会匹配自身
            val pkgPattern = "moe[.]shizuku[.]privileged[.]api"
            val tagPattern = "lin_shizuku_wd_[${id.firstOrNull() ?: 'x'}]${id.drop(1)}"
            val dir = moduleShPath(id)
            val dirPattern = "$dir/[${id.firstOrNull() ?: 'x'}]${id.drop(1)}"
            // 先清旧 monitor 防堆积，再挂新 monitor（nohup 后台，PID 记入模块目录 .wd.pid）
            sh("pkill -f '$tagPattern' 2>/dev/null")
            sh(
                "nohup sh -c '" +
                    "# lin_shizuku_wd_$id" +  // 90e：无方括号 tag，供停用/卸载时字符类 pkill 兜底清理（防自匹配不误杀执行 shell）
                    "miss=0; " +
                    "while :; do " +
                    "if pgrep -f \"$pkgPattern\" >/dev/null 2>&1; then miss=0; " +
                    "else miss=\$((miss+1)); " +
                    "if [ \$miss -ge 3 ]; then pkill -f \"$dirPattern\" 2>/dev/null; exit 0; fi; " +
                    "fi; " +
                    "sleep 60; " +
                    "done' " +
                    ">/dev/null 2>&1 & " +
                    "echo \$! > '$dir/.wd.pid'"
            )
            DiagnosticLog.append("[模块看门狗] $id: 卸载自清理监控已挂载")
        } catch (e: Throwable) {
            DiagnosticLog.append("[模块看门狗] $id: 挂载失败 ${e.message}")
        }
    }

    /**
     * 85 轮：应用/服务就绪时清理孤儿模块进程——模块开关为关闭但后台进程仍在运行
     * （开关关闭后残留 / 上次运行异常退出前未清理）的情况，统一 stopModule 兜底。
     */
    fun cleanupOrphanModules(ctx: Context) {
        try {
            if (!ShizukuManager.isRunningCompat()) return
            for (m in listModules(ctx)) {
                if (!m.enabled) {
                    runCatching { stopModule(ctx, m.id) }
                    DiagnosticLog.append("[孤儿清理] ${m.id}: 未启用残留已清理")
                }
            }
        } catch (e: Throwable) {
            DiagnosticLog.append("[孤儿清理] 失败: ${e.message}")
        }
    }

    /**
     * 模块引擎：Lin_server 服务就绪时调用，对所有 enabled 模块统一启动（幂等）。
     * 只启动已启用模块；disabled 模块的残留清理由「开关关闭」与「卸载」负责。
     */
    fun applyEnabledModules(ctx: Context): String {
        if (!ShizukuManager.isRunningCompat()) return "服务未就绪，跳过模块引擎"
        val results = StringBuilder()
        for (m in listModules(ctx)) {
            // 模块被更新/重装：停旧进程并默认关闭（覆盖安装后不残留开启状态）
            if (checkModuleUpdated(ctx, m.id)) {
                results.appendLine("${m.id}: 模块已更新，已重置为关闭")
                DiagnosticLog.append("[模块引擎] ${m.id}: 模块已更新，已重置为关闭")
                continue
            }
            if (m.enabled) {
                val r = applyModuleState(ctx, m.id, true)
                results.appendLine("${m.id}: ${r.trim().take(60)}")
            }
        }
        val summary = results.toString().ifBlank { "无已启用模块" }
        if (results.isNotEmpty()) DiagnosticLog.append("[模块引擎] 引擎汇总: ${summary.trim().take(300)}")
        return summary
    }

    /**
     * Magisk / KernelSU 风格模块的启动。
     *
     * 这类模块没有 `#on` / `#off` 标记，`service.sh` 本身就是开机服务脚本，语义等价于「开启」。
     * 三点约束：
     *  1. 脚本末尾 `wait $MAIN_PID $FAST_PID` 会常驻，必须 setsid 后台拉起后立即返回，
     *     否则 sh() 的 waitFor() 会一直阻塞；
     *  2. 用绝对路径调用——stopScript 的 pkill 兜底按「模块目录绝对路径」匹配 cmdline，
     *     相对路径调用会让关闭按钮杀不掉这些进程；
     *  3. PATH 补上 Magisk / KernelSU / APatch 的 bin，模块靠 `busybox ash` 起子守护，
     *     服务端 shell 的默认 PATH 里通常没有它。
     *
     * @return 是否检测到进程已起
     */
    private fun startMagiskStyleService(ctx: Context, id: String): Boolean {
        // 入口交给 shell 现找（运行时副本根的 service.sh / run.sh 优先，再 /data/local/tmp/<id>）：
        // 旧写法在 App 侧 `File("/data/local/tmp/...").isFile` 判断，那个路径属 shell、
        // App 连 stat 都拿不到，判断恒为 false ——「运行时目录优先」这条兼容从来没生效过。
        val r = sh(startServiceCmd(id))
        DiagnosticLog.append("[模块] $id 无 #on 块，按 Magisk 服务脚本后台拉起: " + r.takeLast(80))
        val ok = r.contains("MODULE_STARTED")
        if (ok) spawnModuleWatchdog(ctx, id)
        return ok
    }

    /** 模块开关 UI 要真实执行的脚本：#on 块（开）；[stopScript] 完整停止序列（关）。后台登记到终端任务面板执行。 */
    fun moduleToggleScript(ctx: Context, id: String, on: Boolean): String {
        return if (on) {
            // 90s：独立取原始全文提取 #on 块（moduleActionScript 已带 cd 前缀，不能直接用于块提取），
            // 并先 cd 到模块目录——脚本相对路径（如 . ./lib/core.sh）依赖 CWD 为模块根目录
            syncModuleToRuntime(ctx, id)
            val dir = moduleShPath(id)
            // 用 App 侧直读判断 #on 块：多一次 sh cat 只为了读一个自己能读的文件，服务断开还会读到空
            val raw = readModuleFile(id, "run.sh").ifBlank { readModuleFile(id, "service.sh") }
            val block = if (hasOnBlock(raw)) extractBlockText(raw, true) else ""
            if (block.isBlank()) {
                // Magisk/KernelSU 模块没有 #on 标记：service.sh 就是开机服务，后台拉起。
                // 入口与鉴权统一交给 startServiceCmd（含运行时副本与 /data/local/tmp/<id> 两处查找）
                startServiceCmd(id)
            } else
                // 90s：先 cd 到模块目录（脚本相对路径依赖 CWD）；
                // 90u：执行前确保可执行环境（chmod + chcon shell_exec，SELinux enforcing 下
                // shell 域才能 exec 原生 ELF 如 busybox）
                // 只给可执行文件打标签：整棵 -R 会把目录和元数据一起改成 shell_exec，
                // App 之后读不到 module.prop、删不掉目录 → 模块从列表消失且装不回去。
                "chmod -R 755 '$dir' 2>/dev/null; " +
                    "find '$dir' -type f -perm -u+x " +
                    "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; " +
                    "cd '$dir' && $block"
        } else {
            stopScript(ctx, id)
        }
    }

    /**
     * 解析模块 WebUI 地址：
     * https:// 直接返回；http:// 明文拒绝（P1-1 修复）；
     * 本地路径（如 webroot/index.html）通过 shell 同步到 app 缓存目录
     * （WebView 读不了模块目录），再以虚拟 https 域返回。
     *
     * 为什么不是 file:// 而是 https://lin.webui/ ：
     * file:// 是不透明来源（opaque origin），fetch() 读同目录 json 直接被 CORS 拦、
     * localStorage 按「每个文件一个 origin」隔离、crypto.subtle 与 navigator.clipboard
     * 在非安全上下文下不可用。KernelSU 用的也是 https 虚拟域（mui.kernelsu.org），
     * 模块生态基本按这个前提写代码；给它们 file:// 会被判成「浏览器预览」。
     * 具体文件由 BrowserActivity 里的 WebViewAssetLoader 从这个缓存目录流式读出，
     * 不出网、不起服务、不占端口。
     */
    fun webuiUrl(ctx: Context, module: LinModuleItem): String {
        val raw = module.webui
        if (raw.isBlank()) return ""
        // P1-1 修复：仅允许 https 远程 WebUI；http 明文可被中间人劫持投毒
        if (raw.startsWith("https://")) return raw
        if (raw.startsWith("http://")) return ""
        val dirName = raw.substringBeforeLast('/').ifBlank { "." }
        // 先同步到运行时副本再读：App 私有目录 shell 进不去，cd 失败 → out 为空 →
        // 旧代码 `return raw` 会把相对路径当 URL 交给 WebView，拼出 http://webroot/index.html，
        // 用户看到的就是 ERR_CLEARTEXT_NOT_PERMITTED 那个错误页。
        syncModuleToRuntime(ctx, module.id)
        val dir = moduleRunPath(module.id)
        val dest = File(ctx.cacheDir, "webui_${module.id}")
        val entry = File(dest, raw)
        val stampFile = File(dest, STAMP_FILE)

        // 指纹：内容没动就直接复用上次的副本。
        // 以前是「每次打开都全量删掉重拷」—— 一次 shell 把所有文件 base64 打到 stdout，
        // 再在 Kotlin 侧逐行 split + decode + writeBytes，几 MB 的 WebUI 光是这一步就能
        // 吃掉一两秒，表现就是「WebUI 转圈半天才出画面」。模块内容平时不会变，
        // 复制一次就该一直用，只有重装/更新过才需要重来。
        val stamp = webuiStamp(dir, dirName)
        if (stamp.isNotEmpty() && entry.isFile && readStamp(stampFile) == stamp) {
            runCatching { applyBootTheme(module.id, entry) }
            return webuiEntryUrl(raw)
        }

        val out = sh(
            "cd '$dir' 2>/dev/null && " +
                "find '$dirName' -type f 2>/dev/null | while read f; do " +
                "echo \"\$f|\$(base64 -w0 < \"\$f\" 2>/dev/null)\"; done"
        )
        // 拷不出来就明确放弃：把相对路径当 URL 扔给 WebView 只会得到一个无法解析的主机名
        if (out.isBlank()) return ""
        dest.deleteRecursively()
        dest.mkdirs()
        for (line in out.lines()) {
            if (line.isBlank()) continue
            val idx = line.indexOf('|')
            if (idx <= 0) continue
            val rel = line.substring(0, idx)
            val b64 = line.substring(idx + 1)
            try {
                val f = File(dest, rel)
                f.parentFile?.mkdirs()
                f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            } catch (_: Throwable) {}
        }
        // 首帧主题：模块的深色是 JS 起来之后才 setAttribute 的（theme.js 的 init 要先
        // await 一次读配置），在这之前页面停在 CSS 默认的浅色上 —— 用户看到的就是
        // 「上次是深色，这次打开变浅了」「开关显示深色，页面却是浅色」。
        // 这里打开前把模块配置里的 theme / ui_style 直接写进 index.html 的 <html> 标签，
        // 浏览器第一帧就是正确主题，JS 起来只是确认一次，不再闪。
        runCatching { applyBootTheme(module.id, entry) }
        // 记下这次的指纹：下次打开内容没变就直接走缓存，不再重拷
        if (stamp.isNotEmpty()) runCatching { stampFile.writeText(stamp) }
        return webuiEntryUrl(raw)
    }

    /**
     * 按模块 ID 解析 WebUI 地址（给 BrowserActivity 用）。
     *
     * 只传 ID 不传 URL 是有原因的：解析要先 shell 扫模块、再同步 webroot、再读配置做首帧主题，
     * 首开能吃掉一两秒。以前这一步在列表页的点击回调里同步跑 —— 用户点「WEBUI」之后
     * 界面整个僵住，一两秒后才开始转场，感觉就是「点了没反应」。现在改成点击立刻起 Activity，
     * 把这段挪到 Activity 的后台线程里，界面先出加载态。
     */
    fun webuiUrlById(ctx: Context, id: String): String {
        val module = runCatching { listModules(ctx).firstOrNull { it.id == id } }.getOrNull()
            ?: return ""
        return runCatching { webuiUrl(ctx, module) }.getOrDefault("")
    }

    /** 模块 WebUI 的虚拟 https 入口。文件实际由 WebViewAssetLoader 从缓存目录流式读出。 */
    private fun webuiEntryUrl(raw: String): String =
        "https://$WEBUI_HOST/" + raw.trimStart('/')

    /**
     * 内容指纹：文件路径 + 大小 + mtime 一起摘要。
     * 用 ls -l 的字段而不是逐个 hash 文件内容 —— webroot 里可能有大图/字体，
     * 每次打开都全量读一遍算 md5 反而更慢；模块更新必然改 mtime，够用。
     */
    private fun webuiStamp(dir: String, dirName: String): String {
        val out = sh(
            "cd '$dir' 2>/dev/null && " +
                "find '$dirName' -type f -exec ls -l {} + 2>/dev/null " +
                "| awk '{print \$5, \$6, \$7, \$8, \$9}' | sort | md5sum"
        )
        return out.trim().substringBefore(' ').trim()
    }

    private fun readStamp(file: File): String =
        runCatching { if (file.isFile) file.readText().trim() else "" }.getOrDefault("")

    /**
     * 把模块已保存的主题写进 WebUI 入口 HTML 的 `<html>` 标签，让首帧就带上正确主题。
     *
     * 只做属性预置，不改模块任何逻辑：theme.js 起来后会用自己的 state 再 apply 一次，
     * 值一致时不产生额外重排；不一致（比如在别处改过）时以它为准，行为和以前一样。
     */
    private fun applyBootTheme(id: String, entry: File) {
        if (!entry.isFile) return
        if (!entry.name.endsWith(".html", ignoreCase = true)) return
        val cfg = sh("cat '/data/local/tmp/$id/config/settings.conf' 2>/dev/null")
            .ifBlank { sh("cat '${moduleShPath(id)}/config/settings.conf' 2>/dev/null") }
        if (cfg.isBlank()) return
        var theme = ""
        var style = ""
        cfg.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) return@forEach
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).substringBefore('#').trim()
            if (key == "theme") theme = value
            if (key == "ui_style") style = value
        }
        if (theme.isBlank() && style.isBlank()) return
        val html = runCatching { entry.readText() }.getOrNull() ?: return
        val tagMatch = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE).find(html) ?: return
        var tag = tagMatch.value
        // 先清掉已有值（模块以后自己写进模板也不至于变成两份属性）
        tag = tag.replace(Regex("\\s+data-(theme|style)=\"[^\"]*\"", RegexOption.IGNORE_CASE), "")
        val attrs = buildString {
            if (theme.isNotBlank()) append(" data-theme=\"$theme\"")
            if (style.isNotBlank()) append(" data-style=\"$style\"")
        }
        tag = tag.replaceFirst(Regex("^<html", RegexOption.IGNORE_CASE), "<html$attrs")
        val out = html.replaceRange(tagMatch.range, tag)
        if (out != html) runCatching { entry.writeText(out) }
    }

    /**
     * 从 zip（.lin / .zip）安装 Lin 模块（66 轮：逐步日志 + 错误码 + 日志落盘）。
     * 要求包内包含 module.json（含合法 id）。
     *
     * 安装流程（每步通过 [onLog] 实时回传日志行，成功/失败都会落盘与写入统一日志）：
     *   - Copying zip to temp directory        app 解压到缓存
     *   - Installing <文件名>                   开始安装
     *   - Checking module metadata              校验 module.json / module.prop
     *   - Creating module directory             目录一次建好
     *   - Writing N files                       文件分批 base64 写入
     *   - Setting permissions                   chmod
     *   ✓ 安装完成 / ! 安装失败（错误代码 N）
     */
    suspend fun installModule(ctx: Context, uri: Uri, onLog: suspend (String) -> Unit = {}): InstallResult {
        val log = StringBuilder()
        val fileName = queryDisplayName(ctx, uri) ?: "模块包"
        suspend fun emit(prefix: String, text: String) {
            val l = ModuleLogs.line(prefix, text)
            log.appendLine(l)
            onLog(l)
        }
        suspend fun finishFail(code: Int, text: String): InstallResult {
            emit("!", "安装失败（错误代码 $code）：$text")
            val result = InstallResult(false, log.toString(), code, text)
            ModuleLogs.save(ctx, "install_${ModuleLogs.fileStamp()}.log", result.log)
            DiagnosticLog.append("[模块安装] 失败(错误代码 $code) $fileName：$text")
            return result
        }
        val tmp = File(ctx.cacheDir, "mod_install_${System.currentTimeMillis()}")
        try {
            // 1) 复制压缩包到临时目录并解压
            emit("-", "Copying zip to temp directory")
            tmp.mkdirs()
            try {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    ZipInputStream(input).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                val outFile = File(tmp, entry.name)
                                outFile.parentFile?.mkdirs()
                                outFile.outputStream().use { out -> zis.copyTo(out) }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                } ?: run { throw java.io.IOException("无法读取所选文件") }
            } catch (e: Throwable) {
                emit("!", "Unzip error: ${e.message ?: e.javaClass.simpleName}")
                return finishFail(OpErrorCode.UNZIP, "解压失败: ${e.message ?: e.javaClass.simpleName}")
            }

            emit("-", "Installing $fileName")
            // 2) 元数据校验（module.json：Lin 原生 / module.prop：Magisk/KernelSU 兼容）
            emit("-", "Checking module metadata (module.json / module.prop)")
            val metaNames = listOf("module.json", "module/module.json", "module.prop", "module/module.prop")
            // 用户手里的包十有八九是「选中文件夹右键压缩」，解压后多包一层（xxx/module.prop）。
            // Magisk 官方安装器对这种结构直接报错，但在这里报错没有任何意义——包里东西
            // 是齐的，只是根不在顶层。所以：顶层找不到元数据时下钻一层，若唯一子目录里
            // 带着元数据，就认它为内容根。__MACOSX / .DS_Store 这类压缩副产物不算子目录。
            val flatMeta = metaNames.map { File(tmp, it) }.firstOrNull { it.exists() }
            val nestedRoot = if (flatMeta == null) {
                tmp.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith(".") && it.name != "__MACOSX" }
                    ?.singleOrNull()
                    ?.takeIf { root -> metaNames.any { File(root, it).exists() } }
            } else null
            if (nestedRoot != null) {
                emit("-", "Module metadata found in sub folder: ${nestedRoot.name}/")
            }
            val metaFile = flatMeta
                ?: nestedRoot?.let { root -> metaNames.map { File(root, it) }.firstOrNull { it.exists() } }
                ?: run {
                    emit("!", "Module metadata not found (need module.json or module.prop)")
                    return finishFail(
                        OpErrorCode.METADATA,
                        "模块包中未找到 module.json 或 module.prop（请确认 ZIP 里直接含 module.prop 和 service.sh）"
                    )
                }
            // 内容根：元数据在 module/ 子目录时以它为准，否则是压缩包顶层（可能是下钻到的那层）
            val baseRoot = nestedRoot ?: tmp

            val id: String
            val contentRoot: File
            if (metaFile.name == "module.json") {
                val json = try {
                    JSONObject(metaFile.readText())
                } catch (e: Throwable) {
                    emit("!", "module.json parse error: ${e.message ?: e.javaClass.simpleName}")
                    return finishFail(OpErrorCode.METADATA, "module.json 解析失败: ${e.message ?: e.javaClass.simpleName}")
                }
                id = json.optString("id", "").trim()
                if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_.-]+"))) {
                    emit("!", "Invalid module id in module.json")
                    return finishFail(OpErrorCode.METADATA, "module.json 缺少合法 id")
                }
                contentRoot = if (metaFile.parentFile.name == "module") metaFile.parentFile else baseRoot
            } else {
                val prop = parseModuleProp(metaFile.readText())
                id = prop["id"]?.trim().orEmpty()
                if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_.-]+"))) {
                    emit("!", "Invalid module id in module.prop")
                    return finishFail(OpErrorCode.METADATA, "module.prop 缺少合法 id")
                }
                contentRoot = if (metaFile.parentFile.name == "module") metaFile.parentFile else baseRoot
            }

            // 3) 90af：模块落盘到内部自有目录（app File 拷贝，零特权——服务未运行也能安装）。
            //    目录 = /data/user/0/<pkg>/files/lin-modules/<id>/（/data 分区可 exec）。
            val target = File(ctx.filesDir, "lin-modules/$id")
            // 注意模板要用 ${}：旧写法 "$target.absolutePath" 只取 File.toString 再拼字面量，
            // 日志里会出现 "…/game_optimizer.absolutePath" 这种假路径，误导排查。
            emit("-", "Creating module directory: ${target.absolutePath}")
            try {
                target.deleteRecursively()
                // 旧版安装把整个模块目录 chcon 成 u:object_r:shell_exec:s0，App 域（untrusted_app）
                // 对该类型没有删除/写权限，deleteRecursively() 会静默返回 false，目录残留在原地；
                // 再写文件就报 EACCES（实机现场：bin/perf_service: open failed: EACCES）。
                // 这里由服务端 sh 强删兜底，保证重装从干净目录开始。
                if (target.exists()) {
                    emit("-", "Removing stale module directory (previous install left read-only files)")
                    forceRemoveDir(target)
                }
                target.mkdirs()
                if (!target.isDirectory) {
                    return finishFail(OpErrorCode.WRITE, "无法创建模块目录: ${target.absolutePath}")
                }
                contentRoot.walkTopDown().forEach { f ->
                    if (f.isDirectory) {
                        File(target, f.relativeTo(contentRoot).path).mkdirs()
                    }
                }
                val files = contentRoot.walkTopDown().filter { it.isFile }.toList()
                emit("-", "Writing ${files.size} file(s)")
                for (f in files) {
                    val rel = f.relativeTo(contentRoot).path
                    File(target, rel).writeBytes(f.readBytes())
                }
            } catch (e: Throwable) {
                emit("!", "File write failed: ${e.message ?: e.javaClass.simpleName}")
                return finishFail(OpErrorCode.WRITE, "模块文件写入失败: ${e.message ?: e.javaClass.simpleName}")
            }

            // 4) 权限设置（尽力而为：root 模式下 chmod/chcon 生效，shell 模式静默失败不阻断安装）
            // 90t 修复：旧逻辑「非 .sh 文件一律 chmod 644」会把模块内置二进制（busybox/ELF
            // 可执行文件通常无 .sh 后缀）的执行位剥掉 → 运行时报
            // 「sh: busybox: inaccessible or not found」。改为：全部先 755（目录+所有文件，
            // 含无扩展名二进制），仅对明确的数据/资源类扩展名收回 644，保证可执行文件能跑、
            // 数据文件保持不可执行。
            // 90u：追加 chcon shell_exec——SELinux enforcing 下 shell 域 exec 原生 ELF（busybox）
            // 需要 shell_exec 类型。
            emit("-", "Setting permissions")
            val chmodResult = sh(
                "chmod -R 755 '$MODULE_HOME/$id'; " +
                    "find '$MODULE_HOME/$id' -type f \\( " +
                    "-name '*.sh' -o -name '*.json' -o -name '*.conf' -o -name '*.cfg' " +
                    "-o -name '*.ini' -o -name '*.txt' -o -name '*.md' -o -name '*.prop' " +
                    "-o -name '*.list' -o -name '*.rules' -o -name '*.rc' -o -name '*.xml' " +
                    "-o -name '*.html' -o -name '*.css' -o -name '*.js' -o -name '*.png' " +
                    "-o -name '*.jpg' -o -name '*.jpeg' -o -name '*.gif' -o -name '*.svg' " +
                    "-o -name '*.webp' -o -name '*.woff' -o -name '*.woff2' -o -name '*.ttf' " +
                    "-o -name '*.ico' -o -name '*.db' -o -name '*.log' \\) " +
                    "-exec chmod 644 {} \\; ; " +
                    // 只给可执行文件打 shell_exec。旧实现是 `chcon -R` 整棵树，把目录和
                    // module.json / run.sh 一起改成 shell_exec，结果：
                    //   · App（untrusted_app）读不到 module.json → 装成功但列表不显示；
                    //   · App 删不掉、也写不进这些文件 → 重装报 EACCES。
                    // 目录必须保持 app_data_file（App 需要 list/mkdir/delete），
                    // 元数据与脚本保持默认类型（App 要读），只有二进制需要 shell 域可 exec。
                    "find '$MODULE_HOME/$id' -type f -perm -u+x " +
                    "-exec chcon u:object_r:shell_exec:s0 {} \\; 2>/dev/null; " +
                    "echo INSTALL_DONE"
            )
            if (!chmodResult.contains("INSTALL_DONE")) {
                // shell 模式可能无权限 chmod，不阻断安装（执行前 applyModuleState 会再尝试）
                DiagnosticLog.append("[模块安装] $id: 权限设置未完成（服务未运行/无权限），稍后执行时再尝试: ${chmodResult.takeLast(120)}")
            }

            // 4.4) 镜像到 shell 可见的运行时目录。App 私有目录（/data/user/0/lin.core/）shell
            //      进不去，customize.sh 在这里 cd 只会得到 Permission denied（实机现场：
            //      `sh: cd: /data/user/0/lin.core/files/lin-modules/game_optimizer: Permission denied`），
            //      于是模块装得上、customize.sh 一行没跑、service.sh 永远不会被部署。
            emit("-", "Syncing to runtime dir (shell-visible)")
            if (syncModuleToRuntime(ctx, id)) {
                emit("-", "Runtime dir ready")
            } else {
                emit("!", "运行时同步失败：需要先在首页启动服务，模块才能执行")
            }

            // 4.5) Magisk / KernelSU 模块：跑一遍包内的 customize.sh 完成运行时部署。
            // 这类模块既没有 module.json（Lin 原生），也没有 #on/#off 标记，安装逻辑全在
            // customize.sh 里：把 lib / modules / config 铺到 /data/local/tmp/<id>、保存配置
            // 快照、最后自己把 service.sh 后台拉起。不执行这一步，模块只是被摆进了列表，
            // 一个功能都不会生效（game_optimizer 就是这种形态）。
            // App 侧 File(target,"customize.sh") 能判断，但要跑就得在运行时副本里跑
            // （MODPATH 必须指向 shell 可见目录），所以这里两边都看
            val runDir = File(moduleRunPath(id))
            if (File(target, "customize.sh").isFile && runDir.isDirectory) {
                emit("-", "Running module installer (customize.sh)")
                val inst = runMagiskInstaller(id, runDir)
                inst.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("MAGISK_INSTALL_EXIT=") }
                    .forEach { line -> emit(if (line.startsWith("!") || line.startsWith("⚠")) "!" else "-", line) }
                if (!inst.contains("MAGISK_INSTALL_EXIT=0")) {
                    DiagnosticLog.append("[模块安装] $id: customize.sh 未正常结束 → ${inst.takeLast(200)}")
                }
            }

            // 部署型模块：customize.sh 会把 service.sh 放到 /data/local/tmp/<id>。App 无法 stat
            // 那个路径，所以在私有目录留一个标记，让列表知道「这个模块有常驻服务入口」，
            // 开关才会显示；实际起停仍由 shell 现找。
            val deployed = sh(
                "for p in '" + moduleRunPath(id) + "/service.sh' '/data/local/tmp/$id/service.sh' " +
                    "'" + moduleRunPath(id) + "/run.sh' '/data/local/tmp/$id/run.sh'; do " +
                    "[ -f \"\$p\" ] && echo DEPLOYED; done"
            )
            if (deployed.contains("DEPLOYED")) {
                runCatching { File(target, ".deployed_service").writeText("1") }
            } else {
                runCatching { File(target, ".deployed_service").delete() }
            }

            // 能力预告：装完直接把「能跑到哪一层」说明白，别让用户以为装了就该全生效。
            if (!ShizukuManager.isRooted()) {
                when (detectRootLevel(id, target)) {
                    2 -> emit("⚠", "此模块的核心动作依赖 root（写 /sys、/dev/freezer、mount 等），" +
                        "当前仅 shell 身份，这部分不会生效")
                    1 -> emit("·", "此模块部分功能依赖 root，脚本内有 root 判断会自动跳过；" +
                        "settings / cmd / appops 类功能正常")
                }
            }
            // 运行环境预检：它原本依赖什么、这台机器上缺什么
            val missing = missingCommands()
            if (missing.isNotBlank()) {
                emit("·", "环境检查：本机缺少 ${missing.trim()}（模块若依赖这些会自行降级）")
            }
            emit("✓", "Module installed: $id ($fileName)")
            // 装完即启用。Magisk / KernelSU / AxManager 装完都是 enable 态，只有在管理界面
            // 手动关掉才变灰；这里之前不置位，卡片永远是「默认关闭」，用户还得再点一次开关，
            // 而这一下会顺带把服务重新拉一遍，看起来像「装完了还要手动启动」。
            setEnabled(ctx, id, true)
            // 安装本身就是往模块目录写文件，定义文件 mtime 必然变化。这里如果不把
            // stamp 同步到当前值，安装页一关、列表 reload 走到 checkModulesUpdated，
            // 这个模块就会被判成「外部更新/重装」→ setEnabled(false) + stopModule，
            // 表现为「刚装完开关是关的、服务刚起来又被杀掉」（历史反馈「模块安装后默认关闭」）。
            // 安装是用户本人的主动行为，不是外部改动，直接把 stamp 抬到当前值即可。
            runCatching {
                val stamp = moduleDirStamp(ctx, id)
                if (stamp.isNotBlank()) {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(STAMP_PREFIX + id, stamp).apply()
                }
            }
            if (!File(target, "customize.sh").isFile) {
                // Lin 原生脚本模块没有安装器帮忙起服务，这里补一次，让卡片装完即「运行中」；
                // Magisk 形态的 customize.sh 自己已经拉起了服务，重复拉会撞单实例锁，跳过。
                runCatching { applyModuleState(ctx, id, true) }
            }
            val result = InstallResult(true, log.toString(), OpErrorCode.OK, "")
            ModuleLogs.save(ctx, "install_${ModuleLogs.fileStamp()}.log", result.log)
            DiagnosticLog.append("[模块安装] 成功 $id ($fileName)")
            return result
        } catch (e: Throwable) {
            emit("!", "Unexpected error: ${e.message ?: e.javaClass.simpleName}")
            return finishFail(OpErrorCode.OTHER, "安装失败: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** 从 SAF uri 查询原始文件名（安装日志展示「- Installing XXX.zip」用）。 */
    private fun queryDisplayName(ctx: Context, uri: Uri): String? {
        return try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
            }
        } catch (_: Throwable) { null }
            ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun formatSize(kb: Long): String = when {
        kb >= 1024 -> "%.1f MB".format(kb / 1024.0)
        kb >= 1 -> "$kb KB"
        else -> "—"
    }
}
