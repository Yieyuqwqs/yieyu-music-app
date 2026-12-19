#!/bin/bash
# 夜雨 Rust 优化版北京部署 + 43首验收 过90才算交付
set -e
PIN="7593ccea0dbabdfffc2ee138f6626589a87aa7db"
SHA="6f1c7363840964674afec2ec1bc46b41b387a39266ee41cf1a0f7ebc89d51e81"
mkdir -p /opt/yieyu-music-rust-api
ok=0
for host in gh-proxy.com ghfast.top; do
  if curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu43.b64 "https://$host/https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/yieyu-rust-43.b64"; then ok=1; break; fi
done
[ "$ok" = 1 ] || curl -fL --connect-timeout 15 --max-time 300 -o /tmp/yieyu43.b64 "https://raw.githubusercontent.com/Yieyuqwqs/yieyu-music-app/$PIN/yieyu-rust-43.b64"
base64 -d /tmp/yieyu43.b64 > /opt/yieyu-music-rust-api/bin43.tmp
echo "$SHA  /opt/yieyu-music-rust-api/bin43.tmp" | sha256sum -c -
cp -f /opt/yieyu-music-rust-api/yieyu-music-rust-api /opt/yieyu-music-rust-api/yieyu-music-rust-api.bak 2>/dev/null || true
mv /opt/yieyu-music-rust-api/bin43.tmp /opt/yieyu-music-rust-api/yieyu-music-rust-api
chmod +x /opt/yieyu-music-rust-api/yieyu-music-rust-api
systemctl restart yieyu-music-rust-api
sleep 2
curl -s http://127.0.0.1:18083/yieyu/v1/health; echo
cat > /tmp/sample43.json <<'JSONEOF'
[{"title": "山丘", "artist": "李宗盛", "id": "26598946", "duration": 405, "fee": 1}, {"title": "我不难过", "artist": "孙燕姿", "id": "287398", "duration": 320, "fee": 1}, {"title": "成都", "artist": "赵雷", "id": "436514312", "duration": 328, "fee": 1}, {"title": "小幸运", "artist": "田馥甄", "id": "3343236872", "duration": 263, "fee": 0}, {"title": "晴天", "artist": "周杰伦", "id": "2668397359", "duration": 270, "fee": 8}, {"title": "七里香", "artist": "周杰伦", "id": "2108553289", "duration": 301, "fee": 0}, {"title": "稻香", "artist": "周杰伦", "id": "3381542797", "duration": 120, "fee": 8}, {"title": "夜曲", "artist": "周杰伦", "id": "1945895728", "duration": 233, "fee": 1}, {"title": "告白气球", "artist": "周杰伦", "id": "2736327882", "duration": 213, "fee": 0}, {"title": "演员", "artist": "薛之谦", "id": "32507038", "duration": 261, "fee": 1}, {"title": "丑八怪", "artist": "薛之谦", "id": "27808044", "duration": 253, "fee": 1}, {"title": "刚刚好", "artist": "薛之谦", "id": "415792881", "duration": 250, "fee": 1}, {"title": "光年之外", "artist": "邓紫棋", "id": "449818741", "duration": 235, "fee": 1}, {"title": "泡沫", "artist": "邓紫棋", "id": "233931", "duration": 258, "fee": 1}, {"title": "喜欢你", "artist": "邓紫棋", "id": "28949444", "duration": 239, "fee": 1}, {"title": "起风了", "artist": "买辣椒也用券", "id": "1330348068", "duration": 325, "fee": 8}, {"title": "追光者", "artist": "岑宁儿", "id": "483671599", "duration": 235, "fee": 1}, {"title": "凉凉", "artist": "杨宗纬", "id": "472137697", "duration": 323, "fee": 1}, {"title": "年少有为", "artist": "李荣浩", "id": "1293886117", "duration": 279, "fee": 1}, {"title": "麻雀", "artist": "李荣浩", "id": "1407551413", "duration": 252, "fee": 1}, {"title": "模特", "artist": "李荣浩", "id": "27731176", "duration": 306, "fee": 1}, {"title": "平凡之路", "artist": "朴树", "id": "28815250", "duration": 302, "fee": 1}, {"title": "南山南", "artist": "马頔", "id": "29715551", "duration": 325, "fee": 1}, {"title": "董小姐", "artist": "宋冬野", "id": "27646198", "duration": 310, "fee": 1}, {"title": "斑马斑马", "artist": "宋冬野", "id": "421934255", "duration": 261, "fee": 0}, {"title": "理想三旬", "artist": "陈鸿宇", "id": "31445772", "duration": 210, "fee": 8}, {"title": "奇妙能力歌", "artist": "陈粒", "id": "30431366", "duration": 253, "fee": 1}, {"title": "走马", "artist": "陈粒", "id": "30431367", "duration": 235, "fee": 1}, {"title": "易燃易爆炸", "artist": "陈粒", "id": "30431376", "duration": 200, "fee": 1}, {"title": "大鱼", "artist": "周深", "id": "516823132", "duration": 317, "fee": 1}, {"title": "光亮", "artist": "周深", "id": "1899994040", "duration": 288, "fee": 1}, {"title": "人是_", "artist": "周深", "id": "2014291207", "duration": 275, "fee": 1}, {"title": "富士山下", "artist": "陈奕迅", "id": "65766", "duration": 258, "fee": 1}, {"title": "十年", "artist": "陈奕迅", "id": "66842", "duration": 205, "fee": 1}, {"title": "浮夸", "artist": "陈奕迅", "id": "66282", "duration": 283, "fee": 1}, {"title": "红玫瑰", "artist": "陈奕迅", "id": "65533", "duration": 239, "fee": 1}, {"title": "爱情转移", "artist": "陈奕迅", "id": "65536", "duration": 259, "fee": 1}, {"title": "海阔天空", "artist": "Beyond", "id": "1357375695", "duration": 239, "fee": 1}, {"title": "光辉岁月", "artist": "Beyond", "id": "346576", "duration": 298, "fee": 1}, {"title": "真的爱你", "artist": "Beyond", "id": "346075", "duration": 275, "fee": 1}, {"title": "海阔天空", "artist": "信乐团", "id": "387717", "duration": 276, "fee": 1}, {"title": "死了都要爱", "artist": "信乐团", "id": "387812", "duration": 269, "fee": 1}, {"title": "离歌", "artist": "信乐团", "id": "387764", "duration": 267, "fee": 1}]
JSONEOF
cat > /tmp/accept43.py <<'PYEOF2'
import json,urllib.request,time,concurrent.futures
data=json.load(open("/tmp/sample43.json"))
token=""
for line in open("/etc/yieyu-music-rust-api.env"):
    if line.startswith("PUBLIC_TOKEN="): token=line.strip().split("=",1)[1]
