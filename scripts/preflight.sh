#!/system/bin/sh
# 预编译不变量检查：不依赖 JDK/SDK，手机 / CI / 电脑都能跑
set -u
cd "$(dirname "$0")/.." || exit 1

TMP=.preflight; rm -rf $TMP; mkdir -p $TMP
FAILED=0
fail() { FAILED=1; printf 'FAIL  %s\n' "$*"; }
ok()   { printf 'ok    %s\n' "$*"; }

# ---------- 0. 守卫先行（夜雨拍板）：if 先查、架构再查，红了立刻停 ----------
# 两条全仓守卫只要零点几秒，排最前快失败，不让后面的慢检查白跑。
# 全仓全查不缓存；通过才继续其余审计。
if python3 scripts/check_if_regex_ceiling.py; then
  ok "生产 if/正则未超上限"
else
  fail "生产 if/正则超上限（只降不升）"
  echo "PREFLIGHT FAIL（守卫先行，if 先红）"; exit 1
fi
if python3 scripts/check_architecture.py; then
  ok "架构依赖规则"
else
  fail "架构依赖规则违规（见上）"
  echo "PREFLIGHT FAIL（守卫先行，架构红）"; exit 1
fi

# 改动模块清单（增量出包对账用，只报告不跳过任何检查）：
# 没改的模块靠 Gradle build cache 跳过编译，守卫与审计仍全仓全跑。
if git rev-parse HEAD^ >/dev/null 2>&1; then
  echo "改动模块：$(git diff --name-only HEAD^ HEAD | cut -d/ -f1-2 | sort -u | tr '\n' ' ')"
fi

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

# ---------- 2+3. 包名/目录 + 大括号平衡（快速检查器单遍全扫） ----------
if python3 scripts/preflight_fast.py; then
  :
else
  FAILED=1
fi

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

# ---------- 6. 红线：无本地扫描 / 无 JS / 无 LiveData ----------允
# 许显式声明用途的文件；ALLOW_MEDIASTORE。
MEDIA_OFFENDERS=$(grep -rlE '^import android\.provider\.MediaStore|MediaStore\.|MediaScannerConnection' --include='*.kt' . 2>/dev/null \
  | grep -v '^\./\.verify/' \
  | while read -r f; do grep -q 'ALLOW_MEDIASTORE' "$f" || echo "$f"; done)

if [ -n "$MEDIA_OFFENDERS" ]; then
  fail "红线：出现 MediaStore 实际调用（$(echo "$MEDIA_OFFENDERS" | tr '\n' ' ')）"
else
  ok "红线：无本地媒体扫描"
fi

# 平台账号跳转登录必须内嵌官方登录页（Custom Tab 拿不到 cookie）：
# 文件里写 ALLOW_LOGIN_WEBVIEW 才放行 WebView，且仅限该文件；ALLOW_QUICKJS。
JS_OFFENDERS=$(grep -rlE '^import android\.webkit|WebView|QuickJS|Rhino' --include='*.kt' . 2>/dev/null \
  | grep -v '^\./\.verify/' \
  | while read -r f; do
      # 三条独立判定：一个标记不能替另一个放行（沙箱文件里混进 WebView 照样报）
      if grep -qE 'Rhino' "$f"; then echo "$f";
      elif grep -q 'QuickJS' "$f" && ! grep -q 'ALLOW_QUICKJS' "$f"; then echo "$f";
      elif grep -qE '^import android\.webkit|WebView' "$f" && ! grep -q 'ALLOW_LOGIN_WEBVIEW' "$f"; then echo "$f";
      fi
    done)
if [ -n "$JS_OFFENDERS" ]; then
  fail "红线：出现未放行的 JS 引擎痕迹（$(echo "$JS_OFFENDERS" | tr '\n' ' ')）"
else
  ok "红线：JS 引擎仅限 ALLOW_QUICKJS 沙箱文件（Rhino 禁，官方登录页 WebView 除外）"
