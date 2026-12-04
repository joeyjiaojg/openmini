/*
 * sw.js — OpenMini PWA 的 Service Worker
 *
 * 两个职责：
 *  1) 缓存启动器外壳，让 PWA 首次之后完全离线可用
 *  2) 把 /a/<id>/<path> 的请求从 IndexedDB 里取出来返回（相当于 Android 的虚拟域名）
 *
 * 顺带兜底：应用里写死绝对路径（/style.css）时，用 Referer 判断属于哪个应用。
 */
'use strict';

var VERSION = 'v1.aebb1cd545f0';
var CACHE = 'om-pwa-' + VERSION;
var SCOPE = new URL(self.registration.scope);
var BASE = SCOPE.pathname; // 例如 /openmini/

var SHELL = [
  'index.html',
  'app.js',
  'zip.js',
  'scan.js',
  'vault.js',
  'om-i18n.js',
  'pako-inflate.js',
  'shim.js',
  'wx-compat.js',
  'style.css',
  'manifest.json',
  'icon-180.png',
  'icon-192.png',
  'icon-512.png'
];

var MIME = {
  html: 'text/html; charset=utf-8',
  htm: 'text/html; charset=utf-8',
  js: 'text/javascript; charset=utf-8',
  mjs: 'text/javascript; charset=utf-8',
  css: 'text/css; charset=utf-8',
  json: 'application/json; charset=utf-8',
  txt: 'text/plain; charset=utf-8',
  xml: 'application/xml; charset=utf-8',
  svg: 'image/svg+xml',
  png: 'image/png',
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  gif: 'image/gif',
  webp: 'image/webp',
  avif: 'image/avif',
  ico: 'image/x-icon',
  bmp: 'image/bmp',
  mp3: 'audio/mpeg',
  wav: 'audio/wav',
  ogg: 'audio/ogg',
  oga: 'audio/ogg',
  m4a: 'audio/mp4',
  aac: 'audio/aac',
  flac: 'audio/flac',
  mp4: 'video/mp4',
  webm: 'video/webm',
  ogv: 'video/ogg',
  woff: 'font/woff',
  woff2: 'font/woff2',
  ttf: 'font/ttf',
  otf: 'font/otf',
  wasm: 'application/wasm',
  pdf: 'application/pdf',
  zip: 'application/zip'
};

function mimeOf(path) {
  var i = path.lastIndexOf('.');
  if (i < 0) return 'application/octet-stream';
  var ext = path.slice(i + 1).toLowerCase();
  return MIME[ext] || 'application/octet-stream';
}

/* ---------------- IndexedDB ---------------- */

var dbPromise = null;

function db() {
  if (dbPromise) return dbPromise;
  dbPromise = new Promise(function (resolve, reject) {
    var req = indexedDB.open('openmini-pwa', 1);
    req.onupgradeneeded = function () {
      var d = req.result;
      if (!d.objectStoreNames.contains('apps')) d.createObjectStore('apps', { keyPath: 'id' });
      if (!d.objectStoreNames.contains('files')) d.createObjectStore('files', { keyPath: 'k' });
      if (!d.objectStoreNames.contains('storage')) d.createObjectStore('storage', { keyPath: 'id' });
      if (!d.objectStoreNames.contains('kv')) d.createObjectStore('kv', { keyPath: 'k' });
    };
    req.onsuccess = function () { resolve(req.result); };
    req.onerror = function () { reject(req.error); };
  });
  return dbPromise;
}

function idbGet(store, key) {
  return db().then(function (d) {
    return new Promise(function (resolve, reject) {
      var r = d.transaction(store, 'readonly').objectStore(store).get(key);
      r.onsuccess = function () { resolve(r.result); };
      r.onerror = function () { reject(r.error); };
    });
  });
}

function idbAll(store) {
  return db().then(function (d) {
    return new Promise(function (resolve, reject) {
      var r = d.transaction(store, 'readonly').objectStore(store).getAll();
      r.onsuccess = function () { resolve(r.result || []); };
      r.onerror = function () { reject(r.error); };
    });
  });
}

/* ---------------- 安装 / 激活 ---------------- */

self.addEventListener('install', function (event) {
  event.waitUntil(
    caches.open(CACHE).then(function (cache) {
      return Promise.all(SHELL.map(function (p) {
        var url = new URL(p, SCOPE).href;
        return fetch(url, { cache: 'reload' })
          .then(function (res) { if (res.ok) return cache.put(url, res); })
          .catch(function () { /* 单个失败不影响整体 */ });
      }));
    }).then(function () { return self.skipWaiting(); })
  );
});

self.addEventListener('activate', function (event) {
  event.waitUntil(
    caches.keys().then(function (keys) {
      return Promise.all(keys.map(function (k) {
        if (k.indexOf('om-pwa-') === 0 && k !== CACHE) return caches.delete(k);
        return null;
      }));
    }).then(function () { return self.clients.claim(); })
  );
});

self.addEventListener('message', function (event) {
  if (event.data === 'skip-waiting') self.skipWaiting();
});

/* ---------------- 应用文件 ---------------- */

