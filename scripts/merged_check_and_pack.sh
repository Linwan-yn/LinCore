#!/system/bin/sh
# ============================================================
# merged_check_and_pack.sh v4.3.1
# ============================================================
# 合并 check-crash-v3.sh + pack_shizuku_logs.sh v6
#
# 功能：
#   1) 运行 Lin-Shizuku 崩溃/ANR/Native 诊断
#   2) 诊断输出保存为 check-crash-report_<时间戳>.txt
#   3) 打包诊断报告 + 源目录 + 原始 logcat 转储 + anr trace 副本
#      -> /storage/emulated/0/Logs/Logs.zip
#
# v4.3 变更（第九批复核：归属判定与状态取证缺口）：
#   G1: 【8】tombstone 归属判定：解析 Executable/Cmdline/uid，命中本包关键词
#       （PKG / Lin_server / rish / lin.server）才标本包 native 崩溃；系统进程
#       （adbd / system_server / app_process / zygote 等）显式标「非本包」，
#       避免把系统侧 native abort 误判为本包崩溃。
#   G2: 【9d】新增安全 APK 目录取证：stat 安全目录与 Lin_safe.apk 的 uid/gid/
#       mode/软链，与 Lin_server 进程 uid 对照，直接呈现属主是否匹配（对应
#       「路径所有者不匹配」告警）。
#   G3: 【10c】新增配对/授权持久化状态摘要：dump pair_state（pair_success /
#       pair_success_time / last_pairing_port，毫秒时间戳转可读时间）、
#       auth_state 授权 uid 计数、Lin_server.xml 包清单；标注残留 time/port。
#
# v4.3.1 现场修正（第六批 v4.3 回传归档核对）：
#   H1: 报告抬头版本号硬编码 v4.2 同步为 v4.3.1（与头部版本一致）。
#   H2: pair_success_time 毫秒换算在部分设备 toybox date 不支持 `@epoch` 时
#       误显示 1970；改为先 @epoch、再「1970-01-01 +N seconds」相对时间双兜底，
#       仍失败则只打印 epoch 秒/毫秒原始值，不输出误导的 1970 日期。
#
# v4.2 变更（第六批复核：取证口径缺口）：
#   E1: logcat 分 buffer（main/system/crash）独立落盘，逐 buffer 打印行数与
#       首末时间，空 buffer 显式标注；合并 dump 保留；任一 buffer 取空时额外
#       落 logcat_all.txt（-b all 兜底副本），避免 Android17/HyperOS 上 system
#       buffer 改名或不存在时静默丢段。
#   E2: 新增本包精简副本 logcat_pkg.txt（包名 + 桥接 tag + uid 10354 预过滤），
#       全量 dump 保留，复核先看精简副本再回溯全量；dump 空时回落到 all 副本。
#   E3: 打包完成后打印 dump 现存时段首末时间（跳过 beginning of 标记行），提示
#       事发时段不在范围内时需 -C 清 buffer 当场复现，避免把旧残留误判为证据。
#   E4: 【9c】补 BinderSender「没有关联包名」uid 清单与次数统计。
#
# v4.2.1 现场修正（第七批回传归档核对）：
#   F1: 报告抬头版本号硬编码 v4.1 同步为 v4.2。
#   F2: all 兜底由「三者全空才并入 dump」改为「任一 buffer 空即落 all 副本」，
#       system 取空时事件不丢；pkg 副本源回落到 all。
#   F3: 时段首行过滤掉 buffer 标记行，取首条带时间戳的日志行。
#
# v4.1 变更（第五批现场实测修复）：
#   D1: 修复打包段 `BUFS: parameter not set` 致 set -u 中断、Logs.zip 未生成。
#       BUFS 由诊断函数体内提升为全局变量，诊断段与打包转储段共用。
#   D2: 收窄【3a】与【6b】grep：去掉裸 `binder` 词，避免第三方 native 崩溃栈
#       与 binder 线程名刷屏淹没本包桥接行；3a 增补 BinderDistributor/BinderSender。
#
# v4 变更（相对 v3，补齐三批复核暴露的取证缺口）：
#   C1: 原始 logcat 三 buffer 全量转储落盘打包（data/logcat/），报告 grep
#       漏掉的行可回溯；补回 v3 丢失的【3a】桥接链路段（Provider/Lin/binder，
#       不过滤级别）。
#   C2: 命中本包的 anr trace 全文复制进归档（data/anr/），不再只摘计数/帧；
#       【6b】直出本包 main 线程完整栈与 binder 等待行（waiting on/held by）。
#   C3: 【1b】补 am_kill / am_proc_died / Start proc / LMKD 杀进程行，
#       区分 ANR 连带死亡、安装杀进程与低内存回收。
#   C4: 【9】标注 runtime 首末行时间戳与轮转截断提示，避免长段缺失被误判为空。
#   C5: 新增 -C 选项：抓取前清空 logcat buffer（复现取证用；默认不清，保留现场）。
#
# v3 变更（保留）：
#   B1: 【0】starttime 段 cmdline basename + comm 双显示
#   B2: 【9b】stderr 完整性检查 + -T 回溯局限说明
#   B3: 【9c】客户端死亡 / 重复 attach 汇总
#   B4: 【10b】内部兜底日志缺失判定
#
# v2 变更（保留）：
#   A1: 【0】starttime 修复 / A2: 【1】拆 1a/1b
#   A3: 【2】拆 2a/2b / A4: 【9b】/ A5: 【4b】提示
#
# 用法：
#   sh merged_check_and_pack.sh                  # 抓最近 6000 行，保留现有 buffer
#   sh merged_check_and_pack.sh -C               # 先清 logcat buffer 再抓（复现取证）
#   sh merged_check_and_pack.sh "11-22 03:10:00" # 按时刻回溯
#   sh merged_check_and_pack.sh -C "11-22 03:10:00"
#
# 取证建议：复现前先在设备上操作到问题出现，再跑本脚本；若要定位某次刚发生的
# 崩溃/ANR，用 -C 清 buffer 后重新复现一次，保证桥接 tag 不被滚出。
# ============================================================
set -u

OUT_DIR="/storage/emulated/0/Logs"
OUT_ZIP="$OUT_DIR/Logs.zip"
TMP_DIR="/data/local/tmp/.log_pack_tmp_$$"
SEVEN_Z="/data/local/tmp/7zz"

PKG="moe.shizuku.privileged.api"
SERVER_LOG_DIR="/data/local/tmp/Lin-Shizuku/Lin/log"

