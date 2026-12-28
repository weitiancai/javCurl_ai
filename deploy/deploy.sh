#!/usr/bin/env bash
# 一键部署：把源码传到服务器 → 在服务器上编译打包 → 重启服务 → 健康检查
# 用法：bash deploy/deploy.sh root@YOUR_SERVER
#      或 DEPLOY_HOST=root@YOUR_SERVER bash deploy/deploy.sh
set -euo pipefail

HOST="${1:-${DEPLOY_HOST:-}}"
if [ -z "$HOST" ]; then
  echo "用法: $0 root@YOUR_SERVER   （或设置环境变量 DEPLOY_HOST）" >&2
  exit 1
fi
REMOTE_DIR=/opt/meet-before-ai
SRC_DIR="$(cd "$(dirname "$0")/.." && pwd)/meet-before"

echo "==> 上传源码到 $HOST:$REMOTE_DIR/source"
tar czf - --exclude '._*' --exclude '.DS_Store' -C "$SRC_DIR" \
  src build.sh start.sh stop.sh config.env.example lib \
  | ssh -o BatchMode=yes "$HOST" "rm -rf $REMOTE_DIR/source && mkdir -p $REMOTE_DIR/source && tar xzf - -C $REMOTE_DIR/source"

echo "==> 在服务器上编译打包（javac，无需联网）"
ssh -o BatchMode=yes "$HOST" "set -e
  cd $REMOTE_DIR/source
  chmod +x build.sh start.sh stop.sh
  ./build.sh
  cp meet-before-ai.jar $REMOTE_DIR/meet-before-ai.jar
  ls -lh $REMOTE_DIR/meet-before-ai.jar"

echo "==> 重启服务"
ssh -o BatchMode=yes "$HOST" "systemctl restart meet-before-ai && sleep 5 && systemctl is-active meet-before-ai"

echo "==> 健康检查"
ssh -o BatchMode=yes "$HOST" "curl -s --max-time 10 http://127.0.0.1:8083/api/crawler/health; echo"
echo "==> 完成"
