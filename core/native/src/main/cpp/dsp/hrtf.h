// ---------------------------------------------------------------------------
// 头追空间音频（HRTF 双耳渲染）内核：C++17，纯 DSP，不碰 JNI。
//
// 来源：老项目 `android/sound-effects/src/main/cpp/hrtf_jni.cpp`（作者自有代码），
//       那里把 Steam Audio 的调用直接写在 JNI 函数体里；这里按本项目约定拆开：
//       内核类 + C ABI（hrtf_abi.cpp）+ JNI 胶水（native_bridge.cpp）。
//
// 做法（和老项目一致）：
//   左/右声道各当作一只 ±30° 的虚拟音箱 → 一阶 Ambisonics（4 通道）
//   → 按头部朝向旋转整个声场 → HRTF 解码成双耳。
// 效果就是"转头时声音留在原地"（不是跟着脑袋走）。
//
// 帧长：Steam Audio 要求固定帧长，所以内部固定 256 帧一块，
//       与卷积混响同一套「攒够一块再算」的流水方式（代价 256 帧延迟 ≈ 5.8ms）。
//
// 没有链上 SDK 时：configure() 直接返回 false，**不伪造任何 HRTF 效果**。
// ---------------------------------------------------------------------------
#ifndef YIEYU_HRTF_H
#define YIEYU_HRTF_H

#include <atomic>
#include <cstdint>

#ifndef YIEYU_HAVE_PHONON
#define YIEYU_HAVE_PHONON 0
#endif

namespace yieyu {

class HrtfCore {
public:
    static const int kFrame = 256;

    HrtfCore();
    ~HrtfCore();
    HrtfCore(const HrtfCore &) = delete;
    HrtfCore &operator=(const HrtfCore &) = delete;

    /** 采样率 8k..192k；声道固定 2。SDK 缺失时返回 false（调用方必须如实旁路） */
    bool configure(int sample_rate, int channels);
    void reset();

    /** 开/关；关 = 逐字节直通（连延迟都没有）。状态变化时置清缓冲标志，
        音频线程在下一块 process 开头清 in/out/pos，关再开不播旧音频。 */
    void set_enabled(int on) {
        const int next = on != 0 ? 1 : 0;
        if (enabled_.exchange(next, std::memory_order_acq_rel) != next) {
            clear_pending_.store(true, std::memory_order_release);
        }
    }
    bool enabled() const { return enabled_.load(std::memory_order_acquire) != 0; }
    bool ready() const { return ready_.load(std::memory_order_acquire); }

    /**
     * 头部朝向：9 个数 = right(3) + up(3) + ahead(3)，与 Steam Audio 监听者坐标系一致。
     * 非法值（NaN/过大）直接忽略，保留上一次的姿态——姿态错了会把声音甩到背后。
     * 单写者（UI/传感器线程）调用，渲染线程读原子快照。
     */
    void set_listener(const float values[9]);
    /** 当前姿态供诊断用：返回内部快照缓冲（每次调用刷新，非稳定存储） */
    const float *listener() const;

    /** 交错 PCM16 原地处理；@return 处理帧数 */
    int process_i16(const int16_t *in, int16_t *out, int sample_count);

    /** 诊断：最近一块算完后左右的最大差异（双耳线索是否真的存在） */
    int last_diff() const { return last_diff_.load(std::memory_order_relaxed); }
    /** 诊断：累计渲染块数、被非有限值清零的样本数 */
    unsigned long long blocks_done() const { return blocks_done_.load(std::memory_order_relaxed); }
    int sanitized_samples() const { return sanitized_.load(std::memory_order_relaxed); }

private:
    void render_chunk();
    void clear_buffers();
    struct Impl;
    static void release_impl(Impl *impl);

    // Steam Audio 的对象都藏在 Impl 里，头文件不暴露第三方类型
    Impl *impl_ = nullptr;

    int sample_rate_ = 0;
    int channels_ = 0;
    std::atomic<int> enabled_{0};
    std::atomic<bool> ready_{false};
    std::atomic<bool> clear_pending_{false};
    std::atomic<bool> sdk_reset_pending_{false};

    float in0_[kFrame] = {0.0f};
    float in1_[kFrame] = {0.0f};
    float out0_[kFrame] = {0.0f};
    float out1_[kFrame] = {0.0f};
    int pos_ = 0;

    // 姿态原子快照：9 个 atomic<float> + 序号锁，渲染线程读到的
    // 9 个数必来自同一次 set_listener，不撕裂。
    std::atomic<float> listener_atomic_[9];  // 初值在构造函数里 store
    std::atomic<unsigned long long> listener_seq_{0};
    mutable float listener_snapshot_[9] = {1, 0, 0, 0, 1, 0, 0, 0, -1};
    std::atomic<int> last_diff_{0};
    std::atomic<unsigned long long> blocks_done_{0};
    std::atomic<int> sanitized_{0};
    bool configured_ = false;
};

}  // namespace yieyu

#endif
