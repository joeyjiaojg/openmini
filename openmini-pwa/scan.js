/*
 * scan.js — 安装前静态扫描（Web 版）
 * 只读包里的文本资源，不执行任何代码；把可疑能力列出来让用户确认。
 * 与 Android 端 PkgScanner 的规则保持一致（v3：findings 聚合去重，正常行为只进能力清单）。
 */
(function (global) {
  'use strict';

  // [正则, 中文, 英文, code, level, category, risk]
  // risk=false 的项只进能力清单，不进风险列表、不计分
  var HIGH = [
    [/\beval\s*\(/i, '动态代码执行', 'Dynamic code execution', 'dynamic_code', 'high', 'code'],
    [/\bnew\s+Function\s*\(/i, '动态代码执行', 'Dynamic code execution', 'dynamic_code', 'high', 'code'],
    [/\bdocument\.write\s*\(/i, '动态写入页面', 'Dynamic HTML write', 'dynamic_html', 'high', 'code'],
    [/\batob\s*\(/i, '编码/解码数据（常见于隐藏载荷）', 'Encoded payload (atob)', 'obfuscation', 'high', 'code'],
    [/coinhive|cryptonight|webminer|miner\.js/i, '疑似挖矿代码', 'Possible crypto miner', 'mining', 'high', 'code'],
    [/type\s*=\s*["']password["'][^>]*name\s*=|name\s*=\s*["'](pass|pwd|password|token)["']/i,
      '收集账号/密码输入', 'Password/token input', 'credential', 'high', 'privacy'],
  ];
  var MEDIUM = [
    [/\bfetch\s*\(/i, '网络请求 fetch()', 'Network request fetch()', 'network', 'medium', 'network'],
    [/XMLHttpRequest/i, '网络请求 XMLHttpRequest', 'XMLHttpRequest', 'network', 'medium', 'network'],
    [/\bWebSocket\b/, '长连接 WebSocket', 'WebSocket', 'network', 'medium', 'network'],
    [/navigator\.sendBeacon\s*\(/i, '后台上报数据', 'Background beacon', 'network', 'medium', 'network'],
    [/geolocation/i, '请求地理位置', 'Geolocation', 'privacy', 'medium', 'privacy'],
    [/getUserMedia\b|mediaDevices\s*\./i, '请求摄像头/麦克风', 'Camera/microphone', 'privacy', 'medium', 'privacy'],
    [/Notification\s*\.\s*requestPermission/, '请求通知权限', 'Notification permission', 'privacy', 'medium', 'privacy'],
    [/clipboard/i, '访问剪贴板', 'Clipboard access', 'privacy', 'medium', 'privacy'],
    [/<iframe[^>]+src\s*=\s*["']https?:/i, '嵌入外部页面', 'Remote iframe', 'network', 'medium', 'network'],
    [/<form[^>]+action\s*=\s*["']https?:/i, '表单提交到外部地址', 'Remote form action', 'exfil', 'medium', 'network']
  ];
  var LOW = [
    [/<script[^>]+src\s*=\s*["']https?:/i, '加载外部脚本', 'Remote script', 'network', 'low', 'network'],
    [/https?:\/\/[A-Za-z0-9._-]+/i, '包含外部网址', 'External URL', 'url', 'low', 'network', false],
    [/window\.open\s*\(|location\.href\s*=/, '跳转/打开新窗口', 'Navigation', 'navigation', 'low', 'navigation'],
    [/[A-Za-z0-9+/]{300,}={0,2}/, '超长编码字符串（可能隐藏代码）', 'Long encoded blob', 'obfuscation', 'low', 'code'],
    [/\bString\.fromCharCode\s*\(/i, '字符编码（常见于解压/解码库）', 'Char code (often decoders)', 'charcode', 'low', 'code', false],
    [/localStorage\s*\.|sessionStorage\s*\.|indexedDB\s*\./i,
      '本地存储访问（存档用，属正常行为）', 'Local storage access (normal)', 'storage', 'low', 'storage', false]
  ];

  var MAX_HITS_PER_FILE = 50;

  function addAgg(agg, r, file) {
    var code = r[3];
    var a = agg[code];
    if (!a) {
      a = { code: code, zh: r[1], en: r[2], level: r[4], category: r[5],
        risk: r[6] !== false, count: 0, files: [] };
      agg[code] = a;
    }
    a.count++;
    if (a.files.indexOf(file) < 0) a.files.push(file);
  }

  function matchAll(text, rules, agg, file) {
    for (var i = 0; i < rules.length; i++) {
      var r = rules[i];
      // 必须带 g：否则 exec 不推进 lastIndex，同一个匹配会被重复计入
      var flags = r[0].flags.indexOf('g') >= 0 ? r[0].flags : r[0].flags + 'g';
      var re = new RegExp(r[0].source, flags);
      var m, c = 0;
      while ((m = re.exec(text)) && c < MAX_HITS_PER_FILE) {
        addAgg(agg, r, file);
        c++;
        if (m.index === re.lastIndex) re.lastIndex++;
      }
    }
  }

  /** entries: [{path, bytes:Uint8Array}] —— OMZip.read 的产物
   *  opts（可选）：{ trust:'market'|'external'|..., trusted:bool, manifest:Object } */
  function scan(entries, opts) {
    opts = opts || {};
    var agg = {}, hosts = {}, files = 0;
    var decoder = new TextDecoder('utf-8');
    var manifest = null;
    for (var i = 0; i < entries.length && i < 400; i++) {
      var e = entries[i];
      if (e.path === 'manifest.json') {
        try { manifest = JSON.parse(decoder.decode(e.bytes)); } catch (err) { }
      }
      if (!/\.(html?|js|css|json|svg|txt|xml)$/i.test(e.path)) continue;
      if (e.bytes.byteLength > 512 * 1024) continue;
      var text;
      try { text = decoder.decode(e.bytes); } catch (err) { continue; }
      files++;
      matchAll(text, HIGH, agg, e.path);
      matchAll(text, MEDIUM, agg, e.path);
      matchAll(text, LOW, agg, e.path);
      var hm = /https?:\/\/([A-Za-z0-9._-]+)/gi, m;
      while ((m = hm.exec(text))) {
        var h = m[1].toLowerCase();
        if (!/\.apps\.local$/.test(h)) hosts[h] = 1;
        if (Object.keys(hosts).length > 60) break;
      }
    }

    // findings 只收真正需要用户注意的项；所有命中（含正常行为）都进能力清单
    var findings = [], detected = [], high = 0, medium = 0, low = 0;
    Object.keys(agg).forEach(function (k) {
      var a = agg[k];
      detected.push({ category: a.category, code: a.code, zh: a.zh, en: a.en,
        level: a.level, count: a.count });
      if (!a.risk) return;
      findings.push({ code: a.code, zh: a.zh, en: a.en, level: a.level,
        category: a.category, count: a.count, files: a.files.slice() });
      if (a.level === 'high') high++;
      else if (a.level === 'medium') medium++;
      else low++;
    });
    var level = high ? 'high' : (medium ? 'medium' : 'low');

    // 能力清单：声明（manifest）+ 检测到（聚合后的全部命中）
    var declared = [];
    if (manifest) {
      if (manifest.csp) {
        declared.push({ category: 'network', code: 'manifest_csp',
          zh: '包声明了内容安全策略（限制外部脚本/连接）', en: 'Declares a Content Security Policy',
          level: 'low', count: 1, detail: String(manifest.csp).slice(0, 120) });
      }
      if (manifest.orientation) {
        declared.push({ category: 'display', code: 'manifest_orientation',
          zh: '声明屏幕方向：' + manifest.orientation, en: 'Declares orientation: ' + manifest.orientation,
          level: 'low', count: 1 });
      }
    }

    return {
      level: level,
      score: Math.min(100, high * 25 + medium * 8 + low * 2),
      high: high, medium: medium, low: low,
      filesScanned: files,
      bytesScanned: 0,
      findings: findings,
      hosts: Object.keys(hosts).sort(),
      caps: { declared: declared, detected: detected },
      trust: opts.trust || 'external',
      trusted: !!opts.trusted
    };
  }

  global.OmScan = { scan: scan };
})(typeof window !== 'undefined' ? window : self);
