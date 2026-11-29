/*
 * Steam Audio 的链接自检。
 *
 * 目的很具体：证明"SDK 真的链上了、符号真的能调通"，而不是只编过。
 * 老项目的教训是——CMake 写"没有 .so 就编空壳"，结果发布版里的头追一直是 stub，
 * 而代码看上去一切正常。所以这里把"能不能用"变成一个可以断言的返回值。
 */
#include "audio_engine.h"

#if YIEYU_HAVE_PHONON
#include "phonon.h"
#endif

extern "C" int yieyu_phonon_available(void) {
#if YIEYU_HAVE_PHONON
    return 1;
#else
    return 0;
#endif
}

extern "C" int yieyu_phonon_version(void) {
#if YIEYU_HAVE_PHONON
    return (int) STEAMAUDIO_VERSION;
#else
    return 0;
#endif
}

/**
 * 真正创建并释放一次上下文。
 * @return 1 = 成功；-1 = 库在但调用失败；0 = 没有编译进来（stub），或 iplContextCreate 直接返回 0
 */
extern "C" int yieyu_phonon_smoke(void) {
#if YIEYU_HAVE_PHONON
    IPLContextSettings settings{};
    settings.version = STEAMAUDIO_VERSION;
    IPLContext context = nullptr;
    if (iplContextCreate(&settings, &context) != IPL_STATUS_SUCCESS) return -1;
    if (context == nullptr) return -1;
    iplContextRelease(&context);
    return 1;
#else
    return 0;
#endif
}
