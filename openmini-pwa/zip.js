/*
 * zip.js — OpenMini PWA 的最小 ZIP 读取器
 *
 * 只做一件事：把 zip 解开成 [{path, bytes}]。
 * - 支持 store(0) 与 deflate(8)，优先原生 DecompressionStream('deflate-raw')，不支持时用 pako 纯 JS 回退
 * - 拒绝 zip64 / 加密 / zip-slip / 超限
 * - 自动剥掉「只有一层子目录」的外壳（和 tools/make-pkg.py 的约定一致）
 */
(function (global) {
  'use strict';

  var LIMITS = {
    entries: 2000,
    entryBytes: 40 * 1024 * 1024,
    totalBytes: 40 * 1024 * 1024
  };

  function fail(msg) {
    var e = new Error(msg);
    e.code = 'OMZIP';
    throw e;
  }

  function sanitize(name) {
    var p = String(name).replace(/\\/g, '/');
    if (p.charAt(0) === '/') return null;
    if (/^[a-zA-Z]:/.test(p)) return null;
    var parts = p.split('/');
    var out = [];
    for (var i = 0; i < parts.length; i++) {
      var seg = parts[i];
      if (seg === '' || seg === '.') continue;
      if (seg === '..') return null;
      out.push(seg);
    }
    if (!out.length) return null;
    return out.join('/');
  }

  // 原生 DecompressionStream('deflate-raw') 优先；不支持的浏览器（部分国产内核）
  // 回退到纯 JS 的 pako.inflateRaw，无需任何原生 API。
  function inflateFallback(bytes, nativeErr) {
    var pako = typeof self !== 'undefined' ? self.pako : null;
    if (pako && typeof pako.inflateRaw === 'function') {
      try {
        return Promise.resolve(pako.inflateRaw(bytes));
      } catch (e) {
        return Promise.reject(fail('解压失败：' + (e && e.message ? e.message : e)));
      }
    }
    return Promise.reject(fail(
      '当前浏览器不支持解压' + (nativeErr ? '：' + nativeErr.message : '（缺少 deflate-raw 与 pako）')
    ));
  }

  function inflateRaw(bytes) {
    if (typeof DecompressionStream !== 'undefined') {
      var ds = null;
      try { ds = new DecompressionStream('deflate-raw'); } catch (e) { ds = null; }
      if (ds) {
        try {
          var stream = new Blob([bytes]).stream().pipeThrough(ds);
          return new Response(stream).arrayBuffer().then(function (buf) {
            return new Uint8Array(buf);
          }).catch(function (e) { return inflateFallback(bytes, e); });
        } catch (e) { return inflateFallback(bytes, e); }
      }
    }
    return inflateFallback(bytes, null);
  }

  function decodeName(bytes) {
    try {
      return new TextDecoder('utf-8', { fatal: false }).decode(bytes);
    } catch (e) {
      var s = '';
      for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
      return s;
    }
  }

  function findEOCD(dv) {
    var len = dv.byteLength;
    var start = Math.max(0, len - 22 - 0xffff);
    for (var i = len - 22; i >= start; i--) {
      if (dv.getUint32(i, true) === 0x06054b50) return i;
    }
    return -1;
  }

  /** 剥掉唯一一层子目录：xxx/manifest.json → manifest.json */
  function stripSingleRoot(map) {
    if (map['manifest.json']) return map;
    var roots = {};
    var anyRootFile = false;
    for (var k in map) {
      if (!Object.prototype.hasOwnProperty.call(map, k)) continue;
      var i = k.indexOf('/');
      if (i < 0) { anyRootFile = true; break; }
      roots[k.slice(0, i)] = 1;
    }
    if (anyRootFile) return map;
    var keys = Object.keys(roots);
    if (keys.length !== 1) return map;
    var prefix = keys[0] + '/';
    var out = {};
    for (var k2 in map) {
      if (!Object.prototype.hasOwnProperty.call(map, k2)) continue;
      out[k2.slice(prefix.length)] = map[k2];
    }
    return out;
  }

  function read(buffer) {
    if (!buffer || !buffer.byteLength) return Promise.reject(fail('空文件'));
    var dv;
    try {
      dv = new DataView(buffer);
    } catch (e) {
      return Promise.reject(fail('不是有效的二进制数据'));
    }
    if (dv.byteLength < 22 || dv.getUint32(0, true) !== 0x04034b50) {
      return Promise.reject(fail('不是 zip 文件（缺少 PK 头）'));
    }

    var eocd = findEOCD(dv);
    if (eocd < 0) return Promise.reject(fail('zip 结构损坏：找不到目录尾'));

    var count = dv.getUint16(eocd + 10, true);
    var cdSize = dv.getUint32(eocd + 12, true);
    var cdOffset = dv.getUint32(eocd + 16, true);

    if (count === 0xffff || cdOffset === 0xffffffff || cdSize === 0xffffffff) {
      return Promise.reject(fail('不支持 ZIP64（请用普通 zip 重新打包）'));
    }
    if (count === 0) return Promise.reject(fail('zip 里没有文件'));
    if (count > LIMITS.entries) {
      return Promise.reject(fail('条目过多（' + count + ' > ' + LIMITS.entries + '）'));
    }

    var map = {};
    var total = 0;
    var ptr = cdOffset;
    var chain = Promise.resolve();

    for (var n = 0; n < count; n++) {
      if (ptr + 46 > dv.byteLength || dv.getUint32(ptr, true) !== 0x02014b50) {
        return Promise.reject(fail('zip 目录项损坏（第 ' + (n + 1) + ' 项）'));
      }
      var flags = dv.getUint16(ptr + 8, true);
      var method = dv.getUint16(ptr + 10, true);
      var compSize = dv.getUint32(ptr + 20, true);
      var rawSize = dv.getUint32(ptr + 24, true);
      var nameLen = dv.getUint16(ptr + 28, true);
      var extraLen = dv.getUint16(ptr + 30, true);
      var commentLen = dv.getUint16(ptr + 32, true);
      var localOffset = dv.getUint32(ptr + 42, true);

      if (flags & 0x1) return Promise.reject(fail('不支持加密的 zip'));
      if (compSize === 0xffffffff || rawSize === 0xffffffff || localOffset === 0xffffffff) {
        return Promise.reject(fail('不支持 ZIP64 条目'));
      }

      var nameBytes = new Uint8Array(buffer, ptr + 46, nameLen);
      var name = decodeName(nameBytes);
      ptr += 46 + nameLen + extraLen + commentLen;

      var safe = sanitize(name);
      if (!safe || /\/$/.test(name)) continue; // 目录项 / 非法路径

      if (localOffset + 30 > dv.byteLength || dv.getUint32(localOffset, true) !== 0x04034b50) {
        return Promise.reject(fail('zip 本地头损坏：' + name));
      }
      var lNameLen = dv.getUint16(localOffset + 26, true);
      var lExtraLen = dv.getUint16(localOffset + 28, true);
      var dataStart = localOffset + 30 + lNameLen + lExtraLen;
      if (dataStart + compSize > dv.byteLength) {
        return Promise.reject(fail('zip 数据越界：' + name));
      }
      if (rawSize > LIMITS.entryBytes) {
        return Promise.reject(fail('单个文件过大：' + name));
      }
      total += rawSize;
      if (total > LIMITS.totalBytes) {
        return Promise.reject(fail('解压后超过 40 MB 上限'));
      }

      (function (path, m, start, size, raw) {
        chain = chain.then(function () {
          if (m === 0) {
            map[path] = new Uint8Array(buffer, start, size);
            return;
          }
          if (m === 8) {
            return inflateRaw(new Uint8Array(buffer, start, size)).then(function (out) {
              if (out.length !== raw) {
                throw fail('解压大小不符：' + path + '（' + out.length + ' ≠ ' + raw + '）');
              }
              map[path] = out;
            });
          }
          throw fail('不支持的压缩方式 ' + m + '：' + path);
        });
      })(safe, method, dataStart, compSize, rawSize);
    }

    return chain.then(function () {
      var files = stripSingleRoot(map);
      var list = [];
      for (var p in files) {
        if (!Object.prototype.hasOwnProperty.call(files, p)) continue;
        list.push({ path: p, bytes: files[p] });
      }
      list.sort(function (a, b) { return a.path < b.path ? -1 : a.path > b.path ? 1 : 0; });
      if (!list.length) throw fail('zip 里没有可用文件');
      return list;
    });
  }

  var api = { read: read, sanitize: sanitize, LIMITS: LIMITS };
  global.OMZip = api;
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
})(typeof self !== 'undefined' ? self : this);
