#!/bin/sh
# 取混响的脉冲响应（IR）—— 构建前执行，不把 wav 提交进仓库。
#
# 为什么这么做（和 Steam Audio 同一套思路）：
#   · 13 个 IR 共 6.5MB，进仓库会让每次 clone 都变重
#   · 但我们不"编空壳糊弄"：取不到就**明确打印降级原因**，
#     由 C++ 侧回退到内置算法混响（见 PLAN.md「混响为什么先做 FDN」）
#
# 来源：用户自己的仓库 Yieyuqwqs/Yieyu-music（原出处 OpenAIR，CC BY 3.0）
#   仓库内路径：android/sound-effects/src/main/assets/lx_sound_effects/
#   ⚠ 上游 lyswhut/lx-music-mobile 没有这批文件，别改回去（实测 404）
#
# 用法：sh scripts/fetch-ir.sh [--check]
#   --check  只校验现有文件，不下载（CI 缓存命中时用）
#
# 退出码永远是 0：取不到不是构建失败，而是"这轮构建没有真 IR"。

BASE_URL="${YIEYU_IR_BASE:-https://raw.githubusercontent.com/Yieyuqwqs/Yieyu-music/main/android/sound-effects/src/main/assets/lx_sound_effects}"
DEST="app/src/main/assets/ir"
CHECK_ONLY=0
[ "${1:-}" = "--check" ] && CHECK_ONLY=1

MANIFEST="bright-hall.wav 4f0d8c51a4a5f7a5061c4037136a314a673abb502a86fab869a3b068a4754f83
cardiod-35-10-spread.wav cf3ab1550ea86065baa9f63a00c6265de7360e167a0bc6a1d0ca54b3f97050ad
cinema-diningroom.wav c515a820912cd2fe54f687f6cee36bb2c0b947a6bc23ad057327a8ae9abe44b0
dining-living-true-stereo.wav b0287ec2305edc75d6c484c6a9e55339162acdc2edf7c18b53dfb835563b454f
feedback-spring.wav 41d038558169517e38995325de9309c28ebf7c01abda579ec58670043f1961ba
filter-telephone.wav 4dc96614900e1b3fa85611de2ddfd39f2e26530b3b8336239dc1badbfd89f7e9
living-bedroom-leveled.wav d0ec29a1ac756ee6fcd20e1d05018792e645eb606cdc8727a38497f99de34592
matrix-reverb1.wav 333d05904c01c774b28a05a0fae147f8475f6e4f7daa92c3e16d879867f97d0c
matrix-reverb2.wav 888b47ee698110b8e0de89aa8f03edfcd76f19485b2c08675d5ff1d72c6c1343
s2_r4_bd.wav 400e242cb263d1ce83bed6b7fc2e75f498e0695735974f943d0269befcb31b2f
s3_r1_bd.wav 3ae4c9ade438e69c23e2e26ecc9bc579bee345be506a6ac30349c34c66177be0
spreader50-65ms.wav 40fffaf053416be74002d7636c7b469eb17c8762a0d096491c986d00f9a36e64
tim-omni-35-10-magnetic.wav d73086428420282fe2452f71e289d8521ac9b118947637e9ef97bc832de710c4"

verify_one() {
  # $1=名称 $2=期望哈希；文件缺失或哈希不符都算未就绪
  _f="$DEST/$1"
  [ -f "$_f" ] || return 1
  _got=$(sha256sum "$_f" | cut -d' ' -f1)
  [ "$_got" = "$2" ]
}

mkdir -p "$DEST"

# 注意：用 here-doc 而不是管道，否则 while 在子 shell 里，计数传不出来
MISSING=""
MISSING_COUNT=0
while read -r name hash; do
  [ -z "$name" ] && continue
  if ! verify_one "$name" "$hash"; then
    MISSING="$MISSING $name"
    MISSING_COUNT=$((MISSING_COUNT + 1))
  fi
done <<EOF
$MANIFEST
EOF

if [ "$MISSING_COUNT" -eq 0 ]; then
  echo "IR 已就绪（13/13，哈希全部匹配），跳过下载"
  exit 0
fi

if [ "$CHECK_ONLY" -eq 1 ]; then
  echo "IR 未就绪：缺 $MISSING_COUNT 个 ——$MISSING"
  echo "（--check 模式：不下载，由 CI 决定是否重新取）"
  exit 0
fi

echo "取 IR：缺 $MISSING_COUNT 个"
while read -r name hash; do
  [ -z "$name" ] && continue
  verify_one "$name" "$hash" && continue

  url="$BASE_URL/$name"
  if ! curl -sSL --retry 2 -m 120 -o "$DEST/$name.part" "$url"; then
    rm -f "$DEST/$name.part"
    echo "  ⚠ 下载失败：$name（本次构建回退到内置算法混响）"
    continue
  fi
  got=$(sha256sum "$DEST/$name.part" | cut -d' ' -f1)
  if [ "$got" != "$hash" ]; then
    rm -f "$DEST/$name.part"
    echo "  ⚠ 哈希不匹配：$name（拒绝使用，回退内置混响）"
    continue
  fi
  mv "$DEST/$name.part" "$DEST/$name"
  echo "  ✓ $name"
done <<EOF
$MANIFEST
EOF

COUNT=$(ls "$DEST"/*.wav 2>/dev/null | wc -l | tr -d ' ')
echo "IR 就绪：$COUNT / 13"
[ "$COUNT" -eq 0 ] && echo "（全部不可用：C++ 侧回退内置算法混响，不编空壳假装有 IR）"
exit 0
