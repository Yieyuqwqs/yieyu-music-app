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

// 非有限值（NaN/±Inf）落到调用方给的安全值，绝不流进布局/滚动计算
inline float finite_or(float value, float fallback) {
    return std::isfinite(value) ? value : fallback;
}

// NaN 值落到 lo（安全端），±Inf 按方向钳到两端；hi 非有限或小于 lo
// 时退到 lo，结果恒在 [lo, max(hi, lo)] 内（std::min/max 本身会吞掉
// NaN 原样返回，所以 NaN 必须先显式落点）
inline float clamp(float value, float lo, float hi) {
    const float hi_safe = std::max(finite_or(hi, lo), lo);
    const float v = value == value ? value : lo;
    return std::min(std::max(v, lo), hi_safe);
}

// 屏幕正中心换算到列表坐标；量不到根高退回视口中心，结果钳在视口内
inline float screen_center_in_list_px(int32_t root_height_px,
                                      float list_top_in_root_px,
                                      float viewport_px) {
    const float viewport = finite_or(viewport_px, 0.0f);
    return (root_height_px <= 0 || viewport <= 0.0f)
               ? std::max(viewport, 0.0f) / 2.0f
               : clamp(root_height_px / 2.0f -
                           finite_or(list_top_in_root_px, 0.0f),
                       0.0f, viewport);
}

// 当前行目标中心（列表坐标 px）
inline float desired_center_px(Basis basis, Reference reference,
                               float offset_percent, float viewport_px,
                               int32_t root_height_px,
                               float list_top_in_root_px) {
    const float viewport = finite_or(viewport_px, 0.0f);
    const float reference_center_px =
        reference == Reference::kAppWindow
            ? screen_center_in_list_px(root_height_px, list_top_in_root_px,
                                       viewport)
            : std::max(viewport, 0.0f) / 2.0f;
    const float basis_height_px =
        basis == Basis::kScreen && root_height_px > 0
            ? static_cast<float>(root_height_px)
            : std::max(viewport, 0.0f);
    const float offset_px =
        clamp(finite_or(offset_percent, 0.0f), -50.0f, 50.0f) / 100.0f *
        basis_height_px;
    return clamp(reference_center_px + offset_px, 0.0f, viewport);
}

// 播放页歌词窗目标中心：窗口中心 + 偏移%（按窗口高）
inline float window_center_px(float viewport_px, float offset_percent) {
    const float viewport = std::max(finite_or(viewport_px, 0.0f), 0.0f);
    return clamp(viewport / 2.0f +
                     clamp(finite_or(offset_percent, 0.0f), -50.0f, 50.0f) /
                         100.0f * viewport,
                 0.0f, viewport);
}

// 首/末行也能居中的上下内边距
inline float content_padding_px(float viewport_px, float desired_center_px) {
    const float viewport = finite_or(viewport_px, 0.0f);
    // desired 非有限时按居中算（padding=半个视口），不把 NaN 交给布局
    const float desired = finite_or(desired_center_px, viewport / 2.0f);
    return std::max(std::max(desired, viewport - desired), 0.0f);
}

// 当前行中心距目标中心的偏差（正 = 偏下，需要向上滚）
inline float center_delta_px(int32_t item_offset_px, int32_t item_size_px,
                             float desired_center_px) {
    return item_offset_px + item_size_px / 2.0f -
           finite_or(desired_center_px, 0.0f);
}

// 目标不在可见区：最近可见行中心为锚按行距外推偏差
inline float estimated_delta_px(int32_t target_index, int32_t anchor_index,
                                int32_t anchor_offset_px,
                                int32_t anchor_size_px, float estimated_item_px,
                                float desired_center_px) {
    // 索引差先升 int64 再减：target/anchor 取 int32 两端时 int32 相减溢出
    return anchor_offset_px + anchor_size_px / 2.0f +
           static_cast<float>(static_cast<int64_t>(target_index) - anchor_index) *
               finite_or(estimated_item_px, 0.0f) -
           finite_or(desired_center_px, 0.0f);
}

// 粗落点行高估算：可见行高度中位数（原地排序副本由调用方给scratch），
// count<=0 用固定估算。sizes 只读，本函数用选择算法不改入参顺序语义外的数据。
inline float estimated_item_px(const int32_t *sizes, int32_t count,
                               float fallback_px) {
    // 可见行数很少（<64），栈上拷贝排序足够且零分配
    int32_t sorted[64];
    int32_t n = 0;
    for (int32_t i = 0; sizes != nullptr && i < count && n < 64; ++i) {
        if (sizes[i] > 0) sorted[n++] = sizes[i];
    }
    if (n == 0) return finite_or(fallback_px, 0.0f);
    std::sort(sorted, sorted + n);
    return static_cast<float>(sorted[n / 2]);
}

// 粗落点 scrollOffset：估算行高下的行中心落在目标中心
inline int32_t coarse_scroll_offset_px(float desired_center_px,
                                       float estimated_item_px,
                                       float content_padding_px) {
    // lround(NaN/Inf/超 long 范围) 是 UB：先净化非有限值，再钳到
    // ±2^30（远超任何列表像素高，取负也不溢出 int32）
    const float offset = finite_or(desired_center_px, 0.0f) -
                         finite_or(estimated_item_px, 0.0f) / 2.0f -
                         finite_or(content_padding_px, 0.0f);
    return -static_cast<int32_t>(
        std::lround(clamp(offset, -1073741824.0f, 1073741824.0f)));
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
    // 非有限/极端入参先净化钳制：delta/velocity NaN 落 0（不动），
    // omega NaN 落下限、过大钳住防 w*delta 溢出成 Inf 再乘 0 变 NaN。
    // ±2^24 px 远超任何歌词列表高/滚动速度，正常路径逐位不变。
    constexpr float kMaxDeltaPx = 16777216.0f;
    const float delta =
        clamp(finite_or(delta_px, 0.0f), -kMaxDeltaPx, kMaxDeltaPx);
    const float velocity =
        clamp(finite_or(velocity_px_per_sec, 0.0f), -kMaxDeltaPx, kMaxDeltaPx);
    const float dt = clamp(dt_sec, 0.0f, 0.05f);
    const float w = clamp(omega, 0.1f, 100.0f);
    const float raw_e_dot = -velocity;
    const float e_dot0 = delta > 0.0f
                             ? std::max(raw_e_dot, -w * delta)
                             : (delta < 0.0f ? std::min(raw_e_dot, -w * delta)
                                             : 0.0f);
    const float decay = std::exp(-w * dt);
    const float coeff = e_dot0 + w * delta;
    const float next_delta = (delta + coeff * dt) * decay;
    const float next_e_dot = (e_dot0 - w * coeff * dt) * decay;
    return {delta - next_delta, -next_e_dot};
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
