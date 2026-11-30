/*
 * scan.js — 安装前静态扫描（Web 版）
 * 只读包里的文本资源，不执行任何代码；把可疑能力列出来让用户确认。
 * 与 Android 端 PkgScanner 的规则保持一致。
 */
(function (global) {
  'use strict';

  var HIGH = [
    [/\beval\s*\(/i, '动态代码执行', 'Dynamic code execution', 'dynamic_code'],
    [/\bnew\s+Function\s*\(/i, '动态代码执行', 'Dynamic code execution', 'dynamic_code'],
    [/\bdocument\.write\s*\(/i, '动态写入页面', 'Dynamic HTML write', 'dynamic_html'],
    [/\batob\s*\(/i, '编码/解码数据（常见于隐藏载荷）', 'Encoded payload (atob)', 'obfuscation'],
    [/String\.fromCharCode\s*\(/i, '字符编码混淆', 'Character encoding obfuscation', 'obfuscation'],
    [/coinhive|cryptonight|webminer|miner\.js/i, '疑似挖矿代码', 'Possible crypto miner', 'mining'],
    [/type\s*=\s*["']password["'][^>]*name\s*=|name\s*=\s*["'](pass|pwd|password|token)["']/i,
      '收集账号/密码输入', 'Password/token input', 'credential'],
  ];
  var MEDIUM = [
    [/\bfetch\s*\(/i, '网络请求 fetch()', 'Network request fetch()', 'network'],
    [/XMLHttpRequest/i, '网络请求 XMLHttpRequest', 'XMLHttpRequest', 'network'],
    [/\bWebSocket\b/, '长连接 WebSocket', 'WebSocket', 'network'],
    [/navigator\.sendBeacon\s*\(/i, '后台上报数据', 'Background beacon', 'network'],
    [/geolocation/i, '请求地理位置', 'Geolocation', 'privacy'],
    [/getUserMedia\b|mediaDevices\s*\./i, '请求摄像头/麦克风', 'Camera/microphone', 'privacy'],
    [/Notification\s*\.\s*requestPermission/, '请求通知权限', 'Notification permission', 'privacy'],
    [/clipboard/i, '访问剪贴板', 'Clipboard access', 'privacy'],
    [/<iframe[^>]+src\s*=\s*["']https?:/i, '嵌入外部页面', 'Remote iframe', 'network'],
    [/<form[^>]+action\s*=\s*["']https?:/i, '表单提交到外部地址', 'Remote form action', 'exfil']
  ];
  var LOW = [
    [/<script[^>]+src\s*=\s*["']https?:/i, '加载外部脚本', 'Remote script', 'network'],
    [/https?:\/\/[A-Za-z0-9._-]+/i, '包含外部网址', 'External URL', 'url'],
    [/window\.open\s*\(|location\.href\s*=/, '跳转/打开新窗口', 'Navigation', 'navigation'],
    [/[A-Za-z0-9+/]{300,}={0,2}/, '超长编码字符串（可能隐藏代码）', 'Long encoded blob', 'obfuscation'],
    [/localStorage\s*\.|sessionStorage\s*\.|indexedDB\s*\./i,
      '本地存储访问（存档用，正常行为）', 'Local storage access (normal)', 'storage']
  ];

  function matchAll(text, rules, found) {
    var n = 0;
    for (var i = 0; i < rules.length; i++) {
      var re = new RegExp(rules[i][0].source, rules[i][0].flags);
      var m, c = 0;
      while ((m = re.exec(text)) && c < 3) {
        found.push({ zh: rules[i][1], en: rules[i][2], code: rules[i][3] });
        c++; n++;
        if (m.index === re.lastIndex) re.lastIndex++;
      }
    }
    return n;
  }

  /** entries: [{path, bytes:Uint8Array}] —— OMZip.read 的产物 */
  function scan(entries) {
    var findings = [], hosts = {}, files = 0, high = 0, medium = 0, low = 0;
    var decoder = new TextDecoder('utf-8');
    for (var i = 0; i < entries.length && i < 400; i++) {
      var e = entries[i];
      if (!/\.(html?|js|css|json|svg|txt|xml)$/i.test(e.path)) continue;
      if (e.bytes.byteLength > 512 * 1024) continue;
      var text;
      try { text = decoder.decode(e.bytes); } catch (err) { continue; }
      files++;
      var before = findings.length;
      high += matchAll(text, HIGH, findings);
      medium += matchAll(text, MEDIUM, findings);
      low += matchAll(text, LOW, findings);
      var hm = /https?:\/\/([A-Za-z0-9._-]+)/gi, m;
      while ((m = hm.exec(text))) {
        var h = m[1].toLowerCase();
        if (!/\.apps\.local$/.test(h)) hosts[h] = 1;
        if (Object.keys(hosts).length > 60) break;
      }
    }
    var level = high ? 'high' : (medium ? 'medium' : 'low');
    return {
      level: level,
      score: Math.min(100, high * 25 + medium * 8 + low * 2),
      high: high, medium: medium, low: low,
      filesScanned: files,
      bytesScanned: 0,
      findings: findings.slice(0, 60),
      hosts: Object.keys(hosts).sort()
    };
  }

  global.OmScan = { scan: scan };
})(typeof window !== 'undefined' ? window : self);
