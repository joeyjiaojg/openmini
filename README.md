# OpenMini

**A 104 KB mini-app host for Android. Install the shell once, then drop in H5 apps as zip packages — no repackaging, no app-store review.**

English is the default. 中文版：[README.zh.md](README.zh.md)

> ⚠️ **Personal, non-commercial project — use at your own risk.** OpenMini is a WebView runtime and zip installer, **not** an app store. Packages in any market are **not reviewed or audited**; install only what you trust. No warranty, no liability. Read the [Disclaimer](DISCLAIMER.md) (中文: [免责声明](DISCLAIMER.zh.md)) before installing or sharing.

<p align="center">
  <img src="docs/shot-launcher.png" width="240" alt="Launcher">
  <img src="docs/shot-app.png" width="240" alt="App running">
</p>

---

## What problem it solves

Packaging a small app into its own WebView APK (the [android-apk-builder](https://github.com/joeyjiaojg/chess) route) means changing one line of game logic forces a full rebuild, reinstall, and re-send to friends.

OpenMini splits the **runtime** from the **content**:

- The APK holds only a launcher + WebView runtime (~60 KB) and a handful of Java classes, with zero third-party dependencies.
- Each app is a zip package (`manifest.json` + web assets), installed into the box and run independently.
- Each app runs on its own virtual origin `https://<id>.apps.local` — **different origin = isolated `localStorage` saves by design**.
- Upgrading replaces only the package directory; saves live in the WebView data area, so **upgrades never lose saves**.

Changing a game just means rebuilding a tens-of-KB zip and sending it out — the whole cycle takes seconds.

## How it works

```
┌─────────────────────────── APK (install once) ───────────────────────────┐
│  MainActivity                                                            │
│    WebView ── https://host.apps.local/  → assets/host/        (launcher)  │
│           └─ https://<id>.apps.local/*  → files/apps/<id>/    (app pkg)   │
│    shouldInterceptRequest routes by host prefix; no network, no AndroidX  │
│  AppStore    package list / install / upgrade / uninstall / seed builtins │
│  MiniServer  LAN HTTP server with raw-binary PUT upload                   │
└──────────────────────────────────────────────────────────────────────────┘
                                     ▲
                  zip package (manifest.json + index.html + assets)
                  three ways in: paste a link / pick a file / LAN drag & drop
```

There is really only one key idea: **use virtual subdomains for origin isolation**. `WebViewAssetLoader` was not used because it maps a single host — that would make every app share one `localStorage`, so saves would overwrite each other. Splitting on `host` inside `shouldInterceptRequest` takes about 40 lines.

Two things come along for free: pages are a `https://` secure context, so WebAudio / clipboard work directly; and you no longer have to inline JS into HTML like in the `file://` days (where errors were always just `Script error. @:0`) — stack traces now have real line numbers.

## Download / usage

Grab `OpenMini-v1.1.0.apk` from [Releases](https://github.com/joeyjiaojg/openmini/releases) and install it (minSdk 21 / Android 5.0+). On first launch **"Chu-Han Xiangqi" is already installed** (human vs AI, AI-vs-AI spectating, three difficulty levels) so it is playable immediately.

**Desktop users:** the same release page has `OpenMini-Windows-v1.1.0-portable.zip` (Windows) and `OpenMini-Linux-v1.0.0-x64.tar.gz` (Debian/Ubuntu — unpack and run `install-desktop.sh`, then double-click to launch). No install, no registry writes, **no apps preinstalled** — tap one in the market to install. Desktop data lives under `~/.openmini/` (`C:\Users\<you>\.openmini\` on Windows); older `data/` folders migrate automatically. To move everything to a USB stick, create an empty `portable.txt` next to the exe. See [windows/README.md](windows/README.md).

Install a new app:

| Method | How | Best for |
|---|---|---|
| **Paste link** | Bottom-right "＋ Add an app" → Link tab → paste a zip URL | Drop the zip on GitHub Release / cloud storage; friends paste the link |
| **Pick file** | Same → File tab → pick the zip in the system file picker | Zip received in WeChat/QQ; after one install you can also "Open with OpenMini" by tapping a zip |
| **LAN** | Same → LAN tab → open the full address shown (with a 6-digit PIN) in a desktop browser and drag a zip in | Fastest for development; auto-closes after 5 minutes idle to stop neighbours |

Long-press an app card to delete it (its saves go too, since they live under that origin).

## Web version (browser / iPhone / Mac / Windows)

The same zip packages run without the APK: **<https://joeyjiaojg.github.io/openmini/>**

- Pure static, zero backend, zero cost, hosted on GitHub Pages ([`openmini-pwa/`](openmini-pwa/))
- Works in iPhone/iPad, macOS, Android and Windows browsers; "Add to Home Screen / Dock" to use it as a standalone app
- The market reads the same `openmini-market`; tap to install. Local zip picking, link pasting and desktop drag-and-drop also work
- Browsers cannot create `<id>.apps.local`, so a **Service Worker + IndexedDB** stands in for the virtual filesystem and an injected `shim.js` namespaces `localStorage` per app id — saves stay isolated and upgrades still keep them
- Fully offline after the first visit

Details, compatibility and known limits: [openmini-pwa/README.md](openmini-pwa/README.md).

## Private market (authorised apps)

Since v1.6.0 the launcher has a **Private market** tab. The public market only holds apps with no third-party endpoints; apps that need external audio sources / APIs go in the private market:

- The repo `openmini-market-private` (private) holds ciphertext only: `meta.json` (salt / iterations), `catalog.enc`, `apps/*.enc`
- Enter account + password in OpenMini → derive a key on-device (PBKDF2-HMAC-SHA256) → decrypt the catalogue → decrypt and verify sha256 at install time
- An installed app can only read **its own** config from `https://<id>.apps.local/__om__/vault.json`; when the host is locked that request returns 403 and the app falls back to local-only mode
- Packages contain no endpoint addresses or ranking data — the package alone is not a usable "tool"
- The encrypted vault is "one master key + one key envelope per account": `vault.py adduser / passwd / deluser` adds, changes or revokes accounts by editing only `meta.json` (v1.6.1+), no package re-upload

Details, threat model and maintenance: [docs/PRIVATE-MARKET.md](docs/PRIVATE-MARKET.md).

## Package format

A zip with `manifest.json` + entry + assets at the root:

```json
{
  "id": "demo",
  "name": "Marble Screensaver",
  "version": "1.0.0",
  "versionCode": 1,
  "icon": "icon.png",
  "entry": "index.html"
}
```

| Field | Meaning |
|---|---|
| `id` | Required. Lowercase letters/digits/`-`/`_`, ≤40 chars. Sets the virtual origin and save namespace — **changing the id = new app = new saves** |
| `name` | Display name |
| `version` / `versionCode` | Display-only version; reinstalling the same id always overwrites |
| `icon` | Optional, package-relative path, PNG/JPG/WebP |
| `entry` | Defaults to `index.html` |

Full rules in [docs/PACKAGE-FORMAT.md](docs/PACKAGE-FORMAT.md): the zip may be flat at the root or have exactly one subdirectory (zipping a folder works); 40 MB per package; zip-slip checks during extraction.

Packaging:

```bash
python tools/make-pkg.py apps/demo                    # → dist/demo-v1.0.0.zip
python tools/make-pkg.py apps/demo --version 1.1.0 --version-code 2
python tools/make-pkg.py apps/xiangqi -o android/app/src/main/assets/apps/xiangqi.zip
```

Packages placed in `android/app/src/main/assets/apps/*.zip` are installed automatically on **first launch only** (seeded once; deleting them later does not bring them back). The repo ships `xiangqi.zip` (source in `apps/xiangqi/`), so a fresh box opens with Xiangqi ready.

## What runs inside a package? Can I install someone else's mini program?

**A package is an ordinary web page**: `index.html` + CSS + JS, rendered directly by the system WebView. No Node runtime, no build required, no single-file constraint.

Taking `apps/xiangqi/` as an example:

| File | What it is |
|---|---|
| `index.html` / `css/style.css` | Page skeleton and styles |
| `js/game.js` | Game loop, Canvas board rendering (ES5: `var` + `function`, for old WebViews) |
| `js/bundle.js` | Rules engine and AI. Originally CommonJS; at dev time `tools/build-web.js` wraps it in a ~20-line fake module system (`__define` / `__require`) into an IIFE on `window.XQ` |

Node is only used on the **dev machine** (to run `build-web.js` and turn engine sources into a browser bundle); the output is plain JS, so phones need no Node.

**WeChat mini-program source cannot be installed directly**: WXML / WXSS / `App()` / `Page()` / `wx.*` are private to the WeChat runtime; OpenMini provides only a browser environment.

| What you have | Can it go straight into the box? |
|---|---|
| H5 / ordinary web pages / Vite, React, Vue build output | ✅ Yes |
| WeChat mini-program source (WXML / WXSS / `wx.*`) | ❌ No |
| Taro / uni-app / kbone projects that can compile to H5 | ✅ Build H5 first, then package |
| Alipay, Baidu and other mini-program sources | ❌ Convert to H5 first |

Running someone else's mini-program source **as-is** would require a mini-program runtime (a commercial container like FinClip, or WeChat's official Donut/runtime); the size would jump from 104 KB to several MB, and licensing and compatibility are minefields — which is exactly what this project deliberately avoids.

## Build it yourself

Requires JDK 17 + Android SDK (platform 34 / build-tools 34).

```bash
cp android/local.properties.example android/local.properties   # fill sdk.dir and your keystore
cd android && ./gradlew assembleRelease
# output: android/app/build/outputs/apk/release/app-release.apk
```

Building without signing info works too — the output is unsigned (`app-release-unsigned.apk`) and cannot be installed.

### CI build + Release

Push a tag (e.g. `git tag v1.23.0 && git push origin v1.23.0`) or trigger **Build & Release APK** manually in Actions. The workflow builds and creates/updates the Release for that tag with `OpenMini-v<version>.apk` attached.

Signing material stays out of the repo. Add these under **Settings → Secrets and variables → Actions**:

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | base64 of the keystore file (`base64 -w0 your.keystore`) |
| `ANDROID_KEYSTORE_PASSWORD` | store password |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key password |

All four set = signed build; otherwise an unsigned build is produced with `-unsigned` in the filename, for verification only. The version defaults to `android/app/build.gradle`; a manual trigger can override `versionName` / `versionCode` and the release tag via inputs.

Regenerate the seeded app package (optional, only needed after editing `apps/`):

```bash
python tools/make-pkg.py apps/xiangqi -o android/app/src/main/assets/apps/xiangqi.zip
```

## Repository layout

```
android/                          Gradle project (com.openmini.host)
  app/src/main/java/com/openmini/host/
    MainActivity.java             WebView + virtual-origin interception + JS bridge + back stack
    AppStore.java                 package store: list / install / upgrade / uninstall / seed
    MiniServer.java               LAN HTTP server (ServerSocket, PUT upload)
  app/src/main/assets/host/       launcher page (index.html / style.css / host.js / lan.html)
  app/src/main/assets/apps/       seeded app packages (*.zip, installed on first launch)
apps/
  demo/                           example: marble screensaver (single-file canvas animation, ~3 KB)
  xiangqi/                        example: Chu-Han Xiangqi (engine + board UI)
windows/                          Windows / Linux portable desktop build (Electron host + scripts)
  src/paths.js                    data directory resolution and legacy migration (~/.openmini)
  build-portable.js               Windows zip packaging
  build-linux.py                  Linux tar.gz packaging (with .desktop)
tools/make-pkg.py                 directory → app package
docs/                             package format docs, screenshots
```

## Implementation notes / gotchas

- **Subdomain origin isolation**: `shouldInterceptRequest` first rejects `..` paths, then picks `assets/host/` or `files/apps/<id>/` by host prefix and returns a `WebResourceResponse` with `charset = null` for binary assets.
- **Atomic package install**: extract to `cache/stage` (canonicalPath checks against zip-slip) → validate manifest → rename the old dir to `.id.old` → rename stage into place → delete old; fall back to recursive copy if rename fails.
- **JS bridge**: JS→Java uses `@JavascriptInterface` returning a String synchronously; Java→JS can only use `evaluateJavascript`, so long operations run on a background thread and finish by injecting `window.BoxUI.onResult(json)` on the UI thread.
- **Back stack**: Back inside an app returns to the launcher; on the launcher, an open sheet/dialog closes first (Java tracks `overlayOpen` via `Box.setOverlay` from JS); the next Back double-taps to exit.
- **LAN server**: `ServerSocket` binds 0.0.0.0, tries 8 ports from 8089; the protocol is deliberately `PUT` + raw binary with `Content-Length`, avoiding multipart parsing; browser `XMLHttpRequest` gives upload progress for free.
- **Never name a JS global `history` / `location` / `top` / `name`**: assigning to a read-only `window` property in strict mode throws a TypeError and kills the script — the symptom is "every button is dead".
- In automation, the input method popping up changes web layout coordinates: press `keyevent 4` to dismiss the keyboard before `input tap`, or use `uiautomator dump` for real bounds (WebView elements appear in the dump too).

## Security model

Installed packages get **no host capabilities**: the JS bridge uses the `prompt()` channel and accepts calls only from the launcher origin; WebView navigation is confined to `*.apps.local` with external links handed to the system browser; the launcher renders every package string with `createElement` (name/icon are treated as plain text); zips get four checks (zip-slip, entry count, size, path whitelist); LAN uploads require a 6-digit PIN and auto-close after 5 minutes idle; `allowBackup=false` blocks adb/cloud backup.

Full threat model, defences and red-team notes: [docs/SECURITY.md](docs/SECURITY.md).

## Known limitations

- H5 packages only; mini-program source is not supported (see above).
- Uses the system WebView, so the compatibility floor is the device's WebView version; write ES5 for older phones.
- Apps do not share saves (by design) and have no cross-app communication.
- **No signature verification** — installed packages are trusted. Suitable for personal use and small-scale sharing only; do not treat it as an app store.

## Legal

- [Disclaimer](DISCLAIMER.md) (中文: [免责声明](DISCLAIMER.zh.md)) — personal, non-commercial, no warranty, no liability.
- [MIT License](LICENSE)
