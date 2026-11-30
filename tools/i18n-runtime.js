/*
 * i18n-runtime.js — OpenMini render-time translation layer
 *
 * 默认英文；仅当系统/浏览器语言为 zh* 时显示中文（原样，不翻译）。
 * 注入到启动器与每个应用页面，在 DOM 渲染时把中文界面文案替换为英文。
 * 数据类内容（应用名/歌名/新闻正文/词库/棋牌字）用 data-om-i18n-skip 标记可跳过。
 */
(function () {
  'use strict';
  if (window.__omI18nReady) return;
  window.__omI18nReady = true;

  // 语言：显式覆盖 > navigator.language。默认英文。
  var LANG = 'en';
  try {
    var forced = window.__omLang || (location.search.match(/[?&]omlang=(zh|en)/i) || [])[1];
    var nav = (navigator.language || (navigator.languages && navigator.languages[0]) || '').toLowerCase();
    if (forced) LANG = String(forced).toLowerCase();
    else if (/^zh\b|^zh[-_]/.test(nav)) LANG = 'zh';
  } catch (e) { }
  window.OM_LANG = LANG;
  document.documentElement.setAttribute('lang', LANG === 'zh' ? 'zh-CN' : 'en');

  if (LANG === 'zh') return; // 中文：保留原文，零开销

  var DICT = window.OM_I18N_DICT || {};
  // 按 key 长度降序：先替换长句，避免短词先把长句拆掉
  var KEYS = Object.keys(DICT).sort(function (a, b) { return b.length - a.length; });
  var SKIP_TAGS = { SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, TEXTAREA: 1, CODE: 1, PRE: 1 };

  function translate(s) {
    if (!s || typeof s !== 'string') return s;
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
    if (CP && CP.fillText) {
      var origFill = CP.fillText;
      CP.fillText = function (t) {
        return origFill.apply(this, [translate(t)].concat(Array.prototype.slice.call(arguments, 1)));
      };
      var origStroke = CP.strokeText;
      if (origStroke) {
        CP.strokeText = function (t) {
          return origStroke.apply(this, [translate(t)].concat(Array.prototype.slice.call(arguments, 1)));
        };
      }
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

  // 需要翻译的属性：placeholder / title / aria-label / alt / value(button)
  var ATTRS = ['placeholder', 'title', 'aria-label', 'alt'];
  function translateEl(el) {
    if (el.nodeType !== 1 || isSkipped(el)) return;
    if (el.__omI18nDone) return;
    el.__omI18nDone = true;
    for (var a = 0; a < ATTRS.length; a++) {
      var v = el.getAttribute(ATTRS[a]);
      if (v && /[\u4e00-\u9fff]/.test(v)) el.setAttribute(ATTRS[a], translate(v));
    }
    if (el.tagName === 'INPUT' && el.type === 'button' && /[\u4e00-\u9fff]/.test(el.value || '')) {
      el.value = translate(el.value);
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
      n.nodeValue = translate(n.nodeValue);
      n.__omI18nDone = true;
    }
  }

  function apply(root) {
    root = root || document;
    if (document.title && /[\u4e00-\u9fff]/.test(document.title)) {
      document.title = translate(document.title);
    }
    // 元素与属性
    var els = root.querySelectorAll ? root.querySelectorAll('*') : [];
    for (var i = 0; i < els.length; i++) {
      if (els[i].nodeType === 1) translateEl(els[i]);
    }
    translateChildren(root);
  }

  // 首屏
  function boot() {
    apply(document);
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
              if (!n.__omI18nDone) { n.nodeValue = translate(n.nodeValue); n.__omI18nDone = true; }
            }
          }
          // 属性变化
          if (r.type === 'attributes' && r.target && r.target.nodeType === 1 && !isSkipped(r.target)) {
            var v = r.target.getAttribute(r.attributeName);
            if (v && /[\u4e00-\u9fff]/.test(v) && ATTRS.indexOf(r.attributeName) >= 0) {
              r.target.setAttribute(r.attributeName, translate(v));
            }
          }
        }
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
      mo.observe(document.documentElement, {
        childList: true, subtree: true, characterData: true, attributes: true,
        attributeFilter: ATTRS
      });
      window.__omI18nObserver = mo;
    }
    // 兜底：定时再扫一次，处理某些 canvas 之外的延迟渲染
    setTimeout(function () { apply(document); }, 300);
    setTimeout(function () { apply(document); }, 1500);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot, false);
  else boot();
})();
