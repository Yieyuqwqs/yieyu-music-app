// 占位头：真值由 Gradle generateNativeKeyShare 生成到 build 目录并优先 include；
// 此文件只让静态自检能解析 include，CMake 缺生成头直接报错、绝不拿占位出包。
#pragma once
static const unsigned char kYieyuGfShares[4][16] = {{0}};
static const unsigned char kYieyuGfMasks[4][16] = {{0}};
static const unsigned char kYieyuGfBasis[3] = {0};
