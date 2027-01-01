/* dao.sandbox web IDE — SBX.api
 *
 * Classic script (no modules, no imports). Thin fetch wrapper over the REST API
 * in docs/WEB.md §2.5 / §4.
 *
 * - Session id and bearer token are read lazily from SBX.store.state
 *   (falling back to the last values passed to setSession/setToken), so this
 *   file does not require store.js to have run before it is loaded.
 * - Every JSON body is sent as application/json; Authorization: Bearer <token>
 *   is attached when a token is known.
 * - Non-2xx (or network failure) -> throw Error(json.error || 'HTTP ' + status).
 */
(function (global) {
  'use strict';

  var SBX = global.SBX = global.SBX || {};

  // Fallback copies used only when SBX.store is absent or its state is unset.
  var fallback = { sessionId: null, token: null };

  function storeState() {
    var st = global.SBX && global.SBX.store && global.SBX.store.state;
    return st || null;
  }

  function storeSet(patch) {
    if (SBX.store && typeof SBX.store.set === 'function') {
      SBX.store.set(patch);
      return true;
    }
    return false;
  }

  function currentSessionId() {
    var st = storeState();
    if (st && st.sessionId) { return st.sessionId; }
    return fallback.sessionId || null;
  }

  function currentToken() {
    var st = storeState();
    if (st && st.token) { return st.token; }
    return fallback.token || null;
  }

  function cleanToken(token) {
    return (token === undefined || token === null || token === '') ? null : String(token);
  }

  function setSession(sessionId, token) {
    fallback.sessionId = (sessionId === undefined || sessionId === null || sessionId === '')
      ? null : String(sessionId);
    var patch = { sessionId: fallback.sessionId };
    if (token !== undefined) {
      fallback.token = cleanToken(token);
      patch.token = fallback.token;
    }
    // Mirror into SBX.store (no-op when store.js has not loaded).
    storeSet(patch);
  }

  function setToken(token) {
    fallback.token = cleanToken(token);
    storeSet({ token: fallback.token });
  }

  function sessionUrl(suffix) {
    var id = currentSessionId();
    if (!id) {
      throw new Error('No active session (call SBX.api.setSession first)');
    }
    return '/api/sessions/' + encodeURIComponent(id) + (suffix || '');
  }

  function fileUrl(path) {
    if (path === undefined || path === null || path === '') {
      throw new Error('File path required');
    }
    var clean = String(path).replace(/^\/+/, '');
    if (!clean) {
      throw new Error('File path required');
    }
    var encoded = clean.split('/').map(function (seg) {
      return encodeURIComponent(seg);
    }).join('/');
    return sessionUrl('/files/' + encoded);
  }

  // True when the URL addresses a session file endpoint (/api/sessions/<id>/files/...).
  function isFilesUrl(url) {
    return /\/files(\/|$|\?)/.test(String(url || ''));
  }

  // Returns the X-Sandbox-Key header value (the cookie key) for file requests,
  // or null when no key is available (crypto.js absent, or key creation fails).
  // The key is only ever returned for use as a header — never appended to a URL.
  async function headerForFiles() {
    var c = SBX.crypto;
    if (!c || typeof c.ensureKey !== 'function') {
      return (c && typeof c.getKey === 'function') ? (c.getKey() || null) : null;
    }
    try {
      return (await c.ensureKey()) || (typeof c.getKey === 'function' ? c.getKey() || null : null);
    } catch (keyErr) {
      return null;
    }
  }

  // When the IDE is served under a path prefix (e.g. behind the portfolio's
  // /dao-sandbox-ide proxy) every absolute URL it builds must carry the
  // prefix. The server injects <meta name="sbx-base" content="/...">; absent,
  // this is '' and URLs stay root-relative.
  function basePath() {
    try {
      var m = (global.document && global.document.querySelector)
        ? global.document.querySelector('meta[name="sbx-base"]') : null;
      var c = m && m.getAttribute ? (m.getAttribute('content') || '') : '';
      c = String(c).replace(/\/+$/, '');
      return (c.charAt(0) === '/') ? c : '';
    } catch (err) { return ''; }
  }

  async function raw(method, url, body, token, options) {
    var verb = String(method || 'GET').toUpperCase();
    var target = String(url || '');
    if (!/^https?:\/\//i.test(target) && target.charAt(0) !== '/') {
      target = '/api/' + target;
    }
    // Prefix root-absolute paths (never protocol-relative //host or full URLs).
    if (target.charAt(0) === '/' && target.charAt(1) !== '/') {
      var bp = basePath();
      if (bp && target.indexOf(bp + '/') !== 0) target = bp + target;
    }

    var headers = { 'Accept': 'application/json' };
    var tok = (token !== undefined) ? cleanToken(token) : currentToken();
    if (tok) {
      headers['Authorization'] = 'Bearer ' + tok;
    }

    // Attach the session key header on file writes (unless opted out) so the
    // server can seal the body at rest, and on file reads so it can decrypt.
    var opts = (options && typeof options === 'object') ? options : {};
    if (opts.headers && typeof opts.headers === 'object') {
      Object.keys(opts.headers).forEach(function (h) {
        if (opts.headers[h] !== undefined && opts.headers[h] !== null) headers[h] = String(opts.headers[h]);
      });
    }
    if (isFilesUrl(target) && opts.encrypt !== false && (verb === 'PUT' || verb === 'GET')) {
      var fileKey = await headerForFiles();
      if (fileKey) {
        headers['X-Sandbox-Key'] = fileKey;
      }
    }

    var payload;
    var hasBody = (body !== undefined && body !== null && body !== '');
    if (hasBody) {
      headers['Content-Type'] = 'application/json';
      payload = (typeof body === 'string') ? body : JSON.stringify(body);
    } else if (verb === 'POST' || verb === 'PUT' || verb === 'PATCH') {
      // Bodyless POST/PUT still send an empty JSON object so JSON parsers on
      // the server never see an empty stream.
      headers['Content-Type'] = 'application/json';
      payload = '{}';
    }

    var res;
    try {
      res = await fetch(target, {
        method: verb,
        headers: headers,
        body: payload,
        credentials: 'same-origin',
        cache: 'no-store'
      });
    } catch (netErr) {
      throw new Error('Network error: ' + ((netErr && netErr.message) || String(netErr)));
    }

    var text = '';
    try {
      text = await res.text();
    } catch (readErr) {
      text = '';
    }

    var json = null;
    if (text) {
      try {
        json = JSON.parse(text);
      } catch (parseErr) {
        json = null;
      }
    }

    if (!res.ok) {
      var err = new Error((json && json.error) ? json.error : ('HTTP ' + res.status));
      err.status = res.status;
      if (json && json.code) { err.code = json.code; }
      if (json && json.status) { err.apiStatus = json.status; }
      throw err;
    }

    if (json !== null) { return json; }
    if (!text) { return {}; }
    return { text: text };
  }

  async function createSession(name, options) {
    var nm = (name === undefined || name === null || name === '') ? 'Untitled' : String(name);
    var body = { name: nm };
    if (options) {
      if (options.contract) { body.contract = String(options.contract); }
      if (options.cpuCores !== undefined && !isNaN(options.cpuCores)) { body.cpuCores = options.cpuCores; }
      if (options.storageMb !== undefined && !isNaN(options.storageMb)) { body.storageMb = options.storageMb; }
      if (options.memoryMb !== undefined && !isNaN(options.memoryMb)) { body.memoryMb = options.memoryMb; }
      if (options.timeoutMs !== undefined && !isNaN(options.timeoutMs)) { body.timeoutMs = options.timeoutMs; }
      if (options.masterKey) { body.masterKey = String(options.masterKey); }
    }
    // Carry the cookie key so a session re-created under the same id can be
    // warmed from its sealed vault (decrypts only for the key that sealed it).
    var key = await headerForFiles();
    var headers = key ? { 'X-Sandbox-Key': key } : undefined;
    return raw('POST', '/api/sessions', body, undefined, headers ? { headers: headers } : undefined);
  }

  // Resource contracts offered by the provider (or the built-in catalogue).
  async function listContracts() {
    return raw('GET', '/api/contracts');
  }
  // Whether this server has the development master key enabled (+ its public key).
  async function master() {
    return raw('GET', '/api/master');
  }

  // Provider nodes the IDE knows about, each with live capacity + contracts.
  async function listProviders() {
    return raw('GET', '/api/providers');
  }

  async function listSessions() {
    return raw('GET', '/api/sessions');
  }

  async function getSession() {
    return raw('GET', sessionUrl(''));
  }

  async function deleteSession() {
    return raw('DELETE', sessionUrl(''));
  }

  async function putFile(path, source) {
    return raw('PUT', fileUrl(path), { source: (source === undefined || source === null) ? '' : String(source) });
  }

  async function getFile(path) {
    return raw('GET', fileUrl(path));
  }

  async function deleteFile(path) {
    return raw('DELETE', fileUrl(path));
  }

  async function renameFile(path, newPath) {
    if (newPath === undefined || newPath === null || newPath === '') {
      throw new Error('New file path required');
    }
    return raw('POST', fileUrl(path) + '/rename', { to: String(newPath) });
  }

  async function evalCode(code) {
    return raw('POST', sessionUrl('/eval'), { path: (storeState() || {}).activeFile || 'main.py', code: (code === undefined || code === null) ? '' : String(code) });
  }

  async function runFile(path) {
    if (path === undefined || path === null || path === '') {
      throw new Error('File path required');
    }
    return raw('POST', sessionUrl('/run'), { path: String(path) });
  }

  async function snapshot() {
    return raw('POST', sessionUrl('/snapshot'));
  }

  async function listSnapshots() {
    return raw('GET', sessionUrl('/snapshots'));
  }

  async function restore(hash) {
    if (hash === undefined || hash === null || hash === '') {
      throw new Error('Snapshot hash required');
    }
    return raw('POST', sessionUrl('/restore'), { hash: hash });
  }

  async function functions() {
    return raw('GET', sessionUrl('/functions'));
  }

  async function share(caps, ttlSeconds) {
    var capList = (caps === undefined || caps === null) ? ['sandbox/read'] : caps;
    var ttl = (ttlSeconds === undefined || ttlSeconds === null) ? 3600 : ttlSeconds;
    return raw('POST', sessionUrl('/share'), { caps: capList, ttlSeconds: ttl });
  }

  async function renew() {
    return raw('POST', sessionUrl('/renew'));
  }

  async function lease() {
    return raw('GET', sessionUrl('/lease'));
  }

  async function output() {
    return raw('GET', sessionUrl('/output'));
  }

  // Delete every host-side (vault) copy of this session's files. The browser
  // holds the only key, so the ciphertext becomes unrecoverable.
  async function purgeFiles() {
    return raw('POST', sessionUrl('/purge'));
  }

  async function getConfig() {
    return raw('GET', sessionUrl('/config'));
  }

  async function setConfig(config) {
    return raw('POST', sessionUrl('/config'), {
      provider: config && config.provider,
      baseUrl: config && config.baseUrl,
      apiKey: config && config.apiKey,
      model: config && config.model
    });
  }

  // Environment variables live in the workspace ".env" file (KEY=value lines)
  // and are applied to the CPython runtime as os.environ.
  async function getEnv() {
    var res;
    try {
      res = await getFile('.env');
    } catch (e) {
      if (e && (e.status === 404 || e.code === 'not_found')) return { source: '' };
      throw e;
    }
    return { source: (res && (res.source !== undefined ? res.source : '')) || '' };
  }

  async function setEnv(source) {
    return putFile('.env', (source === undefined || source === null) ? '' : String(source));
  }

  SBX.api = {
    setSession: setSession,
    setToken: setToken,
    createSession: createSession,
    listContracts: listContracts,
    master: master,
    listProviders: listProviders,
    listSessions: listSessions,
    getSession: getSession,
    deleteSession: deleteSession,
    putFile: putFile,
    getFile: getFile,
    deleteFile: deleteFile,
    renameFile: renameFile,
    evalCode: evalCode,
    complete: function (prefix, suffix) {
      return raw('POST', sessionUrl('/complete'), {prefix: prefix, suffix: suffix});
    },
    getConfig: getConfig,
    setConfig: setConfig,
    getEnv: getEnv,
    setEnv: setEnv,
    runFile: runFile,
    snapshot: snapshot,
    listSnapshots: listSnapshots,
    restore: restore,
    functions: functions,
    share: share,
    renew: renew,
    lease: lease,
    output: output,
    purgeFiles: purgeFiles,
    raw: raw
  };
})(window);