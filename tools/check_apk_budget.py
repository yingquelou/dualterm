#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""APK 体积预算核对：每一个字节都要能追到「装了什么、为什么值」。

背景（docs/dev/scope.md 第三节第 3 条）：体积不是「不超过某个数」，而是
「每次增长都能说出这笔钱花在哪」。所以门禁不是一刀切的上限，而是一本账：
按桶记账（dex / 每个 ABI 的 .so / res / assets / meta），每桶一个预算数 +
一句依据；构建出来的包逐桶对账，任何一桶超支就点名到桶，而不是只报一个总数。

用法：
    python3 tools/check_apk_budget.py                       # 默认查 release 包
    python3 tools/check_apk_budget.py app/build/...apk      # 查指定包
    python3 tools/check_apk_budget.py --explain <apk>       # 只打印账目，不做判定

退出码：0 全部在预算内；1 有超支或账本对不上；2 用法/文件问题。

为什么用压缩后大小分桶：用户看到的 APK 大小、下载流量、商店体积限制都是压缩后的
数字；同一份 .so 在压缩前 352KB、压缩后可能只有 130KB，按压缩前记账会得出一个
和实际观感不符的结论。
"""

import os
import sys
import unicodedata
import zipfile

BUDGET_FILE = os.path.join("tools", "apk-budget.tsv")
DEFAULT_APK = os.path.join("app", "build", "outputs", "apk", "release", "app-release.apk")

# zip 目录、签名块（v2/v3 记在文件里但不是条目）、对齐填充，都不落在任何桶里。
# 实测 ~12KB，留 32KB 余量；账本里 sum(桶) 与 total 的差必须落在这个区间内，
# 否则说明有人只改了 total 或只改了某一桶，账本内部对不上。
OVERHEAD_LIMIT = 32 * 1024

# 构建抖动带：同一份源码重建，桶大小会差几个到几百字节（R8 重排常量池、资源对齐、
# 版本号注入改 manifest 字符串池）。实测过一次 meta 从 7,617 变 7,618——差 1 字节
# 就红，那是「卡数字」不是「讲道理」。所以每桶留 512 字节的抖动带，超出才算增长。
NOISE_BYTES = 512


def bucket_of(name):
    """把一个 zip 条目归到桶。桶名要稳定：账本是按桶逐行对账的。"""
    if name.startswith("lib/"):
        parts = name.split("/")
        # lib/<abi>/libxxx.so
        return "lib/" + parts[1] if len(parts) > 2 else "lib/其他"
    if name.startswith("res/"):
        return "res"
    if name.startswith("assets/"):
        return "assets"
    if name.startswith("META-INF/") or name in ("AndroidManifest.xml", "resources.arsc"):
        return "meta"
    if name.startswith("classes") and name.endswith(".dex"):
        return "dex"
    return "other"


def measure(apk):
    """返回 (各桶压缩后字节数, 文件大小, 每桶最大的几个条目)。"""
    buckets = {}
    biggest = {}
    with zipfile.ZipFile(apk) as z:
        for info in z.infolist():
            if info.is_dir():
                continue
            b = bucket_of(info.filename)
            buckets[b] = buckets.get(b, 0) + info.compress_size
            biggest.setdefault(b, []).append((info.compress_size, info.filename))
    for b in biggest:
        biggest[b].sort(reverse=True)
        biggest[b] = biggest[b][:3]
    return buckets, os.path.getsize(apk), biggest


def load_budget(path):
    """解析账本。返回 (total, {桶: (字节, 依据)}, 错误行列表)。"""
    total = None
    buckets = {}
    problems = []
    line_no = 0
    # utf-8-sig：Windows 上的编辑器会往文件头塞 BOM，别让它把第一行变成「格式不对」
    with open(path, encoding="utf-8-sig") as f:
        for raw in f:
            line_no += 1
            line = raw.rstrip("\n")
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            cols = line.split("\t")
            # 三列：桶 / 字节 / 依据。依据允许为空但会记一条警告式的错误——
            # 「说不出为什么」本身就是账没结清。
            if len(cols) < 2 or not cols[1].strip().isdigit():
                problems.append("第 %d 行格式不对：%s" % (line_no, line))
                continue
            size = int(cols[1].strip())
            why = cols[2].strip() if len(cols) > 2 else ""
            if cols[0] == "total":
                total = size
                if not why:
                    problems.append("total 没有写依据")
                continue
            if not why:
                problems.append("桶 %s 没有写依据" % cols[0])
            buckets[cols[0]] = (size, why)
    if total is None:
        problems.append("账本缺少 total 行")
    return total, buckets, problems


def fmt(n):
    return "{:,}".format(n)


def pad(text, width):
    """按显示宽度左对齐：中文字符占两格，str.ljust 按字符数算会让表头歪掉。"""
    w = sum(2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in text)
    return text + " " * max(0, width - w)


def print_table(actual, budgets, total_actual, total_budget):
    print(pad("桶", 18) + "%10s %10s %10s" % ("实际", "预算", "余量"))
    for name in sorted(set(actual) | set(budgets)):
        got = actual.get(name, 0)
        want = budgets.get(name, (0, ""))[0]
        print(pad(name, 18) + "%10s %10s %10s" % (fmt(got), fmt(want), fmt(want - got)))
    # 内容小计才是真账：它的差就写在桶那一列上，能指名到人
    content_actual = sum(actual.values())
    content_budget = sum(v[0] for v in budgets.values())
    print(pad("内容小计", 18) + "%10s %10s %10s" % (fmt(content_actual),
                                                 fmt(content_budget),
                                                 fmt(content_budget - content_actual)))
    # 文件大小在它之上再加 zip 目录 / 签名块 / 对齐填充，随密钥长度浮动
    print(pad("文件合计", 18) + "%10s %10s %10s" % (fmt(total_actual),
                                                 fmt(total_budget),
                                                 fmt(total_budget - total_actual)))


def main(argv):
    explain = False
    args = []
    for a in argv:
        if a == "--explain":
            explain = True
        else:
            args.append(a)
    apk = args[0] if args else DEFAULT_APK
    if not os.path.isfile(apk):
        print("找不到 APK：%s\n先构建：./gradlew assembleRelease" % apk, file=sys.stderr)
        return 2
    if not os.path.isfile(BUDGET_FILE):
        if not explain:
            print("找不到账本：%s" % BUDGET_FILE, file=sys.stderr)
            return 2
        # --explain 是「看一眼包里都有什么」，账本还没建时也该能用（建账本时正需要）
        total_budget, budgets, problems = 0, {}, []
    else:
        total_budget, budgets, problems = load_budget(BUDGET_FILE)

    actual, total_actual, biggest = measure(apk)
    print_table(actual, budgets, total_actual, total_budget)
    if explain:
        for name in sorted(biggest):
            print("\n[%s] 最大的条目：" % name)
            for size, fn in biggest[name]:
                print("  %8s  %s" % (fmt(size), fn))
        return 0

    failed = False
    for p in problems:
        print("::error::账本问题：%s" % p)
        failed = True

    buckets_failed = False
    for name in sorted(actual):
        got = actual[name]
        # 账本里没有的桶一律失败，连抖动带都不给：桶的存在本身就是「这一桶该有钱」
        # 的声明，凭空冒出一类内容等于没人认领的账。哪怕只有几十字节——那说明有人
        # 往包里加了账本没覆盖的东西（如某个 ABI 的 so 又被打回来了），该先补账。
        if name not in budgets:
            failed = buckets_failed = True
            detail = "、".join("%s(%s)" % (fn, fmt(sz)) for sz, fn in biggest.get(name, []))
            print("::error::桶 %s 不在账本里（%s）。包里出现了账本没记的一类内容，"
                  "先在 %s 补一行：预算 + 一句依据。桶里最大的是：%s"
                  % (name, fmt(got), BUDGET_FILE, detail))
            continue
        want = budgets[name][0]
        if got > want + NOISE_BYTES:
            failed = buckets_failed = True
            detail = "、".join("%s(%s)" % (fn, fmt(sz)) for sz, fn in biggest.get(name, []))
            print("::error::桶 %s 超预算 %s 字节（%s > %s，已扣掉 %s 字节抖动带）。"
                  "桶里最大的是：%s"
                  % (name, fmt(got - want), fmt(got), fmt(want), fmt(NOISE_BYTES), detail))
            print("         要么把它压下去，要么在 %s 里调高这一桶的预算，"
                  "并在提交信息里写明这 %s 字节是什么。" % (BUDGET_FILE, fmt(got - want)))

    for name in sorted(budgets):
        if name not in actual:
            print("::warning::账本里记了桶 %s，但包里没有对应内容；预算该跟着删。" % name)

    if total_budget is not None:
        # 文件大小的判定只看「不可控的打包开销」那一层，所以是告警不是失败：
        # 内容全部落在桶里，桶才是账；文件比账本大出来的部分只可能是 zip 目录、
        # 签名块与对齐填充，那些随签名密钥长度浮动，跟「代码长了多少」无关。
        if total_actual > total_budget and not buckets_failed:
            print("::warning::APK 文件 %s 字节，比账本记的 %s 多 %s；"
                  "多出来的只该是打包开销，内容层面看上面的桶。"
                  % (fmt(total_actual), fmt(total_budget), fmt(total_actual - total_budget)))
        ledger_sum = sum(v[0] for v in budgets.values())
        slack = total_budget - ledger_sum
        if slack < 0 or slack > OVERHEAD_LIMIT:
            failed = True
            print("::error::账本自相矛盾：各桶预算之和 %s，总预算 %s，差 %s 字节。"
                  "这个差只该是 zip 目录与签名块的开销（0~%s）。"
                  % (fmt(ledger_sum), fmt(total_budget), fmt(slack), fmt(OVERHEAD_LIMIT)))

    if failed:
        print("\n体积账没平。规则见 docs/dev/scope.md 第三节第 3 条："
              "不是不许涨，是每一笔都要有出处。")
        return 1
    print("\n体积账平：每桶都在预算内，账本内部对得上。")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
