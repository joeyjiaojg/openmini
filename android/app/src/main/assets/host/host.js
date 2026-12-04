(function () {
  'use strict';

  var apps = [];
  var marketApps = [];
  var marketLoaded = false;
  var marketQuery = '';      // 市场搜索关键词
  var marketCategory = '';   // 市场分类筛选，''=全部
  var selfUpdate = null;      // 宿主自升级检查结果
  var selfChecking = false;
  var selfDownloading = false;
  var pendingDelete = null;
  var lanUrl = '';
  var suppressClick = false;
  var mainView = 'market';   // 主 Tab：market / vault / installed / about
  var vault = { unlocked: false, user: '', count: 0 };
  var vaultApps = [];
  var vaultUsers = [];
  var vaultBusy = false;
  var runningIds = {};   // 运行中的应用 id -> {name}，宿主切会话时推送过来

  // 市场里已装应用的版本，用来显示"已安装/可更新"
  function installedById(id) {
    for (var i = 0; i < apps.length; i++) if (apps[i].id === id) return apps[i];
    return null;
  }

  function $(id) { return document.getElementById(id); }

  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function toast(msg) {
    var t = $('toast');
    t.textContent = msg;
    t.className = 'toast on';
    if (t._timer) clearTimeout(t._timer);
    t._timer = setTimeout(function () { t.className = 'toast'; }, 2000);
  }

  // 宿主桥：走 prompt() 通道，只有 https://host.apps.local 这个页面能拿到能力。
  // 装进来的应用即使自己调 prompt，也只会收到 forbidden。
  function inHost() {
    return location.protocol === 'https:' &&
      /(^|\.)host\.apps\.local$/i.test(location.hostname);
  }

  function call(m, a) {
    try {
      var r = prompt('__om__' + JSON.stringify({ m: m, a: a === undefined ? null : a }));
      return r == null ? '' : r;
    } catch (e) {
      return '';
    }
  }

  var api = {
    apps: function () { return call('apps'); },
    market: function (force) { call('market', !!force); },
    updateCheck: function () { call('updateCheck'); },
    updateInstall: function () { call('updateInstall'); },
    meta: function () { return call('meta'); },
    installUrl: function (u) { call('installUrl', u); },
    pick: function () { call('pick'); },
    remove: function (id) { call('remove', id); },
    open: function (id) { call('open', id); },
    shortcut: function (id) { return call('shortcut', id); },
    home: function () { call('home'); },
    back: function () { call('back'); },
    running: function () { return call('running'); },
    close: function (id) { call('close', id); },
    serverStart: function () { return call('serverStart'); },
    serverStop: function () { call('serverStop'); },
    setOverlay: function (v) { call('setOverlay', !!v); },
    toastMsg: function (m) { call('toastMsg', m); },
    vaultState: function () { return call('vaultState'); },
    vaultUnlock: function (u, p, remember) { call('vaultUnlock', { u: u, p: p, remember: !!remember }); },
    vaultLock: function () { return call('vaultLock'); },
    vaultList: function () { call('vaultList'); },
    vaultInstall: function (id) { call('vaultInstall', id); },
    vaultUsers: function () { return call('vaultUsers'); },
    vaultMod: function (o) { call('vaultMod', o); },
    setLang: function (lang) { return call('setLang', lang); },
    installConfirm: function (t) { call('installConfirm', t); },
    installCancel: function (t) { call('installCancel', t); },
    scanReport: function (id) { return call('scanReport', id); },
    netlog: function (id) { return call('netlog', id); },
    netpolicy: function (id) { return call('netpolicy', id); },
    setNetpolicy: function (o) { return call('setNetpolicy', o); },
    storage: function () { return call('storage'); },
    clearCache: function () { return call('clearCache'); },
    batchUpdate: function (list) { call('batchUpdate', list); },
    storage: function () { return call('storage'); },
    storageChanged: function () { call('storageChanged'); },
    diagnostics: function () { return call('diagnostics'); },
    copyText: function (s) { return call('copyText', s); },
    exportDiag: function (s) { return call('exportDiag', s); },
    backup: function () { return call('backup'); },
    restore: function () { call('restore'); },
    setSkipLowRisk: function (v) { call('setSkipLowRisk', !!v); },
    getSkipLowRisk: function () { return call('getSkipLowRisk') === 'true'; }
  };

  // 主题：auto 跟随系统，dark/light 手动覆盖；偏好存在 localStorage。
  var themeMode = 'auto';
  function syncTheme() {
    try { themeMode = localStorage.getItem('om_theme') || 'auto'; } catch (e) { }
    if (themeMode !== 'light' && themeMode !== 'dark') themeMode = 'auto';
    var root = document.documentElement;
    if (themeMode === 'auto') root.removeAttribute('data-theme');
    else root.setAttribute('data-theme', themeMode);
    var b = $('themeBtn');
    if (b) {
      var label = themeMode === 'auto' ? '自' : (themeMode === 'dark' ? '深' : '浅');
      var title = themeMode === 'auto' ? '主题：跟随系统' :
        (themeMode === 'dark' ? '主题：深色（点击回到跟随系统）' : '主题：浅色（点击切换到深色）');
      b.textContent = label;
      b.title = title;
      b.setAttribute('aria-label', title);
    }
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', themeMode === 'light' ? '#F7F3EA' : '#14110E');
  }
  function toggleTheme() {
    themeMode = themeMode === 'auto' ? 'light' : (themeMode === 'light' ? 'dark' : 'auto');
    try { localStorage.setItem('om_theme', themeMode); } catch (e) { }
    syncTheme();
  }

  // 按钮显示「点击后会切换到的语言」：当前英文显示「中」，当前中文显示「EN」。
  function syncLangBtn() {
    var b = $('langBtn');
    if (!b) return;
    var zh = window.OM_LANG === 'zh';
    b.textContent = zh ? 'EN' : '中';
    b.title = zh ? 'Switch to English' : '切换到中文';
    b.setAttribute('aria-label', b.title);
  }

  // 语言按钮：运行时切换（不重载页面），同时把偏好写进宿主 SharedPreferences。
  function toggleLang() {
    var next = window.OM_LANG === 'zh' ? 'en' : 'zh';
    if (window.omSetLang) window.omSetLang(next);
    var h = host();
    if (h) { try { h.setLang(next); } catch (e) { } }
  }

  function host() {
    return inHost() ? api : null;
  }

  // ---------- 列表 ----------

  function load() {
    var raw = '[]';
    var h = host();
    if (h) { try { raw = h.apps(); } catch (e) { raw = '[]'; } }
    try { apps = JSON.parse(raw) || []; } catch (e) { apps = []; }
    /* 顺便拿一次运行中列表（页面刚载入时宿主推送可能早于监听器就位） */
    if (h) {
      try {
        var rl = JSON.parse(h.running() || '[]');
        runningIds = {};
        for (var i = 0; i < rl.length; i++) runningIds[rl[i].id] = { name: rl[i].name };
      } catch (e) { }
    }
    render();
  }

  // 全部用 createElement 建节点：包 manifest 里的 name/icon 都当不可信文本处理，
  // 不进 innerHTML，也就没有属性注入/脚本注入的可能。
  function iconNode(a) {
    var name = String(a.name || a.id || '?');
    var wrap = document.createElement('div');
    wrap.className = 'ico-wrap';

    var letter = document.createElement('span');
    letter.className = 'ico-txt';
    letter.textContent = name.charAt(0).toUpperCase();

    if (a.icon) {
      var img = document.createElement('img');
      img.className = 'ico';
      img.alt = '';
      img.onerror = function () {
        img.style.display = 'none';
        letter.style.display = 'flex';
      };
      img.src = 'https://' + a.id + '.apps.local/' + String(a.icon).replace(/^\//, '');
      letter.style.display = 'none';
      wrap.appendChild(img);
    } else {
      letter.style.display = 'flex';
    }
    wrap.appendChild(letter);
    return wrap;
  }

  // 应用当前生效的分类：只有 catalog 带 category 时才显示分类栏
  function marketCategories() {
    var seen = {};
    var cats = [];
    for (var i = 0; i < marketApps.length; i++) {
      var c = marketApps[i].category;
      if (c && !seen[c]) { seen[c] = 1; cats.push(c); }
    }
    return cats;
  }

  function appDisplayName(it) {
    return it.name || prettyName(it.id);
  }

  function renderMarketCats() {
    var bar = $('mktCats');
    if (!bar) return;
    while (bar.firstChild) bar.removeChild(bar.firstChild);
    var cats = marketCategories();
    // 只有一个或零个分类时不显示分类栏，避免无意义的一行
    if (cats.length < 2) { bar.style.display = 'none'; return; }
    bar.style.display = '';
    var all = ['',].concat(cats);
    for (var i = 0; i < all.length; i++) {
      (function (cat) {
        var b = document.createElement('button');
        b.className = 'mkt-cat' + (marketCategory === cat ? ' on' : '');
        b.textContent = cat === '' ? '全部' : cat;
        b.addEventListener('click', function () {
          marketCategory = cat;
          renderMarketCats();
          renderMarket();
        }, false);
        bar.appendChild(b);
      })(all[i]);
    }
  }

  function renderMarket() {
    var box = $('marketList');
    if (!box) return;
    while (box.firstChild) box.removeChild(box.firstChild);
    var tip = $('marketTip');
    var tools = $('mktTools');
    if (tools) tools.style.display = 'none';
    if (!marketLoaded) {
      if (tip) tip.textContent = '正在获取最新应用…';
      return;
    }
    if (!marketApps.length) {
      if (tip) tip.textContent = '市场暂时打不开，不影响本地应用。';
      return;
    }
    if (tip) tip.textContent = '小盒子官方市场 · 点一下就装';
    if (tools) tools.style.display = '';
    renderMarketCats();

    var q = (marketQuery || '').trim().toLowerCase();
    var shown = 0;
    for (var i = 0; i < marketApps.length; i++) {
      (function (it) {
        // 分类过滤
        if (marketCategory && it.category !== marketCategory) return;
        // 关键词过滤：名称 / id / 描述 / 分类
        if (q) {
          var hay = [it.name, prettyName(it.id), it.id, it.desc, it.category]
            .join(' ').toLowerCase();
          if (hay.indexOf(q) < 0) return;
        }
        shown++;
        var row = document.createElement('div');
        row.className = 'mkt-item';

        var ico = document.createElement('div');
        ico.className = 'mkt-ico';
        ico.textContent = it.icon || (it.id || '?').charAt(0).toUpperCase();
        row.appendChild(ico);

        var mid = document.createElement('div');
        mid.className = 'mkt-mid';
        var nm = document.createElement('div');
        nm.className = 'mkt-nm';
        nm.textContent = appDisplayName(it);
        mid.appendChild(nm);
        var sub = document.createElement('div');
        sub.className = 'mkt-sub';
        var inst = installedById(it.id);
        var cmp = inst ? cmpVer(inst, it) : -1;
        var isLatest = !!inst && cmp >= 0;
        if (isLatest) {
          sub.textContent = '已装 v' + (inst.version || it.version || '?') + ' · 已是最新';
        } else if (inst) {
          sub.textContent = '已装 v' + (inst.version || '?') + ' · 可更新 v' + (it.version || '?');
          if (it.changelog) sub.textContent += ' · ' + String(it.changelog).slice(0, 40);
        } else {
          sub.textContent = 'v' + (it.version || '?') + ' · ' + fmtSize(it.size);
        }
        mid.appendChild(sub);
        if (it.desc) {
          var ds = document.createElement('div');
          ds.className = 'mkt-desc';
          ds.textContent = it.desc;
          mid.appendChild(ds);
        }
        row.appendChild(mid);

        var btn;
        if (isLatest) {
          // 已是最新版：只展示状态，不给点击更新的入口
          btn = document.createElement('span');
          btn.className = 'mkt-btn latest';
          btn.textContent = '已最新';
        } else {
          btn = document.createElement('button');
          btn.className = 'mkt-btn' + (inst ? ' ghost' : '');
          btn.textContent = inst ? '更新' : '安装';
          btn.addEventListener('click', function (e) {
            e.stopPropagation();
            doInstallMarket(it);
          }, false);
        }
        row.appendChild(btn);
        box.appendChild(row);
      })(marketApps[i]);
    }
    if (!shown) {
      var none = document.createElement('div');
      none.className = 'mkt-none';
      none.textContent = '没有匹配的应用';
      box.appendChild(none);
    }
  }

  // 市场版本比较：优先 versionCode（整数），没有则按点分版本号逐段比数字。
  // 返回 -1 表示 a 旧，0 相同，1 表示 a 新。
  function cmpVer(a, b) {
    var ac = a && a.versionCode, bc = b && b.versionCode;
    if (ac !== undefined && ac !== null && ac !== '' &&
        bc !== undefined && bc !== null && bc !== '') {
      var ai = parseInt(ac, 10), bi = parseInt(bc, 10);
      if (isFinite(ai) && isFinite(bi)) {
        return ai < bi ? -1 : (ai > bi ? 1 : 0);
      }
    }
    var av = String((a && a.version) || ''), bv = String((b && b.version) || '');
    if (!av || !bv) return av === bv ? 0 : (av ? 1 : -1);
    var as = av.split(/[.-]/), bs = bv.split(/[.-]/);
    var n = Math.max(as.length, bs.length);
    for (var i = 0; i < n; i++) {
      var x = parseInt(as[i] || '0', 10), y = parseInt(bs[i] || '0', 10);
      if (!isFinite(x)) x = 0;
      if (!isFinite(y)) y = 0;
      if (x < y) return -1;
      if (x > y) return 1;
    }
    return 0;
  }

  function prettyName(id) {
    var map = { mahjong: '血战到底', xiangqi: '楚汉象棋', wordbuddy: 'WordBuddy 背单词', demo: '弹珠屏保' };
    return map[id] || id || '应用';
  }

  function fmtSize(n) {
    n = Number(n) || 0;
    return n >= 1048576 ? (n / 1048576).toFixed(1) + 'MB' : Math.round(n / 1024) + 'KB';
  }

  var pendingInstall = null;

  function closePre() {
    $('preMask').className = 'mask';
    $('preSheet').className = 'pre-sheet';
    if (host()) { try { host().setOverlay(false); } catch (e) { } }
  }

  /** 下载前预检：把来源、大小、更新时间、校验状态摆出来，确认后才下载 */
  function showPrecheck(it, arg) {
    pendingInstall = arg;
    var info = $('preInfo');
    info.textContent = '';
    function row(k, v) {
      var d = document.createElement('div');
      d.className = 'pre-row';
      var a = document.createElement('span'); a.className = 'pre-k'; a.textContent = k;
      var b = document.createElement('span'); b.className = 'pre-v'; b.textContent = v;
      d.appendChild(a); d.appendChild(b); info.appendChild(d);
    }
    row('应用', appDisplayName(it));
    row('版本', 'v' + (it.version || '?'));
    row('大小', it.size ? fmtSize(it.size) : '未知');
    row('来源', safeSource(it.url));
    if (it.updated || it.updatedAt) row('更新', String(it.updated || it.updatedAt).slice(0, 10));
    if (arg.sha256) row('校验', '清单已提供 sha256（下载后自动核对）');
    else row('校验', '清单未提供校验值');
    $('preMask').className = 'mask on';
    $('preSheet').className = 'pre-sheet on';
    if (host()) { try { host().setOverlay(true); } catch (e) { } }
  }

  function safeSource(url) {
    try {
      var u = new URL(url);
      var hostPart = u.hostname.replace(/^gh-proxy\.org$/, 'GitHub（经代理）');
      // GitHub release 直链：显示仓库名更有意义
      var m = u.pathname.match(/github\.com\/([^/]+\/[^/]+)/);
      return m ? m[1] : hostPart;
    } catch (e) { return '外部链接'; }
  }

  function doInstallMarket(it) {
    var h = host();
    if (!h) { toast('浏览器里预览不支持'); return; }
    if (!/^https:\/\/gh-proxy\.org\/https:\/\/github\.com\//.test(it.url)) {
      toast('下载地址不合法'); return;
    }
    var arg = { url: it.url, hint: 'url:' + safeSource(it.url) };
    if (it.sha256) arg.sha256 = it.sha256;
    showPrecheck(it, arg);
  }

  /** 批量更新：只挑带 sha256 的官方市场条目，后台逐个下载校验安装 */
  function updateAll() {
    if (!host()) { toast('浏览器里预览不支持'); return; }
    var ups = [];
    for (var i = 0; i < marketApps.length; i++) {
      var it = marketApps[i];
      var inst = installedById(it.id);
      if (inst && cmpVer(inst, it) < 0 && it.sha256 &&
          /^https:\/\/gh-proxy\.org\/https:\/\/github\.com\//.test(it.url)) {
        ups.push({ id: it.id, url: it.url, sha256: it.sha256 });
      }
    }
    if (!ups.length) { toast('没有可批量更新的应用（缺少校验值）'); return; }
    toast('正在更新 ' + ups.length + ' 个应用…');
    host().batchUpdate(JSON.stringify(ups));
  }

  function fetchMarket(force) {
    var h = host();
    if (!h) return;
    marketLoaded = false;
    renderMarket();
    var btn = $('mktRefresh');
    if (btn && force) btn.className = 'mkt-refresh spin';
    h.market(!!force);
  }

  function setMainView(name) {
    mainView = name;
    var tabs = document.querySelectorAll('.main-tab');
    for (var i = 0; i < tabs.length; i++) {
      tabs[i].className = 'main-tab' + (tabs[i].getAttribute('data-view') === name ? ' on' : '');
    }
    $('view-market').className = 'view' + (name === 'market' ? ' on' : '');
    $('view-vault').className = 'view' + (name === 'vault' ? ' on' : '');
    $('view-installed').className = 'view' + (name === 'installed' ? ' on' : '');
    $('view-about').className = 'view' + (name === 'about' ? ' on' : '');
    if (name === 'vault') refreshVault();
  }


  // ---------- 私有市场（加密仓） ----------

  function vaultTip(text) {
    var t = $('vaultTip');
    if (t) t.textContent = text;
  }

  function refreshVault() {
    var h = host();
    if (!h) { vaultTip('浏览器里预览不支持私有市场'); return; }
    var raw = '';
    try { raw = h.vaultState(); } catch (e) { raw = ''; }
    try {
      var st = JSON.parse(raw || '{}');
      if (st && typeof st.unlocked === 'boolean') vault = st;
    } catch (e) { /* 忽略 */ }
    renderVault();
    if (vault.unlocked) {
      try { h.vaultList(); } catch (e) { }
      renderVaultUsers();
    }
  }

  function renderVaultUsers(list) {
    var box = $('vaultUserList');
    if (!box) return;
    if (list) {
      vaultUsers = list;
    } else {
      var raw = '';
      try { var h = host(); if (h) raw = h.vaultUsers(); } catch (e) { raw = ''; }
      try { vaultUsers = JSON.parse(raw || '[]') || []; } catch (e) { vaultUsers = []; }
    }
    while (box.firstChild) box.removeChild(box.firstChild);
    if (!vaultUsers.length) {
      var none = document.createElement('div');
      none.className = 'vault-user-none';
      none.textContent = '（旧版单账号仓，没有账号列表）';
      box.appendChild(none);
      return;
    }
    for (var i = 0; i < vaultUsers.length; i++) {
      var row = document.createElement('div');
      row.className = 'vault-user-row';
      row.textContent = vaultUsers[i].name || '?';
      box.appendChild(row);
    }
  }

  function doVaultMod(action) {
    var h = host();
    if (!h) { toast('浏览器预览不支持私有市场'); return; }
    var acct = ($('vuAccount') ? $('vuAccount').value : '').trim();
    var payload = {
      action: action,
      who: acct,
      name: acct,
      pass: $('vuPass').value || '',
      token: ($('vuToken').value || '').trim(),
      target: $('vuRepo').value || 'mirror'
    };
    vaultBusy = true;
    toast('正在处理…');
    h.vaultMod(payload);
  }

  function renderVault() {
    var login = $('vaultLogin'), appsBox = $('vaultApps'), lockBtn = $('vaultLockBtn');
    if (!login || !appsBox) return;
    var admin = $('vaultAdmin');
    if (admin) admin.hidden = !vault.unlocked;
    if (vault.unlocked) renderVaultUsers();
    if (vault.unlocked) {
      login.style.display = 'none';
      appsBox.style.display = '';
      if (lockBtn) lockBtn.style.display = '';
      vaultTip('已解锁 · ' + (vault.user || '') + ' · ' + (vaultApps.length || vault.count || 0) + ' 个应用');
    } else {
      login.style.display = '';
      appsBox.style.display = 'none';
      if (lockBtn) lockBtn.style.display = 'none';
      vaultTip(vaultBusy ? '正在解密…' : '需要账号口令解锁，解锁后才能看到应用');
    }
    var box = $('vaultList');
    while (box.firstChild) box.removeChild(box.firstChild);
    if (!vault.unlocked) return;
    if (!vaultApps.length) {
      var none = document.createElement('div');
      none.className = 'mkt-none';
      none.textContent = '正在拉取清单…';
      box.appendChild(none);
      return;
    }
    for (var i = 0; i < vaultApps.length; i++) {
      (function (it) {
        var row = document.createElement('div');
        row.className = 'mkt-item';

        var ico = document.createElement('div');
        ico.className = 'mkt-ico';
        ico.textContent = it.icon || (it.id || '?').charAt(0).toUpperCase();
        row.appendChild(ico);

        var mid = document.createElement('div');
        mid.className = 'mkt-mid';
        var nm = document.createElement('div');
        nm.className = 'mkt-nm';
        nm.textContent = it.name || prettyName(it.id);
        mid.appendChild(nm);
        var sub = document.createElement('div');
        sub.className = 'mkt-sub';
        var inst = installedById(it.id);
        var cmp = inst ? cmpVer(inst, it) : -1;
        var isLatest = !!inst && cmp >= 0;
        if (isLatest) sub.textContent = '已装 v' + (inst.version || it.version || '?') + ' · 已是最新';
        else if (inst) sub.textContent = '已装 v' + (inst.version || '?') + ' · 可更新 v' + (it.version || '?');
        else sub.textContent = 'v' + (it.version || '?') + ' · ' + fmtSize(it.size);
        mid.appendChild(sub);
        if (it.desc) {
          var ds = document.createElement('div');
          ds.className = 'mkt-desc';
          ds.textContent = it.desc;
          mid.appendChild(ds);
        }
        row.appendChild(mid);

        var btn;
        if (isLatest) {
          btn = document.createElement('span');
          btn.className = 'mkt-btn latest';
          btn.textContent = '已最新';
        } else {
          btn = document.createElement('button');
          btn.className = 'mkt-btn' + (inst ? ' ghost' : '');
          btn.textContent = inst ? '更新' : '安装';
          btn.addEventListener('click', function (e) {
            e.stopPropagation();
            doInstallVault(it);
          }, false);
        }
        row.appendChild(btn);
        box.appendChild(row);
      })(vaultApps[i]);
    }
  }

  function doInstallVault(it) {
    var h = host();
    if (!h) { toast('浏览器里预览不支持'); return; }
    openSheet();
    $('prog').className = 'prog on';
    $('progBar').style.width = '0%';
    $('msg').textContent = '正在解密安装 ' + (it.name || it.id) + '…';
    h.vaultInstall(it.id);
  }

  function doUnlock() {
    var h = host();
    if (!h) { toast('浏览器里预览不支持'); return; }
    var u = ($('vaultUser').value || '').trim();
    var p = $('vaultPass').value || '';
    if (!u || !p) { toast('账号和口令都要填'); return; }
    vaultBusy = true;
    vaultTip('正在解密…');
    $('vaultGo').disabled = true;
    $('vaultGo').textContent = '解锁中…';
    h.vaultUnlock(u, p, $('vaultRemember').checked);
  }

  // ---------- 宿主自升级 ----------

  function renderUpdate() {
    var sub = $('updSub'), btn = $('updBtn'), notes = $('updNotes');
    if (!sub || !btn) return;

    if (selfDownloading) {
      sub.textContent = '正在下载新版本…';
      setBtn(btn, '下载中', 'ghost', true);
      return;
    }
    if (selfChecking) {
      sub.textContent = '正在检查更新…';
      setBtn(btn, '检查中', 'ghost', true);
      return;
    }
    var s = selfUpdate;
    if (!s) {
      sub.textContent = '尚未检查';
      setBtn(btn, '检查', 'ghost', false);
      return;
    }
    if (!s.ok) {
      sub.textContent = s.msg || '检查失败，点重试';
      setBtn(btn, '重试', 'ghost', false);
      notes.textContent = '';
      return;
    }
    var has = !!s.hasUpdate;
    sub.textContent = has
      ? ('发现新版本 v' + s.version + ' · 当前 v' + s.local + ' · ' + fmtSize(s.size))
      : ('已是最新版本 v' + s.local);
    setBtn(btn, has ? '立即更新' : '已最新', has ? 'solid' : 'latest', false);
    notes.textContent = has ? (s.notes || '') : '';
  }

  function setBtn(btn, text, cls, disabled) {
    btn.textContent = text;
    btn.className = 'upd-btn ' + cls;
    btn.disabled = !!disabled;
  }

  function fetchUpdate() {
    var h = host();
    if (!h) { return; } // 浏览器预览不支持
    selfChecking = true;
    renderUpdate();
    h.updateCheck();
  }

  function doSelfUpdate() {
    if (!selfUpdate || !selfUpdate.ok || !selfUpdate.hasUpdate) return;
    var h = host();
    if (!h) return;
    selfDownloading = true;
    $('updProg').className = 'upd-prog on';
    $('updProgBar').style.width = '0%';
    renderUpdate();
    h.updateInstall();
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
    return apps.slice().sort(function (a, b) {
      var ai = rank[a.id], bi = rank[b.id];
      if (ai === undefined && bi === undefined) return 0;
      if (ai === undefined) return 1;
      if (bi === undefined) return -1;
      return ai - bi;
    });
  }

  var editMode = false;
  var dragCard = null;
  var pressTimer = null;
  var pressCard = null;
  var pressPoint = null;

  function setEditMode(on) {
    editMode = !!on;
    var g = $('grid');
    if (g) g.className = 'grid' + (editMode ? ' editing' : '');
  }

  function pointOf(ev) {
    var t = ev.touches && ev.touches[0] ? ev.touches[0] : ev;
    return { x: t.clientX, y: t.clientY };
  }
  function cardAt(g, x, y) {
    var els = g.querySelectorAll('.card');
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
  function bindGridReorder(g) {
    if (g.__reorderBound) return;
    g.__reorderBound = true;
    function beginDrag() {
      if (!pressCard) return;
      dragCard = pressCard;
      setEditMode(true);
      dragCard.classList.add('dragging');
      // 长按进入编辑态后松手会产生一次 click，必须抑制，否则立即退出编辑态
      suppressClick = true;
      if (navigator.vibrate) { try { navigator.vibrate(15); } catch (e) { } }
    }
    function onDown(ev) {
      if (ev.target.tagName === 'BUTTON') return;
      var card = ev.target.closest ? ev.target.closest('.card') : null;
      if (!card) return;
      clearPress();
      pressCard = card;
      pressPoint = pointOf(ev);
      if (editMode) { beginDrag(); return; }
      pressTimer = setTimeout(function () { pressTimer = null; beginDrag(); }, 500);
    }
    function onMove(ev) {
      var p = pointOf(ev);
      if (pressCard && !dragCard && pressPoint &&
          (Math.abs(p.x - pressPoint.x) > 12 || Math.abs(p.y - pressPoint.y) > 12)) clearPress();
      if (!dragCard) return;
      if (ev.cancelable) ev.preventDefault();
      var over = cardAt(g, p.x, p.y);
      var cards = Array.prototype.slice.call(g.querySelectorAll('.card'));
      cards.forEach(function (c) { c.classList.remove('drop-target'); });
      if (over && over !== dragCard) {
        over.classList.add('drop-target');
        var a = cards.indexOf(dragCard), b = cards.indexOf(over);
        if (a >= 0 && b >= 0) {
          if (a < b) g.insertBefore(dragCard, over.nextSibling);
          else g.insertBefore(dragCard, over);
        }
      }
    }
    function onUp() {
      clearPress();
      if (!dragCard) return;
      dragCard.classList.remove('dragging');
      var cards = g.querySelectorAll('.card');
      var ids = [];
      for (var i = 0; i < cards.length; i++) ids.push(cards[i].getAttribute('data-id'));
      saveAppOrder(ids);
      dragCard = null;
      toast('顺序已保存');
    }
    g.addEventListener('touchstart', onDown, { passive: true });
    g.addEventListener('touchmove', onMove, { passive: false });
    g.addEventListener('touchend', onUp);
    g.addEventListener('touchcancel', onUp);
    g.addEventListener('mousedown', onDown);
    window.addEventListener('mousemove', onMove);
    window.addEventListener('mouseup', onUp);
    g.addEventListener('click', function (ev) {
      if (ev.target.tagName === 'BUTTON') return;
      if (suppressClick) { suppressClick = false; ev.stopPropagation(); return; }
      if (editMode) { ev.stopPropagation(); setEditMode(false); }
    }, true);
  }

  function render() {
    renderMarket();
    var g = $('grid');
    setEditMode(false);
    while (g.firstChild) g.removeChild(g.firstChild);
    $('empty').style.display = apps.length ? 'none' : 'block';
    bindGridReorder(g);
    var sortedApps = orderedApps();
    for (var i = 0; i < sortedApps.length; i++) {
      (function (a) {
        var card = document.createElement('div');
        card.className = 'card' + (runningIds[a.id] ? ' running' : '');
        card.setAttribute('data-id', a.id);
        card.appendChild(iconNode(a));

        /* 编辑态删除按钮（长按后出现） */
        var del = document.createElement('button');
        del.className = 'card-del';
        del.textContent = '×';
        del.setAttribute('aria-label', '删除 ' + (a.name || a.id));
        del.title = '删除';
        ['touchstart', 'touchend', 'mousedown', 'mouseup', 'click'].forEach(function (t) {
          del.addEventListener(t, function (e) { e.stopPropagation(); }, false);
        });
        del.addEventListener('click', function (e) {
          e.stopPropagation();
          setEditMode(false);
          askDelete(a);
        }, false);
        card.appendChild(del);

        var nm = document.createElement('div');
        nm.className = 'nm';
        nm.textContent = String(a.name || a.id || '');
        card.appendChild(nm);

        var ver = document.createElement('div');
        ver.className = 'ver';
        ver.textContent = a.version ? 'v' + String(a.version) : '';
        card.appendChild(ver);

        /* 创建桌面快捷方式：点一下由宿主在桌面加图标，点击图标直接打开该应用 */
        var sc = document.createElement('button');
        sc.className = 'shortcut-btn';
        sc.textContent = '⇪';
        sc.setAttribute('aria-label', '添加「' + (a.name || a.id) + '」到桌面');
        sc.title = '添加到桌面';
        function scStop(e) { e.stopPropagation(); }
        ['touchstart', 'touchend', 'mousedown', 'mouseup'].forEach(function (t) {
          sc.addEventListener(t, scStop, false);
        });
        sc.addEventListener('click', function (e) {
          e.stopPropagation();
          var h = host();
          if (!h) { toast('浏览器里预览不支持'); return; }
          var ret = h.shortcut(a.id);
          var msg = '已发送创建请求，看桌面确认';
          try { var r = JSON.parse(ret); if (r && r.msg) msg = r.msg; } catch (err) { }
          toast(msg);
        }, false);
        card.appendChild(sc);

        /* 查看运行时外联域名：静态扫描说"包里写了什么"，这里说"实际连了谁" */
        var netBtn = document.createElement('button');
        netBtn.className = 'net-btn';
        netBtn.textContent = '🌐';
        netBtn.setAttribute('aria-label', '查看「' + (a.name || a.id) + '」的外联记录');
        netBtn.title = '外联记录';
        ['touchstart', 'touchend', 'mousedown', 'mouseup'].forEach(function (t) {
          netBtn.addEventListener(t, scStop, false);
        });
        netBtn.addEventListener('click', function (e) {
          e.stopPropagation();
          showNetlog(a.id, a.name || a.id);
        }, false);
        card.appendChild(netBtn);

        /* 任务管理：运行中的应用带 ✕，用户点 ✕ 才真正关闭（音乐也会停） */
        if (runningIds[a.id]) {
          var x = document.createElement('button');
          x.className = 'run-x';
          x.textContent = '✕';
          x.setAttribute('aria-label', '关闭 ' + (a.name || a.id));
          x.addEventListener('click', function (e) {
            e.stopPropagation();
            var h = host();
            if (h) h.close(a.id);
            delete runningIds[a.id];
            render();
            toast('已关闭「' + (a.name || a.id) + '」');
          }, false);
          card.appendChild(x);

          var dot = document.createElement('div');
          dot.className = 'run-dot';
          dot.textContent = '运行中';
          card.appendChild(dot);
        }

        /* 安全报告入口：点击只看不改，长按仍是删除 */
        var shield = document.createElement('button');
        shield.className = 'scan-badge';
        shield.textContent = '🛡';
        shield.setAttribute('aria-label', '安全报告');
        shield.setAttribute('title', '安全报告');
        ['touchstart', 'touchend', 'mousedown', 'mouseup'].forEach(function (t) {
          shield.addEventListener(t, scStop, false);
        });
        shield.addEventListener('click', function (e) {
          e.stopPropagation();
          showAppReport(a.id);
        }, false);
        card.appendChild(shield);

        bindCard(card, a);
        g.appendChild(card);
      })(sortedApps[i]);
    }
  }

  function openApp(id) {
    var h = host();
    if (h) h.open(id);
  }

  function bindCard(card, app) {
    // 长按/拖动的按键状态统一由 grid 上的 bindGridReorder 处理；
    // 这里只负责「普通点击打开应用」，编辑态下点击一律不打开。
    card.addEventListener('click', function () {
      if (editMode || suppressClick) { suppressClick = false; return; }
      openApp(app.id);
    }, false);
  }

  // ---------- 安装面板 ----------

  function openSheet() {
    $('mask').className = 'mask on';
    $('sheet').className = 'sheet on';
    if (host()) { try { host().setOverlay(true); } catch (e) { } }
  }

  function closeSheet() {
    $('mask').className = 'mask';
    $('sheet').className = 'sheet';
    $('msg').textContent = '';
    $('prog').className = 'prog';
    if (host()) { try { host().setOverlay(false); } catch (e) { } }
  }

  function setTab(name) {
    var tabs = document.querySelectorAll('.tab');
    for (var i = 0; i < tabs.length; i++) {
      tabs[i].className = 'tab' + (tabs[i].getAttribute('data-tab') === name ? ' on' : '');
    }
    $('pane-link').className = 'pane' + (name === 'link' ? ' on' : '');
    $('pane-file').className = 'pane' + (name === 'file' ? ' on' : '');
    $('pane-lan').className = 'pane' + (name === 'lan' ? ' on' : '');
  }

  function refreshLan() {
    var h = host();
    var box = $('lanBox');
    var btn = $('doLan');
    if (!h) { box.textContent = '浏览器里预览不支持'; return; }
    var m = {};
    try { m = JSON.parse(h.meta()); } catch (e) { m = {}; }
    if (m.lanRunning && m.serverSocket) {
      lanUrl = m.serverSocket;
      box.textContent = lanUrl;
      box.className = 'lanbox on';
      btn.textContent = '关闭通道';
      btn.className = 'go ghost';
    } else {
      lanUrl = '';
      box.textContent = '未开启';
      box.className = 'lanbox';
      btn.textContent = '开启上传通道';
      btn.className = 'go';
    }
  }

  // ---------- 存储统计 / 外联日志 ----------

  function showStorage() {
    var h = host();
    if (!h) { toast('浏览器里预览不支持'); return; }
    var out = $('storageOut');
    var raw = h.storage();
    var r = {};
    try { r = JSON.parse(raw || '{}'); } catch (e) { }
    var lines = [];
    lines.push('应用占用合计：' + fmtSizeB(r.appBytes || 0));
    var list = r.apps || [];
    list.forEach(function (a) {
      lines.push('  · ' + (a.id || '?') + '：' + fmtSizeB(a.bytes || 0) + '（' + (a.files || 0) + ' 个文件）');
    });
    lines.push('音乐缓存：' + fmtSizeB(r.musicCacheBytes || 0));
    out.textContent = lines.join('\n');
    out.hidden = false;
  }

  function clearCache() {
    var h = host();
    if (!h) { toast('浏览器里预览不支持'); return; }
    var r = {};
    try { r = JSON.parse(h.clearCache() || '{}'); } catch (e) { }
    toast(r.ok ? ('已清理 ' + (r.removed || 0) + ' 个缓存文件') : '清理失败');
    showStorage();
  }

  /** 查看并配置某应用的外联策略：观察域名 + 允许/白名单/断网 */
  function showNetlog(id, name) {
    var h = host();
    if (!h) { toast('浏览器里预览不支持'); return; }
    var log = {}, pol = {};
    try { log = JSON.parse(h.netlog(id) || '{}'); } catch (e) { }
    try { pol = JSON.parse(h.netpolicy(id) || '{}'); } catch (e) { }
    var observed = log.hosts || [];
    var mode = pol.mode || 'allow';
    var allow = pol.hosts || [];
    $('npTitle').textContent = '外联策略 · ' + (name || id);
    $('npLead').textContent = '决定「' + (name || id) + '」能访问哪些外部域名。同源应用数据不受影响。';
    $('npObserved').textContent = observed.length
      ? '已观察到 ' + observed.length + ' 个外联域名：' + observed.slice(0, 20).join('、')
      : '还没观察到外联域名。';
    var radios = document.querySelectorAll('input[name="npmode"]');
    for (var i = 0; i < radios.length; i++) radios[i].checked = (radios[i].value === mode);
    $('npWl').value = allow.join('\n');
    $('npWlWrap').style.display = mode === 'whitelist' ? '' : 'none';
    for (var j = 0; j < radios.length; j++) {
      radios[j].onchange = (function () {
        $('npWlWrap').style.display = this.value === 'whitelist' ? '' : 'none';
      });
    }
    $('npMask').className = 'mask on';
    $('npSheet').className = 'scan-sheet on';
    try { h.setOverlay(true); } catch (e) { }
    $('npSave').onclick = function () {
      var sm = '';
      for (var k = 0; k < radios.length; k++) if (radios[k].checked) sm = radios[k].value;
      var lines = $('npWl').value.split(/\r?\n/).map(function (s) { return s.trim(); })
        .filter(function (s) { return !!s; });
      var res = {};
      try { res = JSON.parse(h.setNetpolicy(JSON.stringify({ app: id, mode: sm, hosts: lines })) || '{}'); } catch (e) { }
      closeNetPolicy();
      toast(res.ok ? '外联策略已保存' : ('保存失败：' + (res.msg || '未知错误')));
    };
    $('npCancel').onclick = closeNetPolicy;
  }

  function closeNetPolicy() {
    $('npMask').className = 'mask';
    $('npSheet').className = 'scan-sheet';
    try { host().setOverlay(false); } catch (e) { }
  }

  // ---------- 交互绑定 ----------

  function bind() {
    var langBtn = $('langBtn');
    if (langBtn) langBtn.addEventListener('click', toggleLang, false);
    var themeBtn = $('themeBtn');
    if (themeBtn) themeBtn.addEventListener('click', toggleTheme, false);

    if ($('btnStorage')) $('btnStorage').addEventListener('click', showStorage, false);
    if ($('btnClearCache')) $('btnClearCache').addEventListener('click', clearCache, false);
    if ($('btnDiag')) $('btnDiag').addEventListener('click', function () {
      var r = {};
      try { r = JSON.parse(host().diagnostics() || '{}'); } catch (e) { }
      var out = $('storageOut');
      var text = (r.text || '（暂无日志）') + '\n版本 ' + (r.version || '?') + ' · SDK ' + (r.sdk || '?');
      out.textContent = '诊断报告（点「复制」可贴给开发者）：\n' + text;
      out.hidden = false;
      setMainView('about');
      // 追加一个复制按钮（首次点击时创建）
      var cp = $('btnCopyDiag');
      if (!cp) {
        cp = document.createElement('button');
        cp.id = 'btnCopyDiag';
        cp.className = 'go ghost';
        cp.textContent = '复制诊断报告';
        out.parentNode.insertBefore(cp, out.nextSibling);
        var ex = document.createElement('button');
        ex.id = 'btnExportDiag';
        ex.className = 'go ghost';
        ex.textContent = '导出诊断文件';
        out.parentNode.insertBefore(ex, cp.nextSibling);
      }
      cp.onclick = function () {
        try { host().copyText(text); toast('已复制到剪贴板'); } catch (e) { toast('复制失败'); }
      };
      var ex = $('btnExportDiag');
      ex.onclick = function () {
        try { toast(host().exportDiag(text) === 'true' ? '已打开文件分享' : '导出失败'); }
        catch (e) { toast('导出失败'); }
      };
    }, false);
    if ($('btnBackup')) $('btnBackup').addEventListener('click', function () {
      var r = {};
      try { r = JSON.parse(host().backup() || '{}'); } catch (e) { }
      toast(r.msg || '备份已开始');
    }, false);
    if ($('btnRestore')) $('btnRestore').addEventListener('click', function () {
      host().restore();
    }, false);

    var mainTabs = document.querySelectorAll('.main-tab');
    for (var i = 0; i < mainTabs.length; i++) {
      (function (t) {
        t.addEventListener('click', function () { setMainView(t.getAttribute('data-view')); }, false);
      })(mainTabs[i]);
    }

    if ($('mktUpdateAll')) $('mktUpdateAll').addEventListener('click', updateAll, false);
    $('mktRefresh').addEventListener('click', function () {
      var btn = this;
      if (btn.className.indexOf('spin') >= 0) return;
      if (!host()) { toast('浏览器里预览不支持'); return; }
      btn.className = 'mkt-refresh spin';
      fetchMarket(true);
      toast('正在刷新应用市场…');
    }, false);

    $('vaultGo').addEventListener('click', doUnlock, false);

    if ($('vuAdd')) {
      $('vuAdd').addEventListener('click', function () { doVaultMod('add'); }, false);
      $('vuPassBtn').addEventListener('click', function () { doVaultMod('passwd'); }, false);
      $('vuDel').addEventListener('click', function () { doVaultMod('del'); }, false);
      $('vuCopy').addEventListener('click', function () {
        var t = $('vuExport');
        t.select();
        try { document.execCommand('copy'); toast('已复制 meta.json'); }
        catch (e) { toast('请长按选择复制'); }
      }, false);
    }

    $('vaultLockBtn').addEventListener('click', function () {
      var h = host();
      if (!h) return;
      try { h.vaultLock(); } catch (e) { }
      vault = { unlocked: false, user: '', count: 0 };
      vaultApps = [];
      vaultBusy = false;
      $('vaultPass').value = '';
      renderVault();
      toast('已锁定私有市场');
    }, false);

    var vEnter = function (e) { if (e && e.key === 'Enter') doUnlock(); };
    $('vaultUser').addEventListener('keydown', vEnter, false);
    $('vaultPass').addEventListener('keydown', vEnter, false);

    $('mktSearch').addEventListener('input', function () {
      marketQuery = this.value;
      renderMarket();
    }, false);

    $('add').addEventListener('click', function () {
      openSheet();
      refreshLan();
    }, false);

    function onUpdateAction() {
      var s = selfUpdate;
      if (selfChecking || selfDownloading) return;
      if (s && s.ok && s.hasUpdate) doSelfUpdate();
      else fetchUpdate();
    }
    $('updBtn').addEventListener('click', onUpdateAction, false);
    if ($('updIcon')) $('updIcon').addEventListener('click', onUpdateAction, false);

    $('mask').addEventListener('click', closeSheet, false);
    $('scanMask').addEventListener('click', function () {
      if (scanToken && host()) host().installCancel(scanToken);
      scanToken = null;
      closeScan();
    }, false);

    var tabs = document.querySelectorAll('.tab');
    for (var i = 0; i < tabs.length; i++) {
      (function (t) {
        t.addEventListener('click', function () { setTab(t.getAttribute('data-tab')); }, false);
      })(tabs[i]);
    }

    $('doLink').addEventListener('click', function () {
      var v = $('url').value.trim();
      if (!v) { toast('先填个地址'); return; }
      if (!/^https?:\/\//i.test(v)) { toast('地址要以 http:// 或 https:// 开头'); return; }
      var h = host();
      if (!h) { toast('浏览器里预览不支持'); return; }
      $('prog').className = 'prog on';
      $('progBar').style.width = '0%';
      $('msg').textContent = '正在连接…';
      h.installUrl(v);
    }, false);

    $('doPick').addEventListener('click', function () {
      var h = host();
      if (!h) { toast('浏览器里预览不支持'); return; }
      h.pick();
    }, false);

    $('doLan').addEventListener('click', function () {
      var h = host();
      if (!h) { toast('浏览器里预览不支持'); return; }
      if (lanUrl) {
        h.serverStop();
        setTimeout(refreshLan, 120);
        toast('通道已关闭');
        return;
      }
      var r = {};
      try { r = JSON.parse(h.serverStart()); } catch (e) { r = {}; }
      if (r.ok) {
        setTimeout(refreshLan, 100);
        toast('通道已开启');
      } else {
        toast(r.msg || '开启失败');
      }
    }, false);

    $('preCancel').addEventListener('click', function () {
      pendingInstall = null; closePre();
    }, false);
    $('preOk').addEventListener('click', function () {
      var arg = pendingInstall;
      pendingInstall = null; closePre();
      if (!arg || !host()) return;
      openSheet();
      $('prog').className = 'prog on';
      $('progBar').style.width = '0%';
      $('msg').textContent = '正在下载…';
      host().installUrl(JSON.stringify(arg));
    }, false);
    $('preMask').addEventListener('click', function () { pendingInstall = null; closePre(); }, false);

    $('dlgNo').addEventListener('click', function () {
      pendingDelete = null;
      $('dlg').className = 'dlg';
      if (host()) { try { host().setOverlay(false); } catch (e) { } }
    }, false);

    $('dlgYes').addEventListener('click', function () {
      var id = pendingDelete && pendingDelete.id;
      pendingDelete = null;
      $('dlg').className = 'dlg';
      if (host()) { try { host().setOverlay(false); } catch (e) { } }
      if (id && host()) host().remove(id);
    }, false);
  }

  function askDelete(app) {
    pendingDelete = app;
    $('dlgText').textContent = '删除「' + (app.name || app.id) + '」？\n再装回来存档还在。';
    $('dlg').className = 'dlg on';
    if (host()) { try { host().setOverlay(true); } catch (e) { } }
  }

  // ---------- 安全扫描 ----------

  var scanToken = null;

  function closeScan() {
    $('scanMask').className = 'mask';
    $('scanSheet').className = 'scan-sheet';
    if (host()) { try { host().setOverlay(false); } catch (e) { } }
  }

  function scanLevelText(level) {
    if (level === 'high') return '高风险';
    if (level === 'medium') return '需注意';
    return '低风险';
  }
  function lvShort(level) {
    return level === 'high' ? '高' : (level === 'medium' ? '中' : '低');
  }
  function fmtSizeB(n) {
    n = Number(n) || 0;
    return n >= 1048576 ? (n / 1048576).toFixed(1) + ' MB'
      : (n >= 1024 ? Math.round(n / 1024) + ' KB' : n + ' B');
  }

  /** 渲染扫描报告（安装确认 / 已装应用回看共用） */
  function renderScan(report, title, onConfirm, onCancel) {
    var scan = report.scan || {};
    var level = scan.level || 'low';
    var zh = window.OM_LANG === 'zh';
    var lead = $('scanLead');
    lead.textContent = '';
    var b = document.createElement('b');
    b.textContent = scanLevelText(level);
    lead.appendChild(b);
    lead.appendChild(document.createTextNode(
      ' · 评分 ' + (scan.score || 0) + '/100 · 扫描 ' + (scan.filesScanned || 0) + ' 个文本文件'));
    var titleEl = $('scanSheet').querySelector('h2');
    titleEl.textContent = title || '安全扫描结果';

    // 来源信任分级
    var trust = $('scanTrust');
    trust.textContent = '';
    if (scan.trust) {
      var trusted = !!scan.trusted;
      var tag = document.createElement('span');
      tag.className = 'trust-tag ' + (trusted ? 'ok' : 'warn');
      tag.textContent = trusted ? '来源可信' : '来源需谨慎';
      trust.appendChild(tag);
      var srcName = { builtin: '内置', vault: '私有市场', market: '公开市场', external: '外部/本地文件' }[scan.trust] || scan.trust;
      trust.appendChild(document.createTextNode(' · ' + srcName));
    }

    // 升级变更说明
    var changes = $('scanChanges');
    changes.textContent = '';
    if (report.changes && report.changes.upgrade) {
      var c = report.changes;
      var d = Number(c.deltaBytes) || 0;
      changes.textContent = '本次更新：v' + (c.fromVersion || '?') + ' → v' + (c.toVersion || '?') +
        ' · 体积 ' + (d >= 0 ? '+' : '−') + fmtSizeB(Math.abs(d));
      changes.className = 'scan-changes on';
    } else {
      changes.className = 'scan-changes';
    }

    // 能力清单：声明的 + 检测到的（按类别聚合）
    var caps = $('scanCaps');
    caps.textContent = '';
    var capData = scan.caps || {};
    var detected = capData.detected || [];
    var declared = capData.declared || [];
    if (detected.length || declared.length) {
      var h = document.createElement('div');
      h.className = 'scan-caps-h';
      h.textContent = '能力清单（声明 + 检测到）';
      caps.appendChild(h);
      var grid = document.createElement('div');
      grid.className = 'scan-caps-grid';
      var seen = {};
      function addCap(cap, isDeclared) {
        var key = cap.code;
        if (!key || seen[key]) return;
        seen[key] = 1;
        var chip = document.createElement('span');
        chip.className = 'cap-chip ' + (cap.level || 'low') + (isDeclared ? ' declared' : '');
        var label = zh ? (cap.zh || cap.en) : (cap.en || cap.zh);
        var cnt = Number(cap.count) || 1;
        chip.textContent = (isDeclared ? '声明·' : '') + (label || cap.code) + (cnt > 1 ? ' ×' + cnt : '');
        if (cap.detail) chip.title = cap.detail;
        grid.appendChild(chip);
      }
      declared.forEach(function (c) { addCap(c, true); });
      detected.forEach(function (c) { addCap(c, false); });
      caps.appendChild(grid);
    }

    var hosts = $('scanHosts');
    hosts.textContent = '';
    var ha = scan.hosts || [];
    if (ha.length) {
      hosts.appendChild(document.createTextNode('外联域名：' + ha.slice(0, 12).join('、') + (ha.length > 12 ? ' 等' : '')));
    }

    var list = $('scanList');
    list.textContent = '';
    var fs = scan.findings || [];
    if (!fs.length) {
      var none = document.createElement('div');
      none.className = 'scan-row';
      none.textContent = '未发现明显风险项（这不代表绝对安全）。';
      list.appendChild(none);
    }
    for (var i = 0; i < fs.length && i < 40; i++) {
      var f = fs[i];
      var fLevel = f.level || level; // 每条用自己的等级，不再用全局等级一刀切
      var row = document.createElement('div');
      row.className = 'scan-row';
      var t = document.createElement('div');
      t.className = 'scan-row-t';
      var lv = document.createElement('span');
      lv.className = 'lv ' + fLevel;
      lv.textContent = lvShort(fLevel);
      t.appendChild(lv);
      t.appendChild(document.createTextNode((zh ? (f.zh || f.en) : (f.en || f.zh)) || f.code));
      var fc = Number(f.count) || 0;
      if (fc > 1) {
        var cnt = document.createElement('span');
        cnt.className = 'scan-count';
        cnt.textContent = ' ×' + fc;
        t.appendChild(cnt);
      }
      row.appendChild(t);
      var ff = document.createElement('div');
      ff.className = 'scan-row-f';
      // v3 起 findings 按 code 聚合：files 是去重后的文件列表，旧报告仍是单个 file
      var fl = f.files && f.files.length ? f.files : (f.file ? [f.file] : []);
      ff.textContent = fl.length ? fl.slice(0, 3).join('、') + (fl.length > 3 ? ' 等' : '') : '';
      row.appendChild(ff);
      list.appendChild(row);
    }

    // 「低风险不再提示」只在安装确认（有 onConfirm）且低风险时显示
    var skipWrap = $('scanSkipWrap');
    if (onConfirm && level === 'low' && host()) {
      skipWrap.style.display = '';
      $('scanSkip').checked = api.getSkipLowRisk();
    } else {
      skipWrap.style.display = 'none';
    }

    var okBtn = $('scanOk'), noBtn = $('scanCancel');
    okBtn.onclick = function () {
      if (onConfirm && level === 'low' && $('scanSkip').checked && host()) api.setSkipLowRisk(true);
      onConfirm ? onConfirm() : closeScan();
    };
    noBtn.onclick = onCancel || function () { closeScan(); };
    okBtn.textContent = onConfirm ? '仍然安装' : '知道了';
    okBtn.className = onConfirm ? 'go danger' : 'go';
    noBtn.textContent = onCancel ? '取消安装' : '关闭';
    noBtn.className = 'go ghost';

    $('scanMask').className = 'mask on';
    $('scanSheet').className = 'scan-sheet on';
    if (host()) { try { host().setOverlay(true); } catch (e) { } }
  }

  function showInstallScan(r) {
    scanToken = r.token || null;
    renderScan(r, '安装前安全扫描', function () {
      closeScan();
      if (scanToken && host()) host().installConfirm(scanToken);
      scanToken = null;
    }, function () {
      closeScan();
      if (scanToken && host()) host().installCancel(scanToken);
      $('msg').textContent = '已取消安装';
      toast('已取消安装');
      scanToken = null;
    });
  }

  function showAppReport(id) {
    var h = host();
    if (!h) return;
    var raw = h.scanReport(id);
    var r = {};
    try { r = JSON.parse(raw || '{}'); } catch (e) { }
    if (!r.ok) { toast('拿不到这份报告'); return; }
    renderScan(r, '安全报告 · ' + id, null, null);
  }

  // ---------- 供 Java 回调 ----------

  window.BoxUI = {
    onMarket: function (r) {
      marketLoaded = true;
      var btn = $('mktRefresh');
      if (btn) btn.className = 'mkt-refresh';
      if (r && r.ok && r.apps) {
        marketApps = r.apps;
      } else {
        marketApps = [];
      }
      renderMarket();
    },
    onScan: function (r) {
      $('prog').className = 'prog';
      $('progBar').style.width = '0%';
      if (r && r.needConfirm) showInstallScan(r);
    },
    onProgress: function (pct) {
      $('prog').className = 'prog on';
      $('progBar').style.width = pct + '%';
      $('msg').textContent = '下载中 ' + pct + '%';
    },
    onResult: function (r) {
      $('prog').className = 'prog';
      $('progBar').style.width = '0%';
      var ok = r && r.ok;
      var msg = (r && r.msg) || (ok ? '完成' : '失败');
      $('msg').textContent = msg;
      toast(msg);
      if (ok) {
        $('url').value = '';
        load();
        fetchMarket();
        if (vault.unlocked) refreshVault();
        setTimeout(closeSheet, 600);
      }
    },
    onVault: function (r) {
      vaultBusy = false;
      var go = $('vaultGo');
      if (go) { go.disabled = false; go.textContent = '解锁私有市场'; }
      if (r && r.unlocked) {
        vault = { unlocked: true, user: r.user || '', count: r.count || 0 };
        if (r.apps) vaultApps = r.apps;
        if (r.msg) toast(r.msg);
        if (r.ok && !r.apps && host()) { try { host().vaultList(); } catch (e) { } }
      } else {
        vault = { unlocked: false, user: '', count: 0 };
        vaultApps = [];
        if (r && r.msg && r.msg !== 'locked') toast(r.msg);
      }
      renderVault();
    },
    onVaultUsers: function (r) {
      vaultBusy = false;
      if (!r || !r.ok) { toast(r && r.msg ? r.msg : '操作失败'); return; }
      renderVaultUsers(r.users || []);
      toast(r.msg || '完成');
      var out = $('vuExport'), cp = $('vuCopy');
      if (out) {
        if (r.meta) { out.value = r.meta; out.hidden = false; if (cp) cp.hidden = false; }
        else { out.hidden = true; if (cp) cp.hidden = true; }
      }
      if (r.saved) $('vuToken').value = ''; // 用过的 PAT 立刻从界面清掉
      $('vuPass').value = '';
    },
    onPickRefresh: function () {
      load();
      fetchMarket();
      toast('收到新包');
    },
    /* 宿主推送：运行中的应用变了（打开/关闭/最小化） */
    onRunning: function (list) {
      runningIds = {};
      var arr = list || [];
      for (var i = 0; i < arr.length; i++) runningIds[arr[i].id] = { name: arr[i].name };
      render();
    },
    onBatchUpdate: function (r) {
      toast((r && r.msg) || '批量更新完成');
      load();
      fetchMarket();
    },
    onSelfUpdate: function (r) {
      selfChecking = false;
      selfUpdate = r;
      renderUpdate();
      if (r && r.ok && r.hasUpdate) toast('发现小盒子新版本 v' + r.version);
    },
    onSelfUpdateProgress: function (pct) {
      $('updProg').className = 'upd-prog on';
      $('updProgBar').style.width = pct + '%';
      $('updSub').textContent = '正在下载新版本… ' + pct + '%';
    },
    onSelfInstall: function (r) {
      selfDownloading = false;
      $('updProg').className = 'upd-prog';
      $('updProgBar').style.width = '0%';
      var msg = (r && r.msg) || (r && r.ok ? '完成' : '失败');
      toast(msg);
      if (!r || !r.ok) {
        renderUpdate();
      } else {
        $('updSub').textContent = '正在安装，稍后自动重启…';
        setBtn($('updBtn'), '安装中', 'ghost', true);
      }
    }
  };

  // 返回键交给宿主：应用内按返回回盒子
  window.__onHostBack = function () {
    if (host()) host().home();
  };

  /* 应用内改了缓存后由宿主通知，刷新已打开的存储面板 */
  window.BoxUI.onStorageChanged = function () {
    var out = $('storageOut');
    if (out && !out.hidden) showStorage();
  };

  window.BoxUI.closeOverlays = function () {
    if ($('dlg').className.indexOf('on') >= 0) {
      pendingDelete = null;
      $('dlg').className = 'dlg';
    }
    if ($('sheet').className.indexOf('on') >= 0) closeSheet();
    if ($('scanSheet').className.indexOf('on') >= 0) {
      scanToken = null;
      closeScan();
    }
  };

  syncTheme();
  syncLangBtn();
  bind();
  load();
  fetchMarket();
  renderUpdate();
  // 进入启动器就自动检查一次更新；有新版再提示，不打扰（无新版不弹窗）
  if (host()) setTimeout(fetchUpdate, 600);

  var h = host();
  if (h) {
    try {
      var m = JSON.parse(h.meta());
      $('foot').textContent = '小盒子 v' + m.version + ' · OpenMini · 包体独立，装完即玩';
      if ($('aboutVerZh')) $('aboutVerZh').textContent = 'v' + m.version;
      if ($('aboutVerEn')) $('aboutVerEn').textContent = 'v' + m.version;
    } catch (e) { /* 忽略 */ }
  }

  window.addEventListener('focus', load, false);
})();
