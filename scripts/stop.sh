#!/bin/bash
# photo-recall 停止脚本：SIGTERM 优雅停，15s 不退才 -9
set -u
APP_HOME="$(cd "$(dirname "$0")" && pwd)"
PID_FILE="$APP_HOME/photo-recall.pid"

if [ -f "$PID_FILE" ]; then
  PID=$(cat "$PID_FILE")
else
  PID=$(pgrep -f "photo-recall.jar" | head -1)
  [ -z "${PID:-}" ] && { echo "[INFO] 未在运行"; exit 0; }
fi

if ! kill -0 "$PID" 2>/dev/null; then
  echo "[INFO] pid=$PID 不存在，清理 pid 文件"; rm -f "$PID_FILE"; exit 0
fi

echo "[INFO] 停止 pid=$PID ..."
kill -TERM "$PID"
for _ in $(seq 1 15); do
  sleep 1
  if ! kill -0 "$PID" 2>/dev/null; then echo "[OK] 已停止"; rm -f "$PID_FILE"; exit 0; fi
done
echo "[WARN] 15s 未退出，强制结束"
kill -9 "$PID"
rm -f "$PID_FILE"
