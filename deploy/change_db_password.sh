#!/usr/bin/env bash
# =====================================================================
# 修改 MySQL root 密码，并让两个 Java 服务用新密码自动重启
#   - 新服务 meet-before-ai（8083）：更新 /opt/meet-before-ai/config.env
#   - 旧服务 my-jwt（8081）：更新 systemd 单元里的 --spring.datasource.password
#
# 用法（在服务器上执行）：
#   bash /opt/meet-before-ai/change_db_password.sh            # 正式执行
#   bash /opt/meet-before-ai/change_db_password.sh --dry-run  # 只检查不改动
#   OLD_PASS='当前密码' bash /opt/meet-before-ai/change_db_password.sh
#
# 密码要求：8~64 位，只能包含 字母 数字 和 _ . @ ! # % + = ? ^ ~ -
#           （避免引号/空格/反斜杠等字符导致配置解析问题）
# =====================================================================
set -uo pipefail

DRY_RUN=0
[ "${1:-}" = "--dry-run" ] && DRY_RUN=1

OLD_PASS="${OLD_PASS:-}"
NEW_SERVICE_DIR=/opt/meet-before-ai
NEW_SERVICE_ENV="$NEW_SERVICE_DIR/config.env"
OLD_UNIT=/etc/systemd/system/my-jwt.service
NEW_UNIT=/etc/systemd/system/meet-before-ai.service
MYSQL="mysql -uroot"

say()  { printf '%s\n' "$*"; }
fail() { printf '❌ %s\n' "$*" >&2; exit 1; }

say "=================================================="
say " 修改 MySQL root 密码 + 重启 Java 服务"
say "=================================================="

if [ -z "$OLD_PASS" ]; then
  read -r -s -p "请输入当前的 MySQL root 密码: " OLD_PASS; echo
  [ -n "$OLD_PASS" ] || fail "当前密码不能为空"
fi

# ---------- 1. 读取并校验新密码 ----------
read -r -s -p "请输入新的 MySQL root 密码: " NEW1; echo
read -r -s -p "请再次输入确认: " NEW2; echo
[ -n "$NEW1" ] || fail "密码不能为空"
[ "$NEW1" = "$NEW2" ] || fail "两次输入不一致"
[ "$NEW1" != "$OLD_PASS" ] || fail "新密码与当前密码相同"
printf '%s' "$NEW1" | grep -Eq '^[A-Za-z0-9._@!#%+=?^~-]{8,64}$' \
  || fail "密码只能包含 字母/数字/_ . @ ! # % + = ? ^ ~ -，长度 8~64"

# ---------- 2. 校验旧密码 ----------
if ! $MYSQL -p"$OLD_PASS" -e "SELECT 1" >/dev/null 2>&1; then
  fail "当前密码不可用（可用 OLD_PASS=旧密码 bash $0 重新执行）"
fi
say "✅ 当前密码校验通过"

# ---------- 3. 备份 ----------
TS=$(date +%Y%m%d_%H%M%S)
BACKUP_DIR="$NEW_SERVICE_DIR/backup/password-$TS"
mkdir -p "$BACKUP_DIR"
cp -a "$NEW_SERVICE_ENV" "$BACKUP_DIR/config.env.bak" 2>/dev/null || true
cp -a "$OLD_UNIT" "$BACKUP_DIR/my-jwt.service.bak" 2>/dev/null || true
say "✅ 已备份配置到 $BACKUP_DIR"

if [ "$DRY_RUN" = "1" ]; then
  say ""
  say "【dry-run】以下操作将会执行（本次不实际改动）："
  say "  1) ALTER USER 'root'@'localhost' / 'root'@'%' IDENTIFIED BY '<新密码>'"
  say "  2) 更新 $NEW_SERVICE_ENV 的 DB_PASSWORD"
  say "  3) 更新 $OLD_UNIT 的 --spring.datasource.password"
  say "  4) systemctl daemon-reload && systemctl restart my-jwt meet-before-ai"
  say "  5) 健康检查"
  exit 0
fi

