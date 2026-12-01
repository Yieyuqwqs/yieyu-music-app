#!/system/bin/sh
# 预编译不变量检查：不依赖 JDK/SDK，手机 / CI / 电脑都能跑
set -u
cd "$(dirname "$0")/.." || exit 1

TMP=.preflight; rm -rf $TMP; mkdir -p $TMP
FAILED=0
fail() { FAILED=1; printf 'FAIL  %s\n' "$*"; }
ok()   { printf 'ok    %s\n' "$*"; }

# ---------- 1. version catalog 引用 ----------
awk '
  /^\[libraries\]/ { sec=1; next }
  /^\[plugins\]/   { sec=2; next }
  /^\[/            { sec=0; next }
  sec==1 && $2 == "=" { k=$1; gsub(/-/,".",k); print "libs." k }
  sec==2 && $2 == "=" { k=$1; gsub(/-/,".",k); print "libs.plugins." k }
' gradle/libs.versions.toml | sort -u > $TMP/catalog.txt

grep -ohE 'libs\.[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)*' $(find . -name '*.gradle.kts') \
  | sort -u > $TMP/used.txt

grep -vxF -f $TMP/catalog.txt $TMP/used.txt > $TMP/missing.txt || true
if [ -s $TMP/missing.txt ]; then
  fail "catalog 缺失引用：$(tr '\n' ' ' < $TMP/missing.txt)"
else
  ok "catalog 引用完整（$(grep -c '' $TMP/used.txt) 个 accessor）"
fi

# ---------- 2. 包名 / 目录 ----------
BAD=0
for f in $(find . -name '*.kt' -o -name '*.java'); do
  pkg=$(sed -n 's/^package \(.*\)$/\1/p' "$f" | head -1)
  d=$(echo "$f" | sed -n 's#.*/src/main/java/\(.*\)/[^/]*#\1#p')
  [ -z "$d" ] && d=$(echo "$f" | sed -n 's#.*/src/main/kotlin/\(.*\)/[^/]*#\1#p')
  [ -z "$d" ] && d=$(echo "$f" | sed -n 's#.*/src/test/java/\(.*\)/[^/]*#\1#p')
  [ -z "$d" ] && d=$(echo "$f" | sed -n 's#.*/src/test/kotlin/\(.*\)/[^/]*#\1#p')
  [ -z "$d" ] && d=$(echo "$f" | sed -n 's#.*/src/androidTest/java/\(.*\)/[^/]*#\1#p')
  d=$(echo "$d" | tr '/' '.')
  if [ "$pkg" != "$d" ]; then fail "包名不符 $f  pkg=$pkg path=$d"; BAD=1; fi
done
[ $BAD -eq 0 ] && ok "包名/路径一致（$(find . -name '*.kt' -o -name '*.java' | wc -l) 个文件）"

# ---------- 3. 大括号平衡 ----------
BAD=0
for f in $(find . -name '*.kt' -o -name '*.c' -o -name '*.cpp' -o -name '*.h'); do
  o=$(tr -cd '{' < "$f" | wc -c); c=$(tr -cd '}' < "$f" | wc -c)
  if [ "$o" != "$c" ]; then fail "括号不平衡 $f ($o/$c)"; BAD=1; fi
done
[ $BAD -eq 0 ] && ok "括号平衡"

# ---------- 4. JNI 符号双向匹配 ----------
: > $TMP/expect.txt
for f in $(grep -rl 'external fun' --include='*.kt' .); do
  pkg=$(sed -n 's/^package \(.*\)$/\1/p' "$f" | head -1)
  cls=$(basename "$f" .kt)
  prefix="Java_$(echo "$pkg" | tr '.' '_')_${cls}_"
  for m in $(grep -oE 'external fun [A-Za-z0-9_]+' "$f" | awk '{print $3}' | sort -u); do
    echo "${prefix}${m}" >> $TMP/expect.txt
  done
done
sort -u $TMP/expect.txt > $TMP/expect_sorted.txt && mv $TMP/expect_sorted.txt $TMP/expect.txt
grep -rhoE 'Java_[A-Za-z0-9_]+' --include='*.cpp' . | sort -u > $TMP/actual.txt

grep -vxF -f $TMP/actual.txt $TMP/expect.txt > $TMP/jni_missing.txt || true
grep -vxF -f $TMP/expect.txt $TMP/actual.txt > $TMP/jni_extra.txt || true

if [ -s $TMP/jni_missing.txt ]; then
  fail "JNI 未实现：$(tr '\n' ' ' < $TMP/jni_missing.txt)"
else
  ok "JNI 符号匹配（$(grep -c '' $TMP/expect.txt) 个，C++ 未被引用 $(wc -l < $TMP/jni_extra.txt) 个）"
fi

# ---------- 5. settings 与模块目录一致 ----------
grep -oE 'include\(":[A-Za-z0-9:_-]+"\)' settings.gradle.kts \
  | sed 's/include("//;s/")//;s#^:##;s#:#/#g' | sort -u > $TMP/mods.txt
BAD=0
while read -r m; do
  [ -f "$m/build.gradle.kts" ] || { fail "模块缺 build.gradle.kts：$m"; BAD=1; }
done < $TMP/mods.txt
[ $BAD -eq 0 ] && ok "settings 与模块目录一致（$(grep -c '' $TMP/mods.txt) 个模块）"

# ---------- 6. 红线：无本地扫描 / 无 JS / 无 LiveData ----------
# 允许显式声明用途的文件：文件里写 ALLOW_MEDIASTORE 才放行（目前只有诊断报告导出）
# 这样红线仍然是"默认禁止"，而不是整条规则作废。
# 只认"真的调用"（import / MediaStore. / MediaScannerConnection），
# 注释里提到这个词（比如解释"为什么不走 MediaStore"）不算。
# 同时排除 .verify/：那里是 edit.mjs 的备份，不是源码。
MEDIA_OFFENDERS=$(grep -rlE '^import android\.provider\.MediaStore|MediaStore\.|MediaScannerConnection' --include='*.kt' . 2>/dev/null \
  | grep -v '^\./\.verify/' \
  | while read -r f; do grep -q 'ALLOW_MEDIASTORE' "$f" || echo "$f"; done)

if [ -n "$MEDIA_OFFENDERS" ]; then
  fail "红线：出现 MediaStore 实际调用（$(echo "$MEDIA_OFFENDERS" | tr '\n' ' ')）"
else
  ok "红线：无本地媒体扫描"
fi

if grep -rqE '^import (android\.webkit|com\.easylogging|org\.mozilla)|WebView|QuickJS|Rhino' --include='*.kt' .; then
  fail "红线：出现 JS 引擎痕迹"
else
  ok "红线：无 JS 引擎"
fi
if grep -rqE '^import androidx\.lifecycle\.(LiveData|MutableLiveData)|LiveData<|MutableLiveData' --include='*.kt' .; then
  fail "红线：出现 LiveData"
else
  ok "红线：无 LiveData（纯 StateFlow/State）"
fi

# ---------- 7. 红线：ExoPlayer 只能在 core:player ----------
leak=$(grep -rlE '^import androidx\.media3\.exoplayer' --include='*.kt' . | grep -v '^\./core/player/' || true)
if [ -n "$leak" ]; then
  fail "红线：core:player 之外引入 ExoPlayer：$(echo $leak | tr '\n' ' ')"
else
  ok "红线：ExoPlayer 仅 :core:player 引入"
fi

# ---------- 8. Manifest 声明的组件确实存在 ----------
if grep -q 'service.PlaybackService' core/player/src/main/AndroidManifest.xml; then
  if [ -f core/player/src/main/java/com/yieyu/core/player/service/PlaybackService.kt ]; then
    ok "Manifest 服务类存在"
  else
    fail "Manifest 声明了 PlaybackService 但文件不存在"
  fi
fi

# ---------- 8.5 清单勾选必须拿得出证据（"已完成"不能只靠手勾） ----------
if command -v node >/dev/null 2>&1 && [ -f tools/status.mjs ]; then
  if node tools/status.mjs; then
    ok "清单与事实一致（tools/status.mjs）"
  else
    fail "清单里勾了「已完成」但证据不成立（见 STATUS LIE；别改证据，改代码或改勾）"
  fi
fi

sh scripts/check_impl.sh || FAILED=1

# ---------- 9. 假无损判墙算法的本地等价验证（2 秒，替代一轮 5 分钟模拟器） ----------
if command -v node >/dev/null 2>&1 && [ -f tools/probe-sim.mjs ]; then
  if node tools/probe-sim.mjs; then
    ok "假无损判墙算法（本地等价）"
  else
    fail "假无损判墙算法不达标（详见上面 PROBE-SIM 输出）"
  fi
fi

# ---------- 静态自检（Node）：字符串模板 / 重复声明 / 括号 等"白等一轮 CI"的错误 ----------
if command -v node >/dev/null 2>&1; then
  if node scripts/selfcheck.mjs; then
    ok "静态自检（模板变量 / 重复声明 / 括号平衡）"
  else
    fail "静态自检未通过（详见上面的 SELFCHECK 输出）"
  fi
else
  echo "skip  没有 node，跳过静态自检"
fi

# ---------- 根因审计（P5）：只报告，不阻断 ----------
if command -v node >/dev/null 2>&1; then
  echo ""
  node tools/audit.mjs || true
  echo ""
fi

rm -rf $TMP
echo "----------------------------------------"
if [ $FAILED -eq 0 ]; then echo "PREFLIGHT PASS"; exit 0; else echo "PREFLIGHT FAIL"; exit 1; fi
