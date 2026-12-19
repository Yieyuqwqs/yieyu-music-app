#!/bin/bash
# 全面金标解析服务端部署：金标串行第一梯子逐档 自有第二 跨源最后 不改APK不用填卡密
set -e
PIN="37105a5e32d98d397073573c7f19bc6695295036"
SHA_MAIN="64ffd985b23be7569b834db3d3088ef935178b38e6bcf7cfe3e0d9d2160c93e3"
TS=$(date +%Y%m%d-%H%M%S)
mkdir -p /opt/yieyu-music-rust-api
cp -a /opt/yieyu-music-rust-api/yieyu-music-rust-api "/opt/yieyu-music-rust-api/yieyu-music-rust-api.bak-$TS" 2>/dev/null || true
fetch() {
  for host in gh-proxy.com ghfast.top; do
    if curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://$host/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"; then return 0; fi
  done
  curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"
}
fetch yieyu-music-rust-api.b64 /tmp/yieyu-golden.b64
base64 -d /tmp/yieyu-golden.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA_MAIN  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
rm -f /tmp/yieyu-golden.b64
systemctl restart yieyu-music-rust-api
sleep 1
curl -sf --max-time 10 http://127.0.0.1:18083/yieyu/v1/health; echo
APP_TOKEN=$(grep '^APP_TOKEN=' /etc/yieyu-music-rust-api.env | cut -d= -f2-)
curl -sf --max-time 60 -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $APP_TOKEN" -H 'Content-Type: application/json' -d '{"platform":"netease","track_id":"26598946","quality":"studio","title":"山丘","artist":"李宗盛","duration_seconds":406}' | python3 -c "import json,sys;d=json.load(sys.stdin);s=d.get('stream') or {};print('resolve ok=',d.get('ok'),'quality=',s.get('quality'),'bytes=',s.get('bytes'));print('detail=',d.get('detail'));sys.exit(0 if d.get('ok') and s.get('bytes',0)>1000000 else 1)"
echo MAX_GOLDEN_FULL_OK
