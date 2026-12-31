/* crypto.js — client-side key cookie + AES-GCM helpers (SBX.crypto).
 *
 * Classic script (no modules, no imports, no CDN). Attaches to window.SBX.
 *
 *   SBX.crypto = {
 *     available, init(), getKey(), ensureKey(),
 *     getCookie(name), setCookie(name, value, maxAgeSec),
 *     encryptString(plaintext, keyB64), decryptString(envelopeJson, keyB64),
 *     isSealed(str)
 *   };
 *
 * - Key: 32 random bytes, standard base64 in cookie 'sbx_key' (path=/, SameSite=Lax).
 * - Envelope JSON: {"v":1,"alg":"A256GCM","iv":"<b64 12B>","ct":"<b64 ciphertext+tag>"}
 *   (same shape the Clojure vault uses; iv/ct are plain standard base64).
 * - encryptString/decryptString return Promises; decryptString resolves to
 *   null on wrong key / bad input instead of throwing.
 */
(function (global) {
  'use strict';

  var SBX = global.SBX = global.SBX || {};

  var COOKIE_NAME = 'sbx_key';
  var COOKIE_MAX_AGE = 31536000;   // 1 year
  var KEY_BYTES = 32;
  var IV_BYTES = 12;
  var ALG = 'A256GCM';
  var VER = 1;

  // ---- base64 (standard alphabet, JSON-compatible) -------------------------

  function bytesToB64(bytes) {
    var bin = '';
    for (var i = 0; i < bytes.length; i++) { bin += String.fromCharCode(bytes[i]); }
    return global.btoa(bin);
  }

  function b64ToBytes(b64) {
    var bin = global.atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) { out[i] = bin.charCodeAt(i); }
    return out;
  }

  function subtle() {
    return (global.crypto && global.crypto.subtle) || null;
  }

  function supported() {
    return !!(global.crypto && typeof global.crypto.getRandomValues === 'function' && subtle());
  }

  // ---- cookie helpers ------------------------------------------------------

  function getCookie(name) {
    var doc = global.document;
    if (!doc || typeof doc.cookie !== 'string') { return null; }
    var parts = doc.cookie.split(';');
    for (var i = 0; i < parts.length; i++) {
      var part = parts[i].replace(/^\s+/, '');
      var eq = part.indexOf('=');
      if (eq < 0) { continue; }
      if (part.slice(0, eq) === name) {
        var raw = part.slice(eq + 1).trim();
        try { return decodeURIComponent(raw); } catch (err) { return raw; }
      }
    }
    return null;
  }

  function setCookie(name, value, maxAgeSec) {
    var doc = global.document;
    if (!doc) { return; }
    var age = (typeof maxAgeSec === 'number' && isFinite(maxAgeSec)) ? maxAgeSec : COOKIE_MAX_AGE;
    doc.cookie = name + '=' + encodeURIComponent(String(value)) +
      '; path=/; max-age=' + Math.floor(age) + '; SameSite=Lax';
  }

  // ---- key management ------------------------------------------------------

  // Valid key = standard base64 that decodes to exactly 32 bytes (and round-trips).
  function validKeyB64(val) {
    if (typeof val !== 'string' || !val) { return false; }
    try {
      var bytes = b64ToBytes(val);
      return bytes.length === KEY_BYTES && bytesToB64(bytes) === val;
    } catch (err) { return false; }
  }

  function getKey() {
    var val = getCookie(COOKIE_NAME);
    return validKeyB64(val) ? val : null;
  }

  function randomKeyB64() {
    var bytes = new Uint8Array(KEY_BYTES);
    global.crypto.getRandomValues(bytes);
    return bytesToB64(bytes);
  }

  // Idempotent: returns the existing valid cookie key, or creates one.
  // The key is 32 random bytes from crypto.getRandomValues, which works in
  // insecure contexts (plain http on a LAN IP) too — only encrypt/decrypt
  // need crypto.subtle (the server does the sealing, so the key still exists
  // and is sent as X-Sandbox-Key).
  function ensureKey() {
    var existing = getKey();
    if (existing) { return Promise.resolve(existing); }
    if (!(global.crypto && typeof global.crypto.getRandomValues === 'function')) {
      SBX.crypto.available = false;
      return Promise.resolve(null);
    }
    var key = randomKeyB64();
    setCookie(COOKIE_NAME, key, COOKIE_MAX_AGE);
    return Promise.resolve(key);
  }

  // ---- AES-GCM -------------------------------------------------------------

  function importKey(keyB64, usage) {
    var s = subtle();
    if (!s) { return Promise.reject(new Error('WebCrypto unavailable (insecure context)')); }
    if (!validKeyB64(keyB64)) { return Promise.reject(new Error('Invalid key')); }
    return s.importKey('raw', b64ToBytes(keyB64), { name: 'AES-GCM' }, false, [usage]);
  }

  // Promise<string> -> envelope JSON.
  function encryptString(plaintext, keyB64) {
    return Promise.resolve().then(function () {
      return importKey(keyB64, 'encrypt');
    }).then(function (key) {
      var iv = new Uint8Array(IV_BYTES);
      global.crypto.getRandomValues(iv);
      var data = new global.TextEncoder().encode(String(plaintext == null ? '' : plaintext));
      return subtle().encrypt({ name: 'AES-GCM', iv: iv }, key, data).then(function (ct) {
        return JSON.stringify({
          v: VER,
          alg: ALG,
          iv: bytesToB64(iv),
          ct: bytesToB64(new Uint8Array(ct))
        });
      });
    });
  }

  // Promise<string|null>: resolves to plaintext, or null on wrong key / bad envelope.
  function decryptString(envelopeJson, keyB64) {
    return Promise.resolve().then(function () {
      var env = typeof envelopeJson === 'string' ? JSON.parse(envelopeJson) : envelopeJson;
      if (!env || env.v !== VER || env.alg !== ALG) { return null; }
      if (typeof env.iv !== 'string' || typeof env.ct !== 'string') { return null; }
      var iv = b64ToBytes(env.iv);
      var ct = b64ToBytes(env.ct);
      return importKey(keyB64, 'decrypt').then(function (key) {
        return subtle().decrypt({ name: 'AES-GCM', iv: iv }, key, ct);
      }).then(function (plain) {
        return new global.TextDecoder().decode(new Uint8Array(plain));
      });
    }).catch(function () { return null; });
  }

  // true iff str parses as our envelope: v 1, alg A256GCM, string iv + ct.
  function isSealed(str) {
    if (typeof str !== 'string') { return false; }
    try {
      var env = JSON.parse(str);
      return !!env && typeof env === 'object' &&
        env.v === VER && env.alg === ALG &&
        typeof env.iv === 'string' && typeof env.ct === 'string';
    } catch (err) { return false; }
  }

  function init() {
    SBX.crypto.available = supported();
    return SBX.crypto;
  }

  SBX.crypto = {
    available: supported(),
    init: init,
    getKey: getKey,
    ensureKey: ensureKey,
    getCookie: getCookie,
    setCookie: setCookie,
    encryptString: encryptString,
    decryptString: decryptString,
    isSealed: isSealed
  };

  if (global.document && global.document.addEventListener) {
    global.document.addEventListener('DOMContentLoaded', function () {
      try { init(); } catch (err) { /* never block boot */ }
    });
  }
})(typeof window !== 'undefined' ? window : globalThis);
