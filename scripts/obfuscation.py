#!/usr/bin/env python3
"""混淆漂移生成器（2026-12-15 夜雨拍板 A+B）。

种子 = OBFUSCATION_SEED（CI secret）+ commit（GITHUB_SHA/本地 HEAD）派生：
每包字典顺序、密文、密钥全漂移；同种子同 commit 可复现，mapping 归档还原堆栈。
模式：dict（R8 字典+进阶规则）/ sensitive（域层密文注册表）/
native-share（native 密钥半边）/ encrypt（BuildConfig 值加密，值走环境变量）。
"""

import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
# 公开链接白名单：仓库/字体/模型/标准命名空间，加密无收益且伤可读性。
PUBLIC_URL_PREFIXES = (
    "https://github.com/Yieyuqwqs",
    "https://api.github.com/repos/Yieyuqwqs",
    "https://raw.githubusercontent.com/",
    "https://huggingface.co/",
    "http://www.apache.org",
    "http://schemas.xmlsoap.org",
    "http://purl.org",
    "https://example.com",
    "http://example.com",
    "http://192.168.",
)


def seed_material(seed, commit):
    return f"{seed}\x00{commit}".encode()


def derive(seed, commit, purpose, length=32):
    out = b""
    counter = 0
    while len(out) < length:
        out += hashlib.sha256(
            seed_material(seed, commit) + b"\x00" + purpose.encode()
            + counter.to_bytes(4, "little")
        ).digest()
        counter += 1
    return out[:length]


def key_shares(seed, commit):
    """密钥拆分：dex 半边进生成源码，native 半边进 .so，单扒一边解不出。"""
    master = derive(seed, commit, "sensitive-key")
    return master[:16], master[16:]


def _keystream(key, nonce, length):
    out = b""
    counter = 0
    while len(out) < length:
        out += hashlib.sha256(key + nonce + counter.to_bytes(4, "little")).digest()
        counter += 1
    return out[:length]


def encrypt_value(seed, commit, plain):
    key = b"".join(key_shares(seed, commit))
    nonce = derive(seed, commit, "nonce:" + plain, 8)
    data = plain.encode()
    stream = _keystream(key, nonce, len(data))
    cipher = bytes(a ^ b for a, b in zip(data, stream))
    return (nonce + cipher).hex()


def decrypt_value(seed, commit, hex_text):
    key = b"".join(key_shares(seed, commit))
    raw = bytes.fromhex(hex_text)
    nonce, cipher = raw[:8], raw[8:]
    stream = _keystream(key, nonce, len(cipher))
    return bytes(a ^ b for a, b in zip(cipher, stream)).decode()


def dictionary_names(seed, commit, kind, count):
    """种子洗牌的短名表：短名在前保体积，顺序与集合随种子漂移。"""
    rng_state = derive(seed, commit, f"dict:{kind}", 8)
    state = int.from_bytes(rng_state, "little") or 1

    def next_rand():
        nonlocal state
        state ^= (state << 13) & 0xFFFFFFFFFFFFFFFF
        state ^= state >> 17
        state ^= (state << 5) & 0xFFFFFFFFFFFFFFFF
        state &= 0xFFFFFFFFFFFFFFFF
        return state

    letters = "abcdefghijklmnopqrstuvwxyz"
    tail = letters + "0123456789"
    names = []
    seen = set()
    length = 1
    while len(names) < count:
        batch = []
        capacity = 26 * (36 ** (length - 1))
        want = min(count - len(names), capacity)
        while len(batch) < want:
            name = letters[next_rand() % 26] + "".join(
                tail[next_rand() % 36] for _ in range(length - 1)
            )
            if name not in seen:
                seen.add(name)
                batch.append(name)
        names.extend(batch)
        length += 1
    return names


def load_inventory(root=ROOT):
    doc = json.loads((root / "scripts/sensitive_strings.json").read_text(encoding="utf-8"))
    return doc["entries"]


def kotlin_literals(text):
    """手写扫描 Kotlin 字符串字面量（跳注释/raw string），无正则。"""
    out = []
    i = 0
    while i < len(text):
        if text.startswith("//", i):
            j = text.find("\n", i)
            i = len(text) if j < 0 else j + 1
        elif text.startswith("/*", i):
            j = text.find("*/", i)
            i = len(text) if j < 0 else j + 2
        elif text.startswith('"""', i):
            j = text.find('"""', i + 3)
            i = len(text) if j < 0 else j + 3
        elif text[i] == '"':
            j = i + 1
            buf = []
            while j < len(text) and text[j] not in '"\n':
                if text[j] == "\\" and j + 1 < len(text):
                    buf.append(text[j:j + 2])
                    j += 2
                else:
                    buf.append(text[j])
                    j += 1
            out.append("".join(buf))
            i = j + 1
        else:
            i += 1
    return out


