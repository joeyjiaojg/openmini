/*
 * i18n-runtime.js — OpenMini render-time translation layer
 *
 * 默认英文；仅当系统/浏览器语言为 zh* 时显示中文（原样，不翻译）。
 * 用户可通过界面上的语言按钮切换；偏好写入 cookie + localStorage，下次启动沿用。
 * 注入到启动器与每个应用页面，在 DOM 渲染时把中文界面文案替换为英文。
 * 数据类内容（应用名/歌名/新闻正文/词库/棋牌字）用 data-om-i18n-skip 标记可跳过。
 */
(function () {
  'use strict';
  if (window.__omI18nReady) return;
  window.__omI18nReady = true;

  function readCookie(name) {
    try {
      var parts = document.cookie ? document.cookie.split(';') : [];
      for (var i = 0; i < parts.length; i++) {
        var p = parts[i].trim();
        if (p.indexOf(name + '=') === 0) return decodeURIComponent(p.substring(name.length + 1));
      }
    } catch (e) { }
    return '';
  }
  function writeCookie(lang) {
    try {
      document.cookie = 'om_lang=' + lang + '; path=/; max-age=31536000; SameSite=Lax';
    } catch (e) { }
  }
  function readStore(lang) {
    try { return window.localStorage.getItem('om_lang') || ''; } catch (e) { return ''; }
  }

  // 语言：显式覆盖 > URL 参数 > cookie/localStorage（用户偏好） > navigator.language。默认英文。
  var LANG = 'en';
  try {
    var forced = window.__omLang || (location.search.match(/[?&]omlang=(zh|en)/i) || [])[1];
    var saved = readCookie('om_lang') || readStore();
    var nav = (navigator.language || (navigator.languages && navigator.languages[0]) || '').toLowerCase();
    if (forced) LANG = String(forced).toLowerCase();
    else if (saved === 'zh' || saved === 'en') LANG = saved;
    else if (/^zh\b|^zh[-_]/.test(nav)) LANG = 'zh';
  } catch (e) { }
  if (LANG !== 'zh') LANG = 'en';
  window.OM_LANG = LANG;
  document.documentElement.setAttribute('lang', LANG === 'zh' ? 'zh-CN' : 'en');

  var DICT = window.OM_I18N_DICT || {};
  // 按 key 长度降序：先替换长句，避免短词先把长句拆掉
  var KEYS = Object.keys(DICT).sort(function (a, b) { return b.length - a.length; });
  var SKIP_TAGS = { SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, TEXTAREA: 1, CODE: 1, PRE: 1 };

  function translate(s) {
    if (!s || typeof s !== 'string') return s;
    if (LANG === 'zh') return s;             // 中文模式：原文即为中文
    // 快速路径：没有汉字就直接返回，避免对纯英文/数字反复扫描整本词典
    if (!/[\u4e00-\u9fff]/.test(s)) return s;
    var out = s;
    for (var i = 0; i < KEYS.length; i++) {
      var k = KEYS[i];
      if (out.indexOf(k) >= 0) out = out.split(k).join(DICT[k]);
    }
    return out;
  }
  window.omT = translate; // 供应用主动调用

  // Canvas 文本：象棋/麻将等用 fillText 画棋牌与提示，这里一并翻译。
  try {
    var CP = (window.CanvasRenderingContext2D || {}).prototype;
    if (CP && CP.fillText && !CP.__omI18nPatched) {
      CP.__omI18nPatched = true;
      var origFill = CP.fillText;
      CP.fillText = function (t) {
        return origFill.apply(this, [translate(t)].concat(Array.prototype.slice.call(arguments, 1)));
      };
      var origStroke = CP.strokeText;
      CP.strokeText = function (t) {
        return origStroke.apply(this, [translate(t)].concat(Array.prototype.slice.call(arguments, 1)));
      };
    }
  } catch (e) { }

  function isSkipped(el) {
    if (!el || el.nodeType !== 1) return false;
    if (SKIP_TAGS[el.tagName]) return true;
    if (el.hasAttribute && (el.hasAttribute('data-om-i18n-skip') || el.getAttribute('aria-hidden') === 'true')) return true;
    // 向上找祖先是否标记跳过
    var p = el.parentElement;
    while (p) {
      if (SKIP_TAGS[p.tagName]) return true;
      if (p.hasAttribute && p.hasAttribute('data-om-i18n-skip')) return true;
      p = p.parentElement;
    }
    return false;
  }

  // 需要翻译的属性：placeholder / title / aria-label / alt
  var ATTRS = ['placeholder', 'title', 'aria-label', 'alt'];
  // 关键：只有在结果真的变化时才写回，否则 MutationObserver 会因「翻译后仍含中文」
  // 反复触发属性回调，形成无限重入，把 WebView 主线程占死（界面看起来卡住）。
  function setAttrIfChanged(el, key, value) {
    try {
      if (el.getAttribute(key) !== value) el.setAttribute(key, value);
    } catch (e) { }
  }
  function translateEl(el) {
    if (el.nodeType !== 1 || isSkipped(el)) return;
    if (el.__omI18nDone) return;
    el.__omI18nDone = true;
    for (var a = 0; a < ATTRS.length; a++) {
      var key = ATTRS[a];
      var v = el.getAttribute(key);
      if (v && /[\u4e00-\u9fff]/.test(v)) {
        if (!el.__omOrigAttrs) el.__omOrigAttrs = {};
        if (el.__omOrigAttrs[key] === undefined) el.__omOrigAttrs[key] = v;
        var t = translate(v);
        if (t !== v) setAttrIfChanged(el, key, t);
      }
    }
    if (el.tagName === 'INPUT' && el.type === 'button' && /[\u4e00-\u9fff]/.test(el.value || '')) {
      if (el.__omOrigValue === undefined) el.__omOrigValue = el.value;
      var tv = translate(el.value);
      if (tv !== el.value) el.value = tv;
    }
    // option 文本
    if (el.tagName === 'OPTION') translateChildren(el, true);
  }

  function translateChildren(root, force) {
    if (!root) return;
    var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null, false);
    var node, list = [];
    while ((node = walker.nextNode())) list.push(node);
    for (var i = 0; i < list.length; i++) {
      var n = list[i];
      if (!n.nodeValue || !/[\u4e00-\u9fff]/.test(n.nodeValue)) continue;
      if (isSkipped(n.parentElement)) continue;
      if (!force && n.__omI18nDone) continue;
      if (n.__omOrig === undefined) n.__omOrig = n.nodeValue;
      var tn = translate(LANG === 'zh' ? n.__omOrig : n.nodeValue);
      if (tn !== n.nodeValue) n.nodeValue = tn;
      n.__omI18nDone = true;
    }
  }

  function restoreEl(el) {
    if (el.__omOrigAttrs) {
      for (var k in el.__omOrigAttrs) {
        if (Object.prototype.hasOwnProperty.call(el.__omOrigAttrs, k)) {
          try { el.setAttribute(k, el.__omOrigAttrs[k]); } catch (e) { }
        }
      }
    }
    if (el.__omOrigValue !== undefined) {
      try { el.value = el.__omOrigValue; } catch (e) { }
    }
  }

  /** 切回中文：把翻译前的原文放回，保留节点身份（事件监听器不受影响）。 */
  function restore(root) {
    root = root || document;
    if (document.__omOrigTitle !== undefined) document.title = document.__omOrigTitle;
    var els = root.querySelectorAll ? root.querySelectorAll('*') : [];
    for (var i = 0; i < els.length; i++) restoreEl(els[i]);
    var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null, false);
    var node;
    while ((node = walker.nextNode())) {
      if (node.__omOrig !== undefined && node.nodeValue !== node.__omOrig) node.nodeValue = node.__omOrig;
    }
  }

  /** 清掉翻译标记，让后续切换能重新翻译整棵 DOM（节点本身和事件都保留）。 */
  function clearDone(root) {
    var els = root.querySelectorAll ? root.querySelectorAll('*') : [];
    for (var i = 0; i < els.length; i++) {
      els[i].__omI18nDone = false;
    }
    var walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, null, false);
    var node;
    while ((node = walker.nextNode())) node.__omI18nDone = false;
  }

  function apply(root) {
    root = root || document;
    if (document.title && /[\u4e00-\u9fff]/.test(document.title)) {
      if (document.__omOrigTitle === undefined) document.__omOrigTitle = document.title;
      document.title = translate(document.title);
    }
    var els = root.querySelectorAll ? root.querySelectorAll('*') : [];
    for (var i = 0; i < els.length; i++) {
      if (els[i].nodeType === 1) translateEl(els[i]);
    }
    translateChildren(root);
  }

  // 批量翻译/还原时先断开 MutationObserver，避免我们自己的写回被当成新 DOM 变更，
  // 造成成千上万次回调甚至无限循环。观察者配置集中定义，断开后可原样恢复。
  var OBS_CFG = {
    childList: true, subtree: true, characterData: true, attributes: true,
    attributeFilter: ATTRS
  };
  function refreshQuiet() {
    var mo = window.__omI18nObserver;
    if (mo) mo.disconnect();
    try { refresh(); } finally {
      if (mo) mo.observe(document.documentElement, OBS_CFG);
    }
  }

  function refresh() {
    if (LANG === 'zh') restore(document);
    else apply(document);
  }

  /** 运行时切换语言：不重载页面，DOM 节点与事件都保留。 */
  function setLang(lang, persist) {
    lang = String(lang || '').toLowerCase();
    if (lang !== 'zh' && lang !== 'en') return false;
    if (lang === LANG && persist === false) return true;
    LANG = lang;
    window.OM_LANG = LANG;
    document.documentElement.setAttribute('lang', LANG === 'zh' ? 'zh-CN' : 'en');
    if (persist !== false) {
      writeCookie(LANG);
      try { window.localStorage.setItem('om_lang', LANG); } catch (e) { }
    }
    // 切回中文时清掉「已翻译」标记，否则再切英文会因标记而跳过、翻不回去。
    if (LANG === 'zh') clearDone(document);
    refreshQuiet();
    // 同步界面上的切换按钮文案（按钮自己标记 data-om-i18n-skip，不会被翻译）
    var btns = document.querySelectorAll('[data-om-lang-toggle]');
    for (var i = 0; i < btns.length; i++) {
      btns[i].textContent = LANG === 'zh' ? 'EN' : '中';
      btns[i].setAttribute('title', LANG === 'zh' ? 'Switch to English' : '切换到中文');
      btns[i].setAttribute('aria-label', LANG === 'zh' ? 'Switch to English' : '切换到中文');
    }
    try {
      window.dispatchEvent(new CustomEvent('omlangchange', { detail: { lang: LANG } }));
    } catch (e) { }
    return true;
  }
  window.omSetLang = setLang;

  // 首屏
  function boot() {
    refresh();
    // MutationObserver：捕获动态插入的 DOM（应用大多是 JS 渲染）
    if (window.MutationObserver) {
      var mo = new MutationObserver(function (records) {
        var added = [];
        for (var i = 0; i < records.length; i++) {
          var r = records[i];
          for (var j = 0; j < r.addedNodes.length; j++) {
            var n = r.addedNodes[j];
            if (n.nodeType === 1 || n.nodeType === 11) added.push(n);
            else if (n.nodeType === 3 && n.nodeValue && /[\u4e00-\u9fff]/.test(n.nodeValue) && !isSkipped(n.parentElement)) {
              if (!n.__omI18nDone) {
                if (n.__omOrig === undefined) n.__omOrig = n.nodeValue;
                if (LANG === 'en') { n.nodeValue = translate(n.nodeValue); n.__omI18nDone = true; }
              }
            }
          }
          // 属性变化
          if (r.type === 'attributes' && r.target && r.target.nodeType === 1 && !isSkipped(r.target)) {
            var v = r.target.getAttribute(r.attributeName);
            if (v && /[\u4e00-\u9fff]/.test(v) && ATTRS.indexOf(r.attributeName) >= 0) {
              if (!r.target.__omOrigAttrs) r.target.__omOrigAttrs = {};
              if (r.target.__omOrigAttrs[r.attributeName] === undefined) {
                r.target.__omOrigAttrs[r.attributeName] = v;
              }
              // 只写回真正变化的翻译结果；词典未覆盖的中文若原样写回会再次触发本回调。
              if (LANG === 'en') {
                var tv = translate(v);
                if (tv !== v) setAttrIfChanged(r.target, r.attributeName, tv);
              }
            }
          }
        }
        if (LANG !== 'en') return; // 中文模式下新节点保持原文
        for (var k = 0; k < added.length; k++) {
          var a = added[k];
          if (a.nodeType === 11) { translateChildren(a); continue; }
          if (isSkipped(a)) continue;
          // 若节点本身是文本容器，先翻自身子树
          translateEl(a);
          if (a.querySelectorAll) {
            var sub = a.querySelectorAll('*');
            for (var m = 0; m < sub.length; m++) translateEl(sub[m]);
          }
          translateChildren(a);
        }
      });
      mo.observe(document.documentElement, OBS_CFG);
      window.__omI18nObserver = mo;
    }
    // 兜底：定时再扫一次，处理某些 canvas 之外的延迟渲染（同样静默执行，避免自触发）
    setTimeout(function () { if (LANG === 'en') refreshQuiet(); }, 300);
    setTimeout(function () { if (LANG === 'en') refreshQuiet(); }, 1500);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot, false);
  else boot();
})();
