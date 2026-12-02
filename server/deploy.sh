#!/usr/bin/env bash
# 在 CI 服务器上安装/升级 location-server,并在 Caddy 的 ci.kaicreator.com 站点块里加 /location/* 路由。
#
# 用法:把本目录 scp 到服务器任意位置,然后  bash deploy.sh [--no-caddy]
#   --no-caddy  只装服务、不动 Caddyfile(之后可重跑本脚本补上路由)
#
# 幂等:重复运行只更新程序文件与 unit;已存在的 config.json / 数据不会被覆盖;
#       Caddyfile 里已有路由则不改。Caddy 改动先 validate,失败自动回滚。
set -euo pipefail

SRC="$(cd "$(dirname "$0")" && pwd)"
ROOT=/root/location-server
UNIT=/etc/systemd/system/location-server.service
CADDYFILE=/etc/caddy/Caddyfile
PORT=8790
WITH_CADDY=1
[ "${1:-}" = "--no-caddy" ] && WITH_CADDY=0

[ "$(id -u)" = 0 ] || { echo "请用 root 运行"; exit 1; }
# install 会用源文件覆盖同名目标文件:若就在安装目录本身里运行,等于把程序文件截断成空,直接拒绝
[ "$(readlink -f "$SRC")" != "$(readlink -f "$ROOT")" ] || { echo "不要在 $ROOT 里运行:请把 server/ 目录放到别的目录再执行"; exit 1; }

# 1) 先用服务器自己的 Python 跑一遍单测,再上线
echo "==> unit tests"
( cd "$SRC" && python3 -m unittest -q test_location_server )

# 2) 程序文件
echo "==> install files"
mkdir -p "$ROOT/data"
install -m 755 "$SRC/location_server.py" "$ROOT/location_server.py"
install -m 644 "$SRC/index.html" "$ROOT/index.html"

# 3) 首次部署生成随机令牌;已存在则原样保留
if [ ! -f "$ROOT/config.json" ]; then
  echo "==> generate config.json with random tokens"
  python3 - "$ROOT/config.json" <<'PY'
import json, os, secrets, sys
path = sys.argv[1]
cfg = {
    "tokens": {"admin": secrets.token_urlsafe(24), "ingest": [secrets.token_urlsafe(24)]},
    "settings": {"recordIntervalMinutes": 10, "uploadIntervalMinutes": 60,
                 "fixTimeoutSeconds": 45, "retentionDays": 30},
    "deviceSettings": {},
    "serverRetentionDays": 365,
}
fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
with os.fdopen(fd, "w", encoding="utf-8") as f:
    json.dump(cfg, f, indent=2)
PY
  chmod 600 "$ROOT/config.json"
  echo "    tokens (keep them):"
  python3 -c "import json,sys; t=json.load(open(sys.argv[1]))['tokens']; print('    admin:', t['admin']); print('    ingest:', t['ingest'][0])" "$ROOT/config.json"
fi
[ "$(stat -c %a "$ROOT/config.json")" = 600 ] || chmod 600 "$ROOT/config.json"

# 4) systemd
echo "==> systemd"
install -m 644 "$SRC/location-server.service" "$UNIT"
systemctl daemon-reload
systemctl enable location-server >/dev/null
systemctl restart location-server
# 探活校验响应体:Woodpecker 对未知路径返回 200 的网页兜底,只看状态码会假成功
healthy() { curl -fsS --max-time "$2" "$1/location/v1/healthz" 2>/dev/null | grep -q '"ok":true'; }
for i in 1 2 3 4 5 6 7 8 9 10; do
  if healthy "http://127.0.0.1:$PORT" 2; then echo "local healthz ok"; break; fi
  sleep 1
done
healthy "http://127.0.0.1:$PORT" 2 || { echo "!! local health check failed"; systemctl --no-pager -l status location-server | tail -20; exit 1; }

[ "$WITH_CADDY" = 1 ] || { echo "==> done (Caddy untouched)"; exit 0; }

# 5) Caddy 路由:补丁 -> validate -> 备份 -> 替换 -> reload -> 外部探活;替换之后的任何一步失败都回滚
echo "==> caddy route"
BAK="$CADDYFILE.bak-location-$(date +%Y%m%d-%H%M%S)"
CHANGED=0
rollback() {
  echo "!! rolling back Caddyfile from $BAK"
  cp -p "$BAK" "$CADDYFILE"
  caddy validate --config "$CADDYFILE" --adapter caddyfile >/dev/null 2>&1 && systemctl reload caddy || true
}
if python3 "$SRC/patch_caddy.py" "$CADDYFILE" "$CADDYFILE.location-new"; then
  if grep -q "BEGIN LOCATION TRACKER INGEST" "$CADDYFILE.location-new" && ! cmp -s "$CADDYFILE" "$CADDYFILE.location-new"; then
    if caddy validate --config "$CADDYFILE.location-new" --adapter caddyfile; then
      cp -p "$CADDYFILE" "$BAK"                  # 确定要改了才备份
      CHANGED=1
      cat "$CADDYFILE.location-new" > "$CADDYFILE"   # cat > 保持原文件的属主/权限/inode
      rm -f "$CADDYFILE.location-new"
      if ! systemctl reload caddy; then
        echo "!! caddy reload failed"; rollback; exit 1
      fi
      sleep 2
      # 公网探活同样校验响应体(未生效时 Woodpecker 的兜底页也是 200)
      if healthy "https://ci.kaicreator.com" 8; then
        echo "public healthz ok"
      else
        echo "!! public health check failed"; rollback; exit 1
      fi
      echo "    woodpecker still reachable: HTTP $(curl -s -o /dev/null -w '%{http_code}' --max-time 8 https://ci.kaicreator.com/)"
    else
      echo "!! caddy validate failed; Caddyfile not changed"; rm -f "$CADDYFILE.location-new"; exit 1
    fi
  else
    echo "    route already present; nothing to change"; rm -f "$CADDYFILE.location-new"
  fi
else
  echo "!! patch failed; Caddyfile not changed"; exit 1
fi

if [ "$CHANGED" = 1 ]; then echo "==> done. Caddyfile backup: $BAK"; else echo "==> done. Caddyfile unchanged"; fi
