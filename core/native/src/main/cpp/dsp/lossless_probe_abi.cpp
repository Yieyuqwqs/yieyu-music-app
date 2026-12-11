#include "lossless_probe_abi.h"

#include <mutex>
#include <new>

#include "lossless_probe.h"

/*
 * 同步：内核环形缓冲非原子。feed（音频线程）用 try_lock，分析线程
 * drain/reset/report 持锁期间喂入直接跳过（丢一小段统计样本），
 * 绝不让音频线程等 FFT；drain 分帧持锁见会话层。
 * 构造分配 bad_alloc 转 nullptr（条目 28），不穿透 extern "C"。
 */
struct yieyu_lossless {
    yieyu::LosslessProbe probe;
    int channels;
    std::mutex mutex;
    explicit yieyu_lossless(int rate, int ch, int fft_size)
        : probe(rate, ch, fft_size), channels(ch) {}
};

extern "C" yieyu_lossless *yieyu_lossless_create(int sample_rate, int channels,
                                                 int fft_size) {
    if (sample_rate < 8000 || sample_rate > 768000) return nullptr;
    if (channels < 1 || channels > 8) return nullptr;
    try {
        return new (std::nothrow) yieyu_lossless(sample_rate, channels, fft_size);
    } catch (...) {
        return nullptr;
    }
}
extern "C" void yieyu_lossless_destroy(yieyu_lossless *probe) { delete probe; }
extern "C" void yieyu_lossless_reset(yieyu_lossless *probe) {
    if (probe == nullptr) return;
    std::lock_guard<std::mutex> lock(probe->mutex);
    probe->probe.reset();
}
extern "C" void yieyu_lossless_feed(yieyu_lossless *probe, const int16_t *pcm,
                                    int sample_count, int channels) {
    if (probe == nullptr || pcm == nullptr || sample_count <= 0) return;
    /* channels=0 表示用创建时的声道数；给了就必须一致，防止错位下混 */
    if (channels != 0 && channels != probe->channels) return;
    std::unique_lock<std::mutex> lock(probe->mutex, std::try_to_lock);
    if (!lock.owns_lock()) return;
    probe->probe.feed(pcm, sample_count, probe->channels);
}
extern "C" int yieyu_lossless_drain(yieyu_lossless *probe, int max_frames) {
    if (probe == nullptr) return 0;
    if (max_frames <= 0) max_frames = 1;
    if (max_frames > 1024) max_frames = 1024;
    int done = 0;
    /* 逐帧持锁/释放：音频 feed 最多等一帧 FFT，不等整批 */
    while (done < max_frames) {
        int step;
        {
            std::lock_guard<std::mutex> lock(probe->mutex);
            step = probe->probe.drain(1);
        }
        if (step <= 0) break;
        done += step;
    }
    return done;
}

/* 槽位数必须和内核类里的 kSlots 一样；不一样就是又一次 #454 */
static_assert(YIEYU_LOSSLESS_SLOTS == yieyu::LosslessProbe::kSlots,
              "ABI 槽位数与内核 kSlots 不一致");

extern "C" int yieyu_lossless_report(const yieyu_lossless *probe, double *out,
                                     int capacity) {
    if (probe == nullptr || out == nullptr || capacity < YIEYU_LOSSLESS_SLOTS) return 0;
    /* mutex 是 mutable 语义的同步原语；report 逻辑上只读 */
    std::lock_guard<std::mutex> lock(
        const_cast<std::mutex &>(probe->mutex));
    probe->probe.fill_slots(out, capacity);
    return YIEYU_LOSSLESS_SLOTS;
}