fi
# QuickJS 的 R8 keep 必须写真实包名 com.dokar.quickjs（沙箱文件的 import），
# 不是 Maven groupId io.github.dokar3。
if grep -q '^-keepclasseswithmembernames class com\.dokar\.quickjs\.\*\*' app/proguard-rules.pro \
   && grep -q '^-keepclasseswithmembernames class com\.dokar\.quickjs\.\*\*' core/customsource/consumer-rules.pro; then
  ok "QuickJS keep 包名与 import 一致（com.dokar.quickjs）"
else
  fail "QuickJS keep 包名写错：app/proguard-rules.pro 与 core/customsource/consumer-rules.pro 都须窄 keep com.dokar.quickjs.** 的 native 类名（不是 groupId io.github.dokar3）"
fi
# alpha13 native 转换层唯独对 Unit 靠类名字符串 strcmp("kotlin.Unit"
# ) 识别（其余走 IsInstanceOf 平台类）。
SANDBOX_KT=core/customsource/src/main/java/com/yieyu/core/customsource/QuickJsSandbox.kt
HOST_FN=$(grep -c 'engine\.function' "$SANDBOX_KT")
HOST_TYPED=$(grep -cE 'engine\.function<(Any\?|String|Boolean)>' "$SANDBOX_KT")
HOST_UNIT=$(awk '/private fun bindHostFunctions/,/^    }$/' "$SANDBOX_KT" | grep -cw 'Unit' || true)
if grep -q '^-keep class kotlin\.Unit' app/proguard-rules.pro \
   && grep -q '^-keep class kotlin\.Unit' core/customsource/consumer-rules.pro \
   && [ "$HOST_FN" -gt 0 ] && [ "$HOST_FN" -eq "$HOST_TYPED" ] && [ "$HOST_UNIT" -eq 0 ]; then
  ok "QuickJS 宿主绑定不回 Unit（$HOST_FN 条返回类型在白名单内）且 kotlin.Unit 已 keep"
else
  fail "QuickJS Unit 跨桥防线破了：绑定须显式标注 Any?/String/Boolean 返回且不回 Unit（现有 $HOST_FN 条、白名单内 $HOST_TYPED 条、bindHostFunctions 内 Unit 出现 $HOST_UNIT 次），app/proguard-rules.pro 与 core/customsource/consumer-rules.pro 都须 -keep class kotlin.Unit"
fi
if grep -rqE '^import androidx\.lifecycle\.(LiveData|MutableLiveData)|LiveData<|MutableLiveData' --include='*.kt' .; then
  fail "红线：出现 LiveData"
else
  ok "红线：无 LiveData（纯 StateFlow/State）"
fi

# ---------- 7. 红线：ExoPlayer 只能在 core:player ----------例外：
# 动态视频壁纸背景层文件里写 ALLOW_VIDEO_WALLPAPER 才放行。
leak=$(grep -rlE '^import androidx\.media3\.exoplayer' --include='*.kt' . | grep -v '^\./core/player/' | while read -r f; do grep -q 'ALLOW_VIDEO_WALLPAPER' "$f" || echo "$f"; done || true)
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

# ---------- 防改卷（2026-12-13 夜雨拍板）：
# 守卫断言只许涨不许跌 ----------谁为了绿灯删测试/删断言，这里先红；下限在 scripts/guard_floor.json，下调下限需夜雨拍板。
if command -v python3 >/dev/null 2>&1; then
  if python3 scripts/check_guard_integrity.py; then
    ok "防改卷（守卫断言未删减）"
  else
    fail "防改卷未通过（守卫断言被删减，见上）"
  fi
fi

sh scripts/check_impl.sh || FAILED=1

# ---------- 静态自检（Rust）：字符串模板 / 重复声明 / 括号 等"白等一轮 CI"的错误 ----------
# 二进制按源码哈希缓存（scripts/selfcheck.sh）：首次编译慢，之后直接跑缓存。
sh scripts/selfcheck.sh
SELFCHECK_EXIT=$?
if [ $SELFCHECK_EXIT -eq 0 ]; then
  ok "静态自检（模板变量 / 重复声明 / 括号平衡）"
elif [ $SELFCHECK_EXIT -eq 127 ]; then
  echo "skip  没有 cargo 且无缓存二进制，跳过静态自检"
else
  fail "静态自检未通过（详见上面的 SELFCHECK 输出）"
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
