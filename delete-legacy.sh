#!/bin/bash
# 夜雨删旧Go8080与上游lxsrcs1101 只留Rust 先备份可回滚 删后复测
set -u
TS=$(date +%Y%m%d-%H%M%S)
BK="/root/yieyu-legacy-backup-$TS"
mkdir -p "$BK" && chmod 700 "$BK" || { echo "MAX_DELETE_ABORT backup mkdir failed"; exit 1; }
echo "备份目录 $BK"

# Rust不活就不删旧的 留退路
if ! curl -sf --max-time 10 http://127.0.0.1:18083/yieyu/v1/health >/dev/null; then
  echo "MAX_DELETE_ABORT Rust18083不健康 先不删旧服务"; exit 1
fi
echo "Rust18083健康 继续"

pids_for_port() {
  ss -tlnpH "sport = :$1" 2>/dev/null | grep -o 'pid=[0-9]*' | cut -d= -f2 | sort -u
}
unit_for_pid() {
  tr '/' '\n' < "/proc/$1/cgroup" 2>/dev/null | grep '\.service$' | head -1
}

UNITS=""
PIDS=""
for port in 8080 1101; do
  for pid in $(pids_for_port "$port"); do
    exe=$(readlink "/proc/$pid/exe" 2>/dev/null || echo "?")
    case "$exe" in
      *yieyu-music-rust-api*|*yieyu-control*)
        echo "MAX_DELETE_ABORT 端口$port上是Rust进程 $exe 不动"; exit 1;;
    esac
    unit=$(unit_for_pid "$pid")
    cwd=$(readlink "/proc/$pid/cwd" 2>/dev/null || echo "?")
    echo "发现旧服务 port=$port pid=$pid exe=$exe unit=${unit:-无} cwd=$cwd"
    echo "port=$port pid=$pid exe=$exe unit=${unit:-} cwd=$cwd" >> "$BK/manifest.txt"
    tr '\0' ' ' < "/proc/$pid/cmdline" > "$BK/cmdline-$port.txt" 2>/dev/null || true
    cp -a "/proc/$pid/environ" "$BK/environ-$port.bin" 2>/dev/null || true
    [ -f "$exe" ] && cp -a "$exe" "$BK/exe-$port-$(basename "$exe")" 2>/dev/null || true
    case "$(basename "$exe")" in
      *lxsrcs*|*lx-source*|*resolve*|*go-music*|*music-api*)
        echo "$exe" >> "$BK/exe-remove-list.txt";;
    esac
    if [ -d "$cwd" ] && [ "$cwd" != "/" ]; then
      tar --exclude='*.log' -czf "$BK/cwd-$port.tgz" -C "$(dirname "$cwd")" "$(basename "$cwd")" 2>/dev/null || true
    fi
    PIDS="$PIDS $pid"
    [ -n "$unit" ] && UNITS="$UNITS $unit"
  done
done