def unclassified_urls(root=ROOT):
    """清单覆盖守卫：main 源码明文 URL 必须入敏感清单或公开白名单，
    敏感值以任何形态出现在字面量里都算漏（占位文案/错误提示也算）。"""
    values = [e["value"] for e in load_inventory(root)]
    offenders = []
    for base in ("app", "core", "feature", "design"):
        for path in sorted((root / base).rglob("src/main/**/*.kt")):
            for literal in kotlin_literals(path.read_text(encoding="utf-8")):
                leaked = [v for v in values if v in literal and len(v) >= 8]
                exact = [v for v in values if literal == v and len(v) < 8]
                for value in leaked + exact:
                    offenders.append(f"{path.relative_to(root)}: 明文敏感串 {value}")
                for scheme in ("https://", "http://"):
                    at = literal.find(scheme)
                    while at >= 0:
                        rest = literal[at + len(scheme):]
                        host = rest.split("/")[0].split("$")[0].split("?")[0]
                        url = literal[at:]
                        known = (
                            not host or "." not in host
                            or any(url.startswith(v) for v in values)
                            or any(url.startswith(p) for p in PUBLIC_URL_PREFIXES)
                            or any(p in literal for p in PUBLIC_URL_PREFIXES)
                        )
                        if not known:
                            offenders.append(
                                f"{path.relative_to(root)}: 未分类 URL {url[:80]}"
                            )
                        at = literal.find(scheme, at + 1)
    return sorted(set(offenders))


def env_seed_commit():
    seed = os.environ.get("OBFUSCATION_SEED", "")
    commit = os.environ.get("OBFUSCATION_COMMIT") or os.environ.get("GITHUB_SHA", "")
    if not commit:
        commit = subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=ROOT,
            capture_output=True, text=True,
        ).stdout.strip() or "local"
    return seed, commit


def write_dict(out_dir, seed, commit):
    out_dir.mkdir(parents=True, exist_ok=True)
    class_names = dictionary_names(seed, commit, "class", 60000)
    package_names = dictionary_names(seed, commit, "package", 4000)
    member_names = dictionary_names(seed, commit, "member", 60000)
    (out_dir / "class.dict").write_text("\n".join(class_names) + "\n")
    (out_dir / "package.dict").write_text("\n".join(package_names) + "\n")
    (out_dir / "member.dict").write_text("\n".join(member_names) + "\n")
    target = "y" + derive(seed, commit, "repackage", 4).hex()[:6]
    rules = "\n".join([
        "# 生成文件：R8 进阶混淆（种子漂移，勿手改）",
        f"-repackageclasses '{target}'",
        f"-flattenpackagehierarchy '{target}'",
        "-overloadaggressively",
        "-dontusemixedcaseclassnames",
        f"-classobfuscationdictionary {out_dir / 'class.dict'}",
        f"-packageobfuscationdictionary {out_dir / 'package.dict'}",
        f"-obfuscationdictionary {out_dir / 'member.dict'}",
        "",
    ])
    (out_dir / "rules.pro").write_text(rules)


