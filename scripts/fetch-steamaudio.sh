#!/system/bin/sh
# 取官方 Steam Audio SDK（Valve，Apache-2.0），校验 SHA-256，只解出我们需要的部分。
#
# 为什么不在仓库里存二进制：每个 ABI 的 libphonon.so 有 18~21MB，三个 ABI 就是 58MB。
# 仓库里只留脚本 + 固定版本的校验值，构建前跑一次即可（CI 会缓存下载物）。
#
# 用法：sh scripts/fetch-steamaudio.sh        # 缺失才下载
#       FORCE=1 sh scripts/fetch-steamaudio.sh # 强制重新下载
set -u

VERSION="4.8.1"
SHA256="4a0aa5ec1176f38f0b0993a37c2259d9e86f27e22d5e24f83ec4c3cb9a1d5449"
URL="https://github.com/ValveSoftware/steam-audio/releases/download/v${VERSION}/steamaudio_${VERSION}.zip"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CACHE="$ROOT/.steamaudio"
ZIP="$CACHE/steamaudio_${VERSION}.zip"
DEST_INC="$ROOT/core/native/src/main/cpp/include"
DEST_JNI="$ROOT/core/native/src/main/jniLibs"

mkdir -p "$CACHE" "$DEST_INC" "$DEST_JNI"

if [ "${FORCE:-0}" = "1" ]; then
  rm -f "$ZIP"
fi

if [ ! -f "$ZIP" ]; then
  echo "[steam-audio] 下载 $URL"
  if ! curl -sSL --retry 3 -m 1800 -o "$ZIP.part" "$URL"; then
    echo "[steam-audio] 下载失败，跳过（构建会走 stub）"
    rm -f "$ZIP.part"
    exit 0
  fi
  mv "$ZIP.part" "$ZIP"
fi

ACTUAL="$(sha256sum "$ZIP" | cut -d' ' -f1)"
if [ "$ACTUAL" != "$SHA256" ]; then
  echo "[steam-audio] SHA-256 不匹配，丢弃（构建会走 stub）"
  echo "  expected $SHA256"
  echo "  actual   $ACTUAL"
  rm -f "$ZIP"
  exit 0
fi

TMP="$CACHE/extract"
rm -rf "$TMP"
mkdir -p "$TMP"
# 解全部再挑：toybox unzip 对通配路径的支持不可靠，宁可多解一次
if ! unzip -q -o "$ZIP" -d "$TMP"; then
  echo "[steam-audio] 解压失败，跳过（构建会走 stub）"
  rm -rf "$TMP"
  exit 0
fi

SRC="$TMP/steamaudio"
cp "$SRC/include/phonon.h" "$DEST_INC/" 2>/dev/null
cp "$SRC/include/phonon_version.h" "$DEST_INC/" 2>/dev/null
cp "$SRC/include/phonon_interfaces.h" "$DEST_INC/" 2>/dev/null

mkdir -p "$DEST_JNI/arm64-v8a" "$DEST_JNI/armeabi-v7a" "$DEST_JNI/x86_64"
cp "$SRC/lib/android-armv8/libphonon.so" "$DEST_JNI/arm64-v8a/" 2>/dev/null
cp "$SRC/lib/android-armv7/libphonon.so" "$DEST_JNI/armeabi-v7a/" 2>/dev/null
cp "$SRC/lib/android-x64/libphonon.so" "$DEST_JNI/x86_64/" 2>/dev/null

rm -rf "$TMP"
echo "[steam-audio] 就绪：$(ls "$DEST_JNI" 2>/dev/null | tr '\n' ' ')"
