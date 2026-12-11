#!/system/bin/sh
# 接口实现完整性：漏 override 是必编译失败项
set -u
cd "$(dirname "$0")/.." || exit 1

TMP=.preflight-impl; rm -rf $TMP; mkdir -p $TMP
FAILED=0
fail() { FAILED=1; printf 'FAIL  %s\n' "$*"; }
ok()   { printf 'ok    %s\n' "$*"; }

# ---- 1. MusicPlayer 接口 ----
IFACE=core/player/src/main/java/com/yieyu/core/player/MusicPlayer.kt
IMPL=core/player/src/main/java/com/yieyu/core/player/ExoMusicPlayer.kt
# 成员名要含下划线/数字，且 companion object 段不是接口成员：
# 以前 grep 只取 [a-zA-Z]+，companion 里的 EMPTY_POSITION_MS 被截成
# EMPTY 并误判为"接口成员未实现"。先按花括号深度剔掉 companion 段再提取。
sed -n '/^interface MusicPlayer/,/^}/p' "$IFACE" \
  | awk '
      skipping {
        depth += gsub(/\{/, "{"); depth -= gsub(/\}/, "}")
        if (depth <= 0) skipping = 0
        next
      }
      /companion +object/ {
        skipping = 1
        depth = gsub(/\{/, "{") - gsub(/\}/, "}")
        if (depth <= 0) skipping = 0
        next
      }
      { print }
    ' \
  | grep -oE '(^|[^A-Za-z_])(fun|val) [A-Za-z_][A-Za-z0-9_]*' \
  | awk '{print $NF}' | sort -u > $TMP/iface.txt

BAD=0
while read -r m; do
  grep -qE "override (suspend )?(fun|val) $m[ (:<]" "$IMPL" || { fail "MusicPlayer.$m 未实现"; BAD=1; }
done < $TMP/iface.txt
[ $BAD -eq 0 ] && ok "MusicPlayer 实现完整（$(grep -c '' $TMP/iface.txt) 个成员）"

# ---- 2. Reducer 实现（只查真正实现，不查类型引用） ----
grep -rlE '^(internal |private |public )*(object|class) [A-Za-z]+ : Reducer<' --include='*.kt' . > $TMP/reducers.txt || true
BAD=0
if [ -s $TMP/reducers.txt ]; then
  while read -r f; do
    grep -qE 'override fun reduce\(' "$f" || { fail "Reducer 缺 reduce：$f"; BAD=1; }
  done < $TMP/reducers.txt
fi
[ $BAD -eq 0 ] && ok "Reducer 实现完整（$(grep -c '' $TMP/reducers.txt) 个）"

# ---- 3. MviViewModel 子类必须声明 reducer ----
grep -rl 'MviViewModel<' --include='*.kt' . \
  | grep 'ViewModel\.kt$' | grep -v '^\./core/mvi/' > $TMP/vms.txt || true
BAD=0
if [ -s $TMP/vms.txt ]; then
  while read -r f; do
    grep -qE 'override val reducer' "$f" || { fail "ViewModel 缺 reducer：$f"; BAD=1; }
  done < $TMP/vms.txt
fi
[ $BAD -eq 0 ] && ok "ViewModel 均声明 reducer（$(grep -c '' $TMP/vms.txt) 个）"

# ---- 4. BaseAudioProcessor 子类必须实现 queueInput ----
grep -rl 'BaseAudioProcessor()' --include='*.kt' . > $TMP/aps.txt || true
BAD=0
if [ -s $TMP/aps.txt ]; then
  while read -r f; do
    grep -qE 'override fun queueInput\(' "$f" || { fail "AudioProcessor 缺 queueInput：$f"; BAD=1; }
  done < $TMP/aps.txt
fi
[ $BAD -eq 0 ] && ok "AudioProcessor 实现完整（$(grep -c '' $TMP/aps.txt) 个）"

rm -rf $TMP
[ $FAILED -eq 0 ] || exit 1
