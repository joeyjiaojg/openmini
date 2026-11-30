#!/usr/bin/env python3
"""把本机 android/local.properties 里的签名信息同步为 GitHub Actions Secrets。

用途：换发布密钥后，回到存有原始 keystore 的机器执行本脚本，
CI 之后打出的包就和老版本签名一致，用户可以直接覆盖升级。

前置：
  - 本机装好 gh 并已登录有仓库写权限的账号（gh auth status）
  - android/local.properties 里有 signing.storeFile / storePassword / keyAlias / keyPassword
  - storeFile 相对路径按 build.gradle 的写法：相对 android/ 目录，例如
    signing.storeFile=app/keystore/release.jks
"""
import base64
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROPS = os.path.join(ROOT, "android", "local.properties")
REPO = os.environ.get("OM_REPO", "joeyjiaojg/openmini")


def read_props():
    values = {}
    with open(PROPS, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            values[k.strip()] = v.strip()
    return values


def main():
    p = read_props()
    required = [
        "signing.storeFile", "signing.storePassword",
        "signing.keyAlias", "signing.keyPassword",
    ]
    missing = [k for k in required if not p.get(k)]
    if missing:
        raise SystemExit("android/local.properties 缺少：" + ", ".join(missing))

    ks = p["signing.storeFile"]
    ks_path = ks if os.path.isabs(ks) else os.path.join(ROOT, "android", ks)
    if not os.path.isfile(ks_path):
        raise SystemExit("找不到 keystore：" + ks_path)
    b64 = base64.b64encode(open(ks_path, "rb").read()).decode("ascii")

    values = {
        "ANDROID_KEYSTORE_BASE64": b64,
        "ANDROID_KEYSTORE_PASSWORD": p["signing.storePassword"],
        "ANDROID_KEY_ALIAS": p["signing.keyAlias"],
        "ANDROID_KEY_PASSWORD": p["signing.keyPassword"],
    }
    for name, val in values.items():
        r = subprocess.run(
            ["gh", "secret", "set", name, "--repo", REPO],
            cwd=ROOT, input=val, text=True,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if r.returncode != 0:
            raise SystemExit("gh secret set %s 失败：%s" % (name, r.stderr[-800:]))
        print("已更新 Secret:", name)

    # 打印证书指纹，方便确认是原始签名
    r = subprocess.run(
        ["keytool", "-list", "-v", "-keystore", ks_path,
         "-storepass", p["signing.storePassword"], "-alias", p["signing.keyAlias"]],
        capture_output=True, text=True)
    for line in r.stdout.splitlines():
        if "SHA256:" in line:
            print("证书 SHA-256:", line.split("SHA256:", 1)[1].strip())
            break
    print("完成。接下来 bump 版本号并推 tag 即可发布与旧版同签名的 APK。")


if __name__ == "__main__":
    main()
