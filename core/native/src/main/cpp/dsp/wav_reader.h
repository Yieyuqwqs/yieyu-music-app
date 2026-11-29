// WAV 解析（纯 C++17）：把脉冲响应 wav 读成浮点交错数组。
//
// 为什么要自己写：IR 是构建时下载的第三方 wav，格式不完全一致
// （16/24/32 位整型、float32 都出现过），交给 Android 的 MediaCodec 太重，
// 也不该在音频路径上引入编解码器。
//
// 只支持 WAV 的事实标准子集：
//   · RIFF/WAVE，PCM(1) / IEEE float(3) / EXTENSIBLE(0xFFFE)
//   · 8/16/24/32 位整型，32 位浮点
//   · 不处理压缩格式（ADPCM 等）——遇到就明确返回失败，让调用方回退

#ifndef YIEYU_WAV_READER_H
#define YIEYU_WAV_READER_H

#include <cstdint>
#include <cstring>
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
 * @return 成功返回 true（失败时 out 不可用，调用方必须回退）
 */
inline bool parse_wav(const uint8_t *bytes, int size, WavData *out) {
    if (bytes == nullptr || out == nullptr || size < 44) return false;
    if (std::memcmp(bytes, "RIFF", 4) != 0 || std::memcmp(bytes + 8, "WAVE", 4) != 0) return false;

    int format = 0;
    int channels = 0;
    int sample_rate = 0;
    int bits = 0;
    int data_offset = -1;
    int data_size = 0;

    int pos = 12;
    while (pos + 8 <= size) {
        char id[5] = {0, 0, 0, 0, 0};
        std::memcpy(id, bytes + pos, 4);
        const uint32_t chunk_size = read_u32(bytes + pos + 4);
        const int body = pos + 8;
        if (std::memcmp(id, "fmt ", 4) == 0) {
            if (body + 16 > size) return false;
            format = (int) read_u16(bytes + body);
            channels = (int) read_u16(bytes + body + 2);
            sample_rate = (int) read_u32(bytes + body + 4);
            bits = (int) read_u16(bytes + body + 14);
            // EXTENSIBLE：真正的格式码在 cbSize 之后的 SubFormat 前两字节
            if (format == 0xFFFE && body + 26 <= size) {
                format = (int) read_u16(bytes + body + 24);
            }
        } else if (std::memcmp(id, "data", 4) == 0) {
            data_offset = body;
            data_size = (int) chunk_size;
            if (data_offset + data_size > size) data_size = size - data_offset;
        }
        pos = body + (int) chunk_size + (int) (chunk_size & 1u);  // chunk 按偶数字节对齐
        if (chunk_size == 0) break;
    }

    if (data_offset < 0 || data_size <= 0) return false;
    if (channels < 1 || channels > 8) return false;
    if (sample_rate < 8000 || sample_rate > 192000) return false;

    const int bytes_per_sample = bits / 8;
    if (bytes_per_sample <= 0) return false;
    const int frame_bytes = bytes_per_sample * channels;
    if (frame_bytes <= 0) return false;
    const int frames = data_size / frame_bytes;
    if (frames <= 0) return false;

    try {
        out->samples.assign((size_t) frames * (size_t) channels, 0.0f);
    } catch (...) {
        return false;
    }
    out->channels = channels;
    out->frames = frames;
    out->sample_rate = sample_rate;

    const uint8_t *p = bytes + data_offset;
    for (int i = 0; i < frames * channels; ++i) {
        float value = 0.0f;
        if (format == 3 && bits == 32) {
            float f = 0.0f;
            std::memcpy(&f, p, 4);
            value = f;
        } else if (format != 3 && bits == 8) {
            value = ((float) p[0] - 128.0f) / 128.0f;
        } else if (format != 3 && bits == 16) {
            const int16_t v = (int16_t) read_u16(p);
            value = (float) v / 32768.0f;
        } else if (format != 3 && bits == 24) {
            int32_t v = (int32_t) ((uint32_t) p[0] << 8 | (uint32_t) p[1] << 16 | (uint32_t) p[2] << 24);
            value = (float) (v >> 8) / 8388608.0f;
        } else if (format != 3 && bits == 32) {
            const int32_t v = (int32_t) read_u32(p);
            value = (float) v / 2147483648.0f;
        } else {
            return false;  // 不认识的位深：明确失败，不猜
        }
        out->samples[(size_t) i] = value;
        p += bytes_per_sample;
    }
    return true;
}

} // namespace yieyu

#endif // YIEYU_WAV_READER_H
