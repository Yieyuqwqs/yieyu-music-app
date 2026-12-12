// 歌词居中纯数学主机验证（不依赖 Android/JNI）。
//
// 跑法（仓库根目录）：
//   g++ -std=c++17 -O2 -I core/native/src/main/cpp
//       core/native/src/test/host/lyric_center_host_test.cpp -o /tmp/lyric_center_test
//   /tmp/lyric_center_test
// 全部断言过返回 0 并打印 PASS；任一不过打印 FAIL 明细并返回 1。
#include <cmath>
#include <cstdint>
#include <cstdio>

#include "lyric_center.h"

namespace {

using namespace yieyu::lyric_center;

int g_failures = 0;

void check(bool ok, const char *name) {
    std::printf("%s  %s\n", ok ? "ok  " : "FAIL", name);
    if (!ok) ++g_failures;
}

bool near(float a, float b) { return std::fabs(a - b) <= 0.001f; }

}  // namespace

int main() {
    // 默认设置 = 屏幕正中心换算到列表坐标（根高 2400、列表顶 180 → 1020）
    check(near(desired_center_px(Basis::kScreen, Reference::kAppWindow, 0.0f,
                                 2220.0f, 2400, 180.0f),
               1020.0f),
          "desired default screen center");
    check(near(desired_center_px(Basis::kScreen, Reference::kAppWindow, 10.0f,
                                 2220.0f, 2400, 180.0f),
               1260.0f),
          "desired offset by screen basis");
    check(near(desired_center_px(Basis::kLyricArea, Reference::kLyricArea, 0.0f,
                                 2220.0f, 2400, 180.0f),
               1110.0f),
          "desired lyric area center");
    check(near(desired_center_px(Basis::kScreen, Reference::kAppWindow, 0.0f,
                                 2220.0f, 0, 0.0f),
               1110.0f),
          "desired unmeasured fallback");
    check(near(window_center_px(400.0f, 0.0f), 200.0f), "window center");
    check(near(window_center_px(400.0f, 10.0f), 240.0f), "window offset");
    check(near(content_padding_px(690.0f, 290.0f), 400.0f), "content padding");
    check(near(center_delta_px(340, 64, 332.0f), 40.0f), "center delta");
    check(near(estimated_delta_px(7, 5, 210, 180, 180.0f, 320.0f), 340.0f),
          "estimated delta");
    const int32_t sizes[] = {44, 180, 190, 175};
    check(near(estimated_item_px(sizes, 4, 72.0f), 180.0f), "estimated item median");
    check(near(estimated_item_px(nullptr, 0, 72.0f), 72.0f), "estimated item fallback");
    check(coarse_scroll_offset_px(300.0f, 180.0f, 400.0f) == 190,
          "coarse scroll offset");

    // 弹簧：偏下/偏上都单调收敛到中心，不过冲
    float delta = 180.0f;
    float velocity = 0.0f;
    bool monotonic = true;
    for (int i = 0; i < 120; ++i) {
        const SpringStep step = spring_step(delta, velocity, 1.0f / 60.0f,
                                            spring_omega(600));
        delta -= step.scroll_px;
        velocity = step.velocity_px_per_sec;
        monotonic = monotonic && delta >= -0.001f;
    }
    check(monotonic && std::fabs(delta) <= 1.0f,
          "spring converges from below");
    float up_delta = -60.0f;
    float up_velocity = 400.0f;
    monotonic = true;
    for (int i = 0; i < 120; ++i) {
        const SpringStep step = spring_step(up_delta, up_velocity, 1.0f / 60.0f,
                                            spring_omega(600));
        up_delta -= step.scroll_px;
        up_velocity = step.velocity_px_per_sec;
        monotonic = monotonic && up_delta <= 0.001f;
    }
    check(monotonic && std::fabs(up_delta) <= 1.0f, "spring converges from above");
    // 速度跨句保留：带速起步步长大于静止起步
    check(spring_step(180.0f, 500.0f, 1.0f / 60.0f, spring_omega(600)).scroll_px >
              spring_step(180.0f, 0.0f, 1.0f / 60.0f, spring_omega(600)).scroll_px,
          "spring velocity carries");
    check(spring_omega(300) > spring_omega(900), "spring omega by duration");
    check(settled(0.4f, 10.0f) && !settled(20.0f, 0.0f) && !settled(0.0f, 300.0f),
          "settled tolerance");

    // 手动暂停：时间驱动，卡死手指自动过期
    check(manual_active(1000, 900, 0, false, false, 0), "manual finger down");
    check(!manual_active(10000, 1000, 0, false, false, 0), "manual stale finger expires");
    check(manual_active(2000, 0, 5000, false, false, 0), "manual pause period");
    check(!manual_active(6000, 0, 5000, false, false, 0), "manual pause ends");
    check(manual_active(1000, 0, 0, true, false, 0), "manual fling");
    check(!manual_active(1000, 0, 0, true, true, 0), "programmatic not manual");

    std::printf(g_failures == 0 ? "PASS\n" : "FAIL %d\n", g_failures);
    return g_failures == 0 ? 0 : 1;
}
