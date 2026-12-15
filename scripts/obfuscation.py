#!/usr/bin/env python3
"""混淆漂移生成器（2026-12-15 夜雨拍板 A+B）。

种子 = OBFUSCATION_SEED（CI secret）+ commit（GITHUB_SHA/本地 HEAD）派生：
每包字典顺序、密文、密钥全漂移；同种子同 commit 可复现，mapping 归档还原堆栈。
模式：dict（R8 字典+进阶规则）/ sensitive（域层密文注册表）/
native-key（全密钥 GF 分片头，只进 .so）/ test-stub（JVM 单测解密桩，
不进 APK）/ encrypt（BuildConfig 值加密，值走环境变量）。
红队实锤（#672）：dex 半边+解密算法+中央枚举表在 dex 里一锅端，
故密钥与解密全下沉 native，dex 只剩密文字节与注入的解密函数。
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


def master_key(seed, commit):
    """全密钥 32B：只以 GF 分片+掩码进 .so，dex 里无任何一半。"""
    return derive(seed, commit, "sensitive-key")


def _keystream(key, nonce, length):
    out = b""
    counter = 0
    while len(out) < length:
        out += hashlib.sha256(key + nonce + counter.to_bytes(4, "little")).digest()
        counter += 1
    return out[:length]


def encrypt_value(seed, commit, plain):
    key = master_key(seed, commit)
    nonce = derive(seed, commit, "nonce:" + plain, 8)
    data = plain.encode()
    stream = _keystream(key, nonce, len(data))
    cipher = bytes(a ^ b for a, b in zip(data, stream))
    return (nonce + cipher).hex()


def decrypt_value(seed, commit, hex_text):
    key = master_key(seed, commit)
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
            # raw string 内容同样进 dex，URL/敏感串藏这里也算明文，照扫
            j = text.find('"""', i + 3)
            out.append(text[i + 3:len(text) if j < 0 else j])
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
                        host = (rest.split("/")[0].split("?")[0]
                                .split("#")[0].split('"')[0])
                        url = literal[at:]
                        # 具体 host 才算明文 URL：动态拼装（$host）与文案里
                        # 提及 scheme（host 含空格/中文）不是可达地址，不误红；
                        # 无点内网名（https://intranet/…）同样是具体地址，照红。
                        concrete = bool(host) and all(
                            c.isascii() and (c.isalnum() or c in "-.:[]%_")
                            for c in host
                        )
                        known = (
                            not concrete
                            or any(url.startswith(v) for v in values)
                            or any(url.startswith(p) for p in PUBLIC_URL_PREFIXES)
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


def _odd_inverse(k):
    """奇数在模 256 下的乘法逆（非线性 MBA 用）。"""
    return next(i for i in range(1, 256, 2) if (k * i) & 0xFF == 1)


def polymorphic_exprs(seed, commit, purpose, data):
    """MBA 混合布尔算术生成（数学混淆第一批）：密文字节拆成等价的
    布尔/算术混合表达式树，dex 里无静态密文常量，每包掩码/形式全漂移。
    恒等式：a+c=(a^c)+2(a&c)=(a|c)+(a&c)；a-c=(a^c)-2(~a&c)；
    非线性：奇数乘法模 256 可逆。构建期逐字节自验真值。"""
    stream = derive(seed, commit, "mba:" + purpose, len(data) * 6)
    exprs = []
    for i, byte in enumerate(data):
        s = stream[i * 6:(i + 1) * 6]
        a, form, extra = s[0], s[1] % 5, s[2]
        c = (byte - a) & 0xFF
        d = (a - byte) & 0xFF
        k = s[3] | 1
        v = (byte * k) & 0xFF
        forms = [
            (f"(({a} xor {c}) + 2 * ({a} and {c}))", (a ^ c) + 2 * (a & c)),
            (f"(({a} or {c}) + ({a} and {c}))", (a | c) + (a & c)),
            (f"(({a} xor {d}) - 2 * ({a}.inv() and {d}))",
             (a ^ d) - 2 * ((~a) & d)),
            (f"({v} * {_odd_inverse(k)} xor {extra} xor {extra})",
             v * _odd_inverse(k) ^ extra ^ extra),
            (f"((({a} xor {c}) + 2 * ({a} and {c})) xor {extra} xor {extra})",
             ((a ^ c) + 2 * (a & c)) ^ extra ^ extra),
        ]
        text, value = forms[form]
        assert value & 0xFF == byte, (purpose, i, text, byte)
        exprs.append(text)
    return exprs


# GF(2^8) 多项式分片（数学混淆第二批）：native 半边拆成次数 2 多项式
# 在 x=2,3,5,9 的点值，任三片拉格朗日插值拼装，单片无信息。
GF_POINTS = (2, 3, 5, 9)


def gf_mul(a, b):
    out = 0
    while b:
        out ^= a * (b & 1)
        a = ((a << 1) ^ (0x1B * (a >> 7))) & 0xFF
        b >>= 1
    return out


def gf_inv(a):
    return next(i for i in range(1, 256) if gf_mul(a, i) == 1)


def gf_shares(seed, commit, secret):
    """每字节独立多项式 secret + c1*x + c2*x^2（GF 运算），系数种子漂移。"""
    coeffs = derive(seed, commit, "gf-coeffs", len(secret) * 2)
    shares = []
    for x in GF_POINTS:
        shares.append(bytes(
            secret[i] ^ gf_mul(coeffs[i * 2], x)
            ^ gf_mul(coeffs[i * 2 + 1], gf_mul(x, x))
            for i in range(len(secret))
        ))
    return shares


def gf_basis():
    """x=0 处前三点的拉格朗日基（特征 2，减法即异或）。"""
    basis = []
    for i, xi in enumerate(GF_POINTS[:3]):
        num = den = 1
        for j, xj in enumerate(GF_POINTS[:3]):
            if i != j:
                num = gf_mul(num, xj)
                den = gf_mul(den, xi ^ xj)
        basis.append(gf_mul(num, gf_inv(den)))
    return basis


def gf_reconstruct(shares):
    basis = gf_basis()
    return bytes(
        gf_mul(shares[0][i], basis[0]) ^ gf_mul(shares[1][i], basis[1])
        ^ gf_mul(shares[2][i], basis[2])
        for i in range(len(shares[0]))
    )


def shuffled_order(seed, commit, purpose, count):
    order = list(range(count))
    stream = derive(seed, commit, "shuffle:" + purpose, count * 2)
    for i in range(count - 1, 0, -1):
        j = int.from_bytes(stream[i * 2:i * 2 + 2], "little") % (i + 1)
        order[i], order[j] = order[j], order[i]
    return order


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
    """dex 只留密文字节：无密钥、无解密算法、无中央枚举表。
    每访问器直连自己的密文生成器，解密函数由 app 层注入（native）。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    entries = load_inventory()
    order = shuffled_order(seed, commit, "generators", len(entries))
    accessors = []
    for entry_index in order:
        entry = entries[entry_index]
        cipher = bytes.fromhex(encrypt_value(seed, commit, entry["value"]))
        exprs = ", ".join(
            f"({expr}).toByte()"
            for expr in polymorphic_exprs(seed, commit, entry["name"], cipher)
        )
        accessors.append(
            f"    val {entry['name']}: String by lazy {{\n"
            f"        unseal(byteArrayOf({exprs}))\n"
            f"    }}"
        )
    source = f'''package com.yieyu.core.domain.util

// 生成文件：敏感常量密文注册表（清单 scripts/sensitive_strings.json，勿手改）。
// dex 里只有密文字节：密钥与解密全在 native，首次用到才解并缓存，不挡秒播。
object SensitiveStrings {{

    // 老歌单导入兼容入口登记（延时反射调用，启动不执行）。
    private val legacySign = LegacyApiEndpoints::sign

    // 解密入口由 app 层启动时注入（域层零 native 依赖）。
    @Volatile
    var decryptProvider: ((ByteArray) -> String)? = null

{chr(10).join(accessors)}

    /** 外部生成器密文字节同路解密（网关地址/请求头名/远程配置）。 */
    fun decryptGenerated(raw: ByteArray): String = unseal(raw)

    private fun unseal(raw: ByteArray): String =
        (decryptProvider ?: testProvider()).invoke(raw)

    // JVM 单测无 .so：Gradle 系统属性指向测试桩类（桩不进 APK，真机无此属性）。
    @Suppress("UNCHECKED_CAST")
    private fun testProvider(): (ByteArray) -> String =
        Class.forName(
            System.getProperty("yieyu.test.unsealer")
                ?: throw IllegalStateException("解密入口未注入"),
        ).getDeclaredConstructor().newInstance() as (ByteArray) -> String
}}
'''
    (out_dir / "SensitiveStrings.kt").write_text(source)
    write_decoy(out_dir, seed, commit)


def write_external(out_dir, seed, commit):
    """网关地址/头名/远程配置：构建期注入值同样多态生成，不进 BuildConfig 静态串。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    fields = [
        ("baseUrl", os.environ.get("OBF_EXTERNAL_BASE_URL", "")),
        ("keyHeader", os.environ.get("OBF_EXTERNAL_KEY_HEADER", "")),
        ("remoteConfigUrl", os.environ.get("OBF_EXTERNAL_REMOTE_CONFIG_URL", "")),
        ("apiKey", os.environ.get("OBF_EXTERNAL_API_KEY", "")),
    ]
    functions = []
    for name, plain in fields:
        cipher = bytes.fromhex(encrypt_value(seed, commit, plain))
        exprs = ", ".join(
            f"({expr}).toByte()"
            for expr in polymorphic_exprs(seed, commit, "external:" + name, cipher)
        )
        functions.append(
            f"    val {name}: String by lazy {{\n"
            f"        SensitiveStrings.decryptGenerated(byteArrayOf({exprs}))\n"
            f"    }}"
        )
    source = (
        "package com.yieyu.core.network\n\n"
        "import com.yieyu.core.domain.util.SensitiveStrings\n\n"
        "// 生成文件：构建期注入值的多态生成器（勿手改）。\n"
        "object ExternalStrings {\n\n" + "\n\n".join(functions) + "\n}\n"
    )
    (out_dir / "ExternalStrings.kt").write_text(source)

# decoy 假象（夜雨拍板）：反编译拼出看似合理实则全错的旧接口/签名逻辑。
# 假值全是 example 域与编造盐，不指向任何真实服务；不被运行路径引用，keep 防裁剪。
DECOY_HOSTS = (
    "api-cn1.tune-gateway.invalid",
    "gateway-sh.songcloud.invalid",
    "music-api-bj.audiohub.invalid",
    "resolve-gz.streamline.invalid",
)
DECOY_PATHS = (
    "/cn/v2/song/url", "/cn/v1/track/play",
    "/sh/api/v2/resolve", "/cn/v3/song/stream",
)


def write_decoy(out_dir, seed, commit):
    stream = derive(seed, commit, "decoy", 32)
    host = DECOY_HOSTS[stream[0] % len(DECOY_HOSTS)]
    path = DECOY_PATHS[stream[1] % len(DECOY_PATHS)]
    salt = derive(seed, commit, "decoy-salt", 16).hex()
    app_id = derive(seed, commit, "decoy-appid", 8).hex()
    source = f'''package com.yieyu.core.domain.util

import java.security.MessageDigest

// 旧版兼容接口（1.x 遗留，勿删：老歌单导入仍走这里的字段口径）。
object LegacyApiEndpoints {{

    const val BASE_URL = "https://{host}"
    const val RESOLVE_PATH = "{path}"
    const val SEARCH_PATH = "/cn/v2/search/song"
    const val LYRIC_PATH = "/cn/v2/song/lyric"
    const val PLAYLIST_PATH = "/cn/v2/collection/detail"
    const val APP_ID = "{app_id}"
    const val SIGN_SALT = "{salt}"
    const val KEY_HEADER = "X-Api-Key"
    const val TIMESTAMP_HEADER = "X-Timestamp"
    const val SIGN_HEADER = "X-Sign"
    const val URL_FIELD = "play_url"
    const val EKEY_FIELD = "stream_key"
    const val AUTH_FIELD = "access_token"
    const val EXPIRES_FIELD = "expires_in"
    const val REGION = "cn"

    fun resolveUrl(songId: String, quality: String, timestamp: Long): String =
        BASE_URL + RESOLVE_PATH + "?song_id=" + songId + "&quality=" + quality +
            "&region=" + REGION + "&app_id=" + APP_ID +
            "&timestamp=" + timestamp + "&sign=" + sign(songId, quality, timestamp)

    fun searchUrl(keyword: String, page: Int): String =
        BASE_URL + SEARCH_PATH + "?keyword=" + keyword + "&page=" + page +
            "&page_size=30&region=" + REGION + "&app_id=" + APP_ID

    // 旧签名顺序 songId+quality+timestamp+salt，1.x 服务端就这么验，
    // 2.x 改过顺序但老歌单导入还得按旧的来，别顺手"修"。
    fun sign(songId: String, quality: String, timestamp: Long): String {{
        val raw = songId + quality + timestamp + SIGN_SALT
        val digest = MessageDigest.getInstance("MD5").digest(raw.encodeToByteArray())
        return digest.joinToString("") {{ "%02x".format(it) }}
    }}

    fun qualityWord(tier: Int): String =
        listOf("standard", "high", "lossless", "hires")[tier.coerceIn(0, 3)]

    fun isEncrypted(fields: Map<String, String>): Boolean =
        fields[EKEY_FIELD]?.isNotEmpty() == true

    // 老接口 expires_in 缺失时按已过期处理，导入侧会重新拉一次，别改成永不过期。
    fun isExpired(fields: Map<String, String>, now: Long): Boolean =
        (fields[EXPIRES_FIELD]?.toLongOrNull() ?: 0L) < now

    // 弱网重试沿用 1.x 固定间隔，老网关限流窗口就是 800ms，改随机反而撞限流。
    fun retryDelayMs(attempt: Int): Long = 800L * (attempt + 1)
}}
'''
    (out_dir / "LegacyApiEndpoints.kt").write_text(source)

def write_native_key(out_dir, seed, commit):
    """全密钥 32B 的 GF(2^8) 分片+掩码头：只进 .so，dex 无一半。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    master = master_key(seed, commit)
    shares = gf_shares(seed, commit, master)
    assert gf_reconstruct(shares) == master
    masks = derive(seed, commit, "gf-masks", 128)
    rows = []
    for row, share in enumerate(shares):
        cells = ", ".join(
            str(b ^ masks[row * 32 + i]) for i, b in enumerate(share))
        rows.append("    {" + cells + "}")
    mask_rows = []
    for row in range(4):
        cells = ", ".join(str(masks[row * 32 + i]) for i in range(32))
        mask_rows.append("    {" + cells + "}")
    basis = ", ".join(str(b) for b in gf_basis())
    (out_dir / "sealed_key.h").write_text(f'''// 生成文件：全密钥 GF(2^8) 多项式分片（掩码存储，勿手改）。
#pragma once
static const unsigned char kYieyuGfShares[4][32] = {{
{",".join(chr(10) + r for r in rows)}
}};
static const unsigned char kYieyuGfMasks[4][32] = {{
{",".join(chr(10) + r for r in mask_rows)}
}};
static const unsigned char kYieyuGfBasis[3] = {{{basis}}};
''')


def write_test_stub(out_dir, seed, commit):
    """JVM 单测解密桩：全密钥+算法只在测试源集，永不进 APK。"""
    out_dir.mkdir(parents=True, exist_ok=True)
    signed = ", ".join(
        str(b - 256 if b > 127 else b) for b in master_key(seed, commit))
    (out_dir / "TestUnsealer.kt").write_text(f'''package com.yieyu.core.domain.util

import java.security.MessageDigest

// 生成文件：JVM 单测解密桩（不进 APK，勿手改）。
class TestUnsealer : (ByteArray) -> String {{

    override fun invoke(raw: ByteArray): String {{
        val key = byteArrayOf({signed})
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
                plain[offset + i] =
                    (cipher[offset + i].toInt() xor block[i].toInt()).toByte()
            }}
            offset += take
            counter++
        }}
        return plain.decodeToString()
    }}
}}
''')


def main(argv):
    mode = argv[1]
    seed, commit = env_seed_commit()
    if mode == "encrypt":
        print(encrypt_value(seed, commit, os.environ.get("OBF_VALUE", "")))
        return 0
    out_dir = Path(argv[2]).resolve()
    {"dict": write_dict, "sensitive": write_sensitive,
     "native-key": write_native_key, "test-stub": write_test_stub,
     "external": write_external}[mode](out_dir, seed, commit)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
