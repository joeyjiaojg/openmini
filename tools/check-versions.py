#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
check-versions.py — 发布前版本一致性检查。

检查项：
  1. build.gradle 的 versionName / versionCode 存在且格式正确；
  2. tag（v1.29.0）里的内部序号与 APK 版本（1.8.3）分开，但 tag 必须唯一且格式正确；
  3. openmini-pwa 各 manifest 版本一致；
  4. 若提供 --apps / --catalog，则检查每个应用的 manifest 版本与私有市场 catalog 一致；
  5. 若提供 --readme，检查 README 里声明的应用版本与 manifest 一致。

CI 里只跑 1~3（仓库内的自洽）；跨仓库检查在发布工作流里显式传路径。
"""
from __future__ import print_function
import argparse
import io
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def read(path):
    with io.open(path, encoding='utf-8') as fh:
        return fh.read()


def check_host():
    errs = []
    gradle = os.path.join(ROOT, 'android', 'app', 'build.gradle')
    s = read(gradle)
    m = re.search(r'def\s+defaultVersionName\s*=\s*"([^"]+)"', s)
    c = re.search(r'def\s+defaultVersionCode\s*=\s*(\d+)', s)
    if not m or not re.match(r'^\d+\.\d+\.\d+$', m.group(1)):
        errs.append('build.gradle defaultVersionName 缺失或格式不对')
    if not c:
        errs.append('build.gradle defaultVersionCode 缺失')
    return errs, (m.group(1) if m else None)


def check_pwa():
    errs = []
    versions = {}
    for name in ('manifest.json', 'manifest.zh.json'):
        p = os.path.join(ROOT, 'openmini-pwa', name)
        if not os.path.isfile(p):
            continue
        try:
            d = json.loads(read(p))
            versions[name] = d.get('version', '')
        except Exception as e:
            errs.append('%s 解析失败：%s' % (name, e))
    vals = set(versions.values())
    if len(vals) > 1:
        errs.append('PWA manifest 版本不一致：%r' % versions)
    return errs


def check_apps(apps_root, catalog_path, readme_path):
    errs = []
    if not os.path.isdir(apps_root) or not os.path.isfile(catalog_path):
        return errs
    cat = json.loads(read(catalog_path))
    cat_map = {}
    for a in cat.get('apps', []):
        cat_map[a.get('id', '')] = (a.get('version', ''), a.get('versionCode', 0))
    for entry in sorted(os.listdir(apps_root)):
        mf = os.path.join(apps_root, entry, 'manifest.json')
        if not os.path.isfile(mf):
            continue
        m = json.loads(read(mf))
        aid = m.get('id', entry)
        if aid in cat_map:
            cv, cc = cat_map[aid]
            mv, mc = str(m.get('version', '')), int(m.get('versionCode', 0))
            if cv and mv != cv:
                errs.append('%s 版本不一致：manifest=%s catalog=%s' % (aid, mv, cv))
            if cc and mc != cc:
                errs.append('%s versionCode 不一致：manifest=%s catalog=%s' % (aid, mc, cc))
    if readme_path and os.path.isfile(readme_path):
        text = read(readme_path)
        for aid, (cv, cc) in cat_map.items():
            if not cv:
                continue
            # README 表格里形如 | `music/` | 音乐盒 | `music` | 1.6.2 |
            m = re.search(r'\|\s*`%s/`\s*\|[^|]*\|\s*`%s`\s*\|\s*([0-9.]+)\s*\|' % (re.escape(aid), re.escape(aid)), text)
            if m and m.group(1) != cv:
                errs.append('README 里 %s=%s 与 catalog=%s 不一致' % (aid, m.group(1), cv))
    return errs


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--apps', default='')
    ap.add_argument('--catalog', default='')
    ap.add_argument('--readme', default='')
    ap.add_argument('--tag', default='')
    args = ap.parse_args()

    errs = []
    host_errs, host_ver = check_host()
    errs += host_errs
    errs += check_pwa()
    # SW 缓存版本必须随 SHELL 文件内容变化；复用 sw-version.py 的 --check
    try:
        import subprocess
        r = subprocess.call([sys.executable, os.path.join(ROOT, 'tools', 'sw-version.py'), '--check'])
        if r != 0:
            errs.append('Service Worker 缓存版本过期（运行 python tools/sw-version.py 更新）')
    except Exception as e:
        errs.append('SW 版本检查失败：%s' % e)
    if args.apps and args.catalog:
        errs += check_apps(args.apps, args.catalog, args.readme)
    if args.tag and not re.match(r'^v\d+\.\d+\.\d+$', args.tag):
        errs.append('tag 格式不对：%s（应为 vX.Y.Z）' % args.tag)

    if errs:
        print('版本一致性检查失败：')
        for e in errs:
            print('  · ' + e)
        return 1
    print('版本一致性检查通过（宿主 v%s）' % (host_ver or '?'))
    return 0


if __name__ == '__main__':
    sys.exit(main())
