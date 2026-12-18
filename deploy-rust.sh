#!/bin/bash
set -e
SHA="d048b0b200f4ca9716dc9e3439ccb918077f6a60ff9caef3374c19fc1132dd4f"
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
# 验收歌换《小幸运》3343236872（fee=0 且 privilege pl>0 真可播）；旧验收歌本身无版权 pl=0
curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d '{"platform":"netease","track_id":"3343236872","quality":"studio"}' > /tmp/yieyu-free.json
cat /tmp/yieyu-free.json; echo
URL=$(python3 -c "import json;print(json.load(open('/tmp/yieyu-free.json')).get('stream',{}).get('url',''))")
if [ -n "$URL" ]; then
  curl -s -D - -o /tmp/yieyu-head.bin -H 'Range: bytes=0-65535' -H 'Referer: https://music.163.com/' "$URL" | head -8
  ls -l /tmp/yieyu-head.bin
  od -A x -t x1z /tmp/yieyu-head.bin | head -3
  echo MAX_FREE_BYTES_OK
else
  echo MAX_FREE_NO_STREAM
fi
echo "扫码页(手机浏览器打开,别截图这行): http://47.93.170.110:18083/yieyu/v1/accounts/netease/qr/page?key=$TOKEN"
echo MAX_RUST_DEPLOY_OK
