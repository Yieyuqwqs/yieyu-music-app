#!/bin/bash
set -e
BIN_URL="https://gh-proxy.com/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/01b7ea8c9103b2b547f5f69b338e251e4ba0c507/deploy/yieyu-golden.b64"
curl -fsSL --connect-timeout 15 --max-time 180 "$BIN_URL" | base64 -d > /opt/yieyu-music-rust-api/bin.tmp
echo "2ee42d900ad6b112ef7ad87fdd884f5e4ed1ffb840e99473432c120f63173690  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
cp /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-music-rust-api.bak 2>/dev/null || true
chmod +x /opt/yieyu-music-rust-api/bin.tmp
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
ENV=/etc/yieyu-music-rust-api.env
grep -q GOLDEN_GATEWAY_BASE "$ENV" || echo "GOLDEN_GATEWAY_BASE=" >> "$ENV"
grep -q GOLDEN_GATEWAY_KEY "$ENV" || echo "GOLDEN_GATEWAY_KEY=" >> "$ENV"
chmod 600 "$ENV"
systemctl restart yieyu-music-rust-api
sleep 2
curl -s --max-time 8 http://127.0.0.1:18083/yieyu/v1/health; echo
if grep -q "^GOLDEN_GATEWAY_BASE=." "$ENV" && grep -q "^GOLDEN_GATEWAY_KEY=." "$ENV"; then
  echo "MAX_GOLDEN_OK configured"
else
  echo "MAX_GOLDEN_OK need_fill GOLDEN_GATEWAY_BASE/GOLDEN_GATEWAY_KEY in $ENV then systemctl restart yieyu-music-rust-api"
fi
