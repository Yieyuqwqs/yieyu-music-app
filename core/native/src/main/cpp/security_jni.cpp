// 防泄露 native 出口：字符串还原 + ptrace/注入特征扫描。诚实边界：
// 这里的东西全都能被 Frida hook 掉返回值，.so 也能被静态分析。

#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

#include "key_share.h"

namespace {

// 关键字符串异或存储、运行时解（夜雨拍板）：.so strings 不见明文特征词。
const unsigned char kEnc0[] = {60, 40, 51, 62, 59};
const unsigned char kEnc1[] = {61, 47, 55, 119, 48, 41};
const unsigned char kEnc2[] = {34, 42, 53, 41, 63, 62};
const unsigned char kEnc3[] = {54, 41, 42, 53, 41, 63, 62};
const unsigned char kEnc4[] = {41, 47, 56, 41, 46, 40, 59, 46, 63};
const unsigned char kEnc5[] = {57, 35, 62, 51, 59};
const unsigned char kEnc6[] = {14, 40, 59, 57, 63, 40, 10, 51, 62, 96};
const unsigned char kEnc7[] = {117, 42, 40, 53, 57, 117, 41, 63, 54, 60, 117, 41, 46, 59, 46, 47, 41};
const unsigned char kEnc8[] = {117, 42, 40, 53, 57, 117, 41, 63, 54, 60, 117, 55, 59, 42, 41};

std::string decode_xor(const unsigned char *data, size_t len) {
    std::string out;
    out.reserve(len);
    for (size_t i = 0; i < len; ++i) out.push_back(static_cast<char>(data[i] ^ 0x5A));
    return out;
}

template <size_t N>
std::string decode_xor(const unsigned char (&data)[N]) {
    return decode_xor(data, N);
}

int hex_digit(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/** 读整个 /proc 文件（上限防爆）；失败返回空串，调用方按「没检出」处理 */
std::string read_proc_file(const char *path, size_t limit) {
    FILE *fp = std::fopen(path, "r");
    if (fp == nullptr) return {};
    std::string out;
    char buf[4096];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof(buf), fp)) > 0) {
        out.append(buf, n);
        if (out.size() >= limit) break;
    }
    std::fclose(fp);
    return out;
}

bool contains_ci(const std::string &haystack, const char *needle) {
    // maps 里路径大小写不一，关键词全小写，逐字折叠比较；
    // maps 通常几百 KB，朴素查找足够（启动期只跑一次）
    const size_t nlen = std::strlen(needle);
    if (nlen == 0 || haystack.size() < nlen) return false;
    for (size_t i = 0; i + nlen <= haystack.size(); ++i) {
        size_t j = 0;
        while (j < nlen) {
            char c = haystack[i + j];
            if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
            if (c != needle[j]) break;
            ++j;
        }
        if (j == nlen) return true;
    }
    return false;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_yieyu_core_nativebridge_NativeSecurity_nativeDecode(
        JNIEnv *env, jobject /*thiz*/, jstring hex, jint seed) {
    if (hex == nullptr) return nullptr;
    const char *chars = env->GetStringUTFChars(hex, nullptr);
    if (chars == nullptr) return nullptr;
    const size_t len = std::strlen(chars);
    std::string plain;
    bool ok = (len % 2 == 0);
    uint32_t state = static_cast<uint32_t>(seed);
    if (ok) {
        plain.reserve(len / 2);
        for (size_t i = 0; i < len; i += 2) {
            const int hi = hex_digit(chars[i]);
            const int lo = hex_digit(chars[i + 1]);
            if (hi < 0 || lo < 0) {
                ok = false;
                break;
            }
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            plain.push_back(static_cast<char>(
                    ((hi << 4) | lo) ^ static_cast<int>(state >> 24)));
        }
    }
    env->ReleaseStringUTFChars(hex, chars);
    // 非法 hex 返回 null，Kotlin 侧回退同算法实现（结果同为空串语义）
    if (!ok) return nullptr;
    return env->NewStringUTF(plain.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeSecurity_nativeTracerPid(
        JNIEnv * /*env*/, jobject /*thiz*/) {
    const std::string status = read_proc_file(decode_xor(kEnc7).c_str(), 64 * 1024);
    const std::string key_str = decode_xor(kEnc6);
    const char *key = key_str.c_str();
    const size_t pos = status.find(key);
    if (pos == std::string::npos) return 0;
    return static_cast<jint>(std::strtol(status.c_str() + pos + std::strlen(key),
                                          nullptr, 10));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeSecurity_nativeInjectionMask(
        JNIEnv * /*env*/, jobject /*thiz*/) {
    // maps 上限 4MB：正常进程远小于此，超限截断也够扫到注入库路径
    const std::string maps = read_proc_file(decode_xor(kEnc8).c_str(), 4 * 1024 * 1024);
    if (maps.empty()) return 0;
    jint mask = 0;
    // 特征词与 NativeSecurity.maskOf 保持一致（异或存储）
    if (contains_ci(maps, decode_xor(kEnc0).c_str()) || contains_ci(maps, decode_xor(kEnc1).c_str())) mask |= 1;
    if (contains_ci(maps, decode_xor(kEnc2).c_str()) || contains_ci(maps, decode_xor(kEnc3).c_str())) mask |= 2;
    if (contains_ci(maps, decode_xor(kEnc4).c_str()) || contains_ci(maps, decode_xor(kEnc5).c_str())) mask |= 4;
    return mask;
}

namespace {

// GF(2^8) 乘法（约化多项式 0x11b），掩码选择无数据相关分支。
unsigned char gf_mul(unsigned char a, unsigned char b) {
    unsigned int out = 0;
    unsigned int x = a;
    for (int i = 0; i < 8; ++i) {
        out ^= x & (0u - ((b >> i) & 1u));
        x = ((x << 1) ^ (0x1Bu & (0u - (x >> 7)))) & 0xFFu;
    }
    return static_cast<unsigned char>(out);
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_yieyu_core_nativebridge_NativeKeyShare_nativeShare(
        JNIEnv *env, jobject /*thiz*/) {
    // 多项式分片拼装：前三片拉格朗日基组合还原半边，第四片作诱饵路数据。
    jbyte share[16];
    for (int i = 0; i < 16; ++i) {
        const unsigned char y0 = kYieyuGfShares[0][i] ^ kYieyuGfMasks[0][i];
        const unsigned char y1 = kYieyuGfShares[1][i] ^ kYieyuGfMasks[1][i];
        const unsigned char y2 = kYieyuGfShares[2][i] ^ kYieyuGfMasks[2][i];
        const unsigned char decoy = kYieyuGfShares[3][i] ^ kYieyuGfMasks[3][i];
        const unsigned char real = static_cast<unsigned char>(
                gf_mul(y0, kYieyuGfBasis[0]) ^ gf_mul(y1, kYieyuGfBasis[1])
                ^ gf_mul(y2, kYieyuGfBasis[2]));
        // 不透明谓词：x(x+1) 恒偶，掩码恒 0，无分支选择真值；
        // 静态分析看似可能走诱饵路，正常运行永不触发。
        const unsigned int x = real ^ decoy;
        const unsigned int mask = 0u - ((x * (x + 1)) & 1u);
        share[i] = static_cast<jbyte>(real ^ (mask & (real ^ decoy)));
    }
    jbyteArray out = env->NewByteArray(16);
    if (out != nullptr) env->SetByteArrayRegion(out, 0, 16, share);
    return out;
}