SRC1="/data/user/0/$PKG"
SRC2="/storage/emulated/0/Android/data/$PKG"
SRC3="/data/local/tmp/Lin-Shizuku"

START_TIME=""
CLEAR_BUF=0

# 全局：三 buffer；诊断段与打包转储段共用，避免函数体内定义在函数外被 set -u 判未定义
BUFS="-b crash -b main -b system"

# ---------- 参数解析：-C 清 buffer；其余位置参数作为回溯时刻 ----------
for arg in "$@"; do
    case "$arg" in
        -C|--clear) CLEAR_BUF=1 ;;
        *) START_TIME="$arg" ;;
    esac
done

# ---------- 提权 ----------
if [ "$(id -u)" -ne 0 ]; then
    echo "[*] 非 root，尝试 su 提权..."
    ARGS=""
    [ "$CLEAR_BUF" = 1 ] && ARGS="-C"
    [ -n "$START_TIME" ] && ARGS="$ARGS '$START_TIME'"
    # shellcheck disable=SC2086
    exec su -c "sh '$0' $ARGS"
fi

HAS_ROOT=1
rrun() { sh -c "$1"; }

cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT INT TERM HUP
rm -f /data/local/tmp/.7z_dl_* /data/local/tmp/.7z_ex_* 2>/dev/null
rm -rf "$TMP_DIR"; mkdir -p "$TMP_DIR" || exit 1

