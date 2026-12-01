#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
vault-publish.py — 私有市场「打包 + 发布 + 校验」一条龙。

固化的关键坑（来自长期实践）：
  1. pack 复用主密钥的前提：out 目录里必须同时有 meta.json 和 catalog.enc。
     否则 vault.py 会误判口令不符、生成新密钥，导致已解锁设备要重新输口令。
     本脚本自动从当前 out 目录拷贝这两个文件到暂存目录。
  2. pack 每次生成新 blob 名，旧 blob 可以留着不删（脚本只推送 catalog 引用的新 blob）。
  3. git push 到 GitHub HTTPS 常报 Empty reply/502，改用 gh api 上传 contents。
  4. 密文要同时推到两个远端仓（公开镜像 + 私有仓 vault/ 前缀）。

用法：
  python tools/vault-publish.py --updated 2026-12-01
  python tools/vault-publish.py --updated 2026-12-01 --no-push   # 只本地打包+校验
"""
from __future__ import print_function
import argparse
import base64
import io
import json
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VAULT_PY = os.path.join(ROOT, 'box', 'tools', 'vault.py')
# 若当前工作区没有 box/tools/vault.py，回退到已知的旧工作区副本
FALLBACK_VAULT_PY = 'D:/WorkBuddyData/WorkBuddy/2026-11-18-22-35-39/box/tools/vault.py'
CRED = 'D:/WorkBuddyData/openmini-secrets/vault-credentials.txt'
SRC = 'D:/WorkBuddyData/openmini-vault-src'
OUT = 'D:/WorkBuddyData/openmini-vault-out'
REMOTES = [
    ('joeyjiaojg/openmini-vault', ''),
    ('joeyjiaojg/openmini-market-private', 'vault/'),
]


def read_cred():
    acc = pw = None
    with io.open(CRED, encoding='utf-8') as fh:
        for line in fh:
            s = line.strip()
            if s.startswith('账号:'):
                acc = s.split(':', 1)[1].strip()
            elif s.startswith('口令:'):
                pw = s.split(':', 1)[1].strip()
    if not acc or not pw:
        raise SystemExit('凭据文件缺少账号/口令')
    return acc, pw


def vault_py():
    if os.path.isfile(VAULT_PY):
        return VAULT_PY
    if os.path.isfile(FALLBACK_VAULT_PY):
        return FALLBACK_VAULT_PY
    raise SystemExit('找不到 vault.py')


def run(args, input_data=None):
    r = subprocess.run(args, input=input_data, capture_output=True, text=True)
    return r


def pack(acc, pw, updated, tool):
    # 暂存目录：先塞 meta.json + catalog.enc 复用主密钥
    staging = OUT + '-publish'
    shutil.rmtree(staging, ignore_errors=True)
    os.makedirs(staging)
    for name in ('meta.json', 'catalog.enc'):
        src = os.path.join(OUT, name)
        if os.path.isfile(src):
            shutil.copyfile(src, os.path.join(staging, name))
        else:
            raise SystemExit('当前 out 目录缺少 ' + name + '，无法复用主密钥')
    r = run(['python', tool, 'pack', '--src', SRC, '--out', staging,
             '--account', acc, '--password', pw, '--updated', updated])
    if r.returncode:
        print(r.stdout)
        print(r.stderr[-1500:], file=sys.stderr)
        raise SystemExit('pack 失败')
    print('pack 完成')
    return staging


def referenced_blobs(staging):
    """解析 catalog 里引用的 blob 文件名"""
    acc, pw = read_cred()
    tool = vault_py()
    # 用 ls 输出拿到应用清单，再从 catalog 明文源文件推断 blob；
    # 更稳妥：直接列出 staging/apps 下本次 pack 生成的文件（只推这些）。
    files = ['meta.json', 'catalog.enc']
    apps_dir = os.path.join(staging, 'apps')
    for n in sorted(os.listdir(apps_dir)):
        if n.endswith('.enc'):
            files.append('apps/' + n)
    return files


def push(files, staging, message):
    for repo, prefix in REMOTES:
        for rel in files:
            path = prefix + rel
            with open(os.path.join(staging, rel.replace('/', os.sep)), 'rb') as fh:
                data = base64.b64encode(fh.read()).decode('ascii')
            sha = ''
            r = run(['gh', 'api', 'repos/%s/contents/%s' % (repo, path), '--jq', '.sha'])
            if r.returncode == 0 and r.stdout.strip():
                sha = r.stdout.strip()
            payload = {'message': message, 'content': data, 'branch': 'main'}
            if sha:
                payload['sha'] = sha
            q = run(['gh', 'api', 'repos/%s/contents/%s' % (repo, path), '-X', 'PUT', '--input', '-'],
                    input_data=json.dumps(payload))
            print('%s %s %s' % (repo, path, 'OK' if q.returncode == 0 else 'FAIL'))
            if q.returncode:
                print(q.stderr[-300:], file=sys.stderr)
                raise SystemExit('推送失败')


def verify(staging, acc, pw, tool):
    r = run(['python', tool, 'ls', '--dir', staging, '--account', acc, '--password', pw])
    if r.returncode:
        print(r.stderr[-800:], file=sys.stderr)
        raise SystemExit('解密校验失败')
    if 'music' not in r.stdout:
        print('警告：目录里没看到 music')
    print('解密校验通过')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--updated', required=True, help='更新日期，如 2026-12-01')
    ap.add_argument('--no-push', action='store_true')
    ap.add_argument('--message', default='私有市场更新')
    args = ap.parse_args()

    acc, pw = read_cred()
    tool = vault_py()
    staging = pack(acc, pw, args.updated, tool)
    verify(staging, acc, pw, tool)
    if not args.no_push:
        files = referenced_blobs(staging)
        push(files, staging, args.message)

    # 成功后替换本地 out 目录（保留旧副本）
    backup = OUT + '-backup-' + args.updated.replace('-', '')
    if os.path.isdir(OUT):
        shutil.rmtree(backup, ignore_errors=True)
        shutil.copytree(OUT, backup)
    shutil.rmtree(OUT, ignore_errors=True)
    shutil.move(staging, OUT)
    print('本地 out 已更新，旧副本：' + backup)
    return 0


if __name__ == '__main__':
    sys.exit(main())
