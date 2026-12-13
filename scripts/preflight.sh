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
# 不能用 tr 直接数：字符串/注释里的 { 不是代码（Kuwo 的 "{'AARTIST':"、
# PlatformSearchProvider 注释里的 callback({...}) 都误报过）。
# awk 词法扫描：跳过行注释、块注释（Kotlin 可嵌套，C/C++ 不嵌套）、
# 普通字符串与字符字面量（含转义）、Kotlin 三引号 raw 字符串、
# C++ raw 字符串 R"delim(...)delim"。Kotlin 模板 ${} 里的括号本身平衡，
# 整串跳过不影响计数。只依赖 awk，没有 node 也能跑。
brace_counts() {
  case "$1" in *.kt) _k=1 ;; *) _k=0 ;; esac
  awk -v kotlin="$_k" '
    BEGIN { state = 0; depth = 0; nopen = 0; nclose = 0; delim = "" }
    # state: 0 代码 1 行注释 2 块注释 3 字符串 4 三引号 raw 5 字符字面量 6 C++ raw
    {
      line = $0; n = length(line); i = 1
      while (i <= n) {
        c = substr(line, i, 1); d = substr(line, i + 1, 1); e = substr(line, i + 2, 1)
        if (state == 0) {
          if (c == "/" && d == "/") { state = 1; i = n + 1 }
          else if (c == "/" && d == "*") { state = 2; depth = 1; i += 2 }
          else if (kotlin && c == "\"" && d == "\"" && e == "\"") { state = 4; i += 3 }
          else if (!kotlin && c == "R" && d == "\"") {
            # 试解析 C++ raw 字符串定界符 R"delim( ；解析不出就当普通代码
            j = i + 2; delim = ""
            while (j <= n && substr(line, j, 1) != "(" && length(delim) <= 16) {
              delim = delim substr(line, j, 1); j++
            }
            if (j <= n && substr(line, j, 1) == "(" && delim ~ /^[A-Za-z0-9_]*$/) {
              state = 6; i = j + 1
            } else { delim = ""; i++ }
          }
          else if (c == "\"") { state = 3; i++ }
          else if (c == "\047") {
            # C++ 数字分隔符 1\047000 不是字符字面量开头
            if (!kotlin && substr(line, i - 1, 1) ~ /[0-9]/ && d ~ /[0-9]/) i++
            else { state = 5; i++ }
          }
          else {
            if (c == "{") nopen++
            else if (c == "}") nclose++
            i++
          }
        } else if (state == 2) {
          if (kotlin && c == "/" && d == "*") { depth++; i += 2 }
          else if (c == "*" && d == "/") { depth--; i += 2; if (depth == 0) state = 0 }
          else i++
        } else if (state == 3 || state == 5) {
          q = (state == 3 ? "\"" : "\047")
          if (c == "\\") i += 2
          else if (c == q) { state = 0; i++ }
          else i++
        } else if (state == 4) {
          if (c == "\"" && d == "\"" && e == "\"") { state = 0; i += 3 }
          else i++
        } else if (state == 6) {
          term = ")" delim "\""
          if (substr(line, i, length(term)) == term) { state = 0; i += length(term) }
          else i++
        } else i++
      }
      # 行尾：未闭合的字符串/字符字面量就此结束，别把整份文件吞掉；
      # 行注释结束（C/C++ 行尾反斜杠续行除外，注释延续到下一行）
      if (state == 3 || state == 5) state = 0
      else if (state == 1 && (kotlin || substr(line, n, 1) != "\\")) state = 0
    }
    END { print nopen, nclose }
  ' "$1"
}
BAD=0
for f in $(find . -name '*.kt' -o -name '*.c' -o -name '*.cpp' -o -name '*.h'); do
  set -- $(brace_counts "$f"); o=$1; c=$2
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

# 平台账号跳转登录必须内嵌官方登录页（Custom Tab 拿不到 cookie）：
# 文件里写 ALLOW_LOGIN_WEBVIEW 才放行 WebView，且仅限该文件。
# JS 引擎（2026-12-11 用户批准落雪式自定义源）：只放行 QuickJS，
# 且仅限写了 ALLOW_QUICKJS 的沙箱宿主文件（core/customsource 的引擎层，
# 脚本只能发受限网络请求）；Rhino 等其它引擎仍然无条件禁止，
# WebView 也不因自定义源而放宽。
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
# 不是 Maven groupId io.github.dokar3：写错时 debug/单测全绿、release 真机
# 导入探活必挂，且错误只在混淆包上出现，CI 不打 release 探活就查不出来。
if grep -q '^-keep class com\.dokar\.quickjs\.\*\*' app/proguard-rules.pro \
   && grep -q '^-keep class com\.dokar\.quickjs\.\*\*' core/customsource/consumer-rules.pro; then
  ok "QuickJS keep 包名与 import 一致（com.dokar.quickjs）"
else
  fail "QuickJS keep 包名写错：app/proguard-rules.pro 与 core/customsource/consumer-rules.pro 都须 keep com.dokar.quickjs.**（不是 groupId io.github.dokar3）"
fi
# alpha13 native 转换层唯独对 Unit 靠类名字符串 strcmp("kotlin.Unit") 识别
# （其余走 IsInstanceOf 平台类）：R8 改名后 Unit 跨桥抛
# "Cannot convert java type 'I4.y' to a js value"，release 真机导入脚本
# 顶层 lx.send 即炸、debug 全绿。两道防线缺一不可：宿主绑定回 null 不让
# Unit 跨桥（返回类型只许 Any?/String/Boolean 白名单且须显式标注），
# 且两份 rules 都 keep kotlin.Unit 做纵深防御。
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

# ---------- 7. 红线：ExoPlayer 只能在 core:player ----------
# 例外：动态视频壁纸背景层（文件里写 ALLOW_VIDEO_WALLPAPER 才放行，
# 它是独立的静音循环渲染器，不碰音乐播放链；红线防的是播放器外泄）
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

# ---------- 防改卷（2026-12-13 夜雨拍板）：守卫断言只许涨不许跌 ----------
# 谁为了绿灯删测试/删断言，这里先红；下限在 scripts/guard_floor.json，
# 下调下限需夜雨拍板。python3 不在时跳过（CI 审计步必有 python3）。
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
