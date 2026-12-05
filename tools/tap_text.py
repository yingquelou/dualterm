#!/usr/bin/env python3
"""按文字点屏幕：dump UI → 找到第一个包含给定文字的节点 → 点它的中心。

只用于真机验证时的驱动（坐标手算容易错，尤其在 popup 与弹窗叠在一起时）。
用法：tools/tap_text.py "停止" [--index N] [--contains]
"""
import re
import subprocess
import sys


def sh(*args):
    return subprocess.run(args, capture_output=True, text=True, encoding="utf-8",
                          errors="replace").stdout


def main():
    if len(sys.argv) < 2:
        print("用法: tap_text.py <文字> [序号]")
        return 2
    want = sys.argv[1]
    index = int(sys.argv[2]) if len(sys.argv) > 2 else 0

    sh("adb", "shell", "uiautomator", "dump", "/sdcard/_tap.xml")
    xml = sh("adb", "exec-out", "cat", "/sdcard/_tap.xml")
    hits = []
    for m in re.finditer(r"<node[^>]*?/>", xml):
        node = m.group(0)
        txt = re.search(r'text="([^"]*)"', node) or re.search(r'content-desc="([^"]*)"', node)
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node)
        if not txt or not b or want not in txt.group(1):
            continue
        x1, y1, x2, y2 = (int(b.group(i)) for i in range(1, 5))
        hits.append((txt.group(1), (x1 + x2) // 2, (y1 + y2) // 2))
    if not hits:
        print("没找到:", want)
        return 1
    if index >= len(hits):
        index = 0
    label, x, y = hits[index]
    for i, (t, _, _) in enumerate(hits):
        print(("[%d] " % i) + t[:60])
    print("点击 [%d] %r @ (%d,%d)" % (index, label[:40], x, y))
    sh("adb", "shell", "input", "tap", str(x), str(y))
    return 0


if __name__ == "__main__":
    sys.exit(main())
