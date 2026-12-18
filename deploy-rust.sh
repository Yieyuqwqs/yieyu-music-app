#!/bin/bash
set -e
SHA="8cbea87c8189dccd62f6bc1408a8471a9e7f735de6088cd0c61cc9c5e3757cd9"
RAW="https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/tmp-rust-bin/yieyu-music-rust-api.b64"
mkdir -p /opt/yieyu-music-rust-api
ok=""
for u in "https://gh-proxy.com/$RAW" "https://ghfast.top/$RAW" "$RAW"; do
  echo "try $u"
  if curl -fL --connect-timeout 15 --max-time 300 -o /opt/yieyu-music-rust-api/bin.b64 "$u"; then ok=1; break; fi
done
[ -n "$ok" ]
base64 -d /opt/yieyu-music-rust-api/bin.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
if [ ! -f /etc/yieyu-music-rust-api.env ]; then
  TOKEN=$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')
  printf 'LISTEN_ADDR=0.0.0.0:18083\nPUBLIC_TOKEN=%s\nRATE_LIMIT_PER_MINUTE=90\n' "$TOKEN" > /etc/yieyu-music-rust-api.env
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
systemctl enable --now yieyu-music-rust-api
sleep 1
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep PUBLIC_TOKEN /etc/yieyu-music-rust-api.env | cut -d= -f2)
for id in 26598946 287398 436514312; do
  echo "== $id"
  curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d "{\"platform\":\"netease\",\"track_id\":\"$id\",\"quality\":\"studio\"}" | head -c 300; echo
done
echo MAX_RUST_DEPLOY_OK
