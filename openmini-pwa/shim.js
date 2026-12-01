/*
 * shim.js — 注入到每个应用页面的最前面
 *
 * 作用：把 localStorage / sessionStorage 换成「按 app id 隔离」的实现。
 * 浏览器里没法像 Android 那样给每个应用一个虚拟域名，所以用这一层把
 * 存档命名空间隔开；升级同 id 的应用不会清存档。
 *
 * 优先级：
 *   1) 同源 iframe → 直接用宿主 window.__om.store(id) 的活对象（同步、可落 IndexedDB）
 *   2) 否则退化成宿主 origin 下 __om__store__<id> 的 localStorage 前缀
 */
(function () {
  'use strict';

  var el = document.currentScript;
  var id = el && el.getAttribute('data-om-id');
  if (!id) return;

  var data;
  var flush;

  function hostBridge() {
    try {
      var p = window.parent;
      if (p && p !== window && p.__om && typeof p.__om.store === 'function') return p;
    } catch (e) { /* 跨域就放弃 */ }
    return null;
  }

  var host = hostBridge();
  var bridge = null;
  if (host) {
    try { bridge = host.__om; } catch (e) { bridge = null; }
  }

  if (bridge && typeof bridge.store === 'function') {
    data = bridge.store(id);
    flush = function () { bridge.save(id); };
  } else {
    var KEY = '__om__store__' + id;
    data = {};
    try {
      data = JSON.parse(window.localStorage.getItem(KEY) || '{}') || {};
    } catch (e) { data = {}; }
    var timer = null;
    flush = function () {
      if (timer) return;
      timer = setTimeout(function () {
        timer = null;
        try { window.localStorage.setItem(KEY, JSON.stringify(data)); } catch (e) { /* quota */ }
      }, 200);
    };
  }

  function makeStorage(obj, onChange) {
    var api = {
      getItem: function (k) {
        k = String(k);
        return Object.prototype.hasOwnProperty.call(obj, k) ? obj[k] : null;
      },
      setItem: function (k, v) {
        obj[String(k)] = String(v);
        onChange();
      },
      removeItem: function (k) {
        delete obj[String(k)];
        onChange();
      },
      clear: function () {
        for (var k in obj) {
          if (Object.prototype.hasOwnProperty.call(obj, k)) delete obj[k];
        }
        onChange();
      },
      key: function (i) {
        var ks = Object.keys(obj);
        i = Number(i);
        return i >= 0 && i < ks.length ? ks[i] : null;
      }
    };
    Object.defineProperty(api, 'length', {
      get: function () { return Object.keys(obj).length; }
    });

    // 支持 localStorage.foo = 'bar' 这种属性写法
    if (typeof Proxy === 'function') {
      return new Proxy(api, {
        get: function (t, k) {
          if (typeof k === 'string' && !(k in t) && Object.prototype.hasOwnProperty.call(obj, k)) {
            return obj[k];
          }
          return t[k];
        },
        set: function (t, k, v) {
          if (typeof k === 'string' && !(k in t)) {
            obj[k] = String(v);
            onChange();
            return true;
          }
          t[k] = v;
          return true;
        },
        deleteProperty: function (t, k) {
          delete obj[k];
          onChange();
          return true;
        },
        has: function (t, k) {
          return (k in t) || Object.prototype.hasOwnProperty.call(obj, k);
        },
        ownKeys: function () { return Object.keys(obj); },
        getOwnPropertyDescriptor: function (t, k) {
          if (Object.prototype.hasOwnProperty.call(obj, k)) {
            return { value: obj[k], enumerable: true, configurable: true, writable: true };
          }
          return Object.getOwnPropertyDescriptor(t, k);
        }
      });
    }
    return api;
  }

  var ls = makeStorage(data, flush);
  var ss = makeStorage({}, function () { /* 会话级，不落盘 */ });

  function override(name, value) {
    try {
      Object.defineProperty(window, name, { configurable: true, get: function () { return value; } });
    } catch (e) {
      try { window[name] = value; } catch (e2) { /* 放弃 */ }
    }
  }

  override('localStorage', ls);
  override('sessionStorage', ss);

  // 运行时外联日志 + 策略拦截：包裹 fetch / XHR，先按宿主策略判断是否放行，再上报域名
  function policyHost(u) {
    // 代理路径按真实目标判定
    var proxy = String(u).match(/[?&]u=([^&]+)/);
    if (proxy) {
      try { return new URL(decodeURIComponent(proxy[1])).host; } catch (e) { }
    }
    return u.host;
  }

  function isBlocked(u) {
    if (!bridge || typeof bridge.netpolicy !== 'function') return false;
    var pol;
    try { pol = bridge.netpolicy(id); } catch (e) { return false; }
    if (!pol || !pol.mode || pol.mode === 'allow') return false;
    var h = policyHost(u);
    if (!h) return false;
    if (pol.mode === 'block') return true;
    if (pol.mode === 'whitelist') {
      var list = pol.hosts || [];
      for (var i = 0; i < list.length; i++) {
        var allow = String(list[i]).toLowerCase();
        if (allow.charAt(0) === '*') allow = allow.slice(1); // *.example.com → example.com
        if (h === allow || h.slice(-(allow.length + 1)) === '.' + allow) return false;
      }
      return true;
    }
    return false;
  }

  function recordHost(url) {
    if (!bridge || typeof bridge.netlog !== 'function') return;
    try {
      var u = new URL(String(url), location.href);
      if (u.host === location.host) return; // 同源（含 __om__/proxy）不算外联
      bridge.netlog(id, policyHost(u));
    } catch (e) { }
  }
  try {
    if (typeof window.fetch === 'function') {
      var origFetch = window.fetch;
      override('fetch', function (input, init) {
        var url = typeof input === 'string' ? input : (input && input.url);
        try {
          var u = new URL(String(url), location.href);
          if (isBlocked(u)) {
            return Promise.reject(new TypeError('blocked by OpenMini network policy'));
          }
          recordHost(url);
        } catch (e) { if (e && e.name === 'TypeError' && /blocked/.test(e.message)) throw e; }
        return origFetch.apply(this, arguments);
      });
    }
    if (window.XMLHttpRequest && window.XMLHttpRequest.prototype) {
      var origOpen = window.XMLHttpRequest.prototype.open;
      window.XMLHttpRequest.prototype.open = function (method, url) {
        try {
          var u = new URL(String(url), location.href);
          if (isBlocked(u)) throw new Error('blocked by OpenMini network policy');
          recordHost(url);
        } catch (e) { if (/blocked by OpenMini/.test(e.message)) throw e; }
        return origOpen.apply(this, arguments);
      };
    }
  } catch (e) { /* 钩子失败不影响应用 */ }

  // 标记一下，方便应用/调试识别运行环境
  try {
    window.__OPENMINI__ = { id: id, web: true, version: '1.0.0' };
  } catch (e) { /* ignore */ }
})();