# 没进程也要清残留unit文件
for f in /etc/systemd/system/*.service; do
  [ -f "$f" ] || continue
  if grep -qE 'lxsrcs|lx-source|yieyu-resolve-service|UPSTREAM_BASE_URL' "$f"; then
    u=$(basename "$f")
    case " $UNITS " in *" $u "*) ;; *) UNITS="$UNITS $u"; echo "发现残留unit $u";; esac
  fi
done

# 备份unit与环境文件 生成回滚脚本
{
  echo '#!/bin/bash'
  echo '# 回滚旧Go与上游 恢复unit并启动'
  echo 'set -x'
} > "$BK/rollback.sh"
for unit in $UNITS; do
  systemctl cat "$unit" > "$BK/$unit.cat.txt" 2>/dev/null || true
  [ -f "/etc/systemd/system/$unit" ] && cp -a "/etc/systemd/system/$unit" "$BK/$unit"
  for envf in $(systemctl show "$unit" -p EnvironmentFiles --value 2>/dev/null | tr ' ' '\n' | cut -d: -f1); do
    [ -f "$envf" ] && cp -a "$envf" "$BK/env-$(basename "$envf")" && echo "cp -a $BK/env-$(basename "$envf") $envf" >> "$BK/rollback.sh"
  done
  echo "cp -a $BK/$unit /etc/systemd/system/$unit" >> "$BK/rollback.sh"
done
if [ -f "$BK/exe-remove-list.txt" ]; then
  sort -u "$BK/exe-remove-list.txt" | while read -r f; do
    echo "cp -a $BK/removed-$(basename "$f") $f" >> "$BK/rollback.sh"
  done
fi
echo 'systemctl daemon-reload' >> "$BK/rollback.sh"
for unit in $UNITS; do echo "systemctl enable --now $unit" >> "$BK/rollback.sh"; done
chmod +x "$BK/rollback.sh"
ls -la "$BK"

# 停用删除
for unit in $UNITS; do
  echo "停用 $unit"
  systemctl disable --now "$unit" 2>/dev/null || systemctl stop "$unit" 2>/dev/null || true
done
sleep 2
for pid in $PIDS; do
  if kill -0 "$pid" 2>/dev/null; then echo "TERM pid=$pid"; kill "$pid" 2>/dev/null || true; fi
done
sleep 3
for pid in $PIDS; do
  if kill -0 "$pid" 2>/dev/null; then echo "KILL pid=$pid"; kill -9 "$pid" 2>/dev/null || true; fi
done
for unit in $UNITS; do
  [ -f "/etc/systemd/system/$unit" ] && mv "/etc/systemd/system/$unit" "$BK/$unit.deleted"
done
systemctl daemon-reload
systemctl reset-failed 2>/dev/null || true
if [ -f "$BK/exe-remove-list.txt" ]; then
  sort -u "$BK/exe-remove-list.txt" | while read -r f; do
    if [ -f "$f" ]; then mv "$f" "$BK/removed-$(basename "$f")" && echo "已删旧二进制 $f 备份在 $BK/removed-$(basename "$f")"; fi
  done
fi
crontab -l 2>/dev/null | grep -E 'lxsrcs|8080|1101' && echo "警告 crontab还有旧服务痕迹 手动看" || echo "crontab干净"

# 复测 保留四口加旧8080已关
fail=0
check() { # 名字 地址 期望码
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "$2" || echo 000)
  if [ "$code" = "$3" ]; then echo "OK   $1 $code"; else echo "FAIL $1 实得$code 期望$3"; fail=1; fi
}
check "一起听18081" "http://127.0.0.1:18081/healthz" 200
check "云服务18082" "http://127.0.0.1:18082/healthz" 200
check "Rust主服务18083" "http://127.0.0.1:18083/yieyu/v1/health" 200
TOKEN=$(grep '^PUBLIC_TOKEN=' /etc/yieyu-music-rust-api.env 2>/dev/null | cut -d= -f2-)
code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H "x-yieyu-key: $TOKEN" http://127.0.0.1:18084/yieyu/v1/control/status || echo 000)
if [ "$code" = 200 ]; then echo "OK   控制代理18084 $code"; else echo "FAIL 控制代理18084 实得$code"; fail=1; fi
for port in 8080 1101; do
  if [ -z "$(pids_for_port "$port")" ]; then echo "OK   旧端口$port已关"; else echo "FAIL 旧端口$port还有进程"; fail=1; fi
done

# 43首抽测 同验收样本
cat > /tmp/sample43.json <<'JSONEOF'
[{"title":"山丘","artist":"李宗盛","id":"26598946","duration":405,"fee":1},{"title":"我不难过","artist":"孙燕姿","id":"287398","duration":320,"fee":1},{"title":"成都","artist":"赵雷","id":"436514312","duration":328,"fee":1},{"title":"小幸运","artist":"田馥甄","id":"3343236872","duration":263,"fee":0},{"title":"晴天","artist":"周杰伦","id":"2668397359","duration":270,"fee":8},{"title":"七里香","artist":"周杰伦","id":"2108553289","duration":301,"fee":0},{"title":"稻香","artist":"周杰伦","id":"3381542797","duration":120,"fee":8},{"title":"夜曲","artist":"周杰伦","id":"1945895728","duration":233,"fee":1},{"title":"告白气球","artist":"周杰伦","id":"2736327882","duration":213,"fee":0},{"title":"演员","artist":"薛之谦","id":"32507038","duration":261,"fee":1},{"title":"丑八怪","artist":"薛之谦","id":"27808044","duration":253,"fee":1},{"title":"刚刚好","artist":"薛之谦","id":"415792881","duration":250,"fee":1},{"title":"光年之外","artist":"邓紫棋","id":"449818741","duration":235,"fee":1},{"title":"泡沫","artist":"邓紫棋","id":"233931","duration":258,"fee":1},{"title":"喜欢你","artist":"邓紫棋","id":"28949444","duration":239,"fee":1},{"title":"起风了","artist":"买辣椒也用券","id":"1330348068","duration":325,"fee":8},{"title":"追光者","artist":"岑宁儿","id":"483671599","duration":235,"fee":1},{"title":"凉凉","artist":"杨宗纬","id":"472137697","duration":323,"fee":1},{"title":"年少有为","artist":"李荣浩","id":"1293886117","duration":279,"fee":1},{"title":"麻雀","artist":"李荣浩","id":"1407551413","duration":252,"fee":1},{"title":"模特","artist":"李荣浩","id":"27731176","duration":306,"fee":1},{"title":"平凡之路","artist":"朴树","id":"28815250","duration":302,"fee":1},{"title":"南山南","artist":"马頔","id":"29715551","duration":325,"fee":1},{"title":"董小姐","artist":"宋冬野","id":"27646198","duration":310,"fee":1},{"title":"斑马斑马","artist":"宋冬野","id":"421934255","duration":261,"fee":0},{"title":"理想三旬","artist":"陈鸿宇","id":"31445772","duration":210,"fee":8},{"title":"奇妙能力歌","artist":"陈粒","id":"30431366","duration":253,"fee":1},{"title":"走马","artist":"陈粒","id":"30431367","duration":235,"fee":1},{"title":"易燃易爆炸","artist":"陈粒","id":"30431376","duration":200,"fee":1},{"title":"大鱼","artist":"周深","id":"516823132","duration":317,"fee":1},{"title":"光亮","artist":"周深","id":"1899994040","duration":288,"fee":1},{"title":"人是_","artist":"周深","id":"2014291207","duration":275,"fee":1},{"title":"富士山下","artist":"陈奕迅","id":"65766","duration":258,"fee":1},{"title":"十年","artist":"陈奕迅","id":"66842","duration":205,"fee":1},{"title":"浮夸","artist":"陈奕迅","id":"66282","duration":283,"fee":1},{"title":"红玫瑰","artist":"陈奕迅","id":"65533","duration":239,"fee":1},{"title":"爱情转移","artist":"陈奕迅","id": "65536","duration":259,"fee":1},{"title":"海阔天空","artist":"Beyond","id":"1357375695","duration":239,"fee":1},{"title":"光辉岁月","artist":"Beyond","id":"346576","duration":298,"fee":1},{"title":"真的爱你","artist":"Beyond","id":"346075","duration":275,"fee":1},{"title":"海阔天空","artist":"信乐团","id":"387717","duration":276,"fee":1},{"title":"死了都要爱","artist":"信乐团","id":"387812","duration":269,"fee":1},{"title":"离歌","artist":"信乐团","id":"387764","duration":267,"fee":1}]
JSONEOF
cat > /tmp/check43.py <<'PYEOF'
import json,urllib.request,time,concurrent.futures
data=json.load(open("/tmp/sample43.json"))
token=""
for line in open("/etc/yieyu-music-rust-api.env"):
    if line.startswith("PUBLIC_TOKEN="):
        token=line.strip().split("=",1)[1]
def resolve(s):
    body=json.dumps({"platform":"netease","track_id":s["id"],"quality":"high","duration_seconds":s["duration"],"title":s["title"],"artist":s["artist"]}).encode()
    req=urllib.request.Request("http://127.0.0.1:18083/yieyu/v1/resolve",data=body,headers={"Content-Type":"application/json","x-yieyu-key":token})
    t=time.time()
    try:
        d=json.load(urllib.request.urlopen(req,timeout=90))
        return s,bool(d.get("ok")),round(time.time()-t,1),(d.get("stream") or {}).get("bytes"),d.get("detail")
    except Exception as e:
        return s,False,round(time.time()-t,1),None,str(e)[-160:]
with concurrent.futures.ThreadPoolExecutor(2) as ex:
    out=list(ex.map(resolve,data))
ok=0
for s,good,sec,n,detail in out:
    ok+=good
    print(("OK  " if good else "FAIL"),s["title"],s["artist"],"fee",s["fee"],n,str(sec)+"s","" if good else detail)
print(f"TOTAL {ok}/{len(out)}={ok/len(out)*100:.1f}%")
print("MAX_43_OK" if ok/len(out)>0.90 else "MAX_43_BELOW_90")
PYEOF
python3 /tmp/check43.py
echo "备份在 $BK 回滚跑 $BK/rollback.sh"
if [ "$fail" = 0 ]; then echo "MAX_RUST_ONLY_OK"; else echo "MAX_RUST_ONLY_CHECK_FAIL"; fi
