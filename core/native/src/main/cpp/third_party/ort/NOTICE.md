# ONNX Runtime C API 头文件（vendored）

`onnxruntime_c_api.h` 原样取自官方 Maven 制品
`com.microsoft.onnxruntime:onnxruntime-mobile:1.18.0` 的 AAR
（`headers/onnxruntime_c_api.h`，212,845 字节，
SHA-256 `1e12ca259f96f6311bc7a4f66d8c61a7c158eeb1c341dd39be9dd1ebf1ef5b75`），
文件头保留 Microsoft 版权与 MIT 许可声明，未做任何修改。

运行时只用 AAR 里的 `libonnxruntime.so`（dlopen + C API）；
`libonnxruntime4j_jni.so` 与 Java API 不用，打包时排除。
升级版本时同步替换本头文件与 `gradle/libs.versions.toml` 的版本。
