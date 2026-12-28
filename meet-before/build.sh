#!/usr/bin/env bash
# 本地构建：javac 编译 + 打 jar（无 Maven、无网络依赖，驱动 jar 已放在 lib/）
set -euo pipefail
cd "$(dirname "$0")"

OUT=build
rm -rf "$OUT"
mkdir -p "$OUT/classes"

# 过滤 macOS 产生的 ._ 文件与 .DS_Store，避免服务器编译报错
find src/main/java -name '*.java' ! -name '._*' > "$OUT/sources.txt"
javac -encoding UTF-8 -d "$OUT/classes" @"$OUT/sources.txt"

jar cfe "$OUT/meet-before-ai.jar" com.example.meetbefore.server.MeetBeforeServer -C "$OUT/classes" .
# 同时放一份到项目根目录，和 start.sh / 部署目录结构保持一致
cp "$OUT/meet-before-ai.jar" ./meet-before-ai.jar
echo "构建完成: $(pwd)/meet-before-ai.jar"
ls -lh ./meet-before-ai.jar
