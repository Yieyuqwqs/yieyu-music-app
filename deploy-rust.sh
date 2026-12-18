#!/bin/bash
set -e
SHA="36cd44d1feb5956350280cef8b9ee8e544d7cfa05925015da8de5e627709bb73"
mkdir -p /opt/yieyu-music-rust-api
ok=""
for base in "https://gh-proxy.com/https://raw.githubusercontent.com" "https://ghfast.top/https://raw.githubusercontent.com" "https://raw.githubusercontent.com"; do
  echo "try $base"
  if curl -fsSL --connect-timeout 15 --max-time 180 -o /tmp/rust.b64 "$base/Yieyuqwqs/yieyu-music-app/tmp-rust-bin/yieyu-music-rust-api-v2.b64"; then ok=1; break; fi
done
[ -n "$ok" ] || { echo DOWNLOAD_FAIL; exit 1; }
base64 -d /tmp/rust.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
if [ ! -f /etc/yieyu-music-rust-api.env ]; then
  TOKEN=$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')
  printf 'LISTEN_ADDR=0.0.0.0:18083\nPUBLIC_TOKEN=%s\nRATE_LIMIT_PER_MINUTE=90\nWY_COOKIE_FILE=/opt/yieyu-music-rust-api/wy_cookie.txt\n' "$TOKEN" > /etc/yieyu-music-rust-api.env
  chmod 600 /etc/yieyu-music-rust-api.env
elif ! grep -q WY_COOKIE_FILE /etc/yieyu-music-rust-api.env; then
  echo 'WY_COOKIE_FILE=/opt/yieyu-music-rust-api/wy_cookie.txt' >> /etc/yieyu-music-rust-api.env
fi
cat > /etc/systemd/system/yieyu-music-rust-api.service <<'UNIT'
[Unit]
Description=Yieyu Music Rust API
After=network.target
[Service]
EnvironmentFile=/etc/yieyu-music-rust-api.env
ExecStart=/opt/yieyu-music-rust-api/yieyu-music-rust-api
Restart=always
RestartSec=2
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable yieyu-music-rust-api >/dev/null 2>&1 || true
systemctl restart yieyu-music-rust-api
sleep 1
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep PUBLIC_TOKEN /etc/yieyu-music-rust-api.env | cut -d= -f2)
curl -s http://127.0.0.1:18083/yieyu/v1/accounts/netease/status -H "x-yieyu-key: $TOKEN"; echo
for id in 26598946 287398 436514312; do
  echo "== $id"
  RESP=$(curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d "{\"platform\":\"netease\",\"track_id\":\"$id\",\"quality\":\"studio\"}")
  echo "$RESP" | head -c 500; echo
  URL=$(echo "$RESP" | python3 -c "import sys,json;print(json.load(sys.stdin).get('stream',{}).get('url',''))" 2>/dev/null || true)
  if [ -n "$URL" ]; then curl -s -I -H 'Range: bytes=0-1023' "$URL" | grep -iE 'HTTP/|content-range|content-length|content-type'; fi
done
echo "扫码页(手机浏览器打开,别截图这行): http://47.93.170.110:18083/yieyu/v1/accounts/netease/qr/page?key=$TOKEN"
echo MAX_RUST_DEPLOY_OK