# ---------- 4. 改 MySQL 密码 ----------
say "==> 修改 MySQL 密码"
$MYSQL -p"$OLD_PASS" <<SQL || fail "修改 MySQL 密码失败（配置未改动，可回滚）"
ALTER USER 'root'@'localhost' IDENTIFIED BY '$NEW1';
ALTER USER 'root'@'%' IDENTIFIED BY '$NEW1';
FLUSH PRIVILEGES;
SQL
say "✅ MySQL 密码已修改"

# ---------- 5. 更新两个服务的配置 ----------
say "==> 更新服务配置"
if [ -f "$NEW_SERVICE_ENV" ]; then
  if grep -q '^DB_PASSWORD=' "$NEW_SERVICE_ENV"; then
    sed -i "s|^DB_PASSWORD=.*|DB_PASSWORD=$NEW1|" "$NEW_SERVICE_ENV"
  else
    printf 'DB_PASSWORD=%s\n' "$NEW1" >> "$NEW_SERVICE_ENV"
  fi
  say "✅ 已更新 $NEW_SERVICE_ENV"
else
  say "⚠️ 未找到 $NEW_SERVICE_ENV，跳过"
fi

if [ -f "$OLD_UNIT" ]; then
  sed -i "s|--spring.datasource.password=[^ ]*|--spring.datasource.password=$NEW1|" "$OLD_UNIT"
  say "✅ 已更新 $OLD_UNIT"
else
  say "⚠️ 未找到 $OLD_UNIT，跳过"
fi

# ---------- 6. 重启服务 ----------
say "==> 重启服务"
systemctl daemon-reload
systemctl restart my-jwt 2>/dev/null || say "⚠️ my-jwt 重启失败（可能未安装）"
systemctl restart meet-before-ai 2>/dev/null || say "⚠️ meet-before-ai 重启失败"
sleep 8

# ---------- 7. 健康检查 ----------
say "==> 健康检查"
OK=1
if curl -s --max-time 10 http://127.0.0.1:8083/api/crawler/health | grep -q '"status":"UP"'; then
  say "✅ 新服务 meet-before-ai (8083) 正常"
else
  say "❌ 新服务 meet-before-ai (8083) 异常"
  OK=0
fi

if curl -s -o /dev/null -w '%{http_code}' --max-time 10 "http://127.0.0.1:8081/api/exists?title=test" | grep -q 200; then
  say "✅ 旧服务 my-jwt (8081) 正常"
else
  say "❌ 旧服务 my-jwt (8081) 异常"
  OK=0
fi

if [ "$OK" = "1" ]; then
  say ""
  say "🎉 全部完成！"
  say "⚠️ 别忘了同步修改本机脚本里的数据库密码："
  say "   - javCrul_ai/javCrul_ai.py（不再直连数据库，无需修改）"
  say "   - test/collect.py、test/javCrul.py、test/test_mysql_port.py（直连数据库，需要改）"
  exit 0
fi

# ---------- 8. 失败自动回滚 ----------
say ""
say "==> 检测到服务异常，开始自动回滚"
$MYSQL -p"$NEW1" <<SQL >/dev/null 2>&1 || true
ALTER USER 'root'@'localhost' IDENTIFIED BY '$OLD_PASS';
ALTER USER 'root'@'%' IDENTIFIED BY '$OLD_PASS';
FLUSH PRIVILEGES;
SQL
[ -f "$BACKUP_DIR/config.env.bak" ] && cp -a "$BACKUP_DIR/config.env.bak" "$NEW_SERVICE_ENV"
[ -f "$BACKUP_DIR/my-jwt.service.bak" ] && cp -a "$BACKUP_DIR/my-jwt.service.bak" "$OLD_UNIT"
systemctl daemon-reload
systemctl restart my-jwt 2>/dev/null || true
systemctl restart meet-before-ai 2>/dev/null || true
say "已回滚到旧密码，请查看日志排查："
say "  journalctl -u meet-before-ai -n 50 --no-pager"
say "  tail -50 /var/log/meet-before-ai.log"
exit 1
