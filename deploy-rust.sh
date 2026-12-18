#!/bin/bash
# 夜雨 Rust 解析部署：B站第五 QQ第六平台版。校验二进制装 systemd，验 B站真字节与 QQ 扫码。
set -e
SHA="ec1cf48add2b1635eb102d1bb3aee79307c5406167b903f4c938c41c2c43d140"
PIN="e1a6132fbdf1639232e76b7086c9cd77330c08fc"
mkdir -p /opt/yieyu-music-rust-api
got=""
for host in gh-proxy.com ghfast.top; do
  echo "try $host"
  if curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu.b64 "https://$host/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/yieyu-music-rust-api.b64"; then got=1; break; fi
done
if [ -z "$got" ]; then
  curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu.b64 "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/yieyu-music-rust-api.b64"
fi
base64 -d /tmp/yieyu.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
if [ ! -f /etc/yieyu-music-rust-api.env ]; then
  TOKEN=$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')
  printf 'LISTEN_ADDR=0.0.0.0:18083\nPUBLIC_TOKEN=%s\nRATE_LIMIT_PER_MINUTE=90\nWY_COOKIE_FILE=/opt/yieyu-music-rust-api/wy_cookie.txt\nQQ_COOKIE_FILE=/opt/yieyu-music-rust-api/qq_cookie.txt\n' "$TOKEN" > /etc/yieyu-music-rust-api.env
  chmod 600 /etc/yieyu-music-rust-api.env
fi
grep -q QQ_COOKIE_FILE /etc/yieyu-music-rust-api.env || echo 'QQ_COOKIE_FILE=/opt/yieyu-music-rust-api/qq_cookie.txt' >> /etc/yieyu-music-rust-api.env
printf '[Unit]\nDescription=Yieyu Music Rust API\nAfter=network.target\n[Service]\nEnvironmentFile=/etc/yieyu-music-rust-api.env\nExecStart=/opt/yieyu-music-rust-api/yieyu-music-rust-api\nRestart=always\nRestartSec=2\n[Install]\nWantedBy=multi-user.target\n' > /etc/systemd/system/yieyu-music-rust-api.service
systemctl daemon-reload
systemctl enable yieyu-music-rust-api >/dev/null 2>&1 || true
systemctl restart yieyu-music-rust-api
sleep 1
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep PUBLIC_TOKEN /etc/yieyu-music-rust-api.env | cut -d= -f2)
echo "== bilibili free video audio"
curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d '{"platform":"bilibili","track_id":"BV1GJ411x7h7","quality":"studio"}' > /tmp/yieyu-bi.json
cat /tmp/yieyu-bi.json; echo
URL=$(python3 -c "import json;print(json.load(open('/tmp/yieyu-bi.json')).get('stream',{}).get('url',''))")
if [ -n "$URL" ]; then
  curl -s -D - -o /tmp/yieyu-head.bin -H 'Range: bytes=0-65535' -H 'Referer: https://www.bilibili.com/' -H 'User-Agent: Mozilla/5.0' "$URL" | head -8
  ls -l /tmp/yieyu-head.bin
  od -A x -t x1z /tmp/yieyu-head.bin | head -3
  echo MAX_BILIBILI_BYTES_OK
else
  echo MAX_BILIBILI_NO_STREAM
fi
echo "== qq anonymous detail and qr"
curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d '{"platform":"qq","track_id":"001zgoLn3UZwoX","quality":"standard","duration_seconds":263}'; echo
curl -s http://127.0.0.1:18083/yieyu/v1/accounts/qq/status -H "x-yieyu-key: $TOKEN"; echo
echo "QQ扫码页(手机浏览器打开,别截图这行): http://47.93.170.110:18083/yieyu/v1/accounts/qq/qr/page?key=$TOKEN"
echo MAX_RUST_DEPLOY_OK
