// AI 分轨 JNI：dlopen 内置 libonnxruntime.so 走 C API 跑 Spleeter 双模型，
// 不链接 Java/JNI 胶水库（libonnxruntime4j_jni.so 打包排除）。
// 错误一律状态码 + thread_local 消息返回，绝不让异常/崩溃穿透 JNI。
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <utility>

#include <dlfcn.h>

#include "onnxruntime_c_api.h"
#include "stem_dsp.h"

namespace {

using yieyu::stem::kSpecSize;

// 状态码：0 成功，负数见 NativeStem 注释；消息经 nativeLastError 取
constexpr jint kOk = 0;
constexpr jint kInvalidArg = -1;
[[maybe_unused]] constexpr jint kRuntimeLoad = -2;
[[maybe_unused]] constexpr jint kSessionCreate = -3;
constexpr jint kRun = -4;
constexpr jint kShapeMismatch = -5;
constexpr jint kJniArray = -6;

thread_local std::string g_lastError;

jint fail(jint code, std::string message) {
    g_lastError = std::move(message);
    return code;
}

/** OrtStatus 非空即失败：抄消息、释放、返回 true。 */
bool statusFailed(const OrtApi *api, OrtStatus *status, std::string &message) {
    const bool failed = status != nullptr;
    message = failed ? api->GetErrorMessage(status) : "";
    api->ReleaseStatus(status);
    return failed;
}

struct Runtime {
    const OrtApi *api = nullptr;
    OrtEnv *env = nullptr;
    OrtMemoryInfo *memory = nullptr;
    OrtAllocator *allocator = nullptr;
    std::string error;
};

/** 运行时单例：dlopen + Env 只建一次且进程期常驻，避免 Env/Session 释放次序问题。 */
Runtime &runtime() {
    static Runtime instance;
    static std::once_flag once;
    std::call_once(once, [] {
        void *library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
        using GetApiBase = const OrtApiBase *(*)();
        auto getApiBase = library == nullptr
                              ? nullptr
                              : reinterpret_cast<GetApiBase>(
                                    dlsym(library, "OrtGetApiBase"));
        const OrtApi *api =
            getApiBase == nullptr ? nullptr : getApiBase()->GetApi(ORT_API_VERSION);
        std::string message;
        const bool ready =
            api != nullptr &&
            !statusFailed(api,
                          api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "yieyu-stem",
                                         &instance.env),
                          message) &&
            !statusFailed(api,
                          api->CreateCpuMemoryInfo(OrtDeviceAllocator,
                                                   OrtMemTypeDefault,
                                                   &instance.memory),
                          message) &&
            !statusFailed(api,
                          api->GetAllocatorWithDefaultOptions(
                              &instance.allocator),
                          message);
        instance.api = ready ? api : nullptr;
        instance.error = ready ? ""
                               : "ONNX Runtime 加载失败：" +
                                     (message.empty()
                                          ? std::string(dlerror() == nullptr
                                                            ? "版本不匹配"
                                                            : dlerror())
                                          : message);
    });
    return instance;
}

struct Session {
    OrtSession *session = nullptr;
    std::string inputName;
    std::string outputName;

    ~Session() {
        const OrtApi *api = runtime().api;
        if (api != nullptr) api->ReleaseSession(session);
    }
};

/** jfloatArray 的 pin 守卫：析构按 mode 释放，空指针安全。 */
struct FloatArrayPin {
    JNIEnv *env;
    jfloatArray array;
    float *data;
    jint mode;

    FloatArrayPin(JNIEnv *env_, jfloatArray array_, jint mode_)
        : env(env_),
          array(array_),
          data(array_ == nullptr
                   ? nullptr
                   : env_->GetFloatArrayElements(array_, nullptr)),
          mode(mode_) {}
    ~FloatArrayPin() {
        if (data != nullptr) env->ReleaseFloatArrayElements(array, data, mode);
    }
    FloatArrayPin(const FloatArrayPin &) = delete;
    FloatArrayPin &operator=(const FloatArrayPin &) = delete;
};

/** 校验数组非空且长度精确；长度不对宁可报错也不越界读写。 */
bool arrayReady(JNIEnv *env, jfloatArray array, jsize expected) {
    return array != nullptr && env->GetArrayLength(array) == expected;
}

