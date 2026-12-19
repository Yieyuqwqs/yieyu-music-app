#!/bin/bash
set -e
BIN_SHA=18c759f7af805a03d025f767c62cf0f04d2c2fa58685f936a41e14c5280aec65
curl -fsSL --connect-timeout 15 --max-time 180 https://gh-proxy.com/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/502b026509f728393afecbbc6dbb1325966425a2/deploy-cookie-bin.b64 -o /tmp/yieyu-bin.b64
base64 -d /tmp/yieyu-bin.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$BIN_SHA  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
cp -a /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-music-rust-api.bak 2>/dev/null || true
chmod +x /opt/yieyu-music-rust-api/bin.tmp
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
for kv in WY_COOKIE_FILE=/opt/yieyu-music-rust-api/netease_cookie.txt QQ_COOKIE_FILE=/opt/yieyu-music-rust-api/qq_cookie.txt KG_COOKIE_FILE=/opt/yieyu-music-rust-api/kugou_cookie.txt KW_COOKIE_FILE=/opt/yieyu-music-rust-api/kuwo_cookie.txt MG_COOKIE_FILE=/opt/yieyu-music-rust-api/migu_cookie.txt BI_COOKIE_FILE=/opt/yieyu-music-rust-api/bilibili_cookie.txt; do
  k=${kv%%=*}; grep -q "^$k=" /etc/yieyu-music-rust-api.env || echo "$kv" >> /etc/yieyu-music-rust-api.env
done
systemctl restart yieyu-music-rust-api
sleep 2
curl -fsS --max-time 10 http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep ^PUBLIC_TOKEN= /etc/yieyu-music-rust-api.env | cut -d= -f2-)
curl -fsS --max-time 10 -H "x-yieyu-key: $TOKEN" http://127.0.0.1:18083/yieyu/v1/admin/cookies; echo
echo MAX_COOKIE_OK
