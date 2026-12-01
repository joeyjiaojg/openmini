#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
sw-version.py — 自动维护 Service Worker 的缓存版本。

sw.js 的 VERSION 必须随 SHELL 里任何文件变化而变，否则用户改了 app.js /
style.css 后仍拿到旧缓存。本脚本读取 sw.js 里的 SHELL 列表，对文件内容
求 sha256 拼成短 hash，写回 VERSION 行。

用法：
  python tools/sw-version.py            # 更新 sw.js 的 VERSION
  python tools/sw-version.py --check    # 只校验 VERSION 是否最新（CI 用）
"""
from __future__ import print_function
import argparse
import hashlib
import io
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SW = os.path.join(ROOT, 'openmini-pwa', 'sw.js')
PWA = os.path.join(ROOT, 'openmini-pwa')


def read(path):
    with io.open(path, encoding='utf-8') as fh:
        return fh.read()


def shell_files(src):
    m = re.search(r'var\s+SHELL\s*=\s*\[(.*?)\]', src, re.S)
    if not m:
        raise ValueError('sw.js 里找不到 SHELL 列表')
    return re.findall(r"['\"]([^'\"]+)['\"]", m.group(1))


def compute_version(src):
    h = hashlib.sha256()
    for name in shell_files(src):
        path = os.path.join(PWA, name)
        if not os.path.isfile(path):
            raise IOError('SHELL 文件不存在: ' + name)
        with open(path, 'rb') as fh:
            data = fh.read()
        # Git 用 text=auto 把文本规范化为 LF 存 blob；Windows 工作区通常是 CRLF。
        # 只对文本做 CRLF→LF，二进制（图标）保持原样，保证本地/CI 同版本号。
        if os.path.splitext(name)[1].lower() not in (
                '.png', '.jpg', '.jpeg', '.gif', '.webp', '.ico', '.zip'):
            data = data.replace(b'\r\n', b'\n')
        h.update(name.encode('utf-8'))
        h.update(data)
    return 'v1.' + h.hexdigest()[:12]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--check', action='store_true', help='只校验，不修改')
    args = ap.parse_args()

    src = read(SW)
    want = compute_version(src)
    m = re.search(r"var\s+VERSION\s*=\s*'([^']+)'", src)
    current = m.group(1) if m else None

    if args.check:
        if current != want:
            print('SW 版本过期：当前 %s，应为 %s（运行 python tools/sw-version.py 更新）'
                  % (current, want))
            return 1
        print('SW 版本校验通过（%s）' % want)
        return 0

    if current != want:
        out = re.sub(r"(var\s+VERSION\s*=\s*')[^']*(')",
                     lambda mm: mm.group(1) + want + mm.group(2), src, count=1)
        with io.open(SW, 'w', encoding='utf-8', newline='') as fh:
            fh.write(out)
        print('SW 版本已更新：%s → %s' % (current, want))
    else:
        print('SW 版本已是最新（%s）' % want)
    return 0


if __name__ == '__main__':
    sys.exit(main())
