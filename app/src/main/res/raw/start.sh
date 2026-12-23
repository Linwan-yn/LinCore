#!/system/bin/sh
# LinCore 启动脚本（由 App 自动生成并刷新，请勿手动修改）
#
# 以 app_process 直连本应用 base.apk 启动服务端，进程名 Lin_server，
# 与旧版 Stellar 服务物理隔离，可共存互不干扰。
#
# 改动前必读（这几条都是真机上踩过的）：
#  1. 先启后停：先拉起新进程，确认新进程真实存活后再清理旧进程；新进程没起来就保留旧服务，
#     脚本不能反过来把服务关掉。
#  2. setsid 脱离会话/进程组：App 脚本执行器超时销毁进程树、系统关闭「无线调试」时按 shell
#     会话清理，都会连坐杀掉仍挂在会话里的服务端。
#  3. launch.log 只追加（>>），绝不能覆盖（>）。服务端 Java 侧和 native starter 都按 O_APPEND
#     写这个文件；脚本用 > 截断会把历史启动记录（构建指纹、启动时刻）清空，覆盖安装后的
#     「旧版本还在跑」判断随之失效。
#  4. 进程按 comm 精确匹配（ps -A -o PID,NAME + awk）。pgrep -x 在部分 toybox 上不支持 -x，
#     会退化成模糊匹配，把命令行里带 Lin_server 的宿主进程一起算进来。
#  5. 同一时刻只允许一个启动流程（mkdir 锁）。首页「重启服务」、配对完成、进程守护可能并发触发，
#     两个流程交错会互杀刚拉起的实例。

ROOT=/data/local/tmp/LinCore
LOG_DIR=$ROOT/Lin/log
LAUNCH=$LOG_DIR/Lin_server_launch.log
LOCK=$ROOT/.start.lock
APK="%%%APK_PATH%%%"
SELF_UID=$(id -u 2>/dev/null)

mkdir -p "$LOG_DIR" 2>/dev/null
# 0777：root umask 022 会建成 root:root 0755，导致 shell(uid 2000) 后续写脚本/日志被拒
chmod 0777 "$ROOT" "$ROOT/Lin" "$LOG_DIR" 2>/dev/null

# ---- 启动锁 ----
if ! mkdir "$LOCK" 2>/dev/null; then
  LOCK_MTIME=$(stat -c %Y "$LOCK" 2>/dev/null)
  NOW=$(date +%s 2>/dev/null)
  AGE=999
  if [ -n "$LOCK_MTIME" ] && [ -n "$NOW" ]; then AGE=$((NOW - LOCK_MTIME)); fi
  if [ "$AGE" -ge 0 ] && [ "$AGE" -lt 90 ]; then
    echo "已有启动流程在执行（锁存在 ${AGE} 秒），本次跳过"
    exit 0
  fi
  # 锁超过 90 秒：上次流程多半异常退出（被系统杀/断电），清掉重来
  echo "清理陈旧启动锁（存在 ${AGE} 秒）"
  rmdir "$LOCK" 2>/dev/null
  mkdir "$LOCK" 2>/dev/null || { echo "启动失败：无法获取启动锁 $LOCK"; exit 1; }
fi
trap 'rmdir "$LOCK" 2>/dev/null' EXIT INT TERM

echo "开始启动 LinCore 服务..."

# ---- 旧运行时根目录迁移 ----
# 仅当 /data/local/tmp/Lin-Shizuku 存在时执行。整体 rename 优先（新目录还不存在，最常见）；
# 新目录已存在则逐项并入、同名不覆盖，避免把已经升级过的数据退回旧版。
if [ -d /data/local/tmp/Lin-Shizuku ]; then
  echo "检测到旧目录，迁移到 /data/local/tmp/LinCore ..."
  if [ ! -d "$ROOT" ] && mv /data/local/tmp/Lin-Shizuku "$ROOT" 2>/dev/null; then
    echo "迁移完成（整体改名）"
  else
    mkdir -p "$ROOT" 2>/dev/null
    for x in /data/local/tmp/Lin-Shizuku/*; do
      [ -e "$x" ] || continue
      b=${x##*/}
      if [ -e "$ROOT/$b" ]; then
        # 同名已存在：只合并目录内容，不覆盖已有文件
        if [ -d "$x" ] && [ -d "$ROOT/$b" ]; then
          cp -a "$x/." "$ROOT/$b/" 2>/dev/null
        fi
      else
        mv "$x" "$ROOT/$b" 2>/dev/null || cp -a "$x" "$ROOT/$b" 2>/dev/null
      fi
    done
    rm -rf /data/local/tmp/Lin-Shizuku 2>/dev/null
    echo "迁移完成（逐项合并）"
  fi
  chmod 0777 "$ROOT" "$ROOT/Lin" "$LOG_DIR" 2>/dev/null
fi

# ---- 解析当前安装包 ----
# 覆盖安装后 /data/app 下的随机目录名会变，内置路径可能失效。
# 依次尝试：内置路径 → pm path 实时解析 → /data/app 扫描。
if [ ! -f "$APK" ]; then
  echo "内置 APK 路径已失效（$APK），动态解析当前安装包..."
  RESOLVED=$(pm path lin.core 2>/dev/null | grep '/base.apk$' | head -1 | cut -d: -f2)
  [ -n "$RESOLVED" ] && [ -f "$RESOLVED" ] && APK="$RESOLVED"
