#!/usr/bin/env bash
# 停止服务
set -euo pipefail
cd "$(dirname "$0")"

PID_FILE=meet-before-ai.pid
if [ ! -f "$PID_FILE" ]; then
  echo "未找到 $PID_FILE，尝试按进程名查找"
  pkill -f 'com.example.meetbefore.server.MeetBeforeServer' && echo "已停止" || echo "没有运行中的进程"
  exit 0
fi

PID=$(cat "$PID_FILE")
if kill -0 "$PID" 2>/dev/null; then
  kill "$PID"
  for _ in $(seq 1 20); do
    kill -0 "$PID" 2>/dev/null || break
    sleep 0.5
  done
  kill -0 "$PID" 2>/dev/null && kill -9 "$PID" || true
  echo "已停止 PID=$PID"
else
  echo "进程 $PID 不存在"
fi
rm -f "$PID_FILE"
