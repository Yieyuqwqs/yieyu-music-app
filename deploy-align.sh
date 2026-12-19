#!/bin/bash
# 夜雨软件对齐部署：Rust 主服务换 APP_TOKEN 版（只放行解析不放行管理），旧二进制与 env 先备份。
set -e
PIN="04aceed5c5c0ec6d829218d98b3e3bb879679aa8"
SHA_MAIN="c8747809c93d8fced3420097ece5828d98f016f5567392292f3bb5f6711590df"
TS=$(date +%Y%m%d-%H%M%S)
mkdir -p /opt/yieyu-music-rust-api
cp -a /opt/yieyu-music-rust-api/yieyu-music-rust-api "/opt/yieyu-music-rust-api/yieyu-music-rust-api.bak-$TS" 2>/dev/null || true
cp -a /etc/yieyu-music-rust-api.env "/etc/yieyu-music-rust-api.env.bak-$TS" 2>/dev/null || true
fetch() {
  for host in gh-proxy.com ghfast.top; do
    if curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://$host/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"; then return 0; fi
  done
  curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"
}
fetch yieyu-music-rust-api.b64 /tmp/yieyu-align.b64
base64 -d /tmp/yieyu-align.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA_MAIN  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
# APP_TOKEN 取软件内置令牌（敏感清单里那份），只写服务器 env 不打印
fetch scripts/sensitive_strings.json /tmp/yieyu-sensitive.json
APP_TOKEN=$(python3 -c "import json;print([e['value'] for e in json.load(open('/tmp/yieyu-sensitive.json'))['entries'] if e['name']=='publicGatewayToken'][0])")
touch /etc/yieyu-music-rust-api.env
grep -v '^APP_TOKEN=' /etc/yieyu-music-rust-api.env > /tmp/yieyu.env.tmp || true
printf 'APP_TOKEN=%s\n' "$APP_TOKEN" >> /tmp/yieyu.env.tmp
mv /tmp/yieyu.env.tmp /etc/yieyu-music-rust-api.env
chmod 600 /etc/yieyu-music-rust-api.env
rm -f /tmp/yieyu-sensitive.json /tmp/yieyu-align.b64
systemctl restart yieyu-music-rust-api
sleep 1
curl -sf --max-time 10 http://127.0.0.1:18083/yieyu/v1/health; echo
# APP_TOKEN 解析真歌通、管理必须 401
curl -sf --max-time 30 -X POST http://127.0.0.1:18083/yieyu/v1/resolve \
  -H "x-yieyu-key: $APP_TOKEN" -H 'Content-Type: application/json' \
  -d '{"platform":"netease","track_id":"3343236872","quality":"high","title":"小幸运","artist":"田馥甄","duration_seconds":265}' \
  | python3 -c "import json,sys;d=json.load(sys.stdin);s=d.get('stream') or {};print('resolve ok=',d.get('ok'),'quality=',s.get('quality'),'bytes=',s.get('bytes'));sys.exit(0 if d.get('ok') and s.get('bytes',0)>1000000 else 1)"
CODE=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 http://127.0.0.1:18083/yieyu/v1/admin/status -H "x-yieyu-key: $APP_TOKEN")
echo "admin_with_app_token=$CODE"
[ "$CODE" = "401" ]
echo MAX_ALIGN_DEPLOY_OK
