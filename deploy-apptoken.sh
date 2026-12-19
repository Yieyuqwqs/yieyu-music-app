#!/bin/bash
set -e
PIN="aad53d43556dc31b585db78a7bc916186c5ebaa0"
SHA="c8747809c93d8fced3420097ece5828d98f016f5567392292f3bb5f6711590df"
APP_TOKEN="bzv13ikh1YU2lwexjverzMDG"
mkdir -p /opt/yieyu-music-rust-api
curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu-apptoken.b64 "https://gh-proxy.com/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/yieyu-apptoken.b64" || curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu-apptoken.b64 "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/yieyu-apptoken.b64"
base64 -d /tmp/yieyu-apptoken.b64 > /tmp/yieyu-bin.tmp
echo "$SHA  /tmp/yieyu-bin.tmp" | sha256sum -c -
cp -a /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-music-rust-api.bak 2>/dev/null || true
cp -a /etc/yieyu-music-rust-api.env /etc/yieyu-music-rust-api.env.bak
install -m 755 /tmp/yieyu-bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
grep -v '^APP_TOKEN=' /etc/yieyu-music-rust-api.env > /tmp/yieyu-env.tmp || true
echo "APP_TOKEN=$APP_TOKEN" >> /tmp/yieyu-env.tmp
install -m 600 /tmp/yieyu-env.tmp /etc/yieyu-music-rust-api.env
systemctl restart yieyu-music-rust-api
sleep 2
curl -fsS http://127.0.0.1:18083/yieyu/v1/health; echo
curl -fsS -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $APP_TOKEN" -H 'Content-Type: application/json' -d '{"platform":"netease","track_id":"3343236872","quality":"high","duration_seconds":263,"title":"小幸运","artist":"田馥甄"}' > /tmp/yieyu-resolve.json
python3 -c "import json;d=json.load(open('/tmp/yieyu-resolve.json'));s=d.get('stream') or {};print('resolve_ok',d.get('ok'),'bytes',s.get('bytes'),'quality',s.get('quality'));assert d.get('ok') and s.get('url')"
CODE=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18083/yieyu/v1/admin/status -H "x-yieyu-key: $APP_TOKEN")
echo "admin_with_app_token=$CODE"
test "$CODE" = "401"
echo MAX_APPTOKEN_OK