# ============================================================
# 诊断部分
# ============================================================
run_diagnostic() {
    if [ -z "$START_TIME" ]; then
        TFLAG="-t 6000"
    else
        TFLAG="-T $START_TIME.000"
    fi

    # C5: 可选清 buffer（复现取证用）；清完后 buffer 只剩新事件，回溯时刻参数不再适用
    if [ "$CLEAR_BUF" = 1 ]; then
        echo "[*] -C 已清 logcat buffer（crash/main/system）"
        logcat -c -b crash -b main -b system 2>/dev/null
        TFLAG="-t 6000"
    fi

    line() { echo "--------------------------------"; }

    echo "================================================"
    echo " Lin-Shizuku 崩溃/ANR/Native 诊断（加固版 v4.3.1）"
    echo " 时间: ${START_TIME:-最近 6000 行}   root: ${HAS_ROOT}"
    echo " 报告生成: $(date '+%Y-%m-%d %H:%M:%S')"
    echo "================================================"
    echo ""

    # ========== 0. 设备与本应用进程基线 ==========
    echo "【0】设备 / 本应用进程基线"
    line
    rrun "getprop ro.build.fingerprint" 2>/dev/null
    echo "--- 本应用 / 服务端进程（包名 + server 关键词）---"
    ps -A 2>/dev/null | grep -E "$PKG|shizuku|rish|Lin-Shizuku|start\.sh|app_process|Lin_server|Lin_daemon|lin\.server" | grep -v grep
    echo "--- /proc 命令行扫描（root 下读其他进程 cmdline，补 ps 截断命令行的情况）---"
    if [ "$HAS_ROOT" = 1 ]; then
      for p in /proc/[0-9]*; do
        pid=${p#/proc/}
        cmd=$(rrun "cat $p/cmdline 2>/dev/null" | tr '\0' ' ')
        case "$cmd" in
          *"$PKG"*|*shizuku*|*rish*|*Lin-Shizuku*|*app_process*|*/data/local/tmp/Lin*|*Lin_server*|*Lin_daemon*|*lin.server*) echo "$pid  $cmd" ;;
        esac
      done
    fi
    echo "--- 本包已注册服务（区分保活服务真被杀 / 存活判定误报）---"
    rrun "dumpsys activity services $PKG 2>/dev/null | grep -E 'ServiceRecord|app=|foreground' | head -40"
    echo "--- 本包进程 PID/PPID/身份（存活时长从 /proc/<pid>/stat starttime 辅助判断冷启/重拉）---"
    ps -A -o PID,PPID,USER,NAME 2>/dev/null | grep -E "$PKG|Lin_server" | grep -v grep

    # ---- A1 + B1: starttime 修复版（name=cmdline 首段 basename，comm 双显示） ----
    if [ "$HAS_ROOT" = 1 ]; then
      echo "--- 进程 starttime（clock ticks；name=cmdline 首段 basename，comm 附后）---"
      HZ=$(getconf CLK_TCK 2>/dev/null || echo 100)
      UP=$(awk '{print $1}' /proc/uptime 2>/dev/null)
      echo "uptime_sec=${UP:-?}  CLK_TCK=$HZ"
      for pid in $(ps -A -o PID,NAME 2>/dev/null | grep -E "shizuku|Lin_server" | grep -v grep | awk '{print $1}'); do
        [ -r "/proc/$pid/stat" ] || continue
        st=$(sed 's/.*) //' "/proc/$pid/stat" 2>/dev/null | awk '{print $20}')
        cmd0=$(tr '\0' '\n' < "/proc/$pid/cmdline" 2>/dev/null | head -1)
        name=$(basename "$cmd0" 2>/dev/null)
        comm=$(tr -d '\0' < "/proc/$pid/comm" 2>/dev/null)
        [ -z "$name" ] && name="$comm"
        if [ -n "$st" ]; then
          sec=$(awk -v s="$st" -v h="$HZ" 'BEGIN{printf "%.1f", s/h}')
          echo "pid=$pid name=$name comm=$comm starttime=$st (~${sec}s after boot)"
        fi
      done
    fi
    echo ""

    # ========== 1. Java 崩溃（A2：拆 1a / 1b） ==========
    echo "【1a】本包 FATAL EXCEPTION / 崩溃进程（严格）"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "FATAL EXCEPTION|Process: $PKG|AndroidRuntime: Process: $PKG" \
        | head -60
    echo "【1b】本包进程死亡 / 重建事件"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "am_proc_died.*$PKG|am_kill.*$PKG|am_proc_start.*$PKG|Start proc [0-9]+:$PKG|Force finishing.*$PKG|has died.*$PKG|Killing.*$PKG|lowmemorykiller.*$PKG|oom_kill.*$PKG" \
        | head -60
    echo "--- 系统 LMKD / ActivityManager 杀进程行（全局，定位是否低内存回收）---"
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "Killing [0-9]+:|lowmemorykiller|oom_kill|OutOfMemory|am_kill" \
        | head -40
    echo ""

    # ========== 2. ANR / 无响应（A3：拆 2a / 2b） ==========
    echo "【2a】系统级 ANR 声明（严格）"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "ANR in |not responding|Input dispatching timed out|Application is not responding" \
        | head -40
    echo "【2b】本包相关 ANR 命中"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "ANR in $PKG|$PKG.*ANR|Reason:.*$PKG" \
        | head -40
    echo ""

    # ========== 3a. Binder 桥接链路（C1 补回：Provider/Lin 收发，不过滤级别） ==========
    echo "【3a】Binder 桥接链路（Provider / Lin / Binder 收发，定位管理器是否真正消费 Binder）"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "LinProvider|LinApplication|lin\.Lin|ShizukuProvider|onBinderReceived|BinderContainer|requestBinder|NonProviderProcess|attachApplication|attachApplication 完成|BinderDistributor|BinderSender" \
        | head -150
    echo ""

    # ========== 3. 本应用相关警告/错误 ==========
    echo "【3】$PKG 相关警告/错误"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -E "$PKG|AdbPairingService|ShizukuManager" \
        | grep -iE "error|exception|fail|timeout|denied|fatal| E | W " \
        | head -80
    echo ""

    # ========== 4. 前台服务超时 ==========
    echo "【4】前台服务超时（short-service timeout）"
    line
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -iE "foreground service.*timeout|FOREGROUND_SERVICE_TYPE_SHORT|did not stop" \
        | head -20
    echo ""

    # ========== 4b. #117 开机载体服务 + 广播链路核查 ==========
    echo "【4b】#117 开机载体 BootStarter 驻留 / 广播链路"
    line
    echo "--- dumpsys 中 BootStarter / BootReceiver 记录（自毁后应无 BootStarter 常驻）---"
    rrun "dumpsys activity services $PKG 2>/dev/null | grep -iE 'BootStarter|BootReceiver'"
    echo "--- 广播/载体链路 logcat（BootReceiver 拉起 BootStarter、GoAsync 残留、开机广播；兼看无障碍/进程首棒拉起）---"
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -iE "BootReceiver|BootStarter|BOOT_COMPLETED|GoAsync|boot_auto_start|LinAccessibilityService|onServiceConnected|am_proc_start|Start proc.*$PKG|force-stop|am_kill.*$PKG" | head -80
    echo "--- BOOT_COMPLETED 广播完成 latency（系统侧；completeRealLatency 仍超长即广播未及时 finish）---"
    logcat $BUFS $TFLAG 2>/dev/null \
        | grep -iE "BOOT_COMPLETED_BROADCAST" | head -20
    # ---- A5: 空结果提示 ----
    if [ -z "$(logcat $BUFS $TFLAG 2>/dev/null | grep -iE 'BOOT_COMPLETED_BROADCAST|BootReceiver|BootStarter' | head -1)" ]; then
      echo "（以上全空：6000 行 buffer 已无开机广播，需用 -T 指定开机时刻重跑："
      echo "  sh $0 \"MM-DD HH:MM:SS\"）"
    fi
    echo ""

    # ========== 5. /data/anr 全部 trace 清单 ==========
    echo "【5】/data/anr/ 全部 trace（按时间倒序）"
    line
    rrun "ls -lt /data/anr/ 2>/dev/null | head -20"
    echo ""

    # ========== 6. 逐个 trace 提取 Subject / Cmd line ==========
    echo "【6】各 ANR trace 归属（Subject / Cmd line / Timeout）"
    line
    for f in $(rrun "ls -t /data/anr/anr_* /data/anr/trace_* 2>/dev/null"); do
        echo "== $f"
        rrun "grep -E 'Subject:|Cmd line:|Timeout:|TimeoutStart:' '$f' 2>/dev/null | head -6"
        if rrun "grep -q '$PKG' '$f' 2>/dev/null"; then
            echo "   >> 命中本应用 $PKG"
        fi
        echo ""
    done

    # ========== 6b. 本包 ANR 线程状态与业务栈核查 ==========
    echo "【6b】本包 ANR 线程状态 / 业务栈（区分主线程阻塞 vs 广播超时挂起）"
    line
    LATEST_PKG=""
    for f in $(rrun "ls -t /data/anr/anr_* /data/anr/trace_* 2>/dev/null"); do
        if rrun "grep -q '$PKG' '$f' 2>/dev/null"; then LATEST_PKG="$f"; break; fi
    done
    if [ -n "$LATEST_PKG" ]; then
        echo "文件: $LATEST_PKG"
        echo "--- ANR 类型与超时阈值 ---"
        rrun "grep -E 'Subject:|Timeout:|TimeoutStart:' '$LATEST_PKG' 2>/dev/null"
        echo "--- 线程状态计数（Runnable/BLOCKED 为阻塞；其余多为挂起/空闲）---"
        for st in Runnable "BLOCKED" Waiting TimedWaiting Sleeping Native; do
            n=$(rrun "grep -cE ' $st' '$LATEST_PKG' 2>/dev/null")
            echo "  $st: ${n:-0}"
        done
        echo "--- 本包业务 Java 栈帧（at moe./at lin.server；空=dump 时业务协程未在运行）---"
        rrun "grep -E 'at moe\.|at lin\.server' '$LATEST_PKG' 2>/dev/null | sort -u | head -30"
        echo "--- Binder 等待对象（waiting on / held by / BinderProxy，定位 IPC 挂起）---"
        rrun "grep -E 'waiting on:|held by:|BinderProxy' '$LATEST_PKG' 2>/dev/null | sort -u | head -30"
        echo "--- main 线程完整栈（线程头到下一个线程头；阻塞点以这里为准）---"
        rrun "awk '/^\"main\" /{f=1} f{print} /^\"/ && !/^\"main\" /{if(f)exit}' '$LATEST_PKG' 2>/dev/null | head -45"
        echo "--- 广播 goAsync / finish 事件线索（Debug Store）---"
        rrun "grep -oE 'N:(GoAsync|Rcv|SvcCreate|SvcStart|SvcBind)[^,]*' '$LATEST_PKG' 2>/dev/null | sort -u | head -20"
    else
        echo "无本包 ANR trace"
    fi
    echo ""

    # ========== 7. 最新 ANR trace 头部 ==========
    echo "【7】最新 ANR trace 头部（前 80 行）"
    line
    LATEST=$(rrun "ls -t /data/anr/anr_* /data/anr/trace_* 2>/dev/null | head -1")
    if [ -n "$LATEST" ]; then
        echo "文件: $LATEST"
        rrun "head -80 '$LATEST' 2>/dev/null"
    else
        echo "无 ANR trace 文件"
    fi
    echo ""

    # ========== 8. Native tombstone ==========
    echo "【8】Native tombstone（/data/tombstones）"
    line
    rrun "ls -lt /data/tombstones/ 2>/dev/null | head -10"
    TOMB=$(rrun "ls -t /data/tombstones/tombstone_* 2>/dev/null | head -1")
    if [ -n "$TOMB" ]; then
        echo "== 最新 $TOMB 头部"
        rrun "head -60 '$TOMB' 2>/dev/null"
        # G1: 归属判定——区分本包 native 崩溃与系统进程 native abort
        echo "--- 归属判定（G1）---"
        TB_EXEC=$(rrun "grep -E '^Executable:' '$TOMB' 2>/dev/null | head -1")
        TB_CMD=$(rrun "grep -E '^Cmdline:' '$TOMB' 2>/dev/null | head -1")
        TB_UID=$(rrun "grep -E '^uid:' '$TOMB' 2>/dev/null | head -1")
        echo "$TB_EXEC"; echo "$TB_CMD"; echo "$TB_UID"
        if echo "$TB_EXEC $TB_CMD" | grep -qE "$PKG|Lin_server|Lin_daemon|rish|lin\.server"; then
            echo "  ⚠ 命中本包关键词：疑似本包 native 崩溃，需回溯栈帧"
        elif echo "$TB_EXEC $TB_CMD" | grep -qE 'adbd|system_server|zygote|surfaceflinger|installd|servicemanager|vold|netd|keystore|media\.|thermalserviced'; then
            echo "  ✓ 系统进程 native abort（非本包代码），无需在 App 侧修复"
        else
            echo "  ? 未命中本包关键词也未识别为常见系统进程（app_process/其它），需人工核对栈帧归属"
        fi
    else
        echo "无 native tombstone"
    fi
    echo ""

    # ========== 9. 服务端落盘日志异常摘要 ==========
    echo "【9】服务端落盘日志异常摘要（$SERVER_LOG_DIR）"
    line
    rrun "ls -l $SERVER_LOG_DIR 2>/dev/null"
    for lf in Lin_server_runtime.log Lin_user_service.log Lin_user_service_stderr.log Lin_server_launch.log; do
        echo "--- $lf"
        rrun "grep -iE 'Exception|Error|FATAL|超时|timeout|DeadObject|Caused by' '$SERVER_LOG_DIR/$lf' 2>/dev/null | tail -30"
    done
    echo "--- Lin_server_runtime.log 首/末行时间戳（判断是否被轮转截断）---"
    rrun "echo '首行:'; head -1 '$SERVER_LOG_DIR/Lin_server_runtime.log' 2>/dev/null; echo '末行:'; tail -1 '$SERVER_LOG_DIR/Lin_server_runtime.log' 2>/dev/null"
    rrun "if [ -f '$SERVER_LOG_DIR/Lin_server_launch.log' ]; then echo 'launch 最新阶段:'; tail -6 '$SERVER_LOG_DIR/Lin_server_launch.log' 2>/dev/null; fi"
    echo "--- Lin_server_runtime.log 尾部 60 行原文（客户端死亡回调 / attach / 权限变更时序）---"
    rrun "tail -60 '$SERVER_LOG_DIR/Lin_server_runtime.log' 2>/dev/null"
    echo "--- 授权链路关键行（请求 / 回执 / 通知客户端 / 建配置 / record 命中，定位弹窗两次生效）---"
    rrun "grep -E 'requestPermission|dispatchPermission|notifyPermission|createConfig|已创建配置|已授权|权限状态|recordFound|attachApplication|bindApplication|授权已写库|主动投递|权限请求' '$SERVER_LOG_DIR/Lin_server_runtime.log' 2>/dev/null | tail -80"
    echo ""

    # ========== 9b. Lin_user_service 初始化 NPE 完整栈核查（A4 + B2 增强） ==========
    echo "【9b】Lin_user_service Application 初始化 NPE 完整栈核查"
    line
    NPE_LOG="$SERVER_LOG_DIR/Lin_user_service.log"
    NPE_ERR="$SERVER_LOG_DIR/Lin_user_service_stderr.log"
    echo "--- stderr 全文（若栈落此处）---"
    rrun "tail -80 '$NPE_ERR' 2>/dev/null"
    echo "--- NPE 时间戳（最近 5 次）---"
    NPE_TIMES=$(rrun "grep -E '无法初始化 Application' '$NPE_LOG' 2>/dev/null | tail -5 | awk '{print \$1, \$2}'")
    echo "${NPE_TIMES:-（无）}"
    echo "--- stderr 是否含 Java 栈帧（判断 stderr 是否被配置为落 Java 栈）---"
    NPE_STK=$(rrun "grep -cE 'at (moe|lin)\.|Exception|Caused by' '$NPE_ERR' 2>/dev/null")
    echo "命中行数: ${NPE_STK:-0}"
    echo "--- 结论 ---"
    if [ "${NPE_STK:-0}" -gt 0 ] 2>/dev/null; then
      echo "stderr 已含 Java 栈，可直接看 Lin_user_service_stderr.log"
    else
      echo "stderr 只有 starter 输出，Java 栈未落盘"
      echo "  → 要拿完整 NPE 栈，用 capture-npe-attach.sh 实时抓（复现时运行）"
    fi
    echo "--- 逐时间点回溯 logcat（注意：仅在该时刻未滚出 buffer 时有效）---"
    if [ -n "$NPE_TIMES" ]; then
      echo "$NPE_TIMES" | while read -r d t; do
        [ -z "$d" ] && continue
        ts_sec=$(echo "$t" | cut -d. -f1)
        echo "== NPE @ $d $ts_sec"
        logcat -b main -b system -b crash -T "$d $ts_sec.000" -t 300 2>/dev/null \
            | grep -E "AndroidRuntime|NullPointerException|System.err|at .*\.|Caused by|无法初始化|moe\.shizuku|rikka\.appops|Lin_user" \
            | head -50
        echo ""
      done
      echo "（若上述为空：该时刻 logcat 已滚出 buffer，用 capture-npe-attach.sh 实时抓）"
    else
      echo "（无 NPE 时间戳，跳过）"
    fi
    echo ""

    # ========== 9c. Shizuku 客户端死亡 / 重复 attach 汇总（B3 新增） ==========
    echo "【9c】Shizuku 客户端死亡 / 重复 attach 汇总"
    line
    RT="$SERVER_LOG_DIR/Lin_server_runtime.log"
    echo "--- ClientManager 客户端死亡（最近 30 条）---"
    rrun "grep -E 'Shizuku 客户端死亡' '$RT' 2>/dev/null | tail -30"
    echo "--- attach/bind 重复计数（同 uid+pid 出现 >1 即重复，最近 30 条）---"
    rrun "grep -E 'attachApplication: uid=|bindApplication 成功' '$RT' 2>/dev/null \
      | sed -E 's/.*(attach|bind)Application.*uid=([0-9]+), pid=([0-9]+).*/\1 uid=\2 pid=\3/' \
      | sort | uniq -c | sort -rn | head -30"
    echo "--- BinderSender 无关联包名 uid（残留授权补发失败，无害告警；v4.2 E4）---"
    rrun "grep -E '没有关联包名' '$RT' 2>/dev/null \
      | sed -E 's/.*uid=([0-9]+).*/uid=\1/' | sort | uniq -c | sort -rn"
    echo ""

    # ========== 9d. 安全 APK 目录属主/权限取证（G2） ==========
    echo "【9d】安全 APK 目录取证（对照「路径所有者不匹配」告警）"
    line
    SAFE_DIR="/data/local/tmp/Lin-Shizuku/Lin/Apk"
    SAFE_FILE="$SAFE_DIR/Lin_safe.apk"
    echo "--- Lin_server 进程行（取其 uid 与目录属主对照）---"
    rrun "ps -A 2>/dev/null | grep -E 'Lin_server|Lin_daemon' | grep -v grep"
    echo "--- 目录: $SAFE_DIR ---"
    if [ -L "$SAFE_DIR" ]; then
        echo "  ⚠ 符号链接（安全策略拒绝跟随）"
    elif [ -d "$SAFE_DIR" ]; then
        rrun "ls -ld '$SAFE_DIR' 2>/dev/null"
        rrun "stat -c '%u:%g mode=%a' '$SAFE_DIR' 2>/dev/null"
    else
        echo "  目录不存在（首次启动待创建）"
    fi
    echo "--- 文件: $SAFE_FILE ---"
    if [ -e "$SAFE_FILE" ]; then
        rrun "ls -l '$SAFE_FILE' 2>/dev/null"
        rrun "stat -c '%u:%g mode=%a' '$SAFE_FILE' 2>/dev/null"
    else
        echo "  Lin_safe.apk 不存在（首次启动待拷贝）"
    fi
    echo "--- 对照：目录属主应与 Lin_server 运行 uid 一致；不一致即触发「路径所有者不匹配」并回退原路径 ---"
    echo ""

    # ========== 10. 应用日志目录 ==========
    echo "【10】应用日志目录"
    line
    EXT="/storage/emulated/0/Android/data/$PKG"
    echo "--- 外部专属 files/（统一诊断 日志.log 在此）---"
    rrun "ls -l $EXT/files/ 2>/dev/null"
    echo "--- 外部 cache/Logs/（模块安装/执行日志）---"
    rrun "ls -l $EXT/cache/Logs/ 2>/dev/null"
    echo "--- 公共导出 /storage/emulated/0/Lin-Shizuku/logs/ ---"
    rrun "ls -l /storage/emulated/0/Lin-Shizuku/logs/ 2>/dev/null"
    echo "--- 内部私有兜底 /data/data/$PKG/files/ ---"
    rrun "ls -l /data/data/$PKG/files/ 2>/dev/null"
    echo "--- 日志.log 异常行摘要（外部优先，内部兜底）---"
    rrun "grep -iE 'Exception|Error|FATAL|失败|超时|timeout|denied' '$EXT/files/日志.log' 2>/dev/null | tail -30"
    rrun "grep -iE 'Exception|Error|FATAL|失败|超时|timeout|denied' '/data/data/$PKG/files/日志.log' 2>/dev/null | tail -30"
    echo "--- 日志.log 末尾 60 行原文（启动/配对时序上下文）---"
    rrun "tail -60 '$EXT/files/日志.log' 2>/dev/null"
    echo ""

    # ========== 10b. 诊断日志断更核查 ==========
    echo "【10b】诊断日志断更核查（外部 vs 内部兜底，对照当前时间）"
    line
    EXT_LOG="$EXT/files/日志.log"
    INT_LOG="/data/data/$PKG/files/日志.log"
    echo "--- 当前设备时间（对照日志最后一行时间戳，判断是否断更）---"
    date
    echo "--- 外部 日志.log：mtime / 大小 / 末尾 3 行 ---"
    rrun "ls -l '$EXT_LOG' 2>/dev/null"
    rrun "tail -3 '$EXT_LOG' 2>/dev/null"
    echo "--- 内部兜底 日志.log：mtime / 大小 / 末尾 3 行（外部不可用时应回退到此）---"
    rrun "ls -l '$INT_LOG' 2>/dev/null"
    rrun "tail -3 '$INT_LOG' 2>/dev/null"
    echo "--- 内部 files/ 全部条目（确认兜底目录是否被写入）---"
    rrun "ls -la /data/data/$PKG/files/ 2>/dev/null"
    # ---- B4: 内部兜底缺失判定 ----
    if [ ! -f "/data/data/$PKG/files/日志.log" ]; then
      echo "  ⚠ 内部兜底 /data/data/$PKG/files/日志.log 不存在 → fallbackDir 未实现写入"
    fi
    echo "--- 本轮开机自启结果行（[开机自启]，外部+内部都查）---"
    rrun "grep -E '开机自启|BootStarter|BootReceiver' '$EXT_LOG' 2>/dev/null | tail -10"
    rrun "grep -E '开机自启|BootStarter|BootReceiver' '$INT_LOG' 2>/dev/null | tail -10"
    echo ""

    # ========== 10c. 配对/授权持久化状态摘要（G3） ==========
    echo "【10c】配对 / 授权持久化状态摘要（shared_prefs）"
    line
    SP="/data/user/0/$PKG/shared_prefs"
    echo "--- pair_state.xml（配对标记；time 为毫秒时间戳）---"
    PS="$SP/pair_state.xml"
    if [ -f "$PS" ]; then
        rrun "cat '$PS' 2>/dev/null"
        PST=$(rrun "grep -oE 'pair_success_time\" value=\"[0-9]+' '$PS' | grep -oE '[0-9]+'")
        if [ -n "$PST" ]; then
            PST_SEC=$((PST/1000))
            HUMAN=$(date -d @$PST_SEC '+%Y-%m-%d %H:%M:%S' 2>/dev/null)
            if [ -z "$HUMAN" ]; then
                HUMAN=$(date -d "1970-01-01 00:00:00 UTC +$PST_SEC seconds" '+%Y-%m-%d %H:%M:%S' 2>/dev/null)
            fi
            if [ -n "$HUMAN" ]; then
                echo "  pair_success_time 可读时间: $HUMAN（${PST} ms / ${PST_SEC} s）"
            else
                echo "  pair_success_time: ${PST} ms（${PST_SEC} s；设备 date 不支持 epoch 换算）"
            fi
        fi
        echo "  注：清除残留标记时应连带删除 pair_success_time / last_pairing_port，避免旧值残留"
    else
        echo "  无 pair_state.xml"
    fi
    echo "--- auth_state.xml 授权 uid 计数 ---"
    AU="$SP/auth_state.xml"
    if [ -f "$AU" ]; then
        AU_N=$(rrun "grep -c 'uid_' '$AU' 2>/dev/null")
        echo "  授权条目数: ${AU_N:-0}"
        rrun "grep -oE 'uid_[0-9]+' '$AU' 2>/dev/null | sort -u | tr '\n' ' '"
        echo ""
    else
        echo "  无 auth_state.xml"
    fi
    echo "--- Lin_server.xml 授权包清单 ---"
    LS="$SP/Lin_server.xml"
    if [ -f "$LS" ]; then
        rrun "grep -oE '[a-zA-Z0-9._-]+(\.[a-zA-Z0-9._-]+)+' '$LS' 2>/dev/null | sort -u | tr '\n' ' '"
        echo ""
    else
        echo "  无 Lin_server.xml"
    fi
    echo ""

    echo "================================================"
    echo " 诊断完成"
    echo "================================================"
}

