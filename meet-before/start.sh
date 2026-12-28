#!/usr/bin/env bash
# 启动服务（读取同目录 config.env，可用环境变量覆盖）
set -euo pipefail
cd "$(dirname "$0")"

if [ -f config.env ]; then
  set -a
  # shellcheck disable=SC1091
  . ./config.env
  set +a
fi

JAR=meet-before-ai.jar
LIB=lib/mysql-connector-java-5.1.49.jar
PID_FILE=meet-before-ai.pid
LOG_FILE=logs/meet-before-ai.log

mkdir -p logs
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "服务已在运行，PID=$(cat "$PID_FILE")"
  exit 0
fi

nohup java -Xms128m -Xmx512m -cp "$JAR:$LIB" com.example.meetbefore.server.MeetBeforeServer \
  >> "$LOG_FILE" 2>&1 &
echo $! > "$PID_FILE"
echo "已启动，PID=$(cat "$PID_FILE")，日志: $LOG_FILE"
