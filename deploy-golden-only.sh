#!/bin/bash
# 只留金标全通道：IKUN本体+LX形态 旧自有/跨源全踢 不改APK不用填卡密
set -e
PIN="a91fa35f35cbb4c247ae552d128fcdb4cb715ca2"
SHA_MAIN="313222c802fd0977b596afa8dc298beca5db7a03e73daa5f4719033c9a381715"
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
APP_TOKEN=$(grep -m1 '^APP_TOKEN=' /etc/yieyu-music-rust-api.env 2>/dev/null | cut -d= -f2- || true)
curl -s --max-time 90 -X POST http://127.0.0.1:18083/yieyu/v1/resolve -H "x-yieyu-key: $APP_TOKEN" -H 'Content-Type: application/json' -d '{"platform":"netease","track_id":"26598946","quality":"studio","title":"山丘","artist":"李宗盛","duration_seconds":406}' | python3 -c "import json,sys;d=json.load(sys.stdin);s=d.get('stream') or {};print('resolve ok=',d.get('ok'),'quality=',s.get('quality'),'bytes=',s.get('bytes'));print('detail=',d.get('detail'));print('MAX_GOLDEN_ONLY_OK' if d.get('ok') and s.get('bytes',0)>1000000 else 'MAX_GOLDEN_ONLY_DEPLOYED_GATEWAY_DOWN')"
