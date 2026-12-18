#!/bin/bash
set -e
SHA="440353968136191b18fd366fc1c1212e78fc987b64f84d3e1806cca90adb3f68"
mkdir -p /opt/yieyu-music-rust-api
ok=""
for base in "https://gh-proxy.com/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/tmp-rust-bin" "https://ghfast.top/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/tmp-rust-bin" "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/tmp-rust-bin"; do
  echo "try $base/yieyu-music-rust-api.b64"
  if curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu.b64 "$base/yieyu-music-rust-api.b64"; then ok=1; break; fi
done
[ -n "$ok" ]
base64 -d /tmp/yieyu.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
if [ ! -f /etc/yieyu-music-rust-api.env ]; then
  TOKEN=$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')
  printf 'LISTEN_ADDR=0.0.0.0:18083\nPUBLIC_TOKEN=%s\nRATE_LIMIT_PER_MINUTE=90\nWY_COOKIE_FILE=/opt/yieyu-music-rust-api/wy_cookie.txt\n' "$TOKEN" > /etc/yieyu-music-rust-api.env
  chmod 600 /etc/yieyu-music-rust-api.env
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
echo "== kuwo 477212418"
curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d '{"platform":"kuwo","track_id":"477212418","quality":"studio","duration_seconds":206}' > /tmp/yieyu-kuwo.json
cat /tmp/yieyu-kuwo.json; echo
URL=$(python3 -c "import json;print(json.load(open('/tmp/yieyu-kuwo.json')).get('stream',{}).get('url',''))")
if [ -n "$URL" ]; then
  curl -s -D - -o /tmp/yieyu-head.bin -H 'Range: bytes=0-65535' -H 'Referer: https://www.kuwo.cn/' "$URL" | head -8
  ls -l /tmp/yieyu-head.bin
  echo MAX_KUWO_BYTES_OK
else
  echo MAX_KUWO_NO_STREAM
fi
echo MAX_RUST_DEPLOY_OK
