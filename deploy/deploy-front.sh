#!/usr/bin/env bash
# 部署前端静态文件到 nginx 站点，并给 /api 加反向代理（幂等，可重复执行）
#
# 用法：
#   bash deploy/deploy-front.sh root@YOUR_SERVER
#   或 DEPLOY_HOST=root@YOUR_SERVER bash deploy/deploy-front.sh
#
# 可用环境变量覆盖默认值：
#   WEB_ROOT         前端静态目录，默认 /home/www/build
#   NGINX_SITE_CONF  站点配置文件，默认 /www/server/panel/vhost/nginx/YOUR_SITE.conf
#   NGINX_BIN        nginx 可执行文件，默认 /www/server/nginx/sbin/nginx
#   NGINX_CONF       nginx 主配置，默认 /www/server/nginx/conf/nginx.conf
#   SITE_PORT        站点端口，默认 9099
#   API_PORT         去重服务端口，默认 8083
#   AUTH_PORT        登录服务端口，默认 8081
set -euo pipefail

HOST="${1:-${DEPLOY_HOST:-}}"
if [ -z "$HOST" ]; then
  echo "用法: $0 root@YOUR_SERVER   （或设置环境变量 DEPLOY_HOST）" >&2
  exit 1
fi

FRONT_DIR="$(cd "$(dirname "$0")/.." && pwd)/meet-before-front"
WEB_ROOT="${WEB_ROOT:-/home/www/build}"
NGINX_SITE_CONF="${NGINX_SITE_CONF:-/www/server/panel/vhost/nginx/YOUR_SITE.conf}"
NGINX_BIN="${NGINX_BIN:-/www/server/nginx/sbin/nginx}"
NGINX_CONF="${NGINX_CONF:-/www/server/nginx/conf/nginx.conf}"
SITE_PORT="${SITE_PORT:-9099}"
API_PORT="${API_PORT:-8083}"
AUTH_PORT="${AUTH_PORT:-8081}"

echo "==> 上传前端文件到 $HOST"
tar czf - --exclude '._*' --exclude '.DS_Store' -C "$FRONT_DIR" index.html app.js style.css \
  | ssh -o BatchMode=yes "$HOST" "mkdir -p /tmp/mb-front && tar xzf - -C /tmp/mb-front"

echo "==> 备份旧站点并替换"
ssh -o BatchMode=yes "$HOST" \
  "WEB_ROOT='$WEB_ROOT' bash -s" <<'REMOTE'
set -e
TS=$(date +%Y%m%d_%H%M%S)
# 只有检测到旧的 React 站点时才备份，避免重复备份
if [ -f "$WEB_ROOT/index.html" ] && grep -q 'create-react-app' "$WEB_ROOT/index.html"; then
  cp -a "$WEB_ROOT" "${WEB_ROOT}.bak-${TS}"
  echo "已备份旧站点到 ${WEB_ROOT}.bak-${TS}"
fi
mkdir -p "$WEB_ROOT"
rm -rf "$WEB_ROOT"/* 2>/dev/null || true
cp /tmp/mb-front/index.html /tmp/mb-front/app.js /tmp/mb-front/style.css "$WEB_ROOT/"
# .user.ini 等面板文件可能被设了不可变属性，只改我们自己的 3 个文件
chown www:www "$WEB_ROOT/index.html" "$WEB_ROOT/app.js" "$WEB_ROOT/style.css" 2>/dev/null || true
ls -la "$WEB_ROOT"
REMOTE

echo "==> 配置 nginx 反向代理（幂等）"
ssh -o BatchMode=yes "$HOST" \
  "CONF='$NGINX_SITE_CONF' NGINX_BIN='$NGINX_BIN' NGINX_CONF='$NGINX_CONF' API_PORT='$API_PORT' AUTH_PORT='$AUTH_PORT' bash -s" <<'REMOTE'
set -e
if ! grep -q 'meet-before-ai proxy' "$CONF"; then
  cp -a "$CONF" "${CONF}.bak-$(date +%Y%m%d_%H%M%S)"
  CONF="$CONF" API_PORT="$API_PORT" AUTH_PORT="$AUTH_PORT" python3 - <<'PY'
import io, os
conf = os.environ['CONF']
api_port = os.environ['API_PORT']
auth_port = os.environ['AUTH_PORT']
s = io.open(conf, encoding='utf-8').read()
block = """
    # ===== meet-before-ai proxy START =====
    # 去重服务（采集去重 + 菜单增删改查）：/api/crawler/*
    location ^~ /api/crawler/ {
        proxy_pass http://127.0.0.1:%s;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-API-Key $http_x_api_key;
        proxy_read_timeout 120s;
    }

    # 登录服务（JWT 登录 /api/authenticate 等）：/api/*
    location ^~ /api/ {
        proxy_pass http://127.0.0.1:%s;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_read_timeout 120s;
    }
    # ===== meet-before-ai proxy END =====

""" % (api_port, auth_port)
idx = s.rstrip().rfind('}')
s = s[:idx] + block + s[idx:]
io.open(conf, 'w', encoding='utf-8').write(s)
print('nginx 配置已更新')
PY
else
  echo 'nginx 配置已包含反向代理，跳过'
fi
"$NGINX_BIN" -t -c "$NGINX_CONF"
"$NGINX_BIN" -s reload -c "$NGINX_CONF"
echo 'nginx 已重载'
REMOTE

echo "==> 验证"
ssh -o BatchMode=yes "$HOST" "SITE_PORT='$SITE_PORT' bash -s" <<'REMOTE'
set -e
SITE="http://127.0.0.1:${SITE_PORT}"
echo -n '首页: '; curl -s -o /dev/null -w '%{http_code}\n' --max-time 10 "$SITE/"
echo -n 'app.js: '; curl -s -o /dev/null -w '%{http_code}\n' --max-time 10 "$SITE/app.js"
echo -n '菜单接口无 token（应 401）: '; curl -s -o /dev/null -w '%{http_code}\n' --max-time 10 "$SITE/api/crawler/menu/page?page=1&pageSize=1"
echo -n '登录服务 /api/exists: '; curl -s -o /dev/null -w '%{http_code}\n' --max-time 10 "$SITE/api/exists?title=test"
REMOTE

echo "==> 完成，访问地址: http://<服务器地址>:${SITE_PORT}/"
