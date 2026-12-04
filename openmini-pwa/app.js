/*
 * app.js — OpenMini PWA 启动器
 *
 * 和 Android 宿主同一套应用包格式（manifest.json + 入口 + 资源），
 * 只是把「虚拟域名 + 文件系统」换成了「Service Worker + IndexedDB」。
 */
(function () {
  'use strict';

  var BASE = new URL('./', location.href).href;
  var DB_NAME = 'openmini-pwa';
  var DB_VER = 1;

  var MARKET_REPO = 'joeyjiaojg/openmini-market';
  var MARKET_CATALOG_PATH = 'https://raw.githubusercontent.com/' + MARKET_REPO + '/main/catalog.json';
  var MARKET_RELEASE_PATH = 'https://api.github.com/repos/' + MARKET_REPO + '/releases/latest';
  // GitHub Release 资产的下载响应没有 CORS 头，浏览器里只能走代理。
  // 单一代理挂掉就全装不了，所以准备一组候选源按顺序尝试。
  var GH_PROXIES = [
    'https://gh-proxy.org/',
    'https://gh-proxy.com/',
    'https://ghfast.top/',
    'https://ghproxy.net/',
    'https://ghproxy.cc/'
  ];
  var GH_PROXY = GH_PROXIES[0];

  // 同一个资源依次尝试「各代理 → 直连」，避免只挂在一根代理上。
  function marketUrls(path) {
    return GH_PROXIES.map(function (p) { return p + path; }).concat([path]);
  }

  var MIME = {
    html: 'text/html; charset=utf-8', htm: 'text/html; charset=utf-8',
    js: 'text/javascript; charset=utf-8', mjs: 'text/javascript; charset=utf-8',
    css: 'text/css; charset=utf-8', json: 'application/json; charset=utf-8',
    txt: 'text/plain; charset=utf-8', xml: 'application/xml; charset=utf-8',
    svg: 'image/svg+xml', png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg',
    gif: 'image/gif', webp: 'image/webp', avif: 'image/avif', ico: 'image/x-icon',
    bmp: 'image/bmp', mp3: 'audio/mpeg', wav: 'audio/wav', ogg: 'audio/ogg',
    oga: 'audio/ogg', m4a: 'audio/mp4', aac: 'audio/aac', flac: 'audio/flac',
    mp4: 'video/mp4', webm: 'video/webm', ogv: 'video/ogg', woff: 'font/woff',
    woff2: 'font/woff2', ttf: 'font/ttf', otf: 'font/otf', wasm: 'application/wasm',
    pdf: 'application/pdf', zip: 'application/zip'
  };

  function mimeOf(path) {
    var i = String(path).lastIndexOf('.');
    if (i < 0) return 'application/octet-stream';
    return MIME[String(path).slice(i + 1).toLowerCase()] || 'application/octet-stream';
  }

  /** 计算 ArrayBuffer 的 sha256（市场清单下发校验值时用） */
  function sha256Hex(buffer) {
    if (!window.crypto || !crypto.subtle) return Promise.resolve('');
    return crypto.subtle.digest('SHA-256', buffer).then(function (d) {
      var v = new Uint8Array(d), s = '';
      for (var i = 0; i < v.length; i++) s += ('0' + v[i].toString(16)).slice(-2);
      return s;
    }).catch(function () { return ''; });
  }

  /* ---------------- 小工具 ---------------- */

  function $(sel) { return document.querySelector(sel); }
  function el(tag, cls, text) {
    var n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text != null) n.textContent = text;
    return n;
  }
  function fmtSize(n) {
    n = Number(n) || 0;
    if (n >= 1048576) return (n / 1048576).toFixed(1) + ' MB';
    if (n >= 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  }
  function isPortrait() { return window.innerHeight >= window.innerWidth; }
  function isIOS() {
    return /iPad|iPhone|iPod/.test(navigator.userAgent) ||
      (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  }
  function isAndroid() { return /Android/.test(navigator.userAgent); }
  function isStandalone() {
    return (window.matchMedia && window.matchMedia('(display-mode: standalone)').matches) ||
      navigator.standalone === true;
  }

  /* ---------------- IndexedDB ---------------- */

  var DB = new Promise(function (resolve, reject) {
    var req = indexedDB.open(DB_NAME, DB_VER);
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

  function dbGet(store, key) {
    return DB.then(function (d) {
      return new Promise(function (resolve, reject) {
        var r = d.transaction(store, 'readonly').objectStore(store).get(key);
        r.onsuccess = function () { resolve(r.result); };
        r.onerror = function () { reject(r.error); };
      });
    });
  }

  function dbAll(store) {
    return DB.then(function (d) {
      return new Promise(function (resolve, reject) {
        var r = d.transaction(store, 'readonly').objectStore(store).getAll();
        r.onsuccess = function () { resolve(r.result || []); };
        r.onerror = function () { reject(r.error); };
      });
    });
  }

  function dbPut(store, val) {
    return DB.then(function (d) {
      return new Promise(function (resolve, reject) {
        var t = d.transaction(store, 'readwrite');
        t.objectStore(store).put(val);
        t.oncomplete = function () { resolve(val); };
        t.onerror = function () { reject(t.error); };
      });
    });
  }

  function dbDel(store, key) {
    return DB.then(function (d) {
      return new Promise(function (resolve, reject) {
        var t = d.transaction(store, 'readwrite');
        t.objectStore(store).delete(key);
        t.oncomplete = resolve;
        t.onerror = function () { reject(t.error); };
      });
    });
  }

  function dbDeleteFiles(appId) {
    return DB.then(function (d) {
      return new Promise(function (resolve, reject) {
        var t = d.transaction('files', 'readwrite');
        var store = t.objectStore('files');
        var range = IDBKeyRange.bound(appId + '\n', appId + '\n\uffff');
        var cur = store.openCursor(range);
        cur.onsuccess = function () {
          var c = cur.result;
          if (c) { c.delete(); c.continue(); }
        };
        t.oncomplete = resolve;
        t.onerror = function () { reject(t.error); };
      });
    });
  }

  /* ---------------- 存档：每个应用一份 ---------------- */

  var mem = {};
  var saveTimers = {};

  function loadStorage() {
    return dbAll('storage').then(function (rows) {
      rows.forEach(function (r) { mem[r.id] = r.data || {}; });
    });
  }

  function saveSoon(id) {
    if (saveTimers[id]) return;
    saveTimers[id] = setTimeout(function () {
      saveTimers[id] = null;
      dbPut('storage', { id: id, data: mem[id] || {} }).catch(function () {});
    }, 350);
  }

  // 注入到应用页面的 shim.js 会同步调用这两个方法
  /* 运行时外联日志：每个应用实际访问过的域名 */
  var netLog = {};
  var netPolicyMem = {};
  // 诊断日志（内存，不上报）：启动器自身的错误与应用抛错
  var diagLines = [];
  function logDiag(s) {
    diagLines.push(new Date().toISOString().slice(11, 19) + ' ' + s);
    if (diagLines.length > 200) diagLines.shift();
  }
  window.addEventListener('error', function (e) {
    logDiag('error: ' + (e.message || '?') + ' @ ' + (e.filename || '?') + ':' + (e.lineno || 0));
  });
  window.addEventListener('unhandledrejection', function (e) {
    logDiag('rejection: ' + (e.reason && e.reason.message ? e.reason.message : String(e.reason)));
  });
  function netLogAdd(id, host) {
    if (!id || !host) return;
    if (!netLog[id]) netLog[id] = [];
    if (netLog[id].length >= 80) return;
    if (netLog[id].indexOf(host) < 0) netLog[id].push(host);
  }
  window.__om = {
    version: '1.0.0',
    store: function (id) {
      if (!mem[id]) mem[id] = {};
      return mem[id];
    },
    save: function (id) { saveSoon(id); },
    netlog: function (id, host) { netLogAdd(id, host); },
    netlogGet: function (id) { return (netLog[id] || []).slice(); },
    // 外联策略：宿主侧同步读取（缓存于内存，配置时刷新）
    netpolicy: function (id) { return netPolicyMem[id] || { mode: 'allow', hosts: [] }; },
    setNetpolicy: function (id, pol) {
      netPolicyMem[id] = pol;
      return dbPut('kv', { k: 'netpolicy_' + id, v: pol });
    },
    diagnostics: function () {
      return { ok: true, version: 'web', sdk: 0, text: diagLines.join('\n') };
    },
    storage: function () {
      var out = { apps: [], appBytes: 0, musicCacheBytes: 0 };
      try {
        state.apps.forEach(function (a) {
          out.apps.push({ id: a.id, bytes: a.bytes || 0, files: a.files || 0 });
          out.appBytes += a.bytes || 0;
        });
      } catch (e) { }
      return out;
    }
  };

  /* ---------------- 状态 ---------------- */

  var state = {
    apps: [],
    market: [],
    marketLoaded: false,
    marketError: '',
    query: '',
    category: '',
    current: null,
    pushed: false,
    busy: false
  };
  var iconUrls = {};

  function appById(id) {
    for (var i = 0; i < state.apps.length; i++) {
      if (state.apps[i].id === id) return state.apps[i];
    }
    return null;
  }

  function iconNode(app, cls) {
    var box = el('div', 'icon ' + (cls || ''));
    if (app.iconBlob) {
      if (!iconUrls[app.id]) iconUrls[app.id] = URL.createObjectURL(app.iconBlob);
      var img = el('img');
      img.src = iconUrls[app.id];
      img.alt = '';
      box.appendChild(img);
    } else {
      box.classList.add('icon-text');
      box.textContent = (app.icon || app.name || '?').slice(0, 1);
      box.setAttribute('data-h', String(hash(app.id) % 6));
    }
    return box;
  }

  function hash(s) {
    var h = 0;
    for (var i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0;
    return Math.abs(h);
  }

  /* ---------------- 安装 ---------------- */

  var SKIP_LOW_KEY = 'om_skip_lowrisk_confirm';
  function skipLowRisk() { try { return localStorage.getItem(SKIP_LOW_KEY) === '1'; } catch (e) { return false; } }
  function setSkipLowRisk(v) { try { if (v) localStorage.setItem(SKIP_LOW_KEY, '1'); else localStorage.removeItem(SKIP_LOW_KEY); } catch (e) { } }
  function lvShort(level) { return level === 'high' ? '高' : (level === 'medium' ? '中' : '低'); }

  /**
   * 扫描结果确认：非可信来源一律先给用户看报告（与 Android 宿主一致）。
   * 中高风险必弹；低风险默认也弹一次，除非用户勾了「低风险不再提示」。
   */
  function askScan(scan, id, opts) {
    opts = opts || {};
    var level = (scan && scan.level) || 'low';
    if (!scan) return Promise.resolve(true);
    var trusted = !!scan.trusted;
    var need = !trusted && (level === 'high' || level === 'medium' ||
      (level === 'low' && !skipLowRisk()));
    if (!need) return Promise.resolve(true);
    // 弹出扫描确认框前先收起进度遮罩：.progress(z-index:50) 会盖住 .sheet(z-index:40)，
    // 且进度层拦截点击，导致用户看不到也点不到「确认安装」，安装假死在「正在解压…」。
    var progEl = $('#progress');
    if (progEl) progEl.hidden = true;
    return new Promise(function (resolve) {
      var zh = window.OM_LANG === 'zh';
      var sheet = $('#scanSheet');
      var lead = $('#scanLead');
      var list = $('#scanList');
      var hosts = $('#scanHosts');
      var lv = level === 'high' ? '高风险' : (level === 'medium' ? '需注意' : '低风险');
      lead.textContent = '';
      var b = document.createElement('b');
      b.textContent = lv;
      lead.appendChild(b);
      lead.appendChild(document.createTextNode(' · 评分 ' + (scan.score || 0) + '/100 · ' + (id || '')));

      // 信任分级 + 变更说明
      var extra = document.createElement('div');
      extra.className = 'scan-extra';
      if (scan.trust) {
        var tag = document.createElement('span');
        tag.className = 'trust-tag ' + (trusted ? 'ok' : 'warn');
        tag.textContent = trusted ? '来源可信' : '来源需谨慎';
        extra.appendChild(tag);
        var srcName = { builtin: '内置', vault: '私有市场', market: '公开市场', external: '外部/本地文件' }[scan.trust] || scan.trust;
        extra.appendChild(document.createTextNode(' · ' + srcName));
      }
      if (opts.changes && opts.changes.upgrade) {
        var c = opts.changes;
        var d = Number(c.deltaBytes) || 0;
        var ch = document.createElement('div');
        ch.className = 'scan-changes';
        ch.textContent = '本次更新：v' + (c.fromVersion || '?') + ' → v' + (c.toVersion || '?') +
          ' · 体积 ' + (d >= 0 ? '+' : '−') + Math.round(Math.abs(d) / 1024) + ' KB';
        extra.appendChild(ch);
      }
      lead.appendChild(extra);

      hosts.textContent = (scan.hosts && scan.hosts.length)
        ? '外联域名：' + scan.hosts.slice(0, 12).join('、') : '';

      // 能力清单：声明 + 检测
      var caps = scan.caps || {};
      var capWrap = document.createElement('div');
      capWrap.className = 'scan-caps';
      var declared = caps.declared || [], detected = caps.detected || [];
      if (declared.length || detected.length) {
        var h = document.createElement('div');
        h.className = 'scan-caps-h';
        h.textContent = '能力清单（声明 + 检测到）';
        capWrap.appendChild(h);
        var grid = document.createElement('div');
        grid.className = 'scan-caps-grid';
        var seen = {};
        function addCap(cap, isDeclared) {
          if (!cap.code || seen[cap.code]) return;
          seen[cap.code] = 1;
          var chip = document.createElement('span');
          chip.className = 'cap-chip ' + (cap.level || 'low') + (isDeclared ? ' declared' : '');
          var label = zh ? (cap.zh || cap.en) : (cap.en || cap.zh);
          var cnt = Number(cap.count) || 1;
          chip.textContent = (isDeclared ? '声明·' : '') + (label || cap.code) + (cnt > 1 ? ' ×' + cnt : '');
          grid.appendChild(chip);
        }
        declared.forEach(function (c) { addCap(c, true); });
        detected.forEach(function (c) { addCap(c, false); });
        capWrap.appendChild(grid);
      }
      list.textContent = '';
      list.appendChild(capWrap);

      var fs = scan.findings || [];
      if (!fs.length) {
        var none = document.createElement('div');
        none.className = 'scan-row';
        none.textContent = '未发现明显风险项。';
        list.appendChild(none);
      }
      for (var i = 0; i < fs.length && i < 40; i++) {
        var f = fs[i];
        var fLevel = f.level || level; // 每条用自己的等级
        var row = document.createElement('div');
        row.className = 'scan-row';
        var t = document.createElement('div');
        t.className = 'scan-row-t';
        var tag = document.createElement('b');
        tag.className = 'lv ' + fLevel;
        tag.textContent = '[' + lvShort(fLevel) + '] ';
        t.appendChild(tag);
        t.appendChild(document.createTextNode(zh ? (f.zh || f.en) : (f.en || f.zh)));
        var fc = Number(f.count) || 0;
        if (fc > 1) {
          var cnt = document.createElement('span');
          cnt.className = 'scan-count';
          cnt.textContent = ' ×' + fc;
          t.appendChild(cnt);
        }
        row.appendChild(t);
        list.appendChild(row);
      }

      // 低风险时显示「不再提示」开关
      var skipWrap = $('#scanSkipWrap');
      if (skipWrap) {
        skipWrap.hidden = !(level === 'low');
        if (level === 'low') $('#scanSkip').checked = skipLowRisk();
      }
      function done(ok) {
        if (ok && level === 'low' && $('#scanSkip') && $('#scanSkip').checked) setSkipLowRisk(true);
        sheet.hidden = true;
        document.body.classList.remove('sheet-open');
        $('#scanOk').onclick = null;
        $('#scanCancel').onclick = null;
        $('#scanClose').onclick = null;
        resolve(!!ok);
      }
      $('#scanOk').onclick = function () { done(true); };
      $('#scanCancel').onclick = function () { done(false); };
      $('#scanClose').onclick = function () { done(false); };
      sheet.hidden = false;
      document.body.classList.add('sheet-open');
    });
  }

  /**
   * 安装 zip 包。opts: { sha256, source, trust, trusted, changes }
   * sha256 非空时先核对整包，不一致直接拒绝；升级时先备份旧文件，失败自动回滚。
   */
  function installZipBuffer(buffer, label, opts) {
    opts = opts || {};
    var entries, meta, backup = null, backupMeta = null;
    return (opts.sha256 ? sha256Hex(buffer).then(function (got) {
      if (got && String(opts.sha256).toLowerCase() !== got) {
        throw new Error('校验失败：下载内容与清单不一致（sha256 不匹配），已拒绝安装');
      }
      return buffer;
    }) : Promise.resolve(buffer)).then(function (buf) {
    return OMZip.read(buf).then(function (list) {
      entries = list;
      var map = {};
      entries.forEach(function (e) { map[e.path] = e.bytes; });

      if (!map['manifest.json']) throw new Error('包里缺少 manifest.json');
      var man;
      try {
        man = JSON.parse(new TextDecoder('utf-8').decode(map['manifest.json']));
      } catch (e) {
        throw new Error('manifest.json 不是合法 JSON');
      }

      var id = String(man.id || '').toLowerCase();
      if (!/^[a-z0-9][a-z0-9_-]{0,39}$/.test(id)) throw new Error('manifest.id 不合法：' + man.id);
      if (id === 'host') throw new Error('id "host" 为启动器保留');

      var entry = String(man.entry || 'index.html').replace(/^\/+/, '');
      if (!map[entry]) throw new Error('入口文件不存在：' + entry);

      meta = {
        id: id,
        name: String(man.name || id),
        version: String(man.version || ''),
        versionCode: Number(man.versionCode || 0),
        entry: entry,
        orientation: man.orientation === 'landscape' ? 'landscape' : 'portrait',
        description: String(man.description || ''),
        icon: String(man.icon || ''),
        iconBlob: null,
        bytes: buffer.byteLength,
        files: entries.length,
        sha256: opts.sha256 || '',
        source: opts.source || label || '',
        installedAt: Date.now(),
        updatedAt: Date.now()
      };

      var iconPath = String(man.icon || '').replace(/^\/+/, '');
      if (iconPath && map[iconPath]) {
        meta.iconBlob = new Blob([map[iconPath]], { type: mimeOf(iconPath) });
      }

      // 升级变更说明（版本/体积）
      var changes = { upgrade: false };
      return dbGet('apps', id).then(function (oldMeta) {
        if (oldMeta) {
          changes = {
            upgrade: true,
            fromVersion: oldMeta.version || '',
            toVersion: meta.version || '',
            fromBytes: oldMeta.bytes || 0,
            toBytes: meta.bytes || 0,
            deltaBytes: (meta.bytes || 0) - (oldMeta.bytes || 0)
          };
        }
        // 安装前静态扫描：只读文本资源，不执行包内代码。
        var scan = window.OmScan ? window.OmScan.scan(entries, {
          trust: opts.trust || (opts.source ? 'market' : 'external'),
          trusted: !!opts.trusted,
          manifest: man
        }) : { level: 'low', findings: [], hosts: [], caps: {}, trust: 'external', trusted: false };
        meta.scan = scan;
        meta.changes = changes;
        return askScan(scan, id, { changes: changes });
      }).then(function (allowed) {
        if (!allowed) throw new Error('已取消安装（安全扫描）');
        // 备份旧文件用于失败回滚
        return dbAll('files').then(function (all) {
          backup = all.filter(function (f) { return f.id === id; });
          return dbGet('apps', id);
        }).then(function (oldMeta) {
          backupMeta = oldMeta || null;
          return dbDeleteFiles(id);
        }).then(function () {
          return entries.reduce(function (p, e) {
            return p.then(function () {
              return dbPut('files', {
                k: id + '\n' + e.path,
                id: id,
                path: e.path,
                type: mimeOf(e.path),
                blob: new Blob([e.bytes], { type: mimeOf(e.path) })
              });
            });
          }, Promise.resolve());
        });
      }).then(function () {
        return dbPut('apps', meta);
      }).then(function () {
        if (iconUrls[id]) { URL.revokeObjectURL(iconUrls[id]); delete iconUrls[id]; }
        return meta;
      }).catch(function (err) {
        // 失败回滚：恢复旧文件与旧 meta
        return dbDeleteFiles(id).then(function () {
          return (backup || []).reduce(function (p, f) {
            return p.then(function () { return dbPut('files', f); });
          }, Promise.resolve());
        }).then(function () {
          if (backupMeta) return dbPut('apps', backupMeta);
          return dbDel('apps', id);
        }).then(function () {
          throw err;
        }, function () { throw err; });
      });
    });
    });
  }

  function readFileAsArrayBuffer(file) {
    return new Promise(function (resolve, reject) {
      var fr = new FileReader();
      fr.onload = function () { resolve(fr.result); };
      fr.onerror = function () { reject(fr.error); };
      fr.readAsArrayBuffer(file);
    });
  }

  // 返回候选下载源（按顺序尝试）。同源打包目录优先，GitHub 链接走代理兜底。
  function normalizeUrl(url) {
    var u = String(url || '').trim();
    if (!/^https?:\/\//i.test(u)) {
      var local = new URL(u, BASE).href;
      if (u.indexOf('packages/') < 0) return [local];
      var file = u.split('/').pop();
      var remote = 'https://github.com/' + MARKET_REPO + '/releases/latest/download/' + encodeURIComponent(file);
      return [local].concat(GH_PROXIES.map(function (p) { return p + remote; })).concat([remote]);
    }
    if (/^https?:\/\/(www\.)?github\.com\//i.test(u)) {
      return GH_PROXIES.map(function (p) { return p + u; }).concat([u]);
    }
    if (/^https?:\/\/raw\.githubusercontent\.com\//i.test(u)) {
      return [u].concat(GH_PROXIES.map(function (p) { return p + u; }));
    }
    return [u];
  }

  function isZip(buf) {
    var b = new Uint8Array(buf, 0, Math.min(2, buf.byteLength));
    return b.length === 2 && b[0] === 0x50 && b[1] === 0x4b; // 'PK'
  }

  // 逐个源尝试下载，任一源失败（网络 / CORS / 超时 / 返回非 zip）就换下一个。
  function fetchZip(urls, onProgress) {
    var list = Array.isArray(urls) ? urls.slice() : [urls];
    var i = 0;
    var errs = [];
    function host(u) {
      try { return new URL(u).host; } catch (e) { return String(u).slice(0, 40); }
    }
    function readBody(res) {
      var total = Number(res.headers.get('content-length')) || 0;
      if (!res.body || !res.body.getReader) {
        return res.arrayBuffer().then(function (buf) {
          if (!isZip(buf)) throw new Error('返回的不是 zip 文件');
          return buf;
        });
      }
      var reader = res.body.getReader();
      var chunks = [];
      var got = 0;
      return (function pump() {
        return reader.read().then(function (r) {
          if (r.done) {
            var out = new Uint8Array(got);
            var off = 0;
            chunks.forEach(function (c) { out.set(c, off); off += c.length; });
            var buf = out.buffer;
            if (!isZip(buf)) throw new Error('返回的不是 zip 文件');
            return buf;
          }
          chunks.push(r.value);
          got += r.value.length;
          if (total && onProgress) onProgress(Math.min(1, got / total));
          return pump();
        });
      })();
    }
    function next() {
      if (i >= list.length) {
        console.error('[OpenMini] 各下载源失败详情：', errs);
        return Promise.reject(new Error('下载失败（已试 ' + errs.length + ' 个源，最后：' +
          (errs[errs.length - 1] || '未知错误') + '）'));
      }
      var u = list[i++];
      var ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
      var timer = ctrl ? setTimeout(function () { ctrl.abort(); }, 20000) : null;
      return fetch(u, {
        mode: 'cors', cache: 'no-store',
        signal: ctrl ? ctrl.signal : undefined
      }).then(function (res) {
        if (timer) clearTimeout(timer);
        if (!res.ok) throw new Error('HTTP ' + res.status);
        return readBody(res);
      }).catch(function (e) {
        if (timer) clearTimeout(timer);
        var why = e && e.name === 'AbortError' ? '超时' : (e && e.message ? e.message : String(e));
        errs.push(host(u) + '：' + why);
        return next();
      });
    }
    return next();
  }

  function installFromFile(file) {
    if (!file) return Promise.resolve();
    if (state.busy) return Promise.resolve();
    state.busy = true;
    showProgress('正在读取 ' + file.name + '…', 0.05);
    return readFileAsArrayBuffer(file)
      .then(function (buf) {
        setProgress('正在解压…', 0.45);
        return installZipBuffer(buf, file.name);
      })
      .then(function (meta) {
        setProgress('正在写入…', 0.9);
        return refreshApps().then(function () { return meta; });
      })
      .then(function (meta) {
        finishProgress();
        toast('已安装 ' + meta.name + ' v' + meta.version);
        closeSheet();
      })
      .catch(function (e) {
        finishProgress();
        toast('安装失败：' + (e && e.message ? e.message : e));
      })
      .then(function () { state.busy = false; });
  }

  function installFromUrl(url, opts) {
    if (state.busy) return Promise.resolve();
    opts = opts || {};
    var targets;
    try { targets = normalizeUrl(url); } catch (e) { toast(e.message); return Promise.resolve(); }
    state.busy = true;
    showProgress('正在下载…（共 ' + targets.length + ' 个源）', 0.02);
    return fetchZip(targets, function (r) { setProgress('正在下载… ' + Math.round(r * 100) + '%', r * 0.8); })
      .then(function (buf) {
        setProgress('正在解压…', 0.85);
        return installZipBuffer(buf, String(url), opts);
      })
      .then(function (meta) {
        return refreshApps().then(function () { return meta; });
      })
      .then(function (meta) {
        finishProgress();
        toast('已安装 ' + meta.name + ' v' + meta.version);
        closeSheet();
      })
      .catch(function (e) {
        finishProgress();
        var msg = e && e.message ? e.message : String(e);
        if (/下载失败/.test(msg)) msg += '；可改用「本地文件」装 zip';
        toast(msg);
      })
      .then(function () { state.busy = false; });
  }

  /* ---------------- 应用列表 ---------------- */

  function refreshApps() {
    return dbAll('apps').then(function (rows) {
      state.apps = rows || [];
      renderApps();
      if (state.marketLoaded) renderMarket(); // 让市场里的「安装 / 升级 / 已装」跟着变
    });
  }

  /* -------- 已装应用排序（拖动顺序持久化） -------- */
  var ORDER_KEY = 'om_app_order';
  function loadAppOrder() {
    try {
      var raw = JSON.parse(localStorage.getItem(ORDER_KEY) || '[]');
      return Array.isArray(raw) ? raw.filter(function (x) { return typeof x === 'string'; }) : [];
    } catch (e) { return []; }
  }
  function saveAppOrder(ids) {
    try { localStorage.setItem(ORDER_KEY, JSON.stringify(ids)); } catch (e) { }
  }
  function orderedApps() {
    var order = loadAppOrder();
    var rank = {};
    order.forEach(function (id, i) { rank[id] = i; });
    return state.apps.slice().sort(function (a, b) {
      var ai = rank[a.id], bi = rank[b.id];
      if (ai === undefined && bi === undefined) {
        return String(a.name).localeCompare(String(b.name), 'zh-CN');
      }
      if (ai === undefined) return 1;
      if (bi === undefined) return -1;
      return ai - bi;
    });
  }

  // 长按进入编辑态 → 按住拖动重排；编辑态下点 × 删除，点卡片本身退出编辑态。
  var editMode = false;
  var pressTimer = null;
  var pressCard = null;
  var pressPoint = null;
  var dragCard = null;
  var dragged = false;
  var suppressClick = false;

  function setEditMode(on) {
    editMode = !!on;
    var grid = $('#grid');
    if (grid) grid.classList.toggle('editing', editMode);
  }

  function isEditIntent(x, y) {
    if (!pressPoint) return false;
    return Math.abs(x - pressPoint.x) < 12 && Math.abs(y - pressPoint.y) < 12;
  }

  function bindGridReorder(grid) {
    function pointOf(ev) {
      var t = ev.touches && ev.touches[0] ? ev.touches[0] : ev;
      return { x: t.clientX, y: t.clientY };
    }
    function cardAt(x, y) {
      var els = grid.querySelectorAll('.card');
      for (var i = 0; i < els.length; i++) {
        var r = els[i].getBoundingClientRect();
        if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) return els[i];
      }
      return null;
    }
    function clearPress() {
      if (pressTimer) { clearTimeout(pressTimer); pressTimer = null; }
      pressCard = null; pressPoint = null;
    }
    function beginDrag() {
      if (!pressCard) return;
      dragCard = pressCard;
      dragged = true;
      dragCard.classList.add('dragging');
      setEditMode(true);
      // 长按进入编辑态后，手指/鼠标松开会产生一次 click；
      // 若不抑制，下面的捕获 handler 会立刻退出编辑态，导致删除按钮一闪而过。
      suppressClick = true;
      if (navigator.vibrate) { try { navigator.vibrate(15); } catch (e) { } }
    }
    function onDown(ev) {
      if (ev.target.closest && ev.target.closest('button')) return;
      var card = ev.target.closest ? ev.target.closest('.card') : null;
      if (!card) return;
      clearPress();
      pressCard = card;
      pressPoint = pointOf(ev);
      if (editMode) { beginDrag(); return; }
      pressTimer = setTimeout(function () {
        pressTimer = null;
        beginDrag();
      }, 500);
    }
    function onMove(ev) {
      var p = pointOf(ev);
      if (pressCard && !dragCard && !isEditIntent(p.x, p.y)) clearPress();
      if (!dragCard) return;
      if (ev.cancelable) ev.preventDefault();
      var over = cardAt(p.x, p.y);
      var cards = Array.prototype.slice.call(grid.querySelectorAll('.card'));
      cards.forEach(function (c) { c.classList.remove('drop-target'); });
      if (over && over !== dragCard) {
        over.classList.add('drop-target');
        var a = cards.indexOf(dragCard), b = cards.indexOf(over);
        if (a >= 0 && b >= 0) {
          if (a < b) grid.insertBefore(dragCard, over.nextSibling);
          else grid.insertBefore(dragCard, over);
        }
      }
    }
    function onUp() {
      clearPress();
      if (!dragCard) return;
      dragCard.classList.remove('dragging');
      var cards = grid.querySelectorAll('.card');
      var ids = [];
      for (var i = 0; i < cards.length; i++) ids.push(cards[i].getAttribute('data-id'));
      saveAppOrder(ids);
      dragCard = null;
      toast('顺序已保存');
    }

    grid.addEventListener('touchstart', onDown, { passive: true });
    grid.addEventListener('touchmove', onMove, { passive: false });
    grid.addEventListener('touchend', onUp);
    grid.addEventListener('touchcancel', onUp);
    grid.addEventListener('mousedown', onDown);
    window.addEventListener('mousemove', onMove);
    window.addEventListener('mouseup', onUp);

    grid.addEventListener('click', function (ev) {
      if (ev.target.closest && ev.target.closest('button')) return;
      if (suppressClick) { suppressClick = false; ev.stopPropagation(); return; }
      if (dragged) { dragged = false; ev.stopPropagation(); return; }
      var card = ev.target.closest ? ev.target.closest('.card') : null;
      if (editMode) { ev.stopPropagation(); setEditMode(false); return; }
      if (!card) setEditMode(false);
    }, true);
    document.addEventListener('click', function (ev) {
      if (!editMode) return;
      if (ev.target.closest && ev.target.closest('#grid')) return;
      setEditMode(false);
    });
  }

  function renderApps() {
    var grid = $('#grid');
    grid.textContent = '';
    setEditMode(false);
    var empty = $('#empty');
    if (!state.apps.length) {
      empty.hidden = false;
      return;
    }
    empty.hidden = true;
    if (!grid.__reorderBound) { bindGridReorder(grid); grid.__reorderBound = true; }

    orderedApps().forEach(function (app) {
      var card = el('div', 'card');
      card.setAttribute('data-id', app.id);
      card.tabIndex = 0;
      card.setAttribute('role', 'button');
      card.setAttribute('aria-label', '打开 ' + app.name);
      card.appendChild(iconNode(app));
      card.appendChild(el('span', 'card-name', app.name));

      var del = el('button', 'card-del', '×');
      del.type = 'button';
      del.title = '删除 ' + app.name;
      del.setAttribute('aria-label', '删除 ' + app.name);
      del.addEventListener('click', function (ev) {
        ev.stopPropagation();
        confirmDelete(app);
      });
      card.appendChild(del);

      // 查看运行时外联域名
      var netBtn = el('button', 'card-net', '🌐');
      netBtn.type = 'button';
      netBtn.title = '外联记录';
      netBtn.setAttribute('aria-label', '查看 ' + app.name + ' 的外联记录');
      netBtn.addEventListener('click', function (ev) {
        ev.stopPropagation();
        var hosts = window.__om.netlogGet(app.id);
        var cur = window.__om.netpolicy(app.id) || { mode: 'allow', hosts: [] };
        var msg = '「' + app.name + '」外联策略\n\n当前：' +
          ({ allow: '允许所有', whitelist: '仅白名单', block: '禁止全部' }[cur.mode] || cur.mode) +
          '\n已观察域名：' + (hosts.length ? hosts.join('、') : '（暂无）') +
          '\n\n输入模式：allow / whitelist / block（取消=不改）';
        var mode = window.prompt(msg, cur.mode);
        if (mode === null) return;
        mode = String(mode).trim();
        if (mode !== 'allow' && mode !== 'whitelist' && mode !== 'block') {
          toast('无效模式'); return;
        }
        var list = cur.hosts || [];
        if (mode === 'whitelist') {
          var s = window.prompt('白名单域名，每行一个（支持 *.example.com）', list.join('\n'));
          if (s === null) return;
          list = s.split(/\r?\n/).map(function (x) { return x.trim(); }).filter(Boolean);
        }
        window.__om.setNetpolicy(app.id, { mode: mode, hosts: list });
        toast('外联策略已保存');
      });
      card.appendChild(netBtn);

      function open() { openApp(app); }
      card.addEventListener('click', open);
      card.addEventListener('keydown', function (ev) {
        if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); open(); }
      });

      grid.appendChild(card);
    });
  }

  function confirmDelete(app) {
    if (!window.confirm('删除「' + app.name + '」？\n存档也会一起清掉。')) return;
    dbDeleteFiles(app.id)
      .then(function () { return dbDel('apps', app.id); })
      .then(function () { return dbDel('storage', app.id); })
      .then(function () {
        delete mem[app.id];
        if (iconUrls[app.id]) { URL.revokeObjectURL(iconUrls[app.id]); delete iconUrls[app.id]; }
        return refreshApps();
      })
      .then(function () { toast('已删除 ' + app.name); })
      .catch(function (e) { toast('删除失败：' + e.message); });
  }

  /* ---------------- 打开应用 ---------------- */

  function openApp(app) {
    if (!app) return;
    state.current = app;
    $('#stage').hidden = false;
    document.body.classList.add('app-open');
    $('#appTitle').textContent = app.name;

    var wrap = $('#frameWrap');
    wrap.textContent = '';

    var frame = document.createElement('iframe');
    frame.className = 'app-frame';
    frame.setAttribute('sandbox',
      'allow-scripts allow-same-origin allow-forms allow-modals allow-popups allow-downloads allow-pointer-lock');
    frame.setAttribute('allow', 'autoplay; fullscreen; clipboard-read; clipboard-write; gamepad');
    frame.setAttribute('allowfullscreen', '');
    frame.src = BASE + 'a/' + app.id + '/' +
      String(app.entry).split('/').map(encodeURIComponent).join('/');
    wrap.appendChild(frame);
    applyOrientation();

    $('#stage').classList.add('loading');
    frame.addEventListener('load', function () {
      $('#stage').classList.remove('loading');
    });

    if (!state.pushed) {
      state.pushed = true;
      history.pushState({ omApp: app.id }, '');
    }
  }

  function closeApp(fromPop) {
    state.current = null;
    $('#stage').hidden = true;
    document.body.classList.remove('app-open');
    $('#frameWrap').textContent = '';
    if (!fromPop && state.pushed) {
      state.pushed = false;
      history.back();
    }
  }

  function isTouchDevice() {
    try {
      return ('ontouchstart' in window) || (navigator.maxTouchPoints || 0) > 0 ||
        (window.matchMedia && window.matchMedia('(pointer: coarse)').matches);
    } catch (e) { return false; }
  }
  // 旋转偏好按 app id 持久化：null 表示跟随默认（手机自动转、桌面不转），true/false 强制。
  function rotKey(id) { return 'om_rotate_' + id; }
  function getRotPref(id) {
    try {
      var v = window.localStorage.getItem(rotKey(id));
      return v === '1' ? true : (v === '0' ? false : null);
    } catch (e) { return null; }
  }
  function setRotPref(id, val) {
    try { window.localStorage.setItem(rotKey(id), val ? '1' : '0'); } catch (e) { }
  }
  function applyOrientation() {
    var app = state.current;
    var wrap = $('#frameWrap');
    if (!app || !wrap) return;
    var frame = wrap.querySelector('iframe');
    var btn = $('#appRotate');
    var landscape = app.orientation === 'landscape';
    if (btn) btn.hidden = !landscape;
    var pref = getRotPref(app.id);
    // 桌面浏览器不能转屏幕：默认保持正向，由用户按需手动旋转；
    // 触屏设备仍按竖屏自动旋转，保持原有手机体验。
    var rot = landscape && (pref === null ? (isTouchDevice() && isPortrait()) : pref);
    wrap.classList.toggle('rot', rot);
    if (btn) {
      var label = rot ? '转正' : '旋转';
      btn.textContent = rot ? '▢' : '⟳';
      btn.title = label;
      btn.setAttribute('aria-label', label);
    }
    if (!frame) return;
    if (rot) {
      frame.style.width = wrap.clientHeight + 'px';
      frame.style.height = wrap.clientWidth + 'px';
    } else {
      frame.style.width = '';
      frame.style.height = '';
    }
  }

  window.addEventListener('resize', applyOrientation);
  window.addEventListener('orientationchange', function () { setTimeout(applyOrientation, 120); });

  window.addEventListener('popstate', function () {
    if (state.current) {
      state.pushed = false;
      closeApp(true);
    }
  });

  document.addEventListener('keydown', function (ev) {
    if (ev.key === 'Escape' && state.current) closeApp();
  });

  /* ---------------- 应用市场 ---------------- */

  // 并行请求所有候选源，谁先成功用谁；避免逐个等待导致市场半天刷不出来。
  function fetchJSON(urls) {
    return new Promise(function (resolve, reject) {
      var left = urls.length;
      var settled = false;
      var ctrls = [];
      function done(data) {
        if (settled) return;
        settled = true;
        ctrls.forEach(function (c) { try { c.abort(); } catch (e) {} });
        resolve(data);
      }
      function fail() {
        if (settled) return;
        if (--left === 0) { settled = true; reject(new Error('网络不可用')); }
      }
      urls.forEach(function (u) {
        var ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
        if (ctrl) ctrls.push(ctrl);
        var timer = ctrl ? setTimeout(function () { ctrl.abort(); }, 10000) : null;
        fetch(u, {
          mode: 'cors', cache: 'no-store',
          signal: ctrl ? ctrl.signal : undefined
        }).then(function (res) {
          if (!res.ok) throw new Error('HTTP ' + res.status);
          return res.json();
        }).then(function (data) {
          if (timer) clearTimeout(timer);
          done(data);
        }).catch(function () {
          if (timer) clearTimeout(timer);
          fail();
        });
      });
    });
  }

  function loadMarket(force) {
    state.marketLoaded = false;
    state.marketError = '';
    state.marketCached = false;
    renderMarket();
    $('#refresh').classList.add('spin');

    var catalogP = fetchJSON(marketUrls(MARKET_CATALOG_PATH)).catch(function () { return null; });
    var releaseP = fetchJSON(marketUrls(MARKET_RELEASE_PATH)).catch(function () { return null; });

    return Promise.all([catalogP, releaseP]).then(function (out) {
      var catalog = out[0];
      var release = out[1];
      if (!catalog && !release) throw new Error('目录和版本接口都不可达');
      catalog = catalog || { apps: [] };
      release = release || { assets: [] };
      var meta = {};
      (catalog.apps || []).forEach(function (a) { meta[a.id] = a; });
      var assetsByName = {};
      (release.assets || []).forEach(function (a) { assetsByName[a.name] = a; });

      // 以 catalog 为准：版本和文件名都是它说了算，zip 从站点同源的 packages/ 拿。
      var byId = {};
      (catalog.apps || []).forEach(function (a) {
        var id = String(a.id || '').toLowerCase();
        var file = String(a.file || '');
        if (!id || !file) return;
        var asset = assetsByName[file];
        byId[id] = {
          id: id,
          name: String(a.name || id),
          desc: String(a.desc || ''),
          category: String(a.category || '其它'),
          icon: String(a.icon || ''),
          version: String(a.version || ''),
          versionCode: Number(a.versionCode || 0),
          size: asset ? (asset.size || 0) : 0,
          sha256: String(a.sha256 || ''),
          updated: String(a.updated || a.updatedAt || ''),
          url: './packages/' + file
        };
      });

      // catalog 没列到的 release 资产也补上
      (release.assets || []).forEach(function (a) {
        if (!/\.zip$/i.test(a.name || '')) return;
        var stem = a.name.replace(/\.zip$/i, '');
        var m = stem.match(/^(.*)-v([0-9][0-9A-Za-z.\-]*)$/);
        var id = (m ? m[1] : stem).toLowerCase();
        if (byId[id]) return;
        var info = meta[id] || {};
        byId[id] = {
          id: id,
          name: info.name || id,
          desc: info.desc || '',
          category: info.category || '其它',
          icon: info.icon || '',
          version: info.version || (m ? m[2] : ''),
          versionCode: Number(info.versionCode || 0),
          size: a.size || 0,
          url: './packages/' + a.name
        };
      });

      state.market = Object.keys(byId).map(function (k) { return byId[k]; });
      state.market.sort(function (a, b) {
        if (a.category !== b.category) return String(a.category).localeCompare(String(b.category), 'zh-CN');
        return String(a.name).localeCompare(String(b.name), 'zh-CN');
      });
      state.marketLoaded = true;
      renderMarket();
      dbPut('kv', { k: 'market', v: state.market }).catch(function () {});
    }).catch(function (e) {
      // 网络全挂时回退到上次成功抓取的市场列表，至少还能看到并安装应用
      return dbGet('kv', 'market').then(function (rec) {
        if (rec && rec.v && rec.v.length) {
          // 旧缓存里存的是代理直链，统一改回同源 packages/ 路径
          state.market = rec.v.map(function (a) {
            var item = {};
            Object.keys(a).forEach(function (k) { item[k] = a[k]; });
            var name = String(a.url || '').split('?')[0].split('/').pop();
            if (name) item.url = './packages/' + decodeURIComponent(name);
            return item;
          });
          state.marketCached = true;
        } else {
          state.marketError = e && e.message ? e.message : '网络错误';
        }
        state.marketLoaded = true;
        renderMarket();
      });
    }).then(function () {
      $('#refresh').classList.remove('spin');
    });
  }

  function marketCategories() {
    var seen = {};
    var out = [];
    state.market.forEach(function (a) {
      if (!seen[a.category]) { seen[a.category] = 1; out.push(a.category); }
    });
    return out;
  }

  function renderCats() {
    var box = $('#cats');
    box.textContent = '';
    var cats = marketCategories();
    if (cats.length < 2) return;
    [''].concat(cats).forEach(function (c) {
      var b = el('button', 'chip' + (state.category === c ? ' on' : ''), c || '全部');
      b.type = 'button';
      b.addEventListener('click', function () {
        state.category = c;
        renderMarket();
      });
      box.appendChild(b);
    });
  }

  function versionOf(app) { return Number(app.versionCode) || 0; }

  function renderMarket() {
    renderCats();
    var list = $('#marketList');
    list.textContent = '';
    var tip = $('#marketTip');

    if (!state.marketLoaded) {
      tip.hidden = false;
      tip.textContent = '正在获取最新应用…';
      return;
    }
    if (state.marketError) {
      tip.hidden = false;
      tip.textContent = '市场暂时不可用：' + state.marketError + '（点右上角 ↻ 重试，也可以直接装本地 zip）';
      return;
    }

    var q = state.query.trim().toLowerCase();
    var items = state.market.filter(function (a) {
      if (state.category && a.category !== state.category) return false;
      if (!q) return true;
      return (a.name + ' ' + a.desc + ' ' + a.id).toLowerCase().indexOf(q) >= 0;
    });

    if (!items.length) {
      tip.hidden = false;
      tip.textContent = '没有匹配的应用';
      return;
    }
    tip.hidden = true;
    if (state.marketCached) {
      tip.hidden = false;
      tip.textContent = '网络不可用，下面是上次缓存的市场（点右上角 ↻ 重试）';
    }

    items.forEach(function (item) {
      var row = el('div', 'row');
      row.appendChild(iconNode(item, 'row-icon'));

      var mid = el('div', 'row-mid');
      mid.appendChild(el('div', 'row-name', item.name));
      if (item.desc) mid.appendChild(el('div', 'row-desc', item.desc));
      var tags = el('div', 'row-tags');
      tags.appendChild(el('span', 'tag', item.category));
      if (item.version) tags.appendChild(el('span', 'tag', 'v' + item.version));
      if (item.size) tags.appendChild(el('span', 'tag', fmtSize(item.size)));
      if (item.changelog) tags.appendChild(el('span', 'tag', String(item.changelog).slice(0, 40)));
      mid.appendChild(tags);
      row.appendChild(mid);

      var installed = appById(item.id);
      var btn = el('button', 'row-btn');
      btn.type = 'button';
      if (!installed) {
        btn.textContent = '安装';
      } else if (versionOf(item) > versionOf(installed)) {
        btn.textContent = '升级';
        btn.classList.add('up');
      } else {
        btn.textContent = '已装';
        btn.classList.add('done');
        btn.disabled = true;
      }
      btn.addEventListener('click', function () {
        if (btn.disabled) return;
        installFromUrl(item.url, {
          sha256: item.sha256 || '',
          source: 'market:' + (item.id || ''),
          trust: 'market',
          trusted: false
        });
      });
      row.appendChild(btn);
      list.appendChild(row);
    });
  }

  /* ---------------- 界面：Tab / 抽屉 / 进度 / 提示 ---------------- */

  function setTab(name) {
    state.tab = name;
    document.querySelectorAll('.tab').forEach(function (t) {
      t.classList.toggle('on', t.getAttribute('data-tab') === name);
    });
    $('#view-market').classList.toggle('on', name === 'market');
    $('#view-vault').classList.toggle('on', name === 'vault');
    $('#view-installed').classList.toggle('on', name === 'installed');
    $('#view-about').classList.toggle('on', name === 'about');
    if (name === 'vault') renderVault();
  }

  function openSheet() { $('#sheet').hidden = false; document.body.classList.add('sheet-open'); }
  function closeSheet() { $('#sheet').hidden = true; document.body.classList.remove('sheet-open'); }

  function setSheetTab(name) {
    document.querySelectorAll('.sheet-tab').forEach(function (t) {
      t.classList.toggle('on', t.getAttribute('data-sheet') === name);
    });
    $('#pane-file').classList.toggle('on', name === 'file');
    $('#pane-url').classList.toggle('on', name === 'url');
  }

  var toastTimer = null;
  function toast(msg) {
    var t = $('#toast');
    t.textContent = msg;
    t.classList.add('on');
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.classList.remove('on'); }, 2600);
  }

  function showProgress(title, ratio) {
    $('#progress').hidden = false;
    setProgress(title, ratio);
  }
  function setProgress(title, ratio) {
    $('#progText').textContent = title;
    $('#progBar').style.width = Math.round((ratio || 0) * 100) + '%';
  }
  function finishProgress() {
    $('#progBar').style.width = '100%';
    setTimeout(function () { $('#progress').hidden = true; }, 260);
  }

  /* ---------------- PWA 安装 ---------------- */

  var deferredPrompt = null;

  window.addEventListener('beforeinstallprompt', function (e) {
    e.preventDefault();
    deferredPrompt = e;
    $('#installBtn').hidden = false;
  });

  window.addEventListener('appinstalled', function () {
    $('#installBtn').hidden = true;
    deferredPrompt = null;
    toast('已安装到桌面');
  });

  function showInstallHelp() {
    var ua = navigator.userAgent;
    var lines;
    if (isIOS()) {
      lines = [
        'iPhone / iPad（Safari）',
        '1. 点底部「分享」按钮',
        '2. 往下找「添加到主屏幕」',
        '3. 点「添加」'
      ];
    } else if (/Macintosh/.test(ua)) {
      lines = [
        'macOS',
        'Safari：菜单「文件 → 添加到程序坞」',
        'Chrome / Edge：地址栏右侧的「安装」图标'
      ];
    } else if (/Huawei|Honor|HarmonyOS/i.test(ua)) {
      lines = [
        '荣耀 / 华为自带浏览器',
        '这个浏览器不支持一键安装，需要从菜单手动添加：',
        '1. 点底部或右上角的菜单（⋮ / 三横线）',
        '2. 找「添加到桌面」/「添加到主屏幕」',
        '3. 菜单里没有的话，装 Chrome 后打开本页，⋮ →「安装应用」'
      ];
    } else if (isAndroid()) {
      lines = [
        'Android',
        'Chrome：右上角 ⋮ 菜单 →「安装应用」/「添加到主屏幕」',
        'Edge：右上角 ⋮ 菜单 →「添加到手机」'
      ];
    } else {
      lines = [
        'Windows / Linux',
        'Chrome / Edge：地址栏右侧的「安装」图标',
        '或菜单 →「安装 小盒子」'
      ];
    }
    var box = $('#helpBody');
    box.textContent = '';
    lines.forEach(function (l, i) {
      box.appendChild(el('div', i === 0 ? 'help-title' : 'help-line', l));
    });
    $('#help').hidden = false;
  }

  /* ---------------- 启动 ---------------- */

  function bind() {
    var langBtn = $('#langBtn');
    if (langBtn) {
      var zh = window.OM_LANG === 'zh';
      langBtn.textContent = zh ? 'EN' : '中';
      langBtn.title = zh ? 'Switch to English' : '切换到中文';
      langBtn.setAttribute('aria-label', langBtn.title);
    }
    if ($('#btnStorage')) $('#btnStorage').addEventListener('click', showStoragePWA);

    if (langBtn) langBtn.addEventListener('click', function () {
      var next = window.OM_LANG === 'zh' ? 'en' : 'zh';
      if (window.omSetLang) window.omSetLang(next);
      // 已打开的应用 iframe 也切过去（同源可直接调用）
      try {
        var frames = document.querySelectorAll('iframe');
        for (var i = 0; i < frames.length; i++) {
          if (frames[i].contentWindow && frames[i].contentWindow.omSetLang) {
            frames[i].contentWindow.omSetLang(next, false);
          }
        }
      } catch (e) { }
      // 同步 manifest，下次安装到桌面的名称/语言一致
      try {
        var m = document.querySelector('link[rel="manifest"]');
        if (m) m.href = next === 'zh' ? './manifest.zh.json' : './manifest.json';
      } catch (e) { }
    }, false);

    document.querySelectorAll('.tab').forEach(function (t) {
      t.addEventListener('click', function () { setTab(t.getAttribute('data-tab')); });
    });
    bindVault();

    if ($('#btnExport')) $('#btnExport').addEventListener('click', function () {
      exportBackup().catch(function (e) { toast('导出失败：' + e.message); });
    }, false);
    // 主题：跟随系统 / 深色 / 浅色，三态循环
    var themeOrder = ['auto', 'dark', 'light'];
    var themeLabel = { auto: '跟随系统', dark: '深色', light: '浅色' };
    var theme = 'auto';
    try { theme = localStorage.getItem('om_theme') || 'auto'; } catch (e) { }
    if (themeOrder.indexOf(theme) < 0) theme = 'auto';
    function applyTheme() {
      if (theme === 'auto') document.documentElement.removeAttribute('data-theme');
      else document.documentElement.setAttribute('data-theme', theme);
      var b = $('#btnTheme');
      if (b) b.textContent = '主题：' + themeLabel[theme];
      try { localStorage.setItem('om_theme', theme); } catch (e) { }
    }
    applyTheme();
    if ($('#btnTheme')) $('#btnTheme').addEventListener('click', function () {
      theme = themeOrder[(themeOrder.indexOf(theme) + 1) % themeOrder.length];
      applyTheme();
    }, false);
    if ($('#btnDiag')) $('#btnDiag').addEventListener('click', function () {
      var r = window.__om.diagnostics();
      var out = $('#storageOut');
      var text = (r.text || '（暂无日志）') + '\n版本 ' + r.version + ' · ' + navigator.userAgent;
      if (out) {
        out.textContent = '诊断报告（可导出给开发者）：\n' + text;
        out.hidden = false;
      }
      var cp = $('#btnCopyDiag');
      if (!cp) {
        cp = document.createElement('button');
        cp.id = 'btnCopyDiag'; cp.className = 'primary ghost';
        cp.textContent = '复制诊断报告';
        out.parentNode.insertBefore(cp, out.nextSibling);
        var ex = document.createElement('button');
        ex.id = 'btnExportDiag'; ex.className = 'primary ghost';
        ex.textContent = '导出诊断文件';
        out.parentNode.insertBefore(ex, cp.nextSibling);
      }
      cp.onclick = function () {
        try { navigator.clipboard.writeText(text); toast('已复制到剪贴板'); }
        catch (e) { toast('复制失败，请手动选择文本'); }
      };
      var ex = $('#btnExportDiag');
      ex.onclick = function () {
        try {
          var blob = new Blob([text], { type: 'text/plain;charset=utf-8' });
          var a = document.createElement('a');
          a.href = URL.createObjectURL(blob);
          a.download = 'openmini-diagnostics.txt';
          document.body.appendChild(a); a.click();
          setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
          toast('已导出诊断文件');
        } catch (e) { toast('导出失败'); }
      };
    }, false);
    if ($('#btnImport')) $('#btnImport').addEventListener('click', function () {
      $('#importFile').click();
    }, false);
    if ($('#importFile')) $('#importFile').addEventListener('change', function (ev) {
      var f = ev.target.files && ev.target.files[0];
      if (!f) return;
      importBackup(f).catch(function (e) { toast('恢复失败：' + e.message); });
      ev.target.value = '';
    }, false);

    $('#add').addEventListener('click', openSheet);
    $('#sheetClose').addEventListener('click', closeSheet);
    $('#sheet').addEventListener('click', function (ev) {
      if (ev.target === $('#sheet')) closeSheet();
    });
    document.querySelectorAll('.sheet-tab').forEach(function (t) {
      t.addEventListener('click', function () { setSheetTab(t.getAttribute('data-sheet')); });
    });

    $('#filePick').addEventListener('click', function () { $('#fileInput').click(); });
    $('#fileInput').addEventListener('change', function (ev) {
      var f = ev.target.files && ev.target.files[0];
      ev.target.value = '';
      installFromFile(f);
    });

    $('#urlGo').addEventListener('click', function () {
      var v = $('#urlInput').value.trim();
      if (!v) { toast('先粘贴一个 zip 链接'); return; }
      installFromUrl(v);
    });
    $('#urlInput').addEventListener('keydown', function (ev) {
      if (ev.key === 'Enter') $('#urlGo').click();
    });

    $('#search').addEventListener('input', function (ev) {
      state.query = ev.target.value;
      renderMarket();
    });
    $('#refresh').addEventListener('click', function () { loadMarket(true); });
    $('#updateAll').addEventListener('click', function () {
      var ups = state.market.filter(function (it) {
        var ins = appById(it.id);
        return ins && versionOf(it) > versionOf(ins) && it.url;
      });
      if (!ups.length) { toast('没有可更新的应用'); return; }
      toast('逐个更新 ' + ups.length + ' 个应用…');
      (function next(i) {
        if (i >= ups.length) { toast('批量更新结束'); return; }
        var it = ups[i];
        installFromUrl(it.url, {
          sha256: it.sha256 || '', source: 'market:' + it.id, trust: 'market', trusted: false
        }).then(function () { next(i + 1); })
          .catch(function () { next(i + 1); });
      })(0);
    });

    // 断网启动时市场会失败；恢复联网后自动重试一次
    window.addEventListener('online', function () {
      if (state.marketError) loadMarket(true);
    });

    $('#appBack').addEventListener('click', function () { closeApp(); });
    $('#appReload').addEventListener('click', function () {
      var f = $('#frameWrap').querySelector('iframe');
      if (f) f.src = f.src;
    });
    $('#appOpen').addEventListener('click', function () {
      if (!state.current) return;
      var u = BASE + 'a/' + state.current.id + '/' + state.current.entry;
      window.open(u, '_blank', 'noopener');
    });
    $('#appRotate').addEventListener('click', function () {
      if (!state.current) return;
      var wrap = $('#frameWrap');
      var nowRot = wrap && wrap.classList.contains('rot');
      setRotPref(state.current.id, !nowRot);
      applyOrientation();
    });

    $('#installBtn').addEventListener('click', function () {
      if (deferredPrompt) {
        deferredPrompt.prompt();
        deferredPrompt.userChoice.then(function () { deferredPrompt = null; });
      } else {
        showInstallHelp();
      }
    });
    $('#helpClose').addEventListener('click', function () { $('#help').hidden = true; });
    $('#help').addEventListener('click', function (ev) {
      if (ev.target === $('#help')) $('#help').hidden = true;
    });

    // 桌面拖拽安装
    ['dragenter', 'dragover'].forEach(function (t) {
      document.addEventListener(t, function (ev) {
        if (ev.dataTransfer && Array.prototype.indexOf.call(ev.dataTransfer.types || [], 'Files') >= 0) {
          ev.preventDefault();
          document.body.classList.add('dragging');
        }
      });
    });
    document.addEventListener('dragleave', function (ev) {
      if (!ev.relatedTarget) document.body.classList.remove('dragging');
    });
    document.addEventListener('drop', function (ev) {
      if (!ev.dataTransfer || !ev.dataTransfer.files || !ev.dataTransfer.files.length) return;
      ev.preventDefault();
      document.body.classList.remove('dragging');
      installFromFile(ev.dataTransfer.files[0]);
    });

    // iOS 添加到主屏幕提示
    if (isIOS() && !isStandalone()) {
      var banner = $('#iosHint');
      banner.hidden = false;
      $('#iosHintClose').addEventListener('click', function () { banner.hidden = true; });
    }
    var installBtn = $('#installBtn');
    if (isIOS() || isAndroid()) {
      installBtn.textContent = '添加到主屏幕';
      // 这些平台的浏览器通常不触发 beforeinstallprompt，默认给出按钮入口，
      // 点击回退到手动安装步骤；若浏览器确实触发了该事件，仍会接管点击弹原生安装框。
      installBtn.hidden = isStandalone();
    }
  }

  function registerSW() {
    if (!('serviceWorker' in navigator)) {
      toast('当前环境不支持 Service Worker，离线功能不可用');
      return;
    }
    navigator.serviceWorker.register(BASE + 'sw.js', { scope: BASE }).then(function (reg) {
      reg.addEventListener('updatefound', function () {
        var nw = reg.installing;
        if (!nw) return;
        nw.addEventListener('statechange', function () {
          if (nw.state === 'installed' && navigator.serviceWorker.controller) {
            // 启动器外壳更新：空闲页自动重载一次，让新缓存立即生效；
            // 正在打开应用 / 装包时不打断，用时间戳防止极端情况下重复 reload。
            var last = Number(sessionStorage.getItem('om-shell-reload') || 0);
            if (!state.current && !state.busy && Date.now() - last > 5000) {
              sessionStorage.setItem('om-shell-reload', String(Date.now()));
              location.reload();
              return;
            }
            toast('新版本已就绪，刷新后生效');
          }
        });
      });
    }).catch(function (e) {
      toast('Service Worker 注册失败：' + e.message);
    });
  }

  function boot() {
    bind();
    setTab('market');
    registerSW();
    initVault();

    loadStorage()
      .then(function () { return dbAll('kv'); })
      .then(function (rows) {
        rows.forEach(function (r) {
          if (r && typeof r.k === 'string' && r.k.indexOf('netpolicy_') === 0 && r.v) {
            netPolicyMem[r.k.slice('netpolicy_'.length)] = r.v;
          }
        });
        return refreshApps();
      })
      .then(function () {
        var q = new URLSearchParams(location.search);
        var installUrl = q.get('install');
        var openId = q.get('app');
        var tab = q.get('tab');
        if (tab === 'installed' || tab === 'market' || tab === 'vault') setTab(tab);
        if (installUrl) {
          setTab('installed');
          installFromUrl(installUrl);
        } else if (openId) {
          var a = appById(openId);
          if (a) openApp(a);
        }
        loadMarket(false);
      })
      .catch(function (e) {
        toast('初始化失败：' + e.message);
      });
  }

  /* ---------------- 应用数据备份 / 恢复 ---------------- */

  function blobToB64(blob) {
    return new Promise(function (resolve, reject) {
      var r = new FileReader();
      r.onload = function () {
        var s = String(r.result);
        var i = s.indexOf(',');
        resolve(i >= 0 ? s.slice(i + 1) : s);
      };
      r.onerror = function () { reject(r.error || new Error('读取文件失败')); };
      r.readAsDataURL(blob);
    });
  }

  function b64ToBytes(s) {
    var raw = atob(String(s));
    var out = new Uint8Array(raw.length);
    for (var i = 0; i < raw.length; i++) out[i] = raw.charCodeAt(i);
    return out;
  }

  /** 导出所有已装应用 + 文件 + 存档为 JSON（换浏览器/清数据前留存） */
  function exportBackup() {
    return Promise.all([dbAll('apps'), dbAll('files'), dbAll('storage')])
      .then(function (r) {
        var apps = r[0], files = r[1], storage = r[2];
        var jobs = [];
        files.forEach(function (f) {
          if (f.blob) jobs.push(blobToB64(f.blob).then(function (b64) { f.b64 = b64; delete f.blob; }));
        });
        return Promise.all(jobs).then(function () {
          var payload = { v: 1, at: Date.now(), apps: apps, files: files, storage: storage };
          var blob = new Blob([JSON.stringify(payload)], { type: 'application/json' });
          var url = URL.createObjectURL(blob);
          var a = document.createElement('a');
          a.href = url;
          a.download = 'openmini-backup-' + new Date().toISOString().slice(0, 10) + '.json';
          document.body.appendChild(a);
          a.click();
          document.body.removeChild(a);
          setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
          toast('已导出 ' + apps.length + ' 个应用');
        });
      });
  }

  /** 从备份 JSON 恢复：逐条写回 IndexedDB，冲突时覆盖 */
  function importBackup(file) {
    return new Promise(function (resolve, reject) {
      var r = new FileReader();
      r.onload = function () { resolve(r.result); };
      r.onerror = function () { reject(r.error || new Error('读取失败')); };
      r.readAsText(file);
    }).then(function (text) {
      var p = JSON.parse(text);
      if (!p || p.v !== 1 || !Array.isArray(p.apps)) throw new Error('不是有效的备份文件');
      var jobs = [];
      (p.files || []).forEach(function (f) {
        if (f.b64) {
          f.blob = new Blob([b64ToBytes(f.b64)], { type: f.type || 'application/octet-stream' });
          delete f.b64;
        }
        jobs.push(dbPut('files', f));
      });
      (p.apps || []).forEach(function (a) { jobs.push(dbPut('apps', a)); });
      (p.storage || []).forEach(function (s) { jobs.push(dbPut('storage', s)); });
      return Promise.all(jobs);
    }).then(function () {
      return refreshApps();
    }).then(function () {
      toast('恢复完成');
    });
  }

  /* ---------------- 私有市场（加密仓） ---------------- */

  var vaultReady = false;

  /** 供 vault.js 存/清密钥：只写 IndexedDB kv，不写 localStorage */
  window.__omVaultSave = function (keyBytes, user) {
    if (!keyBytes) {
      return dbPut('kv', { k: 'vault_session', v: null }).then(function () {
        return dbPut('kv', { k: 'vault_cfg', v: null });
      });
    }
    var s = '';
    for (var i = 0; i < keyBytes.length; i++) s += String.fromCharCode(keyBytes[i]);
    var b64 = btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    return dbPut('kv', { k: 'vault_session', v: { key: b64, user: user } });
  };

  function initVault() {
    if (!window.OmVault) return;
    dbGet('kv', 'vault_session').then(function (rec) {
      var s = rec && rec.v;
      return s && s.key ? window.OmVault.restore(s.key, s.user) : null;
    }).then(function () {
      vaultReady = true;
      renderVault();
    }).catch(function () {
      vaultReady = true;
      renderVault();
    });
  }

  /** 把解密出的 cfg 按 appId 写进 kv，SW 在 /a/<id>/__om__/vault.json 时下发 */
  function saveVaultConfig() {
    var catalog = window.OmVault ? window.OmVault.state() : {};
    if (!catalog.unlocked) return Promise.resolve();
    var cfgByApp = {};
    // OmVault 只暴露 cfgFor + apps；遍历 apps 取各自 cfg
    window.OmVault.apps().forEach(function (a) {
      if (!a || !a.id) return;
      var cfg = window.OmVault.cfgFor(a.id);
      if (cfg) cfgByApp[a.id] = cfg;
    });
    return dbPut('kv', { k: 'vault_cfg', v: cfgByApp });
  }

  function renderVault() {
    if (!vaultReady || !window.OmVault) return;
    var st = window.OmVault.state();
    var badge = $('#vaultBadge');
    var login = $('#vaultLogin');
    var body = $('#vaultBody');
    if (!badge || !login || !body) return;
    badge.textContent = st.unlocked ? ('已解锁 · ' + st.user) : '未解锁';
    badge.className = 'trust-tag ' + (st.unlocked ? 'ok' : 'warn');
    login.hidden = st.unlocked;
    body.hidden = !st.unlocked;
    if (!st.unlocked) return;
    var info = $('#vaultInfo');
    if (info) info.textContent = '已解锁 · ' + st.count + ' 个私有应用 · 接口配置已下发到对应应用';
    var list = $('#vaultList');
    if (!list) return;
    list.textContent = '';
    window.OmVault.apps().forEach(function (a) {
      if (!a || !a.id) return;
      var row = document.createElement('div');
      row.className = 'row';
      var mid = document.createElement('div');
      mid.className = 'row-mid';
      var t = document.createElement('div');
      t.className = 'row-name';
      t.textContent = (a.name || a.id) + ' · v' + (a.version || '?');
      mid.appendChild(t);
      if (a.description || a.desc) {
        var s = document.createElement('div');
        s.className = 'row-desc';
        s.textContent = a.description || a.desc || '';
        mid.appendChild(s);
      }
      row.appendChild(mid);
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'row-btn';
      btn.textContent = '安装';
      btn.onclick = function () { doVaultInstall(a); };
      row.appendChild(btn);
      list.appendChild(row);
    });
  }

  function doVaultInstall(app) {
    var url = app.url || app.download || (app.zip && app.zip.url);
    if (!url) { toast('这个应用没有下载地址'); return; }
    var urls = marketUrls(String(url));
    showProgress('下载 ' + (app.name || app.id), 0);
    fetchZip(urls).then(function (buf) {
      return installZipBuffer(buf, app.name || app.id, {
        source: 'vault', trust: 'vault', trusted: true,
        sha256: app.sha256 || null
      });
    }).then(function () {
      finishProgress();
      toast('已安装 ' + (app.name || app.id));
      setTab('installed');
    }).catch(function (e) {
      finishProgress();
      toast('安装失败：' + e.message);
    });
  }

  function bindVault() {
    var btn = $('#vaultUnlockBtn');
    if (btn) btn.onclick = function () {
      var account = ($('#vaultUser') || {}).value || '';
      var pw = ($('#vaultPass') || {}).value || '';
      var rem = !!($('#vaultRemember') && $('#vaultRemember').checked);
      if (!account.trim() || !pw) { toast('请填账号和口令'); return; }
      btn.disabled = true;
      btn.textContent = '解锁中…';
      window.OmVault.unlock(account, pw, rem).then(function () {
        return saveVaultConfig();
      }).then(function () {
        btn.disabled = false;
        btn.textContent = '解锁';
        renderVault();
        toast('私有市场已解锁');
      }).catch(function (e) {
        btn.disabled = false;
        btn.textContent = '解锁';
        toast('解锁失败：' + e.message);
      });
    };
    var lockBtn = $('#vaultLockBtn');
    if (lockBtn) lockBtn.onclick = function () {
      window.OmVault.lock();
      dbPut('kv', { k: 'vault_cfg', v: null }).then(function () {
        renderVault();
        toast('已锁定并清除本机密钥');
      });
    };
  }

  /** 查看存储占用（Web 版无音乐缓存文件，显示为 0） */
  function showStoragePWA() {
    var r = window.__om.storage();
    var lines = ['应用占用合计：' + Math.round((r.appBytes || 0) / 1024) + ' KB'];
    (r.apps || []).forEach(function (a) {
      lines.push('  · ' + a.id + '：' + Math.round((a.bytes || 0) / 1024) + ' KB（' + (a.files || 0) + ' 个文件）');
    });
    lines.push('音乐缓存：0 KB（Web 版不落地缓存文件）');
    var out = $('#storageOut');
    if (out) { out.textContent = lines.join('\n'); out.hidden = false; }
  }

  // 调试 / 自动化测试入口
  window.OM = {
    installBuffer: function (buffer, label) {
      return installZipBuffer(buffer, label || 'buffer').then(function (meta) {
        return refreshApps().then(function () { return meta; });
      });
    },
    apps: function () { return state.apps.slice(); },
    market: function () { return state.market.slice(); },
    open: function (id) { var a = appById(id); if (a) openApp(a); return !!a; },
    close: function () { closeApp(); },
    store: function (id) { return mem[id] || null; },
    reloadMarket: function () { return loadMarket(true); }
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
