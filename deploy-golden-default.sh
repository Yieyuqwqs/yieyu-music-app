#!/bin/bash
set -e
curl -fsSL --connect-timeout 15 --max-time 120 https://gh-proxy.com/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/36a73817725b9900e521e18ded490f17559a9c79/golden-default.b64 -o /tmp/gd.b64
base64 -d /tmp/gd.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "70d5a3d9576db71d16945d489dceb9ade07b92dacb6d320c54253fbb780b81f2  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
cp /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-music-rust-api.bak 2>/dev/null || true
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
systemctl restart yieyu-music-rust-api
sleep 2
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep '^APP_TOKEN=' /etc/yieyu-music-rust-api.env | cut -d= -f2-)
curl -s --max-time 60 -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'Content-Type: application/json' -d '{"platform":"netease","track_id":"26598946","quality":"high","title":"山丘","artist":"李宗盛","duration_seconds":406}' | head -c 600; echo
echo MAX_GOLDEN_DEFAULT_OK
