#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
i18n-build.py — 固化词典增量合并 + 三处运行时文件生成。

规则（来自长期实践，避免踩坑）：
  1. 以仓库里的 i18n-dict-merged.json 为基线，只做增量合并，不重排、不覆盖已有译文；
  2. 过滤单字键（长度 < 2 的键容易被运行时误伤）；
  3. 源词典（apps / pwa-java / core）里新出现的键才补进去，已存在的键保持基线译文；
  4. 生成 window.OM_I18N_DICT=<json>; 前缀 + i18n-runtime.js 运行时，
     同步写到三处：tools/om-i18n.js、Android assets、openmini-pwa。

用法：
  python tools/i18n-build.py            # 合并 + 生成
  python tools/i18n-build.py --check    # 只检查是否需要重生成（CI 用，有改动退出码 1）
"""
from __future__ import print_function
import io
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MERGED = os.path.join(HERE, 'i18n-dict-merged.json')
RUNTIME = os.path.join(HERE, 'i18n-runtime.js')
SOURCES = ['i18n-dict-apps.json', 'i18n-dict-pwa-java.json', 'i18n-dict-core.json']
TARGETS = [
    os.path.join(HERE, 'om-i18n.js'),
    os.path.join(ROOT, 'android', 'app', 'src', 'main', 'assets', 'host', 'om-i18n.js'),
    os.path.join(ROOT, 'openmini-pwa', 'om-i18n.js'),
]


def load(path, default=None):
    if not os.path.isfile(path):
        return default
    with io.open(path, encoding='utf-8') as fh:
        return json.load(fh)


def build():
    base = load(MERGED, {}) or {}
    added = []
    for name in SOURCES:
        src = load(os.path.join(HERE, name), {}) or {}
        for key, val in src.items():
            if len(key) < 2:          # 过滤单字键
                continue
            if key not in base:        # 不覆盖已有译文，只补新键
                base[key] = val
                added.append(key)
    return base, added


def render(merged):
    compact = json.dumps(merged, ensure_ascii=False, separators=(',', ':'))
    with io.open(RUNTIME, encoding='utf-8') as fh:
        runtime = fh.read()
    return 'window.OM_I18N_DICT=' + compact + ';\n' + runtime


def write_all(content):
    for target in TARGETS:
        d = os.path.dirname(target)
        if d and not os.path.isdir(d):
            os.makedirs(d)
        with io.open(target, 'w', encoding='utf-8', newline='\n') as fh:
            fh.write(content)


def main():
    merged, added = build()
    content = render(merged)
    check = '--check' in sys.argv
    if check:
        dirty = []
        with io.open(MERGED, encoding='utf-8') as fh:
            cur = json.load(fh)
        if cur != merged:
            dirty.append('i18n-dict-merged.json')
        for target in TARGETS:
            if not os.path.isfile(target) or io.open(target, encoding='utf-8').read() != content:
                dirty.append(os.path.relpath(target, ROOT))
        if dirty:
            print('i18n 需要先运行 python tools/i18n-build.py：' + ', '.join(dirty))
            return 1
        print('i18n 已是最新')
        return 0
    with io.open(MERGED, 'w', encoding='utf-8', newline='\n') as fh:
        json.dump(merged, fh, ensure_ascii=False, indent=2)
        fh.write('\n')
    write_all(content)
    print('合并完成：%d 条，新增 %d 条' % (len(merged), len(added)))
    if added:
        print('新增键：' + '、'.join(added[:20]) + ('…' if len(added) > 20 else ''))
    return 0


if __name__ == '__main__':
    sys.exit(main())