# ============================================================
# 工具函数（来自 pack_shizuku_logs.sh v6）
# ============================================================

find_busybox() {
    for _bb in /data/adb/magisk/busybox /data/adb/ksu/bin/busybox \
               /data/adb/ap/bin/busybox \
               /data/adb/modules/busybox-ndk/system/bin/busybox \
               /system/xbin/busybox /system/bin/busybox; do
        [ -x "$_bb" ] && { echo "$_bb"; return 0; }
    done
    command -v busybox 2>/dev/null
}

extract_xz_tar() {
    _arc="$1"
    _dst="$2"
    _bb="$3"
    _base="${_arc%.xz}"

    if tar -xJf "$_arc" -C "$_dst" 2>/dev/null; then
        echo "  [✓] tar -xJf 解压成功"; return 0
    fi
    echo "  [-] tar -xJf 不支持/失败"

    if [ -n "$_bb" ] && "$_bb" tar -xJf "$_arc" -C "$_dst" 2>/dev/null; then
        echo "  [✓] busybox tar -xJf 解压成功"; return 0
    fi
    echo "  [-] busybox tar -xJf 失败"

    if [ -n "$_bb" ] && "$_bb" --list 2>/dev/null | tr ' ' '\n' | grep -qx unxz; then
        if "$_bb" unxz -c "$_arc" > "$_base" 2>/dev/null && [ -s "$_base" ]; then
            if tar -xf "$_base" -C "$_dst" 2>/dev/null; then
                echo "  [✓] busybox unxz + tar 解压成功"
                rm -f "$_base"; return 0
            fi
        fi
    fi
    echo "  [-] busybox unxz 不可用/失败"

    if [ -n "$_bb" ] && "$_bb" --list 2>/dev/null | tr ' ' '\n' | grep -qx xz; then
        if "$_bb" xz -dc "$_arc" > "$_base" 2>/dev/null && [ -s "$_base" ]; then
            if tar -xf "$_base" -C "$_dst" 2>/dev/null; then
                echo "  [✓] busybox xz -dc + tar 解压成功"
                rm -f "$_base"; return 0
            fi
        fi
    fi
    echo "  [-] busybox xz 不可用/失败"

    if [ -n "$_bb" ] && "$_bb" --list 2>/dev/null | tr ' ' '\n' | grep -qx xzcat; then
        if "$_bb" xzcat "$_arc" > "$_base" 2>/dev/null && [ -s "$_base" ]; then
            if tar -xf "$_base" -C "$_dst" 2>/dev/null; then
                echo "  [✓] busybox xzcat + tar 解压成功"
                rm -f "$_base"; return 0
            fi
        fi
    fi
    echo "  [-] busybox xzcat 不可用/失败"

    if command -v toybox >/dev/null 2>&1; then
        if toybox --long 2>/dev/null | grep -qw xzcat; then
            if toybox xzcat "$_arc" > "$_base" 2>/dev/null && [ -s "$_base" ]; then
                if tar -xf "$_base" -C "$_dst" 2>/dev/null; then
                    echo "  [✓] toybox xzcat + tar 解压成功"
                    rm -f "$_base"; return 0
                fi
            fi
        fi
    fi
    echo "  [-] toybox xzcat 不可用/失败"

    for _py in /data/data/com.termux/files/usr/bin/python3 python3 python; do
        if [ -x "$_py" ] || command -v "$_py" >/dev/null 2>&1; then
            _pyscr="/data/local/tmp/.ex_xz_$$.py"
            cat > "$_pyscr" <<'PYEOF'
import tarfile, sys
try:
    with tarfile.open(sys.argv[1], 'r:xz') as t:
        t.extractall(sys.argv[2])
except Exception as e:
    sys.stderr.write("py: %s\n" % e); sys.exit(1)
PYEOF
            if "$_py" "$_pyscr" "$_arc" "$_dst" 2>/dev/null; then
                echo "  [✓] Python tarfile 解压成功"
                rm -f "$_pyscr"; return 0
            fi
            rm -f "$_pyscr"
        fi
    done
    echo "  [-] Python 不可用/失败"

    return 1
}