std::string takeName(const OrtApi *api, OrtAllocator *allocator, char *name) {
    std::string copy = name == nullptr ? "" : name;
    api->ReleaseStatus(api->AllocatorFree(allocator, name));
    return copy;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_yieyu_core_nativebridge_NativeStem_nativeCreate(JNIEnv *env, jobject,
                                                         jstring modelPath,
                                                         jint threads) {
    Runtime &rt = runtime();
    if (rt.api == nullptr) {
        g_lastError = rt.error;
        return 0;
    }
    const char *path = modelPath == nullptr
                           ? nullptr
                           : env->GetStringUTFChars(modelPath, nullptr);
    if (path == nullptr) {
        g_lastError = "分轨模型路径为空";
        return 0;
    }
    OrtSessionOptions *options = nullptr;
    std::string message;
    const bool optionsOk =
        !statusFailed(rt.api, rt.api->CreateSessionOptions(&options), message) &&
        !statusFailed(rt.api,
                      rt.api->SetIntraOpNumThreads(
                          options, std::clamp(static_cast<int>(threads), 1, 8)),
                      message) &&
        !statusFailed(rt.api, rt.api->SetInterOpNumThreads(options, 1),
                      message) &&
        // 基础优化足够（卷积占大头），全量优化的图变换风险留真机验证后再开
        !statusFailed(rt.api,
                      rt.api->SetSessionGraphOptimizationLevel(
                          options, ORT_ENABLE_BASIC),
                      message);
    auto *created = new Session();
    const bool sessionOk =
        optionsOk &&
        !statusFailed(rt.api,
                      rt.api->CreateSession(rt.env, path, options,
                                            &created->session),
                      message);
    rt.api->ReleaseSessionOptions(options);
    env->ReleaseStringUTFChars(modelPath, path);
    size_t inputCount = 0;
    size_t outputCount = 0;
    char *inputName = nullptr;
    char *outputName = nullptr;
    const bool namesOk =
        sessionOk &&
        !statusFailed(rt.api,
                      rt.api->SessionGetInputCount(created->session,
                                                   &inputCount),
                      message) &&
        !statusFailed(rt.api,
                      rt.api->SessionGetOutputCount(created->session,
                                                    &outputCount),
                      message) &&
        !statusFailed(rt.api,
                      rt.api->SessionGetInputName(created->session, 0,
                                                  rt.allocator, &inputName),
                      message) &&
        !statusFailed(rt.api,
                      rt.api->SessionGetOutputName(created->session, 0,
                                                   rt.allocator, &outputName),
                      message);
    created->inputName = takeName(rt.api, rt.allocator, inputName);
    created->outputName = takeName(rt.api, rt.allocator, outputName);
    const bool ok = namesOk && inputCount == 1 && outputCount == 1 &&
                    !created->inputName.empty() &&
                    !created->outputName.empty();
    if (!ok) {
        g_lastError = "分轨模型加载失败：" +
                      (message.empty() ? "输入/输出不是单进单出" : message);
        delete created;
        return 0;
    }
    g_lastError.clear();
    return static_cast<jlong>(reinterpret_cast<intptr_t>(created));
}

extern "C" JNIEXPORT void JNICALL
Java_com_yieyu_core_nativebridge_NativeStem_nativeDestroy(JNIEnv *, jclass,
                                                          jlong handle) {
    delete reinterpret_cast<Session *>(static_cast<intptr_t>(handle));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yieyu_core_nativebridge_NativeStem_nativeLastError(JNIEnv *env,
                                                            jclass) {
    return env->NewStringUTF(g_lastError.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeStem_nativeRunChunk(
    JNIEnv *env, jobject, jlong handle, jfloatArray input, jfloatArray output) {
    auto *session = reinterpret_cast<Session *>(static_cast<intptr_t>(handle));
    const jsize expected = static_cast<jsize>(kSpecSize);
    if (session == nullptr || session->session == nullptr ||
        !arrayReady(env, input, expected) ||
        !arrayReady(env, output, expected)) {
        return fail(kInvalidArg, "分轨推理失败：句柄或数组长度不对");
    }
    Runtime &rt = runtime();
    FloatArrayPin inputPin(env, input, JNI_ABORT);
    FloatArrayPin outputPin(env, output, 0);
    if (inputPin.data == nullptr || outputPin.data == nullptr) {
        return fail(kJniArray, "分轨推理失败：数组不可用（内存不足）");
    }
    const int64_t shape[4] = {yieyu::stem::kChannels, 1,
                              yieyu::stem::kFramesPerChunk, yieyu::stem::kBins};
    OrtValue *inputValue = nullptr;
    std::string message;
    if (statusFailed(rt.api,
                     rt.api->CreateTensorWithDataAsOrtValue(
                         rt.memory, inputPin.data, kSpecSize * sizeof(float),
                         shape, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT,
                         &inputValue),
                     message)) {
        return fail(kRun, "分轨推理失败：" + message);
    }
    const char *inputNames[] = {session->inputName.c_str()};
    const char *outputNames[] = {session->outputName.c_str()};
    const OrtValue *inputs[] = {inputValue};
    OrtValue *outputs[] = {nullptr};
    const bool runOk = !statusFailed(
        rt.api,
        rt.api->Run(session->session, nullptr, inputNames, inputs, 1,
                    outputNames, 1, outputs),
        message);
    OrtValue *outputValue = outputs[0];
    OrtTensorTypeAndShapeInfo *info = nullptr;
    size_t elementCount = 0;
    float *resultData = nullptr;
    const bool resultOk =
        runOk && outputValue != nullptr &&
        !statusFailed(rt.api, rt.api->GetTensorTypeAndShape(outputValue, &info),
                      message) &&
        !statusFailed(rt.api,
                      rt.api->GetTensorShapeElementCount(info, &elementCount),
                      message) &&
        !statusFailed(rt.api,
                      rt.api->GetTensorMutableData(
                          outputValue, reinterpret_cast<void **>(&resultData)),
                      message);
    const bool countOk = resultOk && elementCount == kSpecSize &&
                         resultData != nullptr;
    if (countOk) {
        std::memcpy(outputPin.data, resultData, kSpecSize * sizeof(float));
    }
    rt.api->ReleaseTensorTypeAndShapeInfo(info);
    rt.api->ReleaseValue(outputValue);
    rt.api->ReleaseValue(inputValue);
    if (!runOk || !resultOk) return fail(kRun, "分轨推理失败：" + message);
    return countOk ? kOk
                   : fail(kShapeMismatch,
                          "分轨推理失败：模型输出元素数不是 2*512*1024");
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeStem_nativeStft(
    JNIEnv *env, jclass, jfloatArray planar, jfloatArray magnitude,
    jfloatArray real, jfloatArray imag) {
    const jsize planarSize =
        static_cast<jsize>(yieyu::stem::kChannels * yieyu::stem::kChunkSamples);
    const jsize specSize = static_cast<jsize>(kSpecSize);
    if (!arrayReady(env, planar, planarSize) ||
        !arrayReady(env, magnitude, specSize) ||
        !arrayReady(env, real, specSize) || !arrayReady(env, imag, specSize)) {
        return fail(kInvalidArg, "分轨 STFT 失败：数组长度不对");
    }
    FloatArrayPin planarPin(env, planar, JNI_ABORT);
    FloatArrayPin magnitudePin(env, magnitude, 0);
    FloatArrayPin realPin(env, real, 0);
    FloatArrayPin imagPin(env, imag, 0);
    const bool ready = planarPin.data != nullptr &&
                       magnitudePin.data != nullptr && realPin.data != nullptr &&
                       imagPin.data != nullptr;
    if (!ready) return fail(kJniArray, "分轨 STFT 失败：数组不可用（内存不足）");
    try {
        yieyu::stem::stft(planarPin.data, magnitudePin.data, realPin.data,
                          imagPin.data);
    } catch (...) {
        return fail(kJniArray, "分轨 STFT 失败：内存不足");
    }
    return kOk;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yieyu_core_nativebridge_NativeStem_nativeIstftPair(
    JNIEnv *env, jclass, jfloatArray real, jfloatArray imag,
    jfloatArray estimateVocals, jfloatArray estimateAccompaniment,
    jfloatArray carryVocals, jfloatArray carryAccompaniment,
    jfloatArray normCarry, jfloatArray outVocals, jfloatArray outAccompaniment) {
    const jsize specSize = static_cast<jsize>(kSpecSize);
    const jsize carrySize =
        static_cast<jsize>(yieyu::stem::kChannels * yieyu::stem::kCarrySamples);
    const jsize outSize =
        static_cast<jsize>(yieyu::stem::kChannels * yieyu::stem::kChunkAdvance);
    jfloatArray arrays[] = {real, imag, estimateVocals, estimateAccompaniment,
                            carryVocals, carryAccompaniment, normCarry,
                            outVocals, outAccompaniment};
    const jsize sizes[] = {specSize, specSize, specSize, specSize, carrySize,
                           carrySize,
                           static_cast<jsize>(yieyu::stem::kCarrySamples),
                           outSize, outSize};
    const bool argsOk = std::equal(arrays, arrays + 9, sizes,
                                   [env](jfloatArray array, jsize size) {
                                       return arrayReady(env, array, size);
                                   });
    if (!argsOk) return fail(kInvalidArg, "分轨 ISTFT 失败：数组长度不对");
    // 前四个只读（JNI_ABORT 不回写），carry 与输出要回写
    FloatArrayPin pins[9] = {{env, arrays[0], JNI_ABORT},
                             {env, arrays[1], JNI_ABORT},
                             {env, arrays[2], JNI_ABORT},
                             {env, arrays[3], JNI_ABORT},
                             {env, arrays[4], 0},
                             {env, arrays[5], 0},
                             {env, arrays[6], 0},
                             {env, arrays[7], 0},
                             {env, arrays[8], 0}};
    const bool ready = std::all_of(pins, pins + 9, [](const FloatArrayPin &pin) {
        return pin.data != nullptr;
    });
    if (!ready) {
        return fail(kJniArray, "分轨 ISTFT 失败：数组不可用（内存不足）");
    }
    try {
        yieyu::stem::istftPair(pins[0].data, pins[1].data, pins[2].data,
                               pins[3].data, pins[4].data, pins[5].data,
                               pins[6].data, pins[7].data, pins[8].data);
    } catch (...) {
        return fail(kJniArray, "分轨 ISTFT 失败：内存不足");
    }
    return kOk;
}
