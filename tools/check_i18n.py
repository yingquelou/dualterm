#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""多语言的门禁：中文只许出现在账本里，且只许变少。

两条规则，都来自 docs/dev/decisions 第 34 节：

1. **Java 里不许再写死中文界面文案**。已经写死的那些记在
   `tools/i18n-baseline.tsv` 里（按文件记条数），只许降不许升——
   新加一条中文就红，逼你在同一个提交里抽成资源。
2. **两个中文目录的键必须与 base 一一对应**。少一条不会报错，只会在中文设备上
   显示英文；多一条则是死键。这类错不主动查就永远发现不了。

用法：
    python tools/check_i18n.py            # 查（CI 与本地都用这个）
    python tools/check_i18n.py --report   # 只报数，不判红
    python tools/check_i18n.py --tighten  # 把基线压到当前实测（抽串之后跑）
"""

import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC_GLOB = "app/src/main/java/**/*.java"
BASELINE = "tools/i18n-baseline.tsv"
RES = "app/src/main/res"
CJK = re.compile(r"[\u4e00-\u9fff]")
LITERAL = re.compile(r'"((?:[^"\\]|\\.)*)"')


def strip_comments(text):
    """去掉块注释与行注释，避免把注释里的中文算成文案。

    只按行处理、不在字符串上下文里切 `//`——够用：本仓库没有含 `//` 的字符串字面量
    里再嵌引号的写法（有的话早就编译不过了）。
    """
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    out = []
    for line in text.split("\n"):
        inq = False
        cut = len(line)
        i = 0
        while i < len(line):
            ch = line[i]
            if ch == '"' and (i == 0 or line[i - 1] != "\\"):
                inq = not inq
            elif not inq and line.startswith("//", i):
                cut = i
                break
            i += 1
        out.append(line[:cut])
    return "\n".join(out)


def count_literals():
    counts = {}
    for path in glob.glob(os.path.join(ROOT, SRC_GLOB), recursive=True):
        src = strip_comments(open(path, encoding="utf-8").read())
        n = sum(1 for m in LITERAL.finditer(src) if CJK.search(m.group(1)))
        if n:
            rel = os.path.relpath(path, ROOT).replace("\\", "/")
            counts[rel] = n
    return counts


def load_baseline():
    rows = {}
    path = os.path.join(ROOT, BASELINE)
    if not os.path.exists(path):
        return rows
    for line in open(path, encoding="utf-8"):
        line = line.rstrip("\n")
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        rows[parts[0]] = int(parts[1])
    return rows


def write_baseline(counts):
    path = os.path.join(ROOT, BASELINE)
    old = {}
    if os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            parts = line.rstrip("\n").split("\t")
            if len(parts) >= 3 and not line.startswith("#"):
                old[parts[0]] = parts[2]
    lines = [
        "# 多语言基线：每行 = 文件 <TAB> 允许出现的中文字面量条数 <TAB> 说明",
        "#",
        "# 只许降不许升（docs/dev/decisions 第 34 节）。抽完一个文件就 --tighten 压一次。",
        "# 条数为 0 的文件直接从表里消失——那才是目标状态。",
        "#",
        "# 说明那列写清楚「这里的汉语为什么不翻」或「计划在第几步翻」，否则下次没人敢动。",
    ]
    for rel in sorted(counts):
        lines.append("%s\t%d\t%s" % (rel, counts[rel], old.get(rel, "")))
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    print("基线已按实测重写：%d 个文件，共 %d 条。" % (len(counts), sum(counts.values())))


def resource_keys(sub):
    path = os.path.join(ROOT, RES, sub, "strings.xml")
    if not os.path.exists(path):
        return None
    tree = ET.parse(path)
    return {e.get("name") for e in tree.getroot() if e.tag == "string"}


def check_locale_parity():
    problems = []
    base = resource_keys("values")
    if base is None:
        return ["找不到 res/values/strings.xml"], 0
    locales = []
    for d in sorted(glob.glob(os.path.join(ROOT, RES, "values-*"))):
        name = os.path.basename(d)
        keys = resource_keys(name)
        if keys is None:
            continue
        locales.append((name, keys))
    for name, keys in locales:
        missing = sorted(base - keys)
        extra = sorted(keys - base)
        for k in missing:
            problems.append("%s 缺 %s（中文设备上会显示英文，且不报错）" % (name, k))
        for k in extra:
            problems.append("%s 多出 %s（base 里没有这个键，是死条）" % (name, k))
    return problems, len(base)


def main(argv):
    report = "--report" in argv
    counts = count_literals()

    if "--tighten" in argv:
        write_baseline(counts)
        return 0

    baseline = load_baseline()
    total = sum(counts.values())
    print("Java 中文字面量：%d 个文件，共 %d 条（基线 %d 条）"
          % (len(counts), total, sum(baseline.values())))
    print()
    print("%-46s %6s %6s %6s" % ("文件", "实测", "基线", "余量"))
    for rel in sorted(set(counts) | set(baseline)):
        got = counts.get(rel, 0)
        want = baseline.get(rel, 0)
        flag = "← 超" if got > want else ("" if not got else "")
        print("%-46s %6d %6d %6d %s" % (rel.replace("app/src/main/java/dev/dualterm/", ""),
                                        got, want, want - got, flag))

    failed = False
    for rel in sorted(counts):
        got = counts[rel]
        want = baseline.get(rel, 0)
        if got > want:
            failed = True
            print("::error::%s 里有 %d 条中文字面量，基线只允许 %d 条。"
                  "新加的界面文案要抽进 res/values-*，别写死在代码里。" % (rel, got, want))
        elif got < want:
            print("::warning::%s 降到 %d 条（基线 %d），可以 --tighten 压一次基线。"
                  % (rel, got, want))

    problems, key_count = check_locale_parity()
    for p in problems:
        print("::error::%s" % p)
    failed = failed or bool(problems)
    print()
    print("资源键：base %d 条，%d 个语言目录%s"
          % (key_count, len(glob.glob(os.path.join(ROOT, RES, "values-*"))),
             "，键一致" if not problems else "，有不一致"))

    if failed:
        print("\n多语言门禁没过。规则见 docs/dev/decisions 第 34 节："
              "界面文案进资源，终端内容不翻。")
        return 1
    print("\n多语言门禁通过：没有新增写死的中文，语言目录的键与 base 一致。")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