ensure_7zz() {
    if [ -x "$SEVEN_Z" ] && "$SEVEN_Z" i >/dev/null 2>&1; then
        echo "[*] 7zz 已就绪，复用: $SEVEN_Z"
        return 0
    fi

    ARCH=$(getprop ro.product.cpu.abi 2>/dev/null)
    case "$ARCH" in
        arm64*)   PKGARCH="arm64" ;;
        armeabi*) PKGARCH="arm"   ;;
        x86_64*)  PKGARCH="x64"   ;;
        x86*)     PKGARCH="x86"   ;;
        *) echo "[!] 未知架构: ${ARCH:-unknown}"; return 1 ;;
    esac
    echo "[*] 设备架构: $ARCH -> linux-$PKGARCH"

    VER="26.06"; VERNUM="2606"
    PKG="7z${VERNUM}-linux-${PKGARCH}.tar.xz"

    BBX=$(find_busybox)
    if [ -n "$BBX" ]; then
        echo "[*] busybox: $BBX"
        echo "[*] 相关 applet 检查:"
        "$BBX" --list 2>/dev/null | tr ' ' '\n' \
            | grep -E '^(wget|unxz|xz|xzcat|lzma|tar)$' | sort | sed 's/^/    /'
    fi

    DL_CMD=""
    if command -v curl >/dev/null 2>&1; then
        DL_CMD="curl -L --fail --connect-timeout 20 --max-time 300 -o"
        echo "[*] 使用 curl"
    elif command -v wget >/dev/null 2>&1; then
        DL_CMD="wget -T 20 -O"
        echo "[*] 使用 wget"
    elif [ -n "$BBX" ] && "$BBX" --list 2>/dev/null | tr ' ' '\n' | grep -qx wget; then
        DL_CMD="$BBX wget -T 20 -O"
        echo "[*] 使用 busybox wget"
    fi
    if [ -z "$DL_CMD" ]; then
        echo "[!] 没有任何可用下载工具"
        return 1
    fi

    DL="/data/local/tmp/.7z_dl_$$.tar.xz"
    EXTRACT="/data/local/tmp/.7z_ex_$$"
    rm -f "$DL"; rm -rf "$EXTRACT"; mkdir -p "$EXTRACT"

    URLS="
