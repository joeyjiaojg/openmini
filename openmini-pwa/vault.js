/*
 * vault.js — 私有市场（加密仓）的 Web 版客户端
 *
 * 与 Android Vault.java 完全同构：
 *  - meta.json 公开（salt/iter/users[] 信封）
 *  - 口令 → PBKDF2-HMAC-SHA256(账号\u001f口令, salt) → KEK
 *  - KEK 解开 users[].wrap（AES-GCM，AAD="OMV1|wrap/<name>"）→ 主密钥 MK
 *  - MK 解开 catalog.enc（AAD="OMV1|catalog.enc"）→ 应用清单 + cfg
 *
 * 密文格式：'OMV1'(4) + nonce(12) + ciphertext||tag(16)
 * 密钥只留在内存与 IndexedDB kv（记住登录时），不写 localStorage。
 */
(function (global) {
  'use strict';

  var MIRROR_BASE = 'https://gh-proxy.org/https://raw.githubusercontent.com/joeyjiaojg/openmini-vault/main/';
  var MIRROR_DIRECT = 'https://raw.githubusercontent.com/joeyjiaojg/openmini-vault/main/';
  var MAGIC = [0x4f, 0x4d, 0x56, 0x31]; // OMV1
  var enc = new TextEncoder();
  var dec = new TextDecoder('utf-8');

  function b64urlToBytes(s) {
    var b = atob(String(s).replace(/-/g, '+').replace(/_/g, '/'));
    var out = new Uint8Array(b.length);
    for (var i = 0; i < b.length; i++) out[i] = b.charCodeAt(i);
    return out;
  }
  function bytesToB64url(bytes) {
    var s = '';
    for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }
  function concat(a, b) {
    var out = new Uint8Array(a.length + b.length);
    out.set(a, 0); out.set(b, a.length);
    return out;
  }

  function aad(path) {
    var p = enc.encode(path);
    var out = new Uint8Array(5 + p.length);
    out[0] = 0x4f; out[1] = 0x4d; out[2] = 0x56; out[3] = 0x31; out[4] = 0x7c; // 'OMV1|'
    out.set(p, 5);
    return out;
  }

  function pbkdf2(password, salt, iter) {
    return crypto.subtle.importKey('raw', enc.encode(password), 'PBKDF2', false, ['deriveBits'])
      .then(function (key) {
        return crypto.subtle.deriveBits(
          { name: 'PBKDF2', salt: salt, iterations: iter, hash: 'SHA-256' }, key, 256);
      })
      .then(function (bits) { return new Uint8Array(bits); });
  }

  function aesDecrypt(keyBytes, blob, path) {
    if (blob.length < 32) return Promise.reject(new Error('密文损坏'));
    for (var i = 0; i < 4; i++) {
      if (blob[i] !== MAGIC[i]) return Promise.reject(new Error('不是小盒子加密文件'));
    }
    var nonce = blob.slice(4, 16);
    var ct = blob.slice(16);
    return crypto.subtle.importKey('raw', keyBytes, 'AES-GCM', false, ['decrypt'])
      .then(function (key) {
        return crypto.subtle.decrypt(
          { name: 'AES-GCM', iv: nonce, tagLength: 128, additionalData: aad(path) }, key, ct);
      });
  }

  function fetchText(urls) {
    var i = 0;
    function next() {
      if (i >= urls.length) return Promise.reject(new Error('拉不到加密仓'));
      var u = urls[i++];
      return fetch(u, { cache: 'no-store' }).then(function (r) {
        if (!r.ok) throw new Error('HTTP ' + r.status);
        return r.arrayBuffer();
      }).then(function (b) { return new Uint8Array(b); })
        .catch(function () { return next(); });
    }
    return next();
  }

  function fetchBytes(path) {
    return fetchText([MIRROR_BASE + path, MIRROR_DIRECT + path]);
  }

  function parseCatalog(bytes, path) {
    return aesDecrypt(state.key, bytes, path)
      .then(function (plain) { return JSON.parse(dec.decode(plain)); });
  }

  var state = {
    key: null, catalog: null, meta: null, user: '',
    unlock: null,   // 当前 Promise，防止并发重复解锁
  };

  function stateJson() {
    return {
      ok: true,
      unlocked: !!(state.key && state.catalog),
      user: state.unlocked ? state.user : '',
      count: state.catalog && state.catalog.apps ? state.catalog.apps.length : 0
    };
  }

  function deriveKey(meta, account, password) {
    var users = meta.users || [];
    if (users.length) {
      var order = [];
      for (var i = 0; i < users.length; i++) {
        if (String(users[i].name || '').toLowerCase() === String(account).trim().toLowerCase()) order.unshift(i);
        else order.push(i);
      }
      var idx = 0;
      function tryNext() {
        if (idx >= order.length) return Promise.reject(new Error('账号或口令不对'));
        var u = users[order[idx++]];
        var name = String(u.name || '');
        var salt = b64urlToBytes(u.salt || '');
        if (!name || salt.length < 8) return tryNext();
        var iter = Number(u.iter) || 200000;
        return pbkdf2(name + '\u001f' + password, salt, iter)
          .then(function (kek) {
            return aesDecrypt(kek, b64urlToBytes(u.wrap || ''), 'wrap/' + name);
          })
          .then(function (mk) {
            var bytes = new Uint8Array(mk);
            if (bytes.length !== 32) throw new Error('密钥长度错误');
            // 口令可能对上别的账号条目，user 以信封里的规范名字为准
            state.user = name;
            return { key: bytes, user: name };
          })
          .catch(function () { return tryNext(); });
      }
      return tryNext();
    }
    var salt = b64urlToBytes(meta.salt || '');
    if (salt.length < 8) return Promise.reject(new Error('加密仓参数坏了'));
    return pbkdf2(account + '\u001f' + password, salt, Number(meta.iter) || 200000)
      .then(function (key) { return { key: key, user: String(account).trim() }; });
  }

  /** 解锁：拉 meta → 派生 MK → 解 catalog。记住登录时把 MK 存进 IndexedDB kv。 */
  function unlock(account, password, remember) {
    if (state.unlock) return state.unlock;
    state.unlock = (function () {
      return fetchBytes('meta.json')
        .then(function (b) { return JSON.parse(dec.decode(b)); })
        .then(function (meta) {
          return deriveKey(meta, account, password).then(function (r) {
            var catPath = meta.catalog || 'catalog.enc';
            return fetchBytes(catPath).then(function (blob) {
              return aesDecrypt(r.key, blob, catPath).then(function (plain) {
                return JSON.parse(dec.decode(plain));
              }).then(function (catalog) {
                state.key = r.key;
                state.meta = meta;
                state.catalog = catalog;
                state.user = r.user || String(account).trim();
                if (remember) {
                  // r.key 已是 Uint8Array；直接 base64url 编码，不要走 b64urlToBytes
                  global.__omVaultSave(r.key, state.user);
                } else {
                  global.__omVaultSave(null, '');
                }
                return stateJson();
              });
            });
          });
        })
        .catch(function (e) {
          state.key = null; state.catalog = null; state.meta = null; state.user = '';
          throw e;
        })
        .then(function (r) { state.unlock = null; return r; },
              function (e) { state.unlock = null; throw e; });
    })();
    return state.unlock;
  }

  function lock() {
    state.key = null; state.catalog = null; state.meta = null; state.user = '';
    global.__omVaultSave(null, '');
    return stateJson();
  }

  /** 启动时静默恢复「记住登录」的会话 */
  function restore(savedKey, savedUser) {
    if (!savedKey) return Promise.resolve(stateJson());
    var key = b64urlToBytes(savedKey);
    return fetchBytes('meta.json')
      .then(function (b) { return JSON.parse(dec.decode(b)); })
      .then(function (meta) {
        var catPath = meta.catalog || 'catalog.enc';
        return fetchBytes(catPath).then(function (blob) {
          return aesDecrypt(key, blob, catPath).then(function (plain) {
            state.key = key;
            state.meta = meta;
            state.catalog = JSON.parse(dec.decode(plain));
            state.user = savedUser || '';
            return stateJson();
          });
        });
      })
      .catch(function () {
        global.__omVaultSave(null, '');
        return stateJson();
      });
  }

  function apps() { return state.catalog && state.catalog.apps ? state.catalog.apps : []; }
  function cfgFor(id) {
    if (!state.catalog || !state.catalog.cfg) return null;
    var one = state.catalog.cfg[id];
    return one || null;
  }

  global.OmVault = {
    unlock: unlock, lock: lock, restore: restore,
    state: stateJson, apps: apps, cfgFor: cfgFor
  };
})(typeof window !== 'undefined' ? window : self);
