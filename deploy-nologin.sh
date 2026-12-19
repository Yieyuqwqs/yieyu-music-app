#!/bin/bash
set -e
PIN="b86510e75fc7b0366f35fcf3233ffe31332bfa8e"
SHA="3fd4b8bf1e4e9c78de81c8de3ee6db926a38bf51f057d14b7292728e5f18fdfa"
curl -fsSL --connect-timeout 15 --max-time 300 -o /tmp/nologin.b64 "https://gh-proxy.com/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/nologin.b64"
base64 -d /tmp/nologin.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
cp /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-music-rust-api.bak 2>/dev/null || true
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
systemctl restart yieyu-music-rust-api
sleep 2
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
TOKEN=$(grep '^PUBLIC_TOKEN=' /etc/yieyu-music-rust-api.env | cut -d= -f2-)
curl -s -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $TOKEN" -H 'content-type: application/json' -d '{"platform":"qq","track_id":"001zgoLn3UZwoX","quality":"standard"}'; echo
echo MAX_NOLOGIN_OK