https://github.com/ip7z/7zip/releases/download/${VER}/${PKG}
https://7-zip.org/a/${PKG}
"
    ok=0
    OLDIFS="$IFS"; IFS='
'
    for URL in $URLS; do
        IFS="$OLDIFS"; [ -z "$URL" ] && continue
        echo "[*] 下载: $URL"
        if $DL_CMD "$DL" "$URL" 2>/dev/null && [ -s "$DL" ]; then
            ok=1; break
        fi
        rm -f "$DL"
    done
    IFS="$OLDIFS"

    if [ "$ok" -ne 1 ]; then
        echo "[!] 所有下载源都失败"
        rm -f "$DL"; rm -rf "$EXTRACT"
        return 1
    fi
    echo "[*] 下载完成，大小: $(ls -l "$DL" | awk '{print $5}') 字节"

    echo "[*] 开始尝试解压 tar.xz ..."
    if ! extract_xz_tar "$DL" "$EXTRACT" "$BBX"; then
        echo
        echo "[!] 所有解压方式全部失败"
        echo "    下载的包保留在: $DL"
        echo "    最简单的做法（电脑端）："
        echo "      1) 下载 https://github.com/ip7z/7zip/releases/download/${VER}/${PKG}"
        echo "      2) 解压出 7zzs"
        echo "      3) adb push 7zzs /data/local/tmp/7zz"
        echo "      4) adb shell su -c 'chmod 755 /data/local/tmp/7zz'"
        echo "      5) 重跑本脚本"
        rm -rf "$EXTRACT"
        return 1
    fi
    rm -f "$DL"

    BIN_SRC=""
    if [ -f "$EXTRACT/7zzs" ]; then
        BIN_SRC="$EXTRACT/7zzs"; echo "[*] 选择静态版 7zzs"
    elif [ -f "$EXTRACT/7zz" ]; then
        BIN_SRC="$EXTRACT/7zz"; echo "[*] 选择动态版 7zz"
    else
        echo "[!] 解压包里没有 7zz / 7zzs"
        ls -la "$EXTRACT"
        rm -rf "$EXTRACT"
        return 1
    fi

    cp -f "$BIN_SRC" "$SEVEN_Z" && chmod 755 "$SEVEN_Z" \
        || { echo "[!] 复制/赋权失败"; rm -rf "$EXTRACT"; return 1; }
    rm -rf "$EXTRACT"

    if "$SEVEN_Z" i >/dev/null 2>&1; then
        echo "[✓] 7zz 部署成功: $SEVEN_Z"
        return 0
    fi

    echo "[!] 7zz 无法在本机运行（动态链接与 bionic 不兼容？）"
    rm -f "$SEVEN_Z"
    return 1
}