function injectShim(html, id) {
  var tag = '<script src="' + BASE + 'shim.js" data-om-id="' + id + '"></' + 'script>'
    + '<script src="' + BASE + 'wx-compat.js"></' + 'script>'
    + '<script src="' + BASE + 'om-i18n.js"></' + 'script>';
  var head = html.search(/<head[^>]*>/i);
  if (head >= 0) {
    var end = html.indexOf('>', head) + 1;
    return html.slice(0, end) + tag + html.slice(end);
  }
  var htmlTag = html.search(/<html[^>]*>/i);
  if (htmlTag >= 0) {
    var e2 = html.indexOf('>', htmlTag) + 1;
    return html.slice(0, e2) + tag + html.slice(e2);
  }
  return tag + html;
}

function isHtml(path) {
  return /\.html?$/i.test(path);
}

function serveApp(id, rawPath) {
  var path = rawPath || '';
  try { path = decodeURIComponent(path); } catch (e) { /* 保留原样 */ }
  path = path.replace(/^\/+/, '');
  if (path === '') path = 'index.html';
  if (/\/$/.test(path)) path += 'index.html';

  // 私有市场赋能配置：和 Android 的 PART_VAULT 一样，只下发给这个应用自己
  if (path === '__om__/vault.json') {
    return idbGet('kv', 'vault_cfg').then(function (rec) {
      var cfg = (rec && rec.v && rec.v[id]) ? rec.v[id] : null;
      var body = cfg
        ? { ok: true, app: id, cfg: cfg }
        : { ok: false, msg: 'no-config' };
      return new Response(JSON.stringify(body), {
        headers: { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' }
      });
    });
  }

  return idbGet('files', id + '\n' + path).then(function (rec) {
    if (rec) return rec;
    // 目录请求回落到 manifest 的 entry
    if (path === 'index.html') {
      return idbGet('apps', id).then(function (meta) {
        if (meta && meta.entry && meta.entry !== 'index.html') {
          return idbGet('files', id + '\n' + meta.entry);
        }
        return null;
      });
    }
    return null;
  }).then(function (rec) {
    if (!rec || !rec.blob) {
      return new Response('404 · ' + path, {
        status: 404,
        headers: { 'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control': 'no-store' }
      });
    }
    var type = rec.type || mimeOf(path);
    if (isHtml(path) || type.indexOf('text/html') === 0) {
      return rec.blob.text().then(function (html) {
        return new Response(injectShim(html, id), {
          headers: { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' }
        });
      });
    }
    return new Response(rec.blob, {
      headers: { 'Content-Type': type, 'Cache-Control': 'no-store' }
    });
  }).catch(function () {
    return new Response('500 · 读取应用文件失败', {
      status: 500,
      headers: { 'Content-Type': 'text/plain; charset=utf-8' }
    });
  });
}

/* ---------------- 外壳 ---------------- */

function serveShell(request, rel) {
  var url = new URL(request.url);
  var isNav = request.mode === 'navigate';
  var key = new URL(isNav ? 'index.html' : rel, SCOPE).href;

  return caches.open(CACHE).then(function (cache) {
    return cache.match(key, { ignoreSearch: true }).then(function (hit) {
      // 网络优先更新（后台静默写入缓存），命中缓存时立刻返回 → 秒开 + 自动升级
      var net = fetch(request).then(function (res) {
        if (res && res.ok && url.origin === SCOPE.origin) {
          cache.put(key, res.clone()).catch(function () {});
        }
        return res;
      });
      if (hit) {
        net.catch(function () {});
        return hit;
      }
      return net.catch(function () {
        return cache.match(new URL('index.html', SCOPE).href).then(function (shell) {
          return shell || new Response('离线，且没有缓存外壳', { status: 503 });
        });
      });
    });
  });
}

/* ---------------- 路由 ---------------- */

self.addEventListener('fetch', function (event) {
  var request = event.request;
  if (request.method !== 'GET') return;

  var url;
  try { url = new URL(request.url); } catch (e) { return; }
  if (url.origin !== SCOPE.origin) return; // 跨域交给浏览器
  if (url.pathname.indexOf(BASE) !== 0) return;

  var rel = url.pathname.slice(BASE.length);

  var m = rel.match(/^a\/([a-z0-9][a-z0-9_-]{0,39})\/(.*)$/);
  if (m) {
    event.respondWith(serveApp(m[1], m[2]));
    return;
  }

  // 兜底：应用里写了绝对路径 /foo.js，用 Referer 找回所属应用
  if (request.referrer) {
    try {
      var ref = new URL(request.referrer);
      if (ref.origin === SCOPE.origin) {
        var rm = ref.pathname.slice(BASE.length).match(/^a\/([a-z0-9][a-z0-9_-]{0,39})\//);
        if (rm) {
          var target = url.pathname.slice(BASE.length);
          if (SHELL.indexOf(target) < 0) {
            event.respondWith(
              idbGet('files', rm[1] + '\n' + target).then(function (rec) {
                if (rec) {
                  return new Response(rec.blob, {
                    headers: { 'Content-Type': rec.type || mimeOf(target), 'Cache-Control': 'no-store' }
                  });
                }
                return fetch(request);
              })
            );
            return;
          }
        }
      }
    } catch (e) { /* ignore */ }
  }

  event.respondWith(serveShell(request, rel));
});
