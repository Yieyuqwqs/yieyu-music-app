#!/usr/bin/env python3
"""生成 JNI 动态注册表（RegisterNatives）。

类名不进 .so：Kotlin 侧把 Class 对象 + 整数 id 传给 NativeBind.bind，
native 按 id 查表注册。方法名/签名异或存储，运行时解码，不裸奔。
用法：gen_jni_register.py <out_dir>（产 jni_register.cpp + NativeBindTable.kt）
"""

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BRIDGE_DIR = ROOT / "core/native/src/main/java/com/yieyu/core/nativebridge"

JNI_TYPES = {
    "Boolean": "Z", "Byte": "B", "Char": "C", "Short": "S", "Int": "I",
    "Long": "J", "Float": "F", "Double": "D", "String": "Ljava/lang/String;",
    "ByteArray": "[B", "ShortArray": "[S", "IntArray": "[I",
    "LongArray": "[J", "FloatArray": "[F", "DoubleArray": "[D",
    "ByteBuffer": "Ljava/nio/ByteBuffer;", "Array<String>": "[Ljava/lang/String;",
    "Unit": "V",
}


def jni_sig(params, ret):
    sig = "(" + "".join(JNI_TYPES[p.rstrip("?")] for p in params) + ")"
    return sig + JNI_TYPES[(ret or "Unit").rstrip("?")]


def parse_externals(source):
    """无正则解析 external fun 声明 → [(name, [param types], ret)]。"""
    out = []
    i = 0
    while True:
        j = source.find("external fun ", i)
        if j < 0:
            return out
        k = source.find("(", j)
        name = source[j + len("external fun "):k].strip()
        depth, e = 0, k
        while True:
            depth += (source[e] == "(") - (source[e] == ")")
            if depth == 0:
                break
            e += 1
        params = [
            part.split(":", 1)[1].strip()
            for part in source[k + 1:e].split(",") if ":" in part
        ]
        rest = source[e + 1:e + 60].split("\n")[0].strip()
        ret = rest[1:].strip() if rest.startswith(":") else ""
        out.append((name, params, ret))
        i = e


def bridge_classes():
    """[(class_name, [(method, sig), ...]), ...]，含生成的 NativeKeyShare。"""
    classes = []
    for path in sorted(BRIDGE_DIR.glob("*.kt")):
        if path.name == "NativeBind.kt":
            continue  # 唯一符号绑定入口，不进注册表
        source = path.read_text()
        externals = parse_externals(source)
        if not externals:
            continue
        name = None
        for line in source.splitlines():
            for kw in ("object ", "class "):
                if line.startswith(kw):
                    name = line[len(kw):].split("(")[0].split(" ")[0].strip()
                    break
            if name:
                break
        classes.append((name, [(m, jni_sig(p, r)) for m, p, r in externals]))
    classes.append(("NativeKeyShare", [("nativeShare", "()[B")]))
    return sorted(classes)


def xor_bytes(text, key=0x5A):
    return ", ".join(str(b ^ key) for b in text.encode())


def write_cpp(classes, out_dir):
    lines = [
        "// 生成文件：JNI 动态注册表（scripts/gen_jni_register.py，勿手改）。",
        '#include <jni.h>',
        '#include <cstring>',
        "",
        'extern "C" {',
    ]
    for cls, methods in classes:
        for method, _ in methods:
            lines.append(
                f"void Java_com_yieyu_core_nativebridge_{cls}_{method}();")
    lines += ["}", "", "namespace {", "",
              "struct EncodedMethod { const unsigned char* name; int name_len;",
              "                       const unsigned char* sig; int sig_len;",
              "                       void* fn; };", ""]
    for idx, (cls, methods) in enumerate(classes):
        for m_idx, (method, sig) in enumerate(methods):
            lines.append(
                f"const unsigned char kName{idx}_{m_idx}[] = "
                f"{{{xor_bytes(method)}}};")
            lines.append(
                f"const unsigned char kSig{idx}_{m_idx}[] = "
                f"{{{xor_bytes(sig)}}};")
        lines.append(f"const EncodedMethod kTable{idx}[] = {{")
        for m_idx, (method, sig) in enumerate(methods):
            lines.append(
                f"    {{kName{idx}_{m_idx}, {len(method)}, "
                f"kSig{idx}_{m_idx}, {len(sig)}, "
                f"reinterpret_cast<void*>"
                f"(&Java_com_yieyu_core_nativebridge_{cls}_{method})}},")
        lines.append("};")
    lines.append("const EncodedMethod* kTables[] = {")
    lines += [f"    kTable{i}," for i in range(len(classes))]
    lines.append("};")
    lines.append("const int kTableSizes[] = {")
    lines += [f"    {len(m)}," for _, m in classes]
    lines += [
        "};",
        "",
        "void decode(const unsigned char* src, int len, char* dst) {",
        "    for (int i = 0; i < len; ++i) dst[i] = char(src[i] ^ 0x5A);",
        "    dst[len] = '\\0';",
        "}",
        "",
        "}  // namespace",
        "",
        'extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {',
        "    return JNI_VERSION_1_6;",
        "}",
        "",
        "// Kotlin 侧传 Class 对象 + id：类名运行时解析，不进 .so 字符串表。",
        'extern "C" JNIEXPORT jboolean JNICALL',
        "Java_com_yieyu_core_nativebridge_NativeBind_nativeBind(",
        "        JNIEnv* env, jclass, jclass target, jint id) {",
        f"    if (id < 0 || id >= {len(classes)}) return JNI_FALSE;",
        "    const int count = kTableSizes[id];",
        "    JNINativeMethod methods[64];",
        "    char names[64][64];",
        "    char sigs[64][128];",
        "    if (count > 64) return JNI_FALSE;",
        "    for (int i = 0; i < count; ++i) {",
        "        const EncodedMethod& m = kTables[id][i];",
        "        decode(m.name, m.name_len, names[i]);",
        "        decode(m.sig, m.sig_len, sigs[i]);",
        "        methods[i] = {names[i], sigs[i], m.fn};",
        "    }",
        "    if (env->RegisterNatives(target, methods, count) != 0) {",
        "        env->ExceptionClear();",
        "        return JNI_FALSE;",
        "    }",
        "    return JNI_TRUE;",
        "}",
        "",
    ]
    (out_dir / "jni_register.cpp").write_text("\n".join(lines))


def write_kotlin(classes, out_dir):
    refs = ",\n        ".join(
        f"{name}::class.java" for name, _ in classes)
    source = f"""package com.yieyu.core.nativebridge

// 生成文件：JNI 动态绑定表（scripts/gen_jni_register.py，勿手改）。
// 类引用走 Class 对象，类名不以字符串形式存在，R8 可自由改名漂移。
internal object NativeBindTable {{

    private val classes: List<Class<*>> = listOf(
        {refs},
    )

    @Volatile
    private var bound = false

    fun ensure() {{
        if (bound) return
        synchronized(this) {{
            if (bound) return
            runCatching {{
                System.loadLibrary("yieyu_native")
                classes.forEachIndexed {{ id, cls -> NativeBind.nativeBind(cls, id) }}
            }}
            bound = true
        }}
    }}
}}
"""
    (out_dir / "NativeBindTable.kt").write_text(source)


def main(argv):
    out_dir = Path(argv[1])
    out_dir.mkdir(parents=True, exist_ok=True)
    classes = bridge_classes()
    write_cpp(classes, out_dir)
    write_kotlin(classes, out_dir)
    total = sum(len(m) for _, m in classes)
    print(f"jni register: {len(classes)} classes, {total} methods")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
