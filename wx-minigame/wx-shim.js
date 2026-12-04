/*
 * wx-shim.js — OpenMini 微信小游戏兼容层
 *
 * 让微信小游戏代码包（game.js + js/*.js）原样运行在 OpenMini 的 WebView / iframe 中。
 * 提供两部分能力：
 *   1) wx.* API 到 Web API 的映射（Canvas / 触摸 / 存储 / 音频 / 安全区 / 分享）
 *   2) 浏览器端 CommonJS require + 串行脚本加载器（小游戏用 require('./js/xxx.js')）
 *
 * 不依赖宿主改造：任何能加载 index.html 的 WebView 都能用。
 * 用法见同目录 index.html，或 openmini-apps/xiangqi/minigame/。
 */
(function () {
  'use strict';

  var modules = {};
  var files = {};        // 虚拟文件系统：wxfile:// 路径 -> base64
  var canvas = null;
  var touchHandler = null;
  var shareHandler = null;

  function baseKey(p) {
    return String(p).replace(/.*\//, '').replace(/\.js$/, '');
  }

  // ---------- 模块系统 ----------
  window.__omModules = modules;

  // 小游戏代码里的 require('./js/bundle.js') 走这里。
  // bundle.js / shennian.js 同时挂了 window 全局，做兜底兼容。
  window.require = function (p) {
    var k = baseKey(p);
    var m = modules[k];
    if (m !== undefined) return m;
    if (k === 'bundle' && window.XQ) return { XQ: window.XQ };
    if (k === 'shennian' && window.ShenNian) return { ShenNian: window.ShenNian };
    if (k === 'reward-ad' && window.__OMRewardAd) return window.__OMRewardAd;
    throw new Error('[wx-shim] 模块未加载: ' + p);
  };

  if (typeof window.GameGlobal === 'undefined') window.GameGlobal = window;

  // ---------- wx API ----------
  var wx = {};
  wx.env = { USER_DATA_PATH: 'wxfile://usr' };

  wx.getSystemInfoSync = function () {
    return {
      windowWidth: window.innerWidth || 375,
      windowHeight: window.innerHeight || 667,
      screenWidth: (window.screen && window.screen.width) || 375,
      screenHeight: (window.screen && window.screen.height) || 667,
      pixelRatio: window.devicePixelRatio || 1,
      platform: 'devtools'
    };
  };

  // 安全区：用 CSS env(safe-area-inset-top) 探测，兼容刘海屏 / 挖孔屏。
  wx.getWindowInfo = function () {
    var top = 0;
    try {
      var probe = document.createElement('div');
      probe.style.cssText = 'position:fixed;top:0;left:0;padding-top:env(safe-area-inset-top,0px);visibility:hidden;pointer-events:none;';
      document.body.appendChild(probe);
      top = parseFloat(window.getComputedStyle(probe).paddingTop) || 0;
      document.body.removeChild(probe);
    } catch (e) { /* 不支持 env() 时按 0 处理 */ }
    var info = wx.getSystemInfoSync();
    info.safeArea = { left: 0, top: top, right: info.windowWidth, bottom: info.windowHeight };
    return info;
  };

  // 小游戏的 createCanvas 是「全屏画布」，Web 侧创建一个铺满视口的 canvas。
  wx.createCanvas = function () {
    if (canvas) return canvas;
    canvas = document.createElement('canvas');
    canvas.setAttribute('data-om-minigame-canvas', '1');
    canvas.style.cssText = 'position:fixed;left:0;top:0;width:100%;height:100%;display:block;touch-action:none;z-index:1;';
    (document.body || document.documentElement).appendChild(canvas);
    bindTouch();
    return canvas;
  };

  function bindTouch() {
    if (!canvas || canvas.__omBound) return;
    canvas.__omBound = true;

    function emit(clientX, clientY) {
      if (!touchHandler) return;
      var r = canvas.getBoundingClientRect();
      var t = {
        clientX: clientX - r.left,
        clientY: clientY - r.top,
        pageX: clientX, pageY: clientY,
        identifier: 0, target: canvas
      };
      touchHandler({ touches: [t], changedTouches: [t], timeStamp: Date.now() });
    }

    canvas.addEventListener('touchstart', function (e) {
      if (e.touches && e.touches.length) {
        emit(e.touches[0].clientX, e.touches[0].clientY);
        if (e.cancelable) e.preventDefault();
      }
    }, { passive: false });

    // 桌面预览用鼠标单点模拟触摸
    canvas.addEventListener('mousedown', function (e) {
      emit(e.clientX, e.clientY);
    });
  }

  wx.onTouchStart = function (cb) { touchHandler = cb; bindTouch(); };
  wx.onTouchEnd = function () {};
  wx.onTouchMove = function () {};
  wx.onTouchCancel = function () {};

  // 存储：直接复用宿主 shim.js 已按 app id 隔离的 localStorage。
  wx.getStorageSync = function (k) {
    try { return window.localStorage.getItem(String(k)) || ''; } catch (e) { return ''; }
  };
  wx.setStorageSync = function (k, v) {
    try { window.localStorage.setItem(String(k), String(v)); } catch (e) {}
  };
  wx.removeStorageSync = function (k) {
    try { window.localStorage.removeItem(String(k)); } catch (e) {}
  };
  wx.clearStorageSync = function () {
    try { window.localStorage.clear(); } catch (e) {}
  };

  // 虚拟文件系统：小游戏把 base64 WAV 写到 USER_DATA_PATH，这里只存在内存里。
  wx.getFileSystemManager = function () {
    return {
      accessSync: function (p) {
        if (!Object.prototype.hasOwnProperty.call(files, p)) {
          var e = new Error('file not found: ' + p);
          e.errno = -1;
          throw e;
        }
      },
      writeFileSync: function (p, data) { files[p] = data; },
      readFileSync: function (p) { return files[p]; },
      unlinkSync: function (p) { delete files[p]; }
    };
  };

  // InnerAudioContext：把 wxfile:// 路径解析成 data URI，用 HTMLAudioElement 播放。
  wx.createInnerAudioContext = function () {
    var audio = new Audio();
    audio.preload = 'auto';
    var srcPath = '';
    var ctx = {
      volume: 1,
      obeyMuteSwitch: true,
      autoplay: false,
      play: function () {
        try {
          var p = audio.play();
          if (p && typeof p.catch === 'function') p.catch(function () {});
        } catch (e) {}
      },
      stop: function () { try { audio.pause(); audio.currentTime = 0; } catch (e) {} },
      pause: function () { try { audio.pause(); } catch (e) {} },
      destroy: function () { try { audio.pause(); audio.src = ''; } catch (e) {} },
      onError: function () {},
      onCanplay: function () {},
      onPlay: function () {},
      onEnded: function () {}
    };
    Object.defineProperty(ctx, 'src', {
      get: function () { return srcPath; },
      set: function (v) {
        srcPath = v;
        var b64 = files[v];
        if (b64) audio.src = 'data:audio/wav;base64,' + b64;
        else audio.src = v;
        if (typeof ctx.volume === 'number') audio.volume = ctx.volume;
      }
    });
    return ctx;
  };

  // 分享：Web 侧无微信菜单，保存回调供宿主/页面调用。
  wx.showShareMenu = function () {};
  wx.hideShareMenu = function () {};
  wx.onShareAppMessage = function (cb) { shareHandler = cb; };
  wx.showToast = function () {};
  wx.vibrateShort = function () {};
  wx.setNavigationBarTitle = function () {};
  // 注意：故意不提供 showModal / createRewardedVideoAd。
  // reward-ad.js 在未配置广告位时会走「无 showModal → 直接赠送」的演示分支。

  window.wx = wx;
  window.__omShareHandler = function () { return shareHandler ? shareHandler() : {}; };

  // ---------- 串行脚本加载器 ----------
  function loadSeq(paths, i, done, fail) {
    if (i >= paths.length) { if (done) done(); return; }

    var src = paths[i];
    // 每个脚本执行时拿到独立的 module 对象，执行后收集 module.exports。
    window.module = { exports: {} };
    window.exports = window.module.exports;

    var s = document.createElement('script');
    s.src = src;
    s.onload = function () {
      modules[baseKey(src)] = window.module.exports;
      // 兜底：bundle / shennian 同时挂了 window 全局
      if (window.XQ) { modules.bundle = { XQ: window.XQ }; window.GameGlobal.XQ = window.XQ; }
      if (window.ShenNian) { modules.shennian = { ShenNian: window.ShenNian }; window.GameGlobal.ShenNian = window.ShenNian; }
      loadSeq(paths, i + 1, done, fail);
    };
    s.onerror = function () {
      if (fail) fail(new Error('[wx-shim] 加载失败: ' + src));
    };
    (document.head || document.body).appendChild(s);
  }

  window.OMMiniGame = {
    load: function (paths, done, fail) { loadSeq(paths, 0, done, fail); },
    modules: modules,
    files: files,
    wx: wx
  };
})();
