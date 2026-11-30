# 小盒子 · Web 版（openmini-pwa）

Android 宿主的浏览器版：**同一套 zip 应用包**，装进浏览器，iPhone / iPad / Mac / Windows / Android 都能用。
纯静态、零后端、零费用，放 GitHub Pages 就行。

| 能力 | Android APK | Web 版 |
|---|---|---|
| 装 H5 zip 包 | ✅ | ✅ |
| 应用市场 | ✅ | ✅（同一个 `openmini-market`） |
| 存档隔离 | 虚拟域名 | IndexedDB + 注入 shim |
| 升级不丢档 | ✅ | ✅ |
| 离线运行 | ✅ | ✅（Service Worker 缓存外壳，包在 IndexedDB） |
| 局域网传包 | ✅ | ❌（浏览器开不了 socket） |
| 添加到桌面 | 系统桌面 | PWA（iOS 主屏幕 / 桌面程序坞） |
| 需要审核 / 签名 | 需要 | 不需要 |
| 费用 | 0 | 0 |

---

## 部署到 GitHub Pages

仓库里已经带好工作流 `.github/workflows/pages.yml`，把 `openmini-pwa/` 整个目录发布出去。

1. 推到 `main` 分支
2. 仓库 **Settings → Pages → Build and deployment → Source** 选 **GitHub Actions**
3. 等 Actions 跑完，地址是：

```
https://joeyjiaojg.github.io/openmini/
```

> 如果改成「Deploy from a branch」，只能选仓库根目录或 `/docs`，`openmini-pwa/` 用不了。
> 想要根域名（`https://joeyjiaojg.github.io/`），把仓库改名成 `joeyjiaojg.github.io` 即可。

### 自定义域名（可选）

仓库 Settings → Pages → Custom domain 填域名，或在 `openmini-pwa/CNAME` 里写一行域名。
国内访问 `*.github.io` 时通时不通，绑定自己的域名会稳一些。

---

## 本地跑

```bash
cd openmini-pwa
python -m http.server 8080
# 打开 http://localhost:8080/
```

`localhost` 是安全上下文，Service Worker、离线、PWA 安装都能测。
**不要用 `file://` 打开** —— 那样 Service Worker 不可用，装不了应用。

---

## 怎么装应用

| 方式 | 操作 |
|---|---|
| 应用市场 | 「应用市场」→ 点「安装」 |
| 本地 zip | 「已装应用」→「＋ 装一个应用」→ 选文件 |
| 粘贴链接 | 同上 →「粘贴链接」→ 粘 zip 直链（GitHub 链接自动走 `gh-proxy`） |
| 拖拽 | 电脑上把 zip 直接拖进页面 |
| 深链 | `?install=<zip 地址>` 打开即装 |

> 部署时 Actions 会把市场 release 里的 zip 一并下载到站点的 `packages/` 目录，安装走**同源下载**，不需要 CORS、不依赖第三方代理。市场列表本身仍走多代理并发获取；release 接口不可达时用 `catalog.json` 兜底，全部断网时显示上次缓存的市场。同源包缺失时才会回退到代理直链，最后还能用「本地文件」手动装。

装完点图标运行。返回键 / `Esc` 回启动器；长按（桌面端 hover）卡片右上角 `×` 删除，存档一起清掉。

---

## 装到桌面 / 主屏幕

| 平台 | 操作 |
|---|---|
| **iPhone / iPad** | Safari → 分享 → **添加到主屏幕** |
| **macOS** | Safari：文件 → **添加到程序坞**；Chrome/Edge：地址栏右侧安装图标 |
| **Android** | Chrome：菜单 → **安装应用** / 添加到主屏幕 |
| **荣耀 / 华为自带浏览器** | 菜单（⋮ / 三横线）→ **添加到桌面**；没有该选项就装 Chrome |
| **Windows** | Chrome/Edge：地址栏右侧 **安装** 图标 |

页面右上角的「安装到桌面 / 添加到主屏幕」按钮在支持 `beforeinstallprompt` 的浏览器里会直接弹出系统安装框；在 Android（浏览器没有地址栏安装图标）、iOS 等不触发该事件的浏览器里，点它会弹出对应平台的手动安装步骤。

装完之后是一个独立窗口，断网也能打开已装的应用。

---

## 存档是怎么隔离的

Android 靠「每个应用一个虚拟域名」拿天然 origin 隔离；浏览器里造不出域名，所以：

1. 应用跑在 `sandbox` iframe 里，地址是 `./a/<id>/...`
2. Service Worker 拦截这个前缀，从 IndexedDB 取文件返回（相当于一个虚拟文件系统）
3. 返回 HTML 时在最前面注入 `shim.js`，把 `localStorage` / `sessionStorage` 换成按 `<id>` 分命名空间的内存对象
4. 写入防抖后落到 IndexedDB 的 `storage` 表；升级同 id 只换文件，不动这张表

所以 `xiangqi` 和 `mahjong` 的存档互不可见，重装 / 升级也不会丢。

---

## 兼容性

- **iOS / iPadOS**：Safari 16.4+（`DecompressionStream`）
- **macOS**：Safari 16.4+ / Chrome 103+ / Edge 103+
- **Android**：Chrome 103+ / Edge / 三星浏览器
- **Windows**：Chrome 103+ / Edge 103+

解压优先用原生 `DecompressionStream('deflate-raw')`，不支持时自动回退到内置的 `pako`（纯 JS），因此部分国产浏览器内核也能装包。

### 已知限制

- **没有局域网传包**：浏览器不能监听端口，用文件选择或拖拽代替。
- **依赖宿主桥的应用会降级**：比如「扫描宝」调的是 Android 原生相机 / PDF，Web 版只能跑到它自己的纯网页部分。
- **`indexedDB` 没有隔离**：`localStorage` 隔离了，但应用如果自己开 IndexedDB，会和宿主同源。市场里的应用目前都只用 `localStorage`。
- **包被视为可信**：和 Android 版一样，没有签名校验，只装自己来源的包。

---

## 目录

```
openmini-pwa/
├── index.html            启动器
├── app.js                安装 / 市场 / 运行 / PWA
├── zip.js                最小 ZIP 读取器（原生 DecompressionStream + pako 回退）
├── pako-inflate.js       pako 2.1.0（MIT AND Zlib）纯 JS inflate 回退
├── shim.js               注入到应用页面的存档隔离层
├── sw.js                 Service Worker：外壳缓存 + /a/<id>/ 虚拟文件系统
├── style.css
├── manifest.json
├── icon-*.png
└── .nojekyll
```

包格式和 `tools/make-pkg.py` 完全一致，不需要改任何东西：

```bash
python tools/make-pkg.py apps/demo          # → dist/demo-v1.0.0.zip
```

---

## 调试入口

控制台里有 `window.OM`：

```js
OM.apps()                       // 已装应用
OM.market()                     // 市场列表
OM.open('xiangqi')              // 打开应用
OM.store('xiangqi')             // 看这个应用的存档对象
OM.reloadMarket()
```