def write_sensitive(out_dir, seed, commit):
    out_dir.mkdir(parents=True, exist_ok=True)
    dex_half, _ = key_shares(seed, commit)
    entries = load_inventory()
    ciphers = ",\n        ".join(
        f'"{encrypt_value(seed, commit, e["value"])}"' for e in entries
    )
    accessors = "\n".join(
        f"    val {e['name']}: String get() = value({i})"
        for i, e in enumerate(entries)
    )
    dex_bytes = ", ".join(str(b - 256 if b > 127 else b) for b in dex_half)
    source = f'''package com.yieyu.core.domain.util

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

// 生成文件：敏感常量密文注册表（清单 scripts/sensitive_strings.json，勿手改）。
// 懒解密+缓存：首次用到才解（微秒级），不挡秒播；密钥另一半在 native .so。
object SensitiveStrings {{

    private val dexHalf = byteArrayOf({dex_bytes})
    private val ciphers = arrayOf(
        {ciphers},
    )
    private val cache = ConcurrentHashMap<Int, String>()
    private val externalCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var nativeHalf: ByteArray? = null

{accessors}

    private fun value(index: Int): String =
        cache.getOrPut(index) {{ decrypt(ciphers[index]) }}

    /** BuildConfig 等外部密文同密钥解密（网关地址/请求头名/远程配置）。 */
    fun decryptExternal(hex: String): String =
        hex.takeIf {{ it.isNotEmpty() }}
            ?.let {{ externalCache.getOrPut(it) {{ decrypt(it) }} }}.orEmpty()

    private fun decrypt(hex: String): String {{
        val raw = ByteArray(hex.length / 2) {{
            hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }}
        val key = dexHalf + keyShare()
        val nonce = raw.copyOfRange(0, 8)
        val cipher = raw.copyOfRange(8, raw.size)
        val plain = ByteArray(cipher.size)
        var offset = 0
        var counter = 0
        while (offset < cipher.size) {{
            val block = MessageDigest.getInstance("SHA-256").digest(
                key + nonce + byteArrayOf(
                    counter.toByte(), (counter shr 8).toByte(),
                    (counter shr 16).toByte(), (counter shr 24).toByte(),
                ),
            )
            val take = minOf(block.size, cipher.size - offset)
            for (i in 0 until take) {{
                plain[offset + i] = (cipher[offset + i].toInt() xor block[i].toInt()).toByte()
            }}
            offset += take
            counter++
        }}
        return plain.decodeToString()
    }}

    // 域层零 Android/native 依赖：反射取 native 半边（类名由 keep 规则钉死）。
    // JVM 单测无 .so：Gradle 以系统属性注入半边（不进 APK，真机无此属性）。
    private fun keyShare(): ByteArray = nativeHalf ?: synchronized(this) {{
        nativeHalf ?: run {{
            val share = runCatching {{
                val cls = Class.forName("com.yieyu.core.nativebridge.NativeSecurity")
                val instance = cls.getField("INSTANCE").get(null)
                cls.getMethod("keyShare").invoke(instance) as ByteArray
            }}.getOrElse {{
                val hex = System.getProperty("yieyu.keyshare.hex")
                    ?: throw IllegalStateException("密钥半边不可用", it)
                ByteArray(hex.length / 2) {{
                    hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
                }}
            }}
            nativeHalf = share
            share
        }}
    }}
}}
'''
    (out_dir / "SensitiveStrings.kt").write_text(source)


def write_native_share(out_dir, seed, commit):
    _, native_half = key_shares(seed, commit)
    signed = ", ".join(str(b - 256 if b > 127 else b) for b in native_half)
    debug_dir = out_dir / "debug"
    release_dir = out_dir / "release"
    stub_dir = out_dir / "test-stub"
    for d in (debug_dir, release_dir, stub_dir):
        d.mkdir(parents=True, exist_ok=True)
    (debug_dir / "NativeKeyShare.kt").write_text(f'''package com.yieyu.core.nativebridge

// 生成文件：debug/JVM 单测用密钥半边（release 走 native，勿手改）。
internal object NativeKeyShare {{
    fun share(): ByteArray = byteArrayOf({signed})
}}
''')
    (release_dir / "NativeKeyShare.kt").write_text('''package com.yieyu.core.nativebridge

// 生成文件：release 密钥半边只在 .so 里（勿手改）。
internal object NativeKeyShare {
    fun share(): ByteArray = nativeShare()

    private external fun nativeShare(): ByteArray
}
''')
    (stub_dir / "NativeSecurity.kt").write_text(f'''package com.yieyu.core.nativebridge

// 生成文件：域层 JVM 单测桩（不进 APK，勿手改）。
object NativeSecurity {{
    fun keyShare(): ByteArray = byteArrayOf({signed})
}}
''')
    masked = ", ".join(str(b ^ (0xA5 + i) & 0xFF) for i, b in enumerate(native_half))
    (out_dir / "key_share.h").write_text(f'''// 生成文件：native 密钥半边（掩码存储，勿手改）。
#pragma once
static const unsigned char kYieyuKeyShareMasked[16] = {{{masked}}};
''')


def main(argv):
    mode = argv[1]
    seed, commit = env_seed_commit()
    if mode == "share-hex":
        print(key_shares(seed, commit)[1].hex())
        return 0
    if mode == "encrypt":
        print(encrypt_value(seed, commit, os.environ.get("OBF_VALUE", "")))
        return 0
    out_dir = Path(argv[2]).resolve()
    {"dict": write_dict, "sensitive": write_sensitive,
     "native-share": write_native_share}[mode](out_dir, seed, commit)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
