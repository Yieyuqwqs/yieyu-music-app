// 歌词居中纯数学（C++，无 Android/JNI 依赖，主机可测）。
//
// 夜雨拍板：居中/弹簧计算用 C++ 纯数学算，Kotlin 只负责读布局、
// 执行滚动。全部函数无状态、无分配、确定性：
// - 目标中心：参照（屏幕正中心/歌词区域中心）× 偏移基准 × 偏移%，
//   默认 = 屏幕正中心；
// - 偏差：可见行实测或最近可见行外推；
// - 弹簧：临界阻尼解析解，初速钳在不过冲界内，误差单调收敛到 0，
//   速度由调用方跨句保留，换行不从零加速（不僵硬、不回跳、不攒残差）；
// - 手动暂停判定：时间驱动，手指状态丢失自动过期，不靠布尔闩锁。
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace yieyu::lyric_center {

// 与 Kotlin LyricCenterBasis / LyricCenterReference 的 ordinal 对齐
enum class Basis : int32_t { kScreen = 0, kLyricArea = 1 };
enum class Reference : int32_t { kAppWindow = 0, kLyricArea = 1 };

inline constexpr int64_t kManualPauseMs = 3000;
inline constexpr float kSettleDeltaPx = 0.5f;
inline constexpr float kSettleVelocityPxPerSec = 12.0f;

inline float clamp(float value, float lo, float hi) {
    return std::min(std::max(value, lo), hi);
}

// 屏幕正中心换算到列表坐标；量不到根高退回视口中心，结果钳在视口内
inline float screen_center_in_list_px(int32_t root_height_px,
                                      float list_top_in_root_px,
                                      float viewport_px) {
    return (root_height_px <= 0 || viewport_px <= 0.0f)
               ? viewport_px / 2.0f
               : clamp(root_height_px / 2.0f - list_top_in_root_px, 0.0f,
                       viewport_px);
}

// 当前行目标中心（列表坐标 px）
inline float desired_center_px(Basis basis, Reference reference,
                               float offset_percent, float viewport_px,
                               int32_t root_height_px,
                               float list_top_in_root_px) {
    const float reference_center_px =
        reference == Reference::kAppWindow
            ? screen_center_in_list_px(root_height_px, list_top_in_root_px,
                                       viewport_px)
            : viewport_px / 2.0f;
    const float basis_height_px =
        basis == Basis::kScreen && root_height_px > 0
            ? static_cast<float>(root_height_px)
            : viewport_px;
    const float offset_px =
        clamp(offset_percent, -50.0f, 50.0f) / 100.0f * basis_height_px;
    return clamp(reference_center_px + offset_px, 0.0f, viewport_px);
}

// 播放页歌词窗目标中心：窗口中心 + 偏移%（按窗口高）
inline float window_center_px(float viewport_px, float offset_percent) {
    return clamp(viewport_px / 2.0f +
                     clamp(offset_percent, -50.0f, 50.0f) / 100.0f * viewport_px,
                 0.0f, viewport_px);
}

// 首/末行也能居中的上下内边距
inline float content_padding_px(float viewport_px, float desired_center_px) {
    return std::max(std::max(desired_center_px, viewport_px - desired_center_px),
                    0.0f);
}

// 当前行中心距目标中心的偏差（正 = 偏下，需要向上滚）
inline float center_delta_px(int32_t item_offset_px, int32_t item_size_px,
                             float desired_center_px) {
    return item_offset_px + item_size_px / 2.0f - desired_center_px;
}

// 目标不在可见区：最近可见行中心为锚按行距外推偏差
inline float estimated_delta_px(int32_t target_index, int32_t anchor_index,
                                int32_t anchor_offset_px,
                                int32_t anchor_size_px, float estimated_item_px,
                                float desired_center_px) {
    return anchor_offset_px + anchor_size_px / 2.0f +
           static_cast<float>(target_index - anchor_index) * estimated_item_px -
           desired_center_px;
}

// 粗落点行高估算：可见行高度中位数（原地排序副本由调用方给scratch），
// count<=0 用固定估算。sizes 只读，本函数用选择算法不改入参顺序语义外的数据。
inline float estimated_item_px(const int32_t *sizes, int32_t count,
                               float fallback_px) {
    // 可见行数很少（<64），栈上拷贝排序足够且零分配
    int32_t sorted[64];
    int32_t n = 0;
    for (int32_t i = 0; i < count && n < 64; ++i) {
        if (sizes[i] > 0) sorted[n++] = sizes[i];
    }
    if (n == 0) return fallback_px;
    std::sort(sorted, sorted + n);
    return static_cast<float>(sorted[n / 2]);
}

// 粗落点 scrollOffset：估算行高下的行中心落在目标中心
inline int32_t coarse_scroll_offset_px(float desired_center_px,
                                       float estimated_item_px,
                                       float content_padding_px) {
    return -static_cast<int32_t>(std::lround(desired_center_px -
                                             estimated_item_px / 2.0f -
                                             content_padding_px));
}

// 跟随时长 → 弹簧角频率：600ms 约 0.55s 落稳
inline float spring_omega(int32_t scroll_duration_ms) {
    return clamp(5200.0f / static_cast<float>(std::max(scroll_duration_ms, 100)),
                 3.5f, 30.0f);
}

struct SpringStep {
    float scroll_px;
    float velocity_px_per_sec;
};

// 临界阻尼弹簧单步（解析解）：e = 距中心偏差，velocity = 滚动速度。
// 初速钳在不过冲界内，e 单调收敛到 0、永不越过中心弹回来。
inline SpringStep spring_step(float delta_px, float velocity_px_per_sec,
                              float dt_sec, float omega) {
    const float dt = clamp(dt_sec, 0.0f, 0.05f);
    const float w = std::max(omega, 0.1f);
    const float raw_e_dot = -velocity_px_per_sec;
    const float e_dot0 = delta_px > 0.0f
                             ? std::max(raw_e_dot, -w * delta_px)
                             : (delta_px < 0.0f
                                    ? std::min(raw_e_dot, -w * delta_px)
                                    : 0.0f);
    const float decay = std::exp(-w * dt);
    const float coeff = e_dot0 + w * delta_px;
    const float next_delta = (delta_px + coeff * dt) * decay;
    const float next_e_dot = (e_dot0 - w * coeff * dt) * decay;
    return {delta_px - next_delta, -next_e_dot};
}

// 是否已落稳中心
inline bool settled(float delta_px, float velocity_px_per_sec) {
    return std::fabs(delta_px) <= kSettleDeltaPx &&
           std::fabs(velocity_px_per_sec) <= kSettleVelocityPxPerSec;
}

// 手动浏览是否仍暂停跟随（时间驱动）：
// 手指按住且（在滚或按下未满暂停时长）→ 暂停；
// 按下超时且没滚 = DragInteraction 丢失，自动过期恢复居中；
// 松手暂停期未到 / 惯性滚动中 → 暂停；程序滚动不算手动。
inline bool manual_active(int64_t now_ms, int64_t finger_down_at_ms,
                          int64_t manual_pause_until_ms, bool scroll_in_progress,
                          bool programmatic_scroll,
                          int64_t programmatic_grace_until_ms) {
    if (finger_down_at_ms > 0 &&
        (scroll_in_progress || now_ms - finger_down_at_ms < kManualPauseMs)) {
        return true;
    }
    if (now_ms < manual_pause_until_ms) return true;
    return scroll_in_progress && !programmatic_scroll &&
           now_ms > programmatic_grace_until_ms;
}

}  // namespace yieyu::lyric_center
