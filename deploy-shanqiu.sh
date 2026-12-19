#!/bin/bash
# 山丘跨源修复部署：跨源避开 B站 dash（需 Referer 播不动），放宽曲长先找酷我/酷狗/网易。
set -e
PIN="840617bda459e939ce37834514bafadea9895845"
SHA_MAIN="36626425bdc5a261470f99ad7384d9b858724f929521d300b1d08095895c642f"
TS=$(date +%Y%m%d-%H%M%S)
mkdir -p /opt/yieyu-music-rust-api
cp -a /opt/yieyu-music-rust-api/yieyu-music-rust-api "/opt/yieyu-music-rust-api/yieyu-music-rust-api.bak-$TS" 2>/dev/null || true
fetch() {
  for host in gh-proxy.com ghfast.top; do
    if curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://$host/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"; then return 0; fi
  done
  curl -fL --connect-timeout 15 --max-time 300 -o "$2" "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/$1"
}
fetch yieyu-music-rust-api.b64 /tmp/yieyu-shanqiu.b64
base64 -d /tmp/yieyu-shanqiu.b64 > /opt/yieyu-music-rust-api/bin.tmp
echo "$SHA_MAIN  /opt/yieyu-music-rust-api/bin.tmp" | sha256sum -c -
mv /opt/yieyu-music-rust-api/bin.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
rm -f /tmp/yieyu-shanqiu.b64
systemctl restart yieyu-music-rust-api
sleep 1
curl -sf --max-time 10 http://127.0.0.1:18083/yieyu/v1/health; echo
# 验收：山丘带曲长406解析，链不能是B站，拉流206
APP_TOKEN=$(grep '^APP_TOKEN=' /etc/yieyu-music-rust-api.env | cut -d= -f2-)
curl -sf --max-time 90 -X POST http://127.0.0.1:18083/yieyu/v1/resolve \
  -H "x-yieyu-key: $APP_TOKEN" -H 'Content-Type: application/json' \
  -d '{"platform":"netease","track_id":"26598946","quality":"high","title":"山丘","artist":"李宗盛","duration_seconds":406}' \
  > /tmp/yieyu-shanqiu.json
python3 - <<'PY'
import json, urllib.request, sys
d=json.load(open('/tmp/yieyu-shanqiu.json')); s=d.get('stream') or {}
url=s.get('url','')
print('shanqiu ok=',d.get('ok'),'quality=',s.get('quality'),'bytes=',s.get('bytes'),'host=',url.split('/')[2] if '://' in url else '')
assert d.get('ok') and 'bilivideo' not in url, 'still bilibili or failed'
req=urllib.request.Request(url,headers={'Range':'bytes=0-65535','User-Agent':'Mozilla/5.0'})
with urllib.request.urlopen(req,timeout=30) as r:
    b=r.read(); print('pull',r.status,len(b),b[:4])
    assert r.status==206 and len(b)==65536
PY
echo MAX_SHANQIU_OK
