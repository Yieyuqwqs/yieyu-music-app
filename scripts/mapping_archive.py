#!/usr/bin/env python3
"""mapping 私有加密归档（夜雨拍板）：明文绝不进公开仓库/公开附件。

云端只存密文 artifact（每包对应 run），仓库与报告只留 SHA-256 指纹校验。
密钥 = OBFUSCATION_SEED + commit 派生，与混淆种子同源；解密需持有 seed。
用法：encrypt <mapping.txt> <out.enc> / decrypt <in.enc> <out> / fingerprint <file>
"""

import hashlib
import hmac
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from obfuscation import derive, env_seed_commit  # noqa: E402


def _key(seed, commit):
    return derive(seed, commit, "mapping-archive")


def _stream(key, nonce, length):
    # bytearray 累积：bytes += 在 MB 级 mapping 上是 O(n^2)，CI 审计步会挂死
    out = bytearray()
    counter = 0
    while len(out) < length:
        out += hashlib.sha256(key + nonce + counter.to_bytes(4, "little")).digest()
        counter += 1
    return bytes(out[:length])


def encrypt_bytes(seed, commit, plain):
    key = _key(seed, commit)
    nonce = derive(seed, commit, "mapping-nonce", 16)
    cipher = bytes(a ^ b for a, b in zip(plain, _stream(key, nonce, len(plain))))
    tag = hmac.new(key, nonce + cipher, hashlib.sha256).digest()
    return nonce + tag + cipher


def decrypt_bytes(seed, commit, blob):
    key = _key(seed, commit)
    nonce, tag, cipher = blob[:16], blob[16:48], blob[48:]
    expected = hmac.new(key, nonce + cipher, hashlib.sha256).digest()
    if not hmac.compare_digest(tag, expected):
        raise ValueError("mapping 密文校验失败（种子/commit 不对或文件损坏）")
    return bytes(a ^ b for a, b in zip(cipher, _stream(key, nonce, len(cipher))))


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def main(argv):
    seed, commit = env_seed_commit()
    mode = argv[1]
    if mode == "fingerprint":
        print(fingerprint(Path(argv[2]).read_bytes()))
        return 0
    data = Path(argv[2]).read_bytes()
    out = encrypt_bytes(seed, commit, data) if mode == "encrypt" \
        else decrypt_bytes(seed, commit, data)
    Path(argv[3]).write_bytes(out)
    if mode == "encrypt":
        print(f"mapping sha256={fingerprint(data)} bytes={len(data)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