fi
if [ ! -f "$APK" ]; then
  RESOLVED=$(find /data/app -maxdepth 4 -name base.apk -path '*lin.core*' 2>/dev/null | head -1)
  [ -n "$RESOLVED" ] && [ -f "$RESOLVED" ] && APK="$RESOLVED"
fi
if [ ! -f "$APK" ]; then
  echo "启动失败：未找到本应用 base.apk（内置路径: $APK）"
  echo "请重新打开 LinCore 应用后再试；若仍失败，重启手机后重新激活服务"
  exit 1
fi
echo "APK 路径: $APK"

# ---- 枚举旧进程（先不杀）----
list_pids() {
  ps -A -o PID,NAME 2>/dev/null | awk -v n="$1" '$1 ~ /^[0-9]+$/ && $2 == n { printf "%s ", $1 }'
}
OLD_ALL=""
for name in Lin_server Stellar_server Lin_daemon Stellar_daemon; do
  for p in $(list_pids "$name"); do
    [ "$p" = "$$" ] && continue
    OLD_ALL="$OLD_ALL $p"
  done
done
[ -n "$OLD_ALL" ] && echo "旧进程:$OLD_ALL"

# ---- 启动新进程 ----
echo "启动新服务进程（先启后停）..."
# 分隔行写给取证用：谁拉起的、什么身份、哪个 APK。时间格式与 Java 侧一致，便于按行解析。
echo "=== start.sh 拉起 $(date '+%m-%d %H:%M:%S.000') uid=${SELF_UID:-?} apk=$APK ===" >> "$LAUNCH"
# 显式 -Djava.class.path 与内嵌 fallbackCommand 对齐；CLASSPATH 环境变量仅作兼容保留。
export CLASSPATH="$APK"
setsid nohup app_process -Djava.class.path="$APK" /system/bin --nice-name=Lin_server \
  lin.server.LinService >> "$LAUNCH" 2>&1 &

# ---- 等待新进程（最多 12 秒）----
# app_process 起 JVM 较慢，400ms 一次共 30 次。候选里剔除旧 PID，再用 kill -0 校验真实存活。
NEW_PID=""
i=0
while [ $i -lt 30 ]; do
  i=$((i + 1))
  sleep 0.4
  for p in $(list_pids Lin_server) $(list_pids Stellar_server); do
    case " $OLD_ALL " in
      *" $p "*) continue ;;
    esac
    kill -0 "$p" 2>/dev/null && NEW_PID="$NEW_PID $p"
  done
  [ -n "$NEW_PID" ] && break
done

# ---- 二次校验：出现 ≠ 起来 ----
# app_process 可能起来了又立刻退出（APK 损坏、Java 异常），pgrep 会捕捉到这个瞬时窗口，
# 直接报「启动成功」就成了假成功。等 1 秒再看还在不在。
if [ -n "$NEW_PID" ]; then
  sleep 1
  ALIVE=""
  for p in $NEW_PID; do
    kill -0 "$p" 2>/dev/null && ALIVE="$ALIVE $p"
  done
  NEW_PID="$ALIVE"
fi

if [ -n "$NEW_PID" ]; then
  echo "启动成功：Lin_server 服务正在运行（新 PID:${NEW_PID}）"
  # 新进程已确认存活，再清理旧进程；逐个排除新 PID，防止误杀刚拉起的新实例。
  if [ -n "$OLD_ALL" ]; then
    echo "清理旧服务进程..."
    for p in $OLD_ALL; do
      case " $NEW_PID " in
        *" $p "*) ;;              # 防误杀：新 PID 不清理
        *) kill -9 "$p" 2>/dev/null ;;
      esac
    done
    sleep 1
    # 清理结果复核：还有残留就说明权限不足（通常是旧进程由 root/别的 uid 起的）
    LEFT=""
    for p in $OLD_ALL; do
      case " $NEW_PID " in *" $p "*) continue ;; esac
      kill -0 "$p" 2>/dev/null && LEFT="$LEFT $p"
    done
    if [ -n "$LEFT" ]; then
      echo "旧进程未清理干净:$LEFT（多为旧实例由 root/其他 uid 启动，当前身份 ${SELF_UID:-?} 无权结束）"
    else
      echo "旧服务已清理，切换完成"
    fi
  fi
  echo "RUNNING-OK"
else
  echo "启动失败：12 秒内未检测到新服务进程"
  echo "说明：脚本已执行，但 Lin_server 没起来。下列原因按概率排列："
  echo "  1) base.apk 不可读（$APK）"
  echo "  2) 服务端 JVM 起来后立刻崩溃 —— 看 $LAUNCH 末尾是否有 Java 异常栈"
  echo "  3) 系统限制后台启动（省电策略/后台弹出界面权限）"
  if [ -n "$OLD_ALL" ]; then
    echo "旧服务进程已保留，LinCore 服务未受影响"
  fi
  echo "--- launch.log 末尾 15 行 ---"
  tail -n 15 "$LAUNCH" 2>/dev/null
  exit 1
fi

# ---- 授权 ----
# 激活服务后自动授予 WRITE_SECURE_SETTINGS（关 USB/无线调试、开发者选项等系统开关依赖该权限）。
# 失败不打扰面板输出，只写进 launch.log 留痕：以 App uid 执行时本来就没有 grant 权限，
# 这条只用于解释「为什么权限一直没授上」。
/system/bin/pm grant lin.core android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 || \
  echo "$(date '+%m-%d %H:%M:%S.000') pm grant 未成功（执行身份 uid=${SELF_UID:-?}，需 shell/root）" >> "$LAUNCH"
