#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""文档链接与锚点校验。

只做一件事：把 docs/ 与根目录 Markdown 里的相对链接逐个解析，确认
目标文件存在、锚点能在目标文件的标题里找到。CI 每次 push 都跑。

为什么值得单独一个脚本：2026-12 重组文档时手工查出 8 处失效引用，其中一处
指向的章节**根本不存在**（roadmap 说「见 internals 的进程清理章节」，而那一章
没写）。手工核对一次要十几分钟，脚本一秒。

锚点按 GitHub 的 slug 规则算：小写、删掉除字母数字/下划线/连字符/中文以外的
字符、空格转连字符、同名标题依次加 -1。不做模糊匹配——猜错就是死链。

用法：
    python3 tools/check_docs.py            # 仓库根目录运行
    python3 tools/check_docs.py --verbose  # 同时打印统计
"""

import os
import re
import sys
import unicodedata
from urllib.parse import unquote

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SKIP_DIRS = {".git", ".gradle", ".toolchain", ".workbuddy", "build", "app"}
MD_LINK = re.compile(r"\[([^\]]*)\]\(([^)\s]+)\)")
HEADING = re.compile(r"^(#{1,6})\s+(.*?)\s*$")


def md_files():
    """所有需要校验的 Markdown：根目录两份 + docs/ 全量。"""
    out = []
    for name in ("README.md", "THIRD_PARTY_NOTICES.md"):
        p = os.path.join(ROOT, name)
        if os.path.isfile(p):
            out.append(p)
    docs = os.path.join(ROOT, "docs")
    for base, dirs, files in os.walk(docs):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for f in files:
            if f.endswith(".md"):
                out.append(os.path.join(base, f))
    return sorted(out)


def slug(text):
    """GitHub 风格的标题锚点。"""
    s = text.strip().lower()
    # 去掉 HTML 标签与反引号（标题里偶尔有 <code>）
    s = re.sub(r"<[^>]+>", "", s)
    s = s.replace("`", "")
    kept = []
    for ch in s:
        if ch == " ":
            kept.append("-")
        elif ch in "-_":
            kept.append(ch)
        elif ch.isalnum() or unicodedata.category(ch).startswith("L"):
            # 中文/日文等文字算字母；全角括号、冒号、间隔号都是标点，删掉。
            # 早先用 east_asian_width 判断，把「（」也留下了，锚点全对不上。
            kept.append(ch)
    return "".join(kept)


def anchors_of(path):
    """返回该文件所有可用锚点（含重复标题的 -1/-2 后缀）。"""
    seen = {}
    out = set()
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            m = HEADING.match(line.rstrip("\n"))
            if not m:
                continue
            base = slug(m.group(2))
            n = seen.get(base, 0)
            seen[base] = n + 1
            out.add(base if n == 0 else "%s-%d" % (base, n))
    return out


def main():
    verbose = "--verbose" in sys.argv
    files = md_files()
    cache = {}
    problems = []
    links = 0

    for path in files:
        rel = os.path.relpath(path, ROOT).replace(os.sep, "/")
        base_dir = os.path.dirname(path)
        with open(path, encoding="utf-8") as fh:
            text = fh.read()

        # 代码块不参与链接解析（示例里的 []（） 不是链接）
        text = re.sub(r"```.*?```", "", text, flags=re.S)

        for m in MD_LINK.finditer(text):
            label, target = m.group(1), m.group(2)
            if target.startswith(("http://", "https://", "mailto:", "tel:")):
                continue
            # 纯锚点指向本文件；<...> 包裹的去掉尖括号
            target = target.strip("<>")
            path_part, _, anchor = target.partition("#")
            path_part = unquote(path_part)
            anchor = unquote(anchor)

            if path_part:
                dest = os.path.normpath(os.path.join(base_dir, path_part))
            else:
                dest = path
            links += 1

            if not os.path.exists(dest):
                problems.append((rel, target, "目标不存在", label))
                continue

            if not anchor:
                continue
            if os.path.isdir(dest) or not dest.endswith(".md"):
                # 非 Markdown 目标不做锚点校验（GitHub 对图片/目录没有标题锚点）
                continue

            if dest not in cache:
                cache[dest] = anchors_of(dest)
            if anchor not in cache[dest]:
                problems.append((rel, target, "锚点不存在", label))

    print("docs: %d 个文件, %d 条相对链接, %d 处问题"
          % (len(files), links, len(problems)))
    for rel, target, kind, label in problems:
        print("  [%s] %s -> %s   (%s)" % (kind, rel, target, label[:40]))

    if verbose and not problems:
        print("  全部可达")

    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
