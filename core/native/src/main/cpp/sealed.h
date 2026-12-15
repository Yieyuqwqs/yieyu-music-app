// 敏感常量解密核心：全密钥只以 GF 分片+掩码存 .so，解密全在此。
// dex 里无密钥无算法；诚实边界：动态插桩仍可 hook 明文出口。
#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

#include <sealed_key.h>

namespace yieyu_sealed {

inline uint32_t rotr(uint32_t x, int n) { return (x >> n) | (x << (32 - n)); }

// 标准 SHA-256（FIPS 180-4），与构建期 Python 密钥流逐字节一致，
// 守卫测试编译本头真跑 95 条清单往返，错一位先红。
inline void sha256(const unsigned char *data, size_t len,
                   unsigned char out[32]) {
    static const uint32_t k[64] = {
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b,
        0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01,
        0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7,
        0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152,
        0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
        0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819,
        0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08,
        0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f,
        0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
        0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    };
    uint32_t h[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                     0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    const size_t padded = ((len + 9 + 63) / 64) * 64;
    // 输入恒为密钥+nonce+计数器 44B，上限防御只防误用爆栈。
    unsigned char block[128];
    if (padded > sizeof(block)) {
        std::memset(out, 0, 32);
        return;
    }
    std::memset(block, 0, padded);
    std::memcpy(block, data, len);
    block[len] = 0x80;
    const uint64_t bits = static_cast<uint64_t>(len) * 8;
    for (int i = 0; i < 8; ++i) {
        block[padded - 1 - i] =
            static_cast<unsigned char>((bits >> (i * 8)) & 0xFF);
    }
    for (size_t base = 0; base < padded; base += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            const unsigned char *p = block + base + i * 4;
            w[i] = (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) |
                   (uint32_t(p[2]) << 8) | uint32_t(p[3]);
        }
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^
                                (w[i - 15] >> 3);
            const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^
                                (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            const uint32_t ch = (e & f) ^ (~e & g);
            const uint32_t t1 = hh + s1 + ch + k[i] + w[i];
            const uint32_t s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t t2 = s0 + maj;
            hh = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }
    for (int i = 0; i < 8; ++i) {
        out[i * 4] = static_cast<unsigned char>(h[i] >> 24);
        out[i * 4 + 1] = static_cast<unsigned char>(h[i] >> 16);
        out[i * 4 + 2] = static_cast<unsigned char>(h[i] >> 8);
        out[i * 4 + 3] = static_cast<unsigned char>(h[i]);
    }
}

// GF(2^8) 乘法（约化多项式 0x11b），掩码选择无数据相关分支。
inline unsigned char gf_mul(unsigned char a, unsigned char b) {
    unsigned int out = 0;
    unsigned int x = a;
    for (int i = 0; i < 8; ++i) {
        out ^= x & (0u - ((b >> i) & 1u));
        x = ((x << 1) ^ (0x1Bu & (0u - (x >> 7)))) & 0xFFu;
    }
    return static_cast<unsigned char>(out);
}

// 前三片拉格朗日拼全密钥，第四片作诱饵路数据；密钥不出本函数外。
inline void reconstruct_key(unsigned char key[32]) {
    for (int i = 0; i < 32; ++i) {
        const unsigned char y0 = kYieyuGfShares[0][i] ^ kYieyuGfMasks[0][i];
        const unsigned char y1 = kYieyuGfShares[1][i] ^ kYieyuGfMasks[1][i];
        const unsigned char y2 = kYieyuGfShares[2][i] ^ kYieyuGfMasks[2][i];
        const unsigned char decoy =
            kYieyuGfShares[3][i] ^ kYieyuGfMasks[3][i];
        const unsigned char real = static_cast<unsigned char>(
            gf_mul(y0, kYieyuGfBasis[0]) ^ gf_mul(y1, kYieyuGfBasis[1]) ^
            gf_mul(y2, kYieyuGfBasis[2]));
        // 不透明谓词：x(x+1) 恒偶，掩码恒 0，无分支选择真值。
        const unsigned int x = real ^ decoy;
        const unsigned int mask = 0u - ((x * (x + 1)) & 1u);
        key[i] = static_cast<unsigned char>(real ^ (mask & (real ^ decoy)));
    }
}

// 密文格式 nonce(8)+cipher，密钥流 SHA256(key+nonce+counterLE) 逐块异或。
// 返回明文长，输入不足 nonce 返回 -1；out 容量须 >= len-8。
inline int unseal(const unsigned char *raw, size_t len, unsigned char *out) {
    if (len < 8) return -1;
    unsigned char key[32];
    reconstruct_key(key);
    const size_t cipher_len = len - 8;
    size_t offset = 0;
    uint32_t counter = 0;
    while (offset < cipher_len) {
        unsigned char input[44];
        std::memcpy(input, key, 32);
        std::memcpy(input + 32, raw, 8);
        input[40] = static_cast<unsigned char>(counter);
        input[41] = static_cast<unsigned char>(counter >> 8);
        input[42] = static_cast<unsigned char>(counter >> 16);
        input[43] = static_cast<unsigned char>(counter >> 24);
        unsigned char stream[32];
        sha256(input, sizeof(input), stream);
        const size_t take =
            cipher_len - offset < 32 ? cipher_len - offset : 32;
        for (size_t i = 0; i < take; ++i) {
            out[offset + i] = raw[8 + offset + i] ^ stream[i];
        }
        offset += take;
        ++counter;
    }
    std::memset(key, 0, sizeof(key));
    return static_cast<int>(cipher_len);
}

}  // namespace yieyu_sealed