copy_dir() {
    _s="$1"; _d="$2"
    if [ -d "$_s" ]; then
        mkdir -p "$_d"
        cp -af "$_s"/. "$_d"/ 2>/dev/null
        echo "[+] 复制: $_s"
    elif [ -e "$_s" ]; then
        mkdir -p "$(dirname "$_d")"
        cp -af "$_s" "$_d" 2>/dev/null
        echo "[+] 复制(文件): $_s"
    else
        echo "[-] 跳过(不存在): $_s"
    fi
}

# ============================================================
# 1) 先运行诊断，报告写入 TMP_DIR（会一起打包）
# ============================================================
REPORT_NAME="check-crash-report_$(date +%Y%m%d_%H%M%S).txt"
REPORT_FILE="$TMP_DIR/$REPORT_NAME"

echo "[*] 开始诊断，报告将保存为: $REPORT_NAME"
echo ""

if command -v tee >/dev/null 2>&1; then
    run_diagnostic 2>&1 | tee "$REPORT_FILE"
else
    run_diagnostic > "$REPORT_FILE" 2>&1
    echo "[i] 诊断输出已写入: $REPORT_FILE"
fi
echo ""

# ============================================================
# 2) 确保 7zz；失败则单独保存诊断报告后退出
# ============================================================
if ! ensure_7zz; then
    echo
    echo "[!] 无法部署 7zz，无法打包"
    mkdir -p "$OUT_DIR"
    if cp -f "$REPORT_FILE" "$OUT_DIR/$REPORT_NAME" 2>/dev/null; then
        echo "[i] 诊断报告已单独保存: $OUT_DIR/$REPORT_NAME"
    fi
    exit 1
fi

# ============================================================
# 3) 复制三个源目录（保留原始路径）
# ============================================================
copy_dir "$SRC1" "$TMP_DIR$SRC1"
copy_dir "$SRC2" "$TMP_DIR$SRC2"
copy_dir "$SRC3" "$TMP_DIR$SRC3"

# ============================================================
# 3b) 取证材料：原始 logcat 转储 + anr trace / tombstone 副本（C1/C2）
# ============================================================
mkdir -p "$TMP_DIR/data/logcat" "$TMP_DIR/data/anr" "$TMP_DIR/data/tombstones"