def resolve(s):
    body=json.dumps({"platform":"netease","track_id":s["id"],"quality":"high","duration_seconds":s["duration"],"title":s["title"],"artist":s["artist"]}).encode()
    req=urllib.request.Request("http://127.0.0.1:18083/yieyu/v1/resolve",data=body,headers={"Content-Type":"application/json","x-yieyu-key":token})
    t=time.time()
    try:
        d=json.load(urllib.request.urlopen(req,timeout=90))
        return {**s,"ok":bool(d.get("ok")),"sec":round(time.time()-t,1),"detail":d.get("detail"),"bytes":(d.get("stream") or {}).get("bytes")}
    except Exception as e:
        try:
            d=json.load(e);return {**s,"ok":False,"sec":round(time.time()-t,1),"detail":d.get("detail")}
        except Exception:return {**s,"ok":False,"detail":str(e)}
with concurrent.futures.ThreadPoolExecutor(2) as ex:out=list(ex.map(resolve,data))
ok=sum(x["ok"] for x in out)
for x in out:print(("OK  " if x["ok"] else "FAIL"),x["title"],x["artist"],"fee",x.get("fee"),x.get("bytes"),str(x.get("sec"))+"s","" if x["ok"] else str(x.get("detail"))[-200:])
print(f"TOTAL {ok}/{len(out)}={ok/len(out)*100:.1f}%")
print("MAX_ACCEPT_90_OK" if ok/len(out)>0.90 else "MAX_ACCEPT_BELOW_90")
PYEOF2
python3 /tmp/accept43.py
