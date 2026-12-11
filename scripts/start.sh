#!/bin/bash
# ============================================================================
# photo-recall 后端启动脚本
# 用法： ./start.sh   启动并阻塞到就绪判定；./stop.sh 停止
# 依赖：本目录 photo-recall.jar + recall.env（权限 600，只有变量，无注释也可）
# ============================================================================
set -u

APP_HOME="$(cd "$(dirname "$0")" && pwd)"
JAR="$APP_HOME/photo-recall.jar"
ENV_FILE="$APP_HOME/recall.env"
PID_FILE="$APP_HOME/photo-recall.pid"
LOG_DIR="$APP_HOME/logs"
LOG_FILE="$LOG_DIR/photo-recall.log"

# 显式指定 JDK 21：机器默认 JDK 可能更高，避免"默认 JDK 升级"导致的静默问题
JAVA_BIN="${RECALL_JAVA_BIN:-/usr/lib/jvm/java-21-openjdk-amd64/bin/java}"
[ -x "$JAVA_BIN" ] || JAVA_BIN="$(command -v java || true)"

# ---------------- 前置检查 ----------------
[ -f "$JAR" ] || { echo "[FATAL] 缺少 $JAR"; exit 1; }
[ -f "$ENV_FILE" ] || { echo "[FATAL] 缺少 $ENV_FILE"; exit 1; }
[ -n "${JAVA_BIN:-}" ] && [ -x "$JAVA_BIN" ] || { echo "[FATAL] 找不到可用 java"; exit 1; }

if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE" 2>/dev/null)" 2>/dev/null; then
  echo "[WARN] 已在运行 pid=$(cat "$PID_FILE")，先 ./stop.sh"; exit 1
fi

mkdir -p "$LOG_DIR" "$APP_HOME/data/thumbs"

# ---------------- 加载环境变量 ----------------
set -a
. "$ENV_FILE"
set +a

# 就绪判定只看本次新增的日志行（日志是追加的，grep 全文会把上次的 Started 当本次）
LOG_OFFSET=$({ [ -f "$LOG_FILE" ] && wc -l < "$LOG_FILE"; } 2>/dev/null || echo 0)
new_log() { tail -n +$((LOG_OFFSET + 1)) "$LOG_FILE"; }

echo "[INFO] 启动 $(date '+%F %T') jar=$JAR"

nohup "$JAVA_BIN" \
  -Xms128m -Xmx512m \
  -XX:+UseG1GC \
  -Dfile.encoding=UTF-8 \
  -Duser.timezone=Asia/Shanghai \
  -jar "$JAR" \
  >> "$LOG_FILE" 2>&1 &

PID=$!
echo "$PID" > "$PID_FILE"
echo "[INFO] pid=$PID 日志=$LOG_FILE"

# ---------------- 就绪判定 ----------------
START_TS=$(date +%s)
READY=0
for _ in $(seq 1 60); do
  sleep 2
  if ! kill -0 "$PID" 2>/dev/null; then
    echo "[FATAL] 进程已退出，最近日志："
    new_log | tail -n 40
    rm -f "$PID_FILE"
    exit 1
  fi
  if new_log | grep -q "Started PhotoRecallApplication"; then READY=1; break; fi
done

if [ "$READY" = "1" ]; then
  echo "[OK] 启动成功，耗时 $(( $(date +%s) - START_TS ))s"
  new_log | grep -aE "Tomcat started|Started PhotoRecallApplication" | tail -2
  echo "[OK] 自检： curl -s http://127.0.0.1:\${SERVER_PORT:-8096}/api/health"
else
  echo "[FATAL] 120s 内未就绪，最近日志："
  new_log | tail -n 40
  exit 1
fi