# C1/E1: logcat 分 buffer 独立落盘 + 合并全量转储（不经 grep；漏抓的桥接/死亡行可回溯）
LOG_DIR="$TMP_DIR/data/logcat"
echo "[*] 转储原始 logcat -> data/logcat/"
: > "$LOG_DIR/logcat_dump.txt"
EMPTY_BUFS=""
for buf in main system crash; do
    bf="$LOG_DIR/logcat_$buf.txt"
    logcat -d -b "$buf" 2>/dev/null > "$bf" || true
    if [ -s "$bf" ]; then
        ln=$(wc -l < "$bf")
        first=$(grep -v 'beginning of' "$bf" | head -1 | cut -c1-24)
        last=$(tail -1 "$bf" | cut -c1-24)
        echo "[✓] logcat -b $buf: ${ln} 行（${first} ~ ${last}）"
        cat "$bf" >> "$LOG_DIR/logcat_dump.txt"
    else
        echo "[-] logcat -b $buf: 空或该 buffer 不存在"
        : > "$bf"
        EMPTY_BUFS="$EMPTY_BUFS $buf"
    fi
done
# E1 兜底：任一 buffer 取空时，额外落一份 -b all 全量副本（system 在部分机型改名/并入 main）
if [ -n "$EMPTY_BUFS" ]; then
    logcat -d -b all 2>/dev/null > "$LOG_DIR/logcat_all.txt" || true
    if [ -s "$LOG_DIR/logcat_all.txt" ]; then
        echo "[✓] 空 buffer（$EMPTY_BUFS）已用 -b all 兜底: logcat_all.txt $(wc -l < "$LOG_DIR/logcat_all.txt") 行"
    fi
fi
# 逐 buffer 均空时，all 副本并入 dump
if [ ! -s "$LOG_DIR/logcat_dump.txt" ] && [ -s "$LOG_DIR/logcat_all.txt" ]; then
    cat "$LOG_DIR/logcat_all.txt" > "$LOG_DIR/logcat_dump.txt"
fi
if [ -s "$LOG_DIR/logcat_dump.txt" ]; then
    echo "[✓] logcat 合并转储: $(wc -l < "$LOG_DIR/logcat_dump.txt") 行"
else
    echo "[-] logcat 转储为空（buffer 已清或无日志）"
fi

# E2: 本包精简副本（包名 + 桥接 tag + 本包 uid 预过滤；全量 dump 保留）
PKG_SRC="$LOG_DIR/logcat_dump.txt"
[ ! -s "$PKG_SRC" ] && PKG_SRC="$LOG_DIR/logcat_all.txt"
grep -E "$PKG|LinProvider|LinApplication|lin\.Lin|ShizukuProvider|onBinderReceived|BinderContainer|requestBinder|NonProviderProcess|attachApplication|BinderDistributor|BinderSender|ShizukuManager|AdbPairingService|uid=10354" \
    "$PKG_SRC" 2>/dev/null > "$LOG_DIR/logcat_pkg.txt" || true
echo "[✓] 本包精简副本 logcat_pkg.txt: $(wc -l < "$LOG_DIR/logcat_pkg.txt") 行"

# C2: 命中本包的 anr trace 全文入包；未命中的 trace 只在诊断报告列清单，避免包体过大
echo "[*] 收集命中本包的 ANR trace -> data/anr/"
ANR_COUNT=0
for f in $(rrun "ls -t /data/anr/anr_* /data/anr/trace_* 2>/dev/null"); do
    if rrun "grep -q '$PKG' '$f' 2>/dev/null"; then
        if cp -af "$f" "$TMP_DIR/data/anr/" 2>/dev/null; then
            sz=$(ls -l "$f" 2>/dev/null | awk '{print $5}')
            echo "[✓] $(basename "$f") (${sz:-?}B)"
            ANR_COUNT=$((ANR_COUNT+1))
        fi
    fi
done
[ "$ANR_COUNT" -eq 0 ] && echo "[-] 无命中本包的 ANR trace"

# 最新一份 tombstone 一并入包（native crash 时本体在手）
TOMB=$(rrun "ls -t /data/tombstones/tombstone_* 2>/dev/null | head -1")
if [ -n "$TOMB" ]; then
    cp -af "$TOMB" "$TMP_DIR/data/tombstones/" 2>/dev/null \
        && echo "[✓] tombstone: $(basename "$TOMB")"
fi

if [ -z "$(ls -A "$TMP_DIR" 2>/dev/null)" ]; then
    echo "[!] 三个源目录与取证材料都不存在或为空，无内容可打包"
    exit 1
fi

# ============================================================
# 4) 用 7zz 生成 .zip
# ============================================================
mkdir -p "$OUT_DIR" || { echo "[!] 无法创建 $OUT_DIR"; exit 1; }
rm -f "$OUT_ZIP"

echo "[*] 开始打包 -> $OUT_ZIP"
if ( cd "$TMP_DIR" && "$SEVEN_Z" a -tzip -mx=5 -bso0 -bsp0 "$OUT_ZIP" . ); then
    if [ -s "$OUT_ZIP" ]; then
        echo "[✓] 打包完成: $OUT_ZIP"
        ls -lh "$OUT_ZIP"
        echo "[i] 内含诊断报告: $REPORT_NAME"
        echo "[i] 取证材料: data/logcat/logcat_dump.txt（分 buffer 合并全量转储）"
        echo "[i] 取证材料: data/logcat/logcat_main.txt / logcat_system.txt / logcat_crash.txt"
        [ -f "$LOG_DIR/logcat_all.txt" ] && echo "[i] 取证材料: data/logcat/logcat_all.txt（空 buffer 的 -b all 兜底副本）"
        echo "[i] 取证材料: data/logcat/logcat_pkg.txt（本包 + 桥接 tag 精简副本）"
        echo "[i] 取证材料: data/anr/（命中本包的 ANR trace 全文）"
        echo "[i] 取证材料: data/tombstones/（最新 native tombstone，报告【8】已判归属）"
        echo "[i] 取证材料: data/user/0/$PKG/shared_prefs/（配对/授权/服务端持久化状态，报告【10c】摘要）"
        if [ -s "$LOG_DIR/logcat_dump.txt" ]; then
            d_first=$(grep -v 'beginning of' "$LOG_DIR/logcat_dump.txt" | head -1 | cut -c1-24)
            d_last=$(tail -1 "$LOG_DIR/logcat_dump.txt" | cut -c1-24)
            echo "[i] logcat 现存时段: ${d_first} ~ ${d_last}"
            echo "[i] 若事发时段不在此范围（旧残留/已滚出环），需 -C 清 buffer 后当场复现再抓"
        fi
        [ -f "$OUT_DIR/Logs.tar.gz" ] && echo "[i] 旧的 Logs.tar.gz 可自行删除"
        exit 0
    fi
fi

echo "[!] 7zz 打包失败"
exit 1