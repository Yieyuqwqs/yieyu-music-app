#!/usr/bin/env python3
"""给远程配置签名：私钥路径由环境变量 YIEYU_REMOTE_CONFIG_KEY 指定，不进仓库。
用法：YIEYU_REMOTE_CONFIG_KEY=/path/key.pem python3 scripts/sign_remote_config.py config.json
原地把 signature 写回 config.json。待签原文与 RemoteConfigSignature.canonical 同口径。"""
import base64, json, os, subprocess, sys, tempfile

path = sys.argv[1]
cfg = json.load(open(path, encoding="utf-8"))
canonical = "\n".join([
    str(cfg.get("version", 0)),
    cfg.get("baseUrl") or "",
    cfg.get("apiKey") or "",
    str(cfg.get("searchEnabled", True)).lower(),
    ",".join(sorted(cfg.get("disabledSearchPlatforms") or [])),
    cfg.get("note") or "",
    cfg.get("minQuality") or "",
])
key = os.environ["YIEYU_REMOTE_CONFIG_KEY"]
with tempfile.NamedTemporaryFile(delete=False) as f:
    f.write(canonical.encode())
    tmp = f.name
sig = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", key, tmp])
os.unlink(tmp)
cfg["signature"] = base64.b64encode(sig).decode()
json.dump(cfg, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
print("signed version", cfg.get("version"))
