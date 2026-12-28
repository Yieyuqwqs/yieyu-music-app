#!/usr/bin/env python3
# preflight 快速检查：包名/路径 + 大括号平衡，单进程一遍扫完。
# 语义与旧 shell 循环逐条对齐（字符串/注释/raw 字符串里的括号不算），
# 只是把逐文件起 sed/awk 的开销去掉。全仓全查，不缓存、不抽样。
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SKIP_DIRS = {".git", ".preflight", ".verify", "build", ".gradle", ".cxx"}


def brace_counts(text, kotlin):
    state = 0  # 0代码 1行注释 2块注释 3字符串 4三引号 5字符 6 C++raw
    depth = 0
    nopen = nclose = 0
    delim = ""
    for line in text.splitlines():
        n = len(line)
        i = 0
        while i < n:
            c = line[i]
            d = line[i + 1] if i + 1 < n else ""
            e = line[i + 2] if i + 2 < n else ""
            if state == 0:
                if c == "/" and d == "/":
                    state = 1
                    i = n
                elif c == "/" and d == "*":
                    state = 2
                    depth = 1
                    i += 2
                elif kotlin and c == '"' and d == '"' and e == '"':
                    state = 4
                    i += 3
                elif not kotlin and c == "R" and d == '"':
                    j = i + 2
                    delim = ""
                    while j < n and line[j] != "(" and len(delim) <= 16:
                        delim += line[j]
                        j += 1
                    if j < n and line[j] == "(" and all(ch.isalnum() or ch == "_" for ch in delim):
                        state = 6
                        i = j + 1
                    else:
                        delim = ""
                        i += 1
                elif c == '"':
                    state = 3
                    i += 1
                elif c == "'":
                    if not kotlin and i > 0 and line[i - 1].isdigit() and d.isdigit():
                        i += 1
                    else:
                        state = 5
                        i += 1
                else:
                    if c == "{":
                        nopen += 1
                    elif c == "}":
                        nclose += 1
                    i += 1
            elif state == 2:
                if kotlin and c == "/" and d == "*":
                    depth += 1
                    i += 2
                elif c == "*" and d == "/":
                    depth -= 1
                    i += 2
                    if depth == 0:
                        state = 0
                else:
                    i += 1
            elif state in (3, 5):
                q = '"' if state == 3 else "'"
                if c == "\\":
                    i += 2
                elif c == q:
                    state = 0
                    i += 1
                else:
                    i += 1
            elif state == 4:
                if c == '"' and d == '"' and e == '"':
                    state = 0
                    i += 3
                else:
                    i += 1
            elif state == 6:
                term = ")" + delim + '"'
                if line.startswith(term, i):
                    state = 0
                    i += len(term)
                else:
                    i += 1
            else:
                i += 1
        if state in (3, 5):
            state = 0
        elif state == 1 and (kotlin or not line.endswith("\\")):
            state = 0
    return nopen, nclose


def main():
    bad = 0
    kt_java = 0
    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for name in filenames:
            if not name.endswith((".kt", ".java", ".c", ".cpp", ".h")):
                continue
            path = os.path.join(dirpath, name)
            rel = "./" + os.path.relpath(path, ROOT)
            with open(path, encoding="utf-8", errors="replace") as fh:
                text = fh.read()
            if name.endswith((".kt", ".java")):
                kt_java += 1
                pkg = ""
                for line in text.splitlines():
                    if line.startswith("package "):
                        pkg = line.split()[1]
                        break
                parts = os.path.relpath(path, ROOT).split(os.sep)
                expect = ""
                for i in range(len(parts) - 3):
                    if parts[i] == "src" and parts[i + 1] in ("main", "test", "androidTest") and parts[i + 2] in ("java", "kotlin"):
                        expect = ".".join(parts[i + 3:-1])
                        break
                if pkg != expect:
                    print(f"FAIL  包名不符 {rel}  pkg={pkg} path={expect}")
                    bad = 1
            if name.endswith((".kt", ".c", ".cpp", ".h")):
                o, c = brace_counts(text, name.endswith(".kt"))
                if o != c:
                    print(f"FAIL  括号不平衡 {rel} ({o}/{c})")
                    bad = 1
    if not bad:
        print(f"ok    包名/路径一致（{kt_java} 个文件）")
        print("ok    括号平衡")
    return bad


if __name__ == "__main__":
    sys.exit(main())
