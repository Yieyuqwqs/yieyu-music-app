// WAV 解析（纯 C++17）：把脉冲响应 wav 读成浮点交错数组。
//
// 为什么要自己写：IR 是构建时下载的第三方 wav，格式不完全一致
// （16/24/32 位整型、float32 都出现过），交给 Android 的 MediaCodec 太重，
// 也不该在音频路径上引入编解码器。
//
// 只支持 WAV 的事实标准子集：
//   · RIFF/WAVE，PCM(1) / IEEE float(3) / EXTENSIBLE(0xFFFE，子格式须为 1/3）
//   · 8/16/24/32 位整型，32 位浮点
//   · 不处理压缩格式（ADPCM 等）——遇到就明确返回失败，让调用方回退
//
// 健壮性：所有偏移/长度用 int64 计算，chunk_size 必须 <= 剩余字节，
// pos 严格单调推进；fmt 长度与格式白名单逐项校验；float 样本清洗非有限值。

#ifndef YIEYU_WAV_READER_H
#define YIEYU_WAV_READER_H

#include <cmath>
#include <cstdint>
#include <cstring>
#include <utility>
#include <vector>

namespace yieyu {

struct WavData {
    std::vector<float> samples;  // 交错
    int channels = 0;
    int frames = 0;
    int sample_rate = 0;
};

inline uint32_t read_u32(const uint8_t *p) {
    return (uint32_t) p[0] | ((uint32_t) p[1] << 8) | ((uint32_t) p[2] << 16) | ((uint32_t) p[3] << 24);
}

inline uint16_t read_u16(const uint8_t *p) {
    return (uint16_t) ((uint16_t) p[0] | ((uint16_t) p[1] << 8));
}

/**
 * 解析 WAV。
 * @param bytes 文件内容；@param size 字节数
 * @return 成功返回 true（失败时 out 被清空，调用方必须回退）
 */
inline bool parse_wav(const uint8_t *bytes, int size, WavData *out) {
    if (out == nullptr) return false;
    out->samples.clear();
    out->channels = 0;
    out->frames = 0;
    out->sample_rate = 0;
    if (bytes == nullptr || size < 44) return false;
    const int64_t total = (int64_t) size;
    if (std::memcmp(bytes, "RIFF", 4) != 0 || std::memcmp(bytes + 8, "WAVE", 4) != 0) return false;

    int format = 0;
    int channels = 0;
    int64_t sample_rate = 0;
    int bits = 0;
    int block_align = 0;
    bool have_fmt = false;
    int64_t data_offset = -1;
    int64_t data_size = 0;

    int64_t pos = 12;
    while (pos + 8 <= total) {
        const uint8_t *header = bytes + pos;
        const int64_t chunk_size = (int64_t) read_u32(header + 4);  // 不强转 int：>2GB 不变负
        const int64_t body = pos + 8;
        if (chunk_size > total - body) return false;  // 声明长度超过剩余：截断/伪造，拒绝
        if (std::memcmp(header, "fmt ", 4) == 0) {
            if (have_fmt) return false;
            if (chunk_size < 16) return false;  // fmt 至少 16 字节，不读后续 chunk
            format = (int) read_u16(bytes + body);
            channels = (int) read_u16(bytes + body + 2);
            sample_rate = (int64_t) read_u32(bytes + body + 4);
            block_align = (int) read_u16(bytes + body + 12);
            bits = (int) read_u16(bytes + body + 14);
            if (format == 0xFFFE) {
                // WAVEFORMATEXTENSIBLE 固定 40 字节：SubFormat GUID 在偏移 24，
                // 前两字节是真实格式码，其余须为标准 GUID 尾巴。
                if (chunk_size < 40) return false;
                static const uint8_t kGuidTail[12] = {0x00, 0x00, 0x10, 0x00, 0x80, 0x00,
                                                      0x00, 0xAA, 0x00, 0x38, 0x9B, 0x71};
                if (std::memcmp(bytes + body + 28, kGuidTail, 12) != 0) return false;
                format = (int) read_u16(bytes + body + 24);
            }
            if (format != 1 && format != 3) return false;  // 白名单：压缩格式不按 PCM 猜
            have_fmt = true;
        } else if (std::memcmp(header, "data", 4) == 0) {
            if (data_offset >= 0) return false;  // 多个 data 段语义不明，拒绝
            data_offset = body;
            data_size = chunk_size;
        }
        const int64_t next = body + chunk_size + (chunk_size & 1);  // 偶数字节对齐
        if (next <= pos) return false;  // pos 必须单调推进
        pos = next;                     // 末尾奇数 chunk 缺 pad 时 pos==total+1，循环结束
    }

    if (!have_fmt || data_offset < 0 || data_size <= 0) return false;
    if (channels < 1 || channels > 8) return false;
    if (sample_rate < 8000 || sample_rate > 192000) return false;
    if (format == 3 ? bits != 32 : (bits != 8 && bits != 16 && bits != 24 && bits != 32)) {
        return false;
    }
    const int bytes_per_sample = bits / 8;
    const int frame_bytes = bytes_per_sample * channels;
    if (block_align != 0 && block_align != frame_bytes) return false;
    const int64_t frames64 = data_size / (int64_t) frame_bytes;
    if (frames64 <= 0 || frames64 > 0x7fffffffLL) return false;

    std::vector<float> samples;
    try {
        samples.assign((size_t) frames64 * (size_t) channels, 0.0f);
    } catch (...) {
        return false;
    }

    const uint8_t *p = bytes + data_offset;
    const int64_t count = frames64 * (int64_t) channels;
    for (int64_t i = 0; i < count; ++i) {
        float value = 0.0f;
        if (format == 3) {  // bits 已校验为 32
            float f = 0.0f;
            std::memcpy(&f, p, 4);
            value = std::isfinite(f) ? f : 0.0f;  // NaN/Inf 不直达卷积
        } else if (bits == 8) {
            value = ((float) p[0] - 128.0f) / 128.0f;
        } else if (bits == 16) {
            value = (float) (int16_t) read_u16(p) / 32768.0f;
        } else if (bits == 24) {
            int32_t v = (int32_t) ((uint32_t) p[0] << 8 | (uint32_t) p[1] << 16 | (uint32_t) p[2] << 24);
            value = (float) (v >> 8) / 8388608.0f;
        } else {  // bits == 32 PCM
            value = (float) (int32_t) read_u32(p) / 2147483648.0f;
        }
        samples[(size_t) i] = value;
        p += bytes_per_sample;
    }
    out->samples = std::move(samples);
    out->channels = channels;
    out->frames = (int) frames64;
    out->sample_rate = (int) sample_rate;
    return true;
}

} // namespace yieyu

#endif // YIEYU_WAV_READER_H
