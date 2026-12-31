/* app.js — SBX.app.boot(): session bootstrap + wiring for the dao.sandbox web IDE.
 *
 * Classic script (no modules, no imports). Contract: docs/WEB.md §4.
 *
 *   SBX.app = { boot() };
 *
 * Flow (all steps guarded: a missing sibling module never breaks boot):
 *   1. ?s=&token= shared link  ->  localStorage.sbx_session  ->  api.createSession('Untitled')
 *   2. api.setSession(id, token) + store.set({sessionId, token})
 *   3. api.getSession() -> store files / fileOrder / functions / lease / sandbox
 *      (empty sandbox -> putFile('main.py', template))
 *   4. mount SBX.editor on #editor-host, load active file; onChange -> store + 800ms
 *      debounced autosave (api.putFile); onRun -> SBX.runner.runActiveFile()
 *   5. init files / console(+bindRepl) / runner / snapshots / share / lease, outline.render
 *   6. store subscription -> #session-name, #session-status, #status-text, #outline
 *   7. read-only mode when the token lacks :sandbox/eval (run / REPL / save disabled)
 *   8. DOMContentLoaded -> boot()
 */
(function (global) {
  'use strict';

  var SBX = (global.SBX = global.SBX || {});
  var doc = global.document;

  var STORAGE_KEY = 'sbx_session';
  var TEMPLATE_FILE = 'main.py';
  var TEMPLATE_MAIN_PY = 'def square(x): return x * x\nprint(square(6))\n';
  var SAVE_DEBOUNCE_MS = 800;
  var AUTOSAVE_MS = 5000;        // periodic autosave tick for dirty files

  // Module-level wiring flags / transient state.
  var booting = false;
  var booted = false;
  var editorWired = false;
  var globalWired = false;
  var canWrite = true;           // token carries :sandbox/write (unknown caps -> true)
  var saveTimers = {};           // path -> timeout id (pending debounced PUT)
  var autosaveTimer = null;      // setInterval id for the 5s autosave tick
  var pendingRun = false;        // a flush-then-run is in flight
  var lastActiveFile = null;     // for the editor sync safety net
  var lastOutlineRef = null;     // last store.functions array rendered
  var unsubscribes = [];
  var warnedInsecure = false;    // one-shot console warning for non-https

  // ---------------------------------------------------------------------------
  // Client encryption key (cookie: sbx_key)
  // ---------------------------------------------------------------------------
  //
  // The key lives in an httpOnly-less cookie managed by crypto.js; it is never
  // written to localStorage. localStorage keeps only { id, token }.

  function ensureKey() {
    var c = SBX.crypto;
    if (!c) return null;
    if (c.available === false && !warnedInsecure) {
      warnedInsecure = true;
      if (global.console && global.console.warn) {
        global.console.warn('[SBX.app] Insecure context (http): the page cannot call WebCrypto; '
          + 'the file key is still generated and files are still sealed at rest by the server.');
      }
    }
    if (typeof c.ensureKey === 'function') {
      try {
        var res = c.ensureKey();
        if (res && typeof res.catch === 'function') res.catch(function () { /* logged by crypto.js */ });
        return res;
      } catch (err) { /* crypto.js missing/misconfigured never blocks boot */ }
    }
    return null;
  }

  // ---------------------------------------------------------------------------
  // Tiny helpers
  // ---------------------------------------------------------------------------

  function $(id) {
    try { return doc ? doc.getElementById(id) : null; } catch (e) { return null; }
  }

  function stateOf(mod) {
    return (mod && typeof mod.get === 'function') ? (mod.get() || {}) : {};
  }

  function getState() {
    var s = stateOf(SBX.store);
    if (s && (s.files || s.sessionId !== undefined)) return s;
    return (SBX.store && SBX.store.state) || {};
  }

  function setState(patch) {
    if (SBX.store && typeof SBX.store.set === 'function') {
      try { SBX.store.set(patch); return; } catch (err) { logErr('store.set failed', err); }
    } else if (SBX.store && SBX.store.state && patch && typeof patch === 'object') {
      for (var k in patch) {
        if (Object.prototype.hasOwnProperty.call(patch, k)) SBX.store.state[k] = patch[k];
      }
    }
  }

  function subscribe(fn) {
    if (SBX.store && typeof SBX.store.on === 'function') {
      try {
        var off = SBX.store.on(fn);
        if (typeof off === 'function') unsubscribes.push(off);
      } catch (err) { logErr('store.on failed', err); }
    }
  }

  function logErr(msg, err) {
    if (global.console && global.console.error) {
      global.console.error('[SBX.app] ' + msg + (err ? ': ' + errMsg(err) : ''), err || '');
    }
  }

  function errMsg(err) {
    if (!err) return 'unknown error';
    return err.message ? String(err.message) : String(err);
  }

  function assign(target) {
    for (var i = 1; i < arguments.length; i++) {
      var src = arguments[i];
      if (src && typeof src === 'object') {
        for (var k in src) {
          if (Object.prototype.hasOwnProperty.call(src, k)) target[k] = src[k];
        }
      }
    }
    return target;
  }

  function hasOwn(obj, key) {
    return !!obj && Object.prototype.hasOwnProperty.call(obj, key);
  }

  function nearest(el, selector) {
    if (!el) return null;
    if (typeof el.closest === 'function') {
      try { return el.closest(selector); } catch (e) { return null; }
    }
    return null;
  }

  // Toast: prefer SBX.toast.show when another module provides it, else paint
  // into #toast-root using the shell's `.toast` class.
  function toast(msg, kind) {
    if (SBX.toast && typeof SBX.toast.show === 'function') {
      try { SBX.toast.show(msg, kind); return; } catch (e) { /* fall through */ }
    }
    var root = $('toast-root');
    if (!root) {
      if (global.console && global.console.warn) global.console.warn('[SBX.app] ' + msg);
      return;
    }
    var el = doc.createElement('div');
    el.className = 'toast' + (kind ? ' ' + kind : '');
    el.setAttribute('role', kind === 'error' ? 'alert' : 'status');
    el.textContent = String(msg);
    root.appendChild(el);
    var ttl = kind === 'error' ? 4500 : 2600;
    var timer = global.setTimeout(function () {
      if (el.parentNode) el.parentNode.removeChild(el);
    }, ttl);
    el.addEventListener('click', function () {
      global.clearTimeout(timer);
      if (el.parentNode) el.parentNode.removeChild(el);
    });
  }

  // ---------------------------------------------------------------------------
  // Credentials: shared link / localStorage / fresh session
  // ---------------------------------------------------------------------------

  function parseQuery() {
    var out = {};
    try {
      var search = (global.location && global.location.search) || '';
      if (!search) return out;
      if (typeof global.URLSearchParams === 'function') {
        var usp = new global.URLSearchParams(search);
        var s = usp.get('s');
        var t = usp.get('token');
        if (s) out.s = s;
        if (t) out.token = t;
        return out;
      }
      // Manual fallback: strip leading '?', split on '&'.
      search.replace(/^\?/, '').split('&').forEach(function (pair) {
        if (!pair) return;
        var idx = pair.indexOf('=');
        var rawKey = idx === -1 ? pair : pair.slice(0, idx);
        var rawVal = idx === -1 ? '' : pair.slice(idx + 1);
        var key = '';
        var val = '';
        try { key = decodeURIComponent(rawKey.replace(/\+/g, ' ')); val = decodeURIComponent(rawVal.replace(/\+/g, ' ')); }
        catch (e) { key = rawKey; val = rawVal; }
        if (key === 's' || key === 'token') out[key] = val;
      });
    } catch (err) { /* ignore malformed URLs */ }
    return out;
  }

  function readSaved() {
    try {
      var raw = global.localStorage ? global.localStorage.getItem(STORAGE_KEY) : null;
      if (!raw) return null;
      var parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object') return null;
      var id = parsed.id || parsed.sessionId;
      if (!id || typeof id !== 'string') return null;
      return { id: id, token: parsed.token ? String(parsed.token) : null };
    } catch (err) { return null; }
  }

  function writeSaved(creds) {
    try {
      if (global.localStorage) {
        global.localStorage.setItem(STORAGE_KEY, JSON.stringify({ id: creds.id, token: creds.token || null }));
      }
    } catch (err) { /* private mode / quota — ignore */ }
  }

  function clearSaved() {
    try {
      if (global.localStorage) global.localStorage.removeItem(STORAGE_KEY);
    } catch (err) { /* ignore */ }
  }

  // ---------------------------------------------------------------------------
  // Capability sniffing: bearer = base64(EDN map) — see dao.sandbox.shibi.
  // Returns the list of cap strings (e.g. ["sandbox/read", "sandbox/eval"]) or
  // null when the token cannot be decoded (then we assume full access and let
  // the server be the judge).
  // ---------------------------------------------------------------------------

  function decodeTokenText(token) {
    if (!token || typeof token !== 'string') return null;
    if (typeof global.atob !== 'function') return null;
    var b64 = token.trim().replace(/ /g, '+').replace(/-/g, '+').replace(/_/g, '/').replace(/\s/g, '');
    if (!b64) return null;
    while (b64.length % 4) b64 += '=';
    var bin = global.atob(b64);
    if (typeof global.TextDecoder === 'function' && typeof global.Uint8Array === 'function') {
      try {
        var bytes = new global.Uint8Array(bin.length);
        for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i) & 0xff;
        return new global.TextDecoder('utf-8').decode(bytes);
      } catch (e) { /* fall through to escape() */ }
    }
    try { return decodeURIComponent(global.escape(bin)); } catch (e2) { return bin; }
  }

  function decodeCaps(token) {
    try {
      var text = decodeTokenText(token);
      if (!text) return null;
      var m = /:token\/caps\s*#\{([^}]*)\}/.exec(text);
      if (!m) {
        // Decoded to an EDN token map with no caps set -> no capabilities.
        return (/:token\/sig|:token\/id/.test(text)) ? [] : null;
      }
      var found = m[1].match(/sandbox\/[a-z]+/g);
      return found || [];
    } catch (err) { return null; }
  }

  function capsInclude(caps, cap) {
    return !!caps && caps.indexOf(cap) !== -1;
  }

  // ---------------------------------------------------------------------------
  // Session bundle normalisation
  // ---------------------------------------------------------------------------

  function normalizeBundle(data) {
    var session = (data && data.session && typeof data.session === 'object') ? data.session : {};
    var sources = (data && data.sources && typeof data.sources === 'object') ? data.sources : {};
    var files = {};
    var order = [];
    var declared = Array.isArray(session.files) ? session.files : [];

    for (var i = 0; i < declared.length; i++) {
      var p = declared[i];
      if (typeof p === 'string' && order.indexOf(p) === -1) order.push(p);
    }
    Object.keys(sources).forEach(function (path) {
      var src = sources[path];
      files[path] = (src === null || src === undefined) ? '' : String(src);
      if (order.indexOf(path) === -1) order.push(path);
    });
    order.forEach(function (path) {
      if (!hasOwn(files, path)) files[path] = '';
    });

    return { session: session, files: files, order: order };
  }

  // ---------------------------------------------------------------------------
  // Editor: mount + listeners
  // ---------------------------------------------------------------------------

  function mountEditor() {
    var ed = SBX.editor;
    if (!ed || typeof ed.mount !== 'function') return;
    var host = $('editor-host');
    try {
      ed.mount('#editor-host');
    } catch (err) {
      logErr('editor.mount(selector) failed', err);
    }
    // Tolerate an editor implementation that wants an element instead of a selector.
    if (host && !host.firstChild) {
      try { ed.mount(host); } catch (err2) { logErr('editor.mount(element) failed', err2); }
    }
  }

  function setEditorValue(text) {
    if (SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(text === null || text === undefined ? '' : String(text)); return true; }
      catch (err) { logErr('editor.setValue failed', err); }
    }
    return false;
  }

  function getEditorValue() {
    if (SBX.editor && typeof SBX.editor.getValue === 'function') {
      try { return SBX.editor.getValue(); } catch (err) { /* ignore */ }
    }
    return null;
  }

  // ---------------------------------------------------------------------------
  // Autosave: debounce 800ms per path -> api.putFile(path, source)
  // ---------------------------------------------------------------------------

  function scheduleSave(path) {
    if (!path) return;
    if (saveTimers[path]) global.clearTimeout(saveTimers[path]);
    saveTimers[path] = global.setTimeout(function () {
      delete saveTimers[path];
      saveFile(path);
    }, SAVE_DEBOUNCE_MS);
  }

  function saveFile(path) {
    var ap = SBX.api;
    var s = getState();
    if (!ap || typeof ap.putFile !== 'function') return Promise.resolve(null);
    if (!path || s.readOnly === true || !canWrite) return Promise.resolve(null);
    var files = s.files || {};
    if (!hasOwn(files, path)) return Promise.resolve(null);
    var source = files[path];
    if (typeof source !== 'string') source = source === null || source === undefined ? '' : String(source);

    var p;
    try {
      p = ap.putFile(path, source);
    } catch (err) {
      p = Promise.reject(err);
    }
    return Promise.resolve(p).then(function () {
      var st = getState();
      var dirty = assign({}, st.dirty || {});
      // Only clear the flag if the buffer still matches what we just saved.
      if (st.files && st.files[path] === source) delete dirty[path];
      setState({ dirty: dirty });
      // A save is activity: renew the lease in the background (silently; a
      // failed renew just means the connection is gone and the lease lapses).
      if (SBX.lease && typeof SBX.lease.autoRenew === 'function') {
        try { Promise.resolve(SBX.lease.autoRenew()).catch(function () {}); } catch (err) {}
      }
      return true;
    }).catch(function (err) {
      var st = getState();
      if (st.status !== 'running') setState({ status: 'error' });
      toast('Save failed (' + path + '): ' + errMsg(err), 'error');
      return false;
    });
  }

  // Flush every pending debounced save now; resolves when all PUTs settle.
  function flushSaves() {
    var paths = Object.keys(saveTimers);
    if (!paths.length) return Promise.resolve([]);
    var waits = paths.map(function (path) {
      global.clearTimeout(saveTimers[path]);
      delete saveTimers[path];
      return saveFile(path);
    });
    return Promise.all(waits);
  }

  function handleEditorChange(value) {
    var s = getState();
    var path = s.activeFile;
    if (!path) return;
    var files = assign({}, s.files || {});
    var text = (value === null || value === undefined) ? '' : String(value);
    if (files[path] === text) return; // no-op echo

    // Safety: a programmatic load of another file (should already be silent in
    // editor.js) must never be attributed to the old active file.
    var keys = Object.keys(files);
    for (var i = 0; i < keys.length; i++) {
      if (keys[i] !== path && files[keys[i]] === text) return;
    }

    files[path] = text;
    var dirty = assign({}, s.dirty || {});
    dirty[path] = true;
    setState({ files: files, dirty: dirty });

    if (s.readOnly === true || !canWrite) return; // no saving in read-only mode
    scheduleSave(path);
  }

  // Ctrl/Cmd+S: stop the debounce, save the active file right now, and say so.
  function requestSave() {
    var s = getState();
    if (s.readOnly === true || !canWrite) {
      toast('Read-only share — saving is disabled', 'error');
      return Promise.resolve(null);
    }
    var path = s.activeFile;
    if (!path) return Promise.resolve(null);
    // Cancel any pending debounce for this path so it doesn't double-PUT.
    if (saveTimers[path]) {
      global.clearTimeout(saveTimers[path]);
      delete saveTimers[path];
    }
    return saveFile(path).then(function (ok) {
      if (ok) toast('Saved ' + path);
      return ok;
    });
  }

  // ---------------------------------------------------------------------------
  // Running (Run button / Ctrl+Enter): flush pending saves, then runner.runActiveFile
  // ---------------------------------------------------------------------------

  function requestRun() {
    var s = getState();
    if (s.readOnly === true) {
      toast('Read-only share — running is disabled', 'error');
      return;
    }
    var runner = SBX.runner;
    if (!runner || typeof runner.runActiveFile !== 'function') {
      toast('Run is not available (runner.js missing)', 'error');
      return;
    }
    if (s.status === 'running' || pendingRun) {
      toast('Already running…', 'info');
      return;
    }
    var btn = $('btn-run');
    if (btn && btn.disabled) return; // runner busy / lease reclaimed / read-only

    pendingRun = true;
    flushSaves().then(function () {
      pendingRun = false;
      try {
        var res = runner.runActiveFile();
        if (res && typeof res.catch === 'function') res.catch(function () { /* runner logs its own errors */ });
      } catch (err) {
        toast('Run failed: ' + errMsg(err), 'error');
      }
    }, function () {
      pendingRun = false;
    });
  }

  function wireNewSession() {
    var open = $('btn-new-session');
    var dialog = $('session-dialog');
    var form = $('session-form');
    if (!open || !dialog || !form) return;
    var create = $('session-create');
    var cancel = $('session-cancel');
    var error = $('session-error');
    var select = $('session-contract');
    var terms = $('session-contract-terms');
    var list = $('session-contract-list');
    var contractList = [];
    var contractFor = function (id) {
      for (var i = 0; i < contractList.length; i++) {
        if (contractList[i].id === id) return contractList[i];
      }
      return null;
    };
    var stamp = function (ms) {
      if (typeof ms !== 'number' || !ms) return '';
      var d = new Date(ms);
      return d.toISOString().replace('T', ' ').slice(0, 16) + ' UTC';
    };
    var describe = function (c) {
      return c.cpuCores + ' CPU · ' + c.storageMb + ' MiB disk · ' + c.memoryMb + ' MiB RAM · '
        + (c.timeoutMs >= 1000 ? (c.timeoutMs / 1000) + ' s' : c.timeoutMs + ' ms') + ' turn';
    };
    var syncTerms = function () {
      var c = contractFor(select.value);
      if (!terms) return;
      if (!c) { terms.textContent = ''; return; }
      terms.textContent = describe(c) + ' · expires ' + stamp(c.expiresAt);
    };
    var renderCards = function () {
      if (!list) return;
      list.innerHTML = '';
      contractList.forEach(function (c) {
        var card = document.createElement('button');
        card.type = 'button';
        card.className = 'contract-card' + (c.id === select.value ? ' picked' : '');
        card.setAttribute('aria-pressed', c.id === select.value ? 'true' : 'false');
        card.innerHTML =
          '<span class="cc-head"><span class="cc-name">' + esc(c.name) + '</span>'
          + '<span class="cc-addr">' + esc(c.address || '') + '</span></span>'
          + '<span class="cc-res">' + esc(describe(c)) + '</span>'
          + '<span class="cc-exp">expires ' + esc(stamp(c.expiresAt)) + '</span>';
        card.onclick = function () {
          select.value = c.id;
          syncTerms();
          renderCards();
        };
        list.appendChild(card);
      });
    };
    var esc = function (s) {
      return String(s === undefined || s === null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
    };
    var loadContracts = function () {
      if (!SBX.api || typeof SBX.api.listContracts !== 'function') return;
      Promise.resolve(SBX.api.listContracts()).then(function (res) {
        var arr = res && res.contracts;
        if (!Array.isArray(arr) || !arr.length) return;
        contractList = arr;
        var current = select.value;
        select.innerHTML = '';
        arr.forEach(function (c) {
          var opt = document.createElement('option');
          opt.value = c.id;
          opt.textContent = c.name + ' — ' + c.storageMb + ' MiB disk · ' + c.memoryMb + ' MiB RAM';
          select.appendChild(opt);
        });
        if (contractFor(current)) select.value = current;
        syncTerms();
        renderCards();
      }).catch(function () { /* keep the default option */ });
    };
    open.disabled = false;
    open.onclick = function () {
      error.hidden = true;
      loadContracts();
      dialog.showModal();
    };
    select.onchange = function () { syncTerms(); renderCards(); };
    cancel.onclick = function () { dialog.close(); };
    dialog.oncancel = function (ev) { if (create.disabled) ev.preventDefault(); };
    form.onsubmit = async function (ev) {
      ev.preventDefault();
      if (create.disabled) return;
      create.disabled = cancel.disabled = true;
      error.hidden = true;
      try {
        await flushSaves();
        if (Object.keys(getState().dirty || {}).length) throw new Error('Save your edits before switching sessions.');
        var fields = form.elements;
        var advanced = $('session-advanced');
        var picked = contractFor(select.value);
        var options = { contract: select.value };
        if (advanced && advanced.open) {
          options.cpuCores = fields.cpuCores.valueAsNumber;
          options.storageMb = fields.storageMb.valueAsNumber;
          options.memoryMb = fields.memoryMb.valueAsNumber;
          options.timeoutMs = fields.timeoutMs.valueAsNumber;
        } else if (picked) {
          options = { contract: picked.id };
        }
        var masterKey = fields.masterKey && fields.masterKey.value ? fields.masterKey.value.trim() : '';
        if (masterKey) { options.masterKey = masterKey; }
        var created = await SBX.api.createSession(fields.sessionName.value.trim(), options);
        writeSaved(created);
        var saved = readSaved();
        if (!saved || saved.id !== created.id) throw new Error('Enable browser storage to switch sessions.');
        global.location.replace(global.location.pathname);
      } catch (err) {
        error.textContent = errMsg(err);
        error.hidden = false;
        create.disabled = cancel.disabled = false;
      }
    };
  }

  function wireGlobals() {
    if (globalWired || !doc || !doc.addEventListener) return;
    globalWired = true;

    // Ctrl/Cmd+Enter inside the editor: take it over so pending edits are
    // flushed before the file runs (capture phase -> editor/runner never see it).
    doc.addEventListener('keydown', function (ev) {
      if (!ev || ev.defaultPrevented) return;
      if (!(ev.ctrlKey || ev.metaKey) || ev.altKey) return;
      if (ev.key !== 'Enter' && ev.key !== 'Return' && ev.keyCode !== 13) return;
      if (!nearest(ev.target, '#editor-host')) return; // REPL & elsewhere: leave alone
      var s = getState();
      if (s.readOnly === true) {
        if (typeof ev.preventDefault === 'function') ev.preventDefault();
        if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
        toast('Read-only share — running is disabled', 'error');
        return;
      }
      if (typeof ev.preventDefault === 'function') ev.preventDefault();
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      requestRun();
    }, true);

    // Ctrl/Cmd+S anywhere: save the active file immediately (no page reload).
    doc.addEventListener('keydown', function (ev) {
      if (!ev || ev.defaultPrevented) return;
      if (!(ev.ctrlKey || ev.metaKey) || ev.altKey || ev.shiftKey) return;
      var k = ev.key;
      if (!(k === 's' || k === 'S' || ev.keyCode === 83)) return;
      if (typeof ev.preventDefault === 'function') ev.preventDefault();
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      requestSave();
    }, true);

    // Autosave: every 5s, flush any file that is still dirty.
    if (!autosaveTimer) {
      autosaveTimer = global.setInterval(function () {
        var s = getState();
        var dirty = s.dirty || {};
        var paths = Object.keys(dirty).filter(function (p) { return dirty[p] === true; });
        if (!paths.length) return;
        if (s.readOnly === true || !canWrite) return;
        paths.forEach(function (p) { saveFile(p); });
      }, AUTOSAVE_MS);
    }

    // #btn-run: same treatment (capture phase on document beats runner.js's
    // own click listener, which would otherwise run the stale server copy).
    doc.addEventListener('click', function (ev) {
      if (!ev) return;
      var btn = nearest(ev.target, '#btn-run');
      if (!btn) return;
      if (btn.disabled) return; // busy / reclaimed / read-only — let other modules react
      var s = getState();
      if (s.readOnly === true) return;
      if (typeof ev.preventDefault === 'function') ev.preventDefault();
      if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
      requestRun();
    }, true);

    // Best-effort save on unload.
    if (global.addEventListener) {
      global.addEventListener('pagehide', function () { flushSaves(); });
    }
  }

  function wireEditor() {
    var ed = SBX.editor;
    if (!ed || editorWired) return;
    editorWired = true;

    if (typeof ed.onChange === 'function') {
      try {
        ed.onChange(function (value) { handleEditorChange(value); });
      } catch (err) { logErr('editor.onChange failed', err); }
    }

    if (typeof ed.onRun === 'function') {
      try {
        ed.onRun(function () {
          var s = getState();
          if (s.readOnly === true) {
            toast('Read-only share — running is disabled', 'error');
            return;
          }
          var btn = $('btn-run');
          // runner.init() wires its own onRun handler first; if it already
          // started (button disabled / status running) don't run a second time.
          if (btn && btn.disabled) return;
          if (s.status === 'running') return;
          global.setTimeout(function () {
            var s2 = getState();
            var b = $('btn-run');
            if (s2.status === 'running' || (b && b.disabled)) return;
            requestRun();
          }, 0);
        });
      } catch (err) { logErr('editor.onRun failed', err); }
    }

    // Fallback for external activeFile changes that didn't push the text.
    subscribe(function (state) {
      var st = state || getState();
      if (st.activeFile === lastActiveFile) return;
      lastActiveFile = st.activeFile;
      if (!st.activeFile) return;
      var files = st.files || {};
      var src = hasOwn(files, st.activeFile) ? files[st.activeFile] : '';
      if (typeof src !== 'string') src = src === null || src === undefined ? '' : String(src);
      var cur = getEditorValue();
      if (cur !== null && cur !== src) setEditorValue(src);
    });
  }

  // ---------------------------------------------------------------------------
  // Read-only mode
  // ---------------------------------------------------------------------------

  var READONLY_DISABLE = ['btn-run', 'btn-snapshot', 'btn-share', 'btn-renew', 'btn-new-file', 'btn-packages', 'btn-repl', 'repl-input'];

  function applyReadOnly(readOnly) {
    if (!readOnly) return;
    for (var i = 0; i < READONLY_DISABLE.length; i++) {
      var el = $(READONLY_DISABLE[i]);
      if (!el) continue;
      el.disabled = true;
      if (el.setAttribute) el.setAttribute('aria-disabled', 'true');
      el.title = 'Read-only share — not available';
    }
    if (SBX.editor && typeof SBX.editor.setReadOnly === 'function') {
      try { SBX.editor.setReadOnly(true); } catch (err) { /* ignore */ }
    }
    var btn = $('btn-share');
    if (btn) btn.classList.add('is-disabled');
  }

  // ---------------------------------------------------------------------------
  // Chrome rendering (#session-name, #session-status, #status-text, #outline)
  // ---------------------------------------------------------------------------

  function statusText(state) {
    var status = state.status || 'idle';
    var base = status === 'running' ? 'Running…' : (status === 'error' ? 'Error' : 'Ready');
    if (state.readOnly === true) return base + ' · read-only';
    return base;
  }

  function renderChrome(state) {
    var st = state || getState();

    var nameEl = $('session-name');
    if (nameEl) {
      var name = st.sessionName || 'Untitled';
      var tag = nameEl.tagName ? String(nameEl.tagName).toUpperCase() : '';
      if (tag === 'INPUT' || tag === 'TEXTAREA') {
        if (nameEl.value !== name) nameEl.value = name;
      } else if (nameEl.textContent !== name) {
        nameEl.textContent = name;
      }
      if (doc && doc.title.indexOf(name) === -1) doc.title = name + ' — dao.sandbox';
    }

    var dot = $('session-status');
    if (dot) {
      var status = st.status || 'idle';
      if (dot.getAttribute('data-state') !== status) dot.setAttribute('data-state', status);
      if (dot.textContent !== status) dot.textContent = status;
      // keep the class tokens in sync too (css matches [data-state] and .running/.error)
      var cls = (dot.className || '').split(/\s+/).filter(function (c) {
        return c && c !== 'running' && c !== 'error' && c !== 'idle';
      });
      if (status === 'running' || status === 'error') cls.push(status);
      var nextCls = cls.join(' ');
      if (dot.className !== nextCls) dot.className = nextCls;
    }

    var stText = $('status-text');
    if (stText) {
      var txt = statusText(st);
      if (stText.textContent !== txt) stText.textContent = txt;
    }

    // outline: re-render whenever store.functions is replaced (boot calls it too)
    if (st.functions !== lastOutlineRef) {
      lastOutlineRef = st.functions;
      renderOutline(st.functions);
    }
  }

  function renderOutline(functions) {
    if (SBX.outline && typeof SBX.outline.render === 'function') {
      try { SBX.outline.render(functions); } catch (err) { logErr('outline.render failed', err); }
    }
  }

  // ---------------------------------------------------------------------------
  // Module init helpers
  // ---------------------------------------------------------------------------

  function callInit(name) {
    var mod = SBX[name];
    if (mod && typeof mod.init === 'function') {
      try { mod.init(); } catch (err) { logErr(name + '.init failed', err); }
    }
  }

  function initModules(functions) {
    callInit('files');
    callInit('console');
    // terminal.js wires the Terminal tab's ARIA/keyboard handling in init()
    // (guarded by its own `wired` flag, so this is idempotent).
    callInit('terminal');

    if (SBX.console && typeof SBX.console.bindRepl === 'function') {
      try {
        SBX.console.bindRepl(function (code) {
          var s = getState();
          if (s.readOnly === true) {
            toast('Read-only share — REPL is disabled', 'error');
            return Promise.resolve(null);
          }
          if (!SBX.runner || typeof SBX.runner.runRepl !== 'function') {
            return Promise.resolve(null);
          }
          return SBX.runner.runRepl(code);
        });
      } catch (err) { logErr('console.bindRepl failed', err); }
    }

    callInit('runner');
    callInit('snapshots');
    callInit('share');
    callInit('lease');
    callInit('settings');
    callInit('providers');

    renderOutline(functions);
    lastOutlineRef = functions;
  }

  // ---------------------------------------------------------------------------
  // Fatal boot error display
  // ---------------------------------------------------------------------------

  function fatal(message) {
    logErr(message);
    toast(message, 'error');
    var text = $('status-text');
    if (text) text.textContent = 'Error';
    var dot = $('session-status');
    if (dot) {
      dot.setAttribute('data-state', 'error');
      dot.textContent = 'error';
    }
    ['btn-run', 'btn-snapshot', 'btn-share', 'btn-repl', 'repl-input'].forEach(function (id) {
      var el = $(id);
      if (el) el.disabled = true;
    });
  }

  // ---------------------------------------------------------------------------
  // boot()
  // ---------------------------------------------------------------------------

  async function boot() {
    if (booting || booted) return;
    booting = true;

    var ap = SBX.api;
    if (!SBX.store) {
      booting = false;
      fatal('Boot failed: SBX.store is not loaded (store.js missing)');
      return;
    }
    if (!ap || typeof ap.createSession !== 'function') {
      booting = false;
      fatal('Boot failed: SBX.api is not loaded (api.js missing)');
      return;
    }

    // 0. Cookie key: create sbx_key on first visit before touching localStorage,
    //    so the key never has to be (and is not) stored in localStorage.
    ensureKey();

    // 1. Credentials: shared link -> localStorage -> new session.
    var qs = parseQuery();
    var creds = null;
    var fromShared = false;
    var fromStored = false;

    if (qs.s) {
      creds = { id: String(qs.s), token: qs.token ? String(qs.token) : null };
      fromShared = true;
    } else {
      var saved = readSaved();
      if (saved) {
        creds = { id: saved.id, token: saved.token || null };
        fromStored = true;
      }
    }

    if (!creds) {
      try {
        var created = await ap.createSession('Untitled');
        creds = { id: created.id, token: created.token || null };
        writeSaved(creds);
        ensureKey();
      } catch (err) {
        booting = false;
        fatal('Could not create a session: ' + errMsg(err));
        return;
      }
    }

    // 2. Point the API at the session (+ mirror into store).
    if (typeof ap.setSession === 'function') {
      try { ap.setSession(creds.id, creds.token || undefined); }
      catch (err) { logErr('api.setSession failed', err); }
    }
    setState({ sessionId: creds.id, token: creds.token || null });

    // 3. Load the session; a stale localStorage entry falls back to a new session.
    var data = null;
    try {
      data = await ap.getSession();
    } catch (err) {
      if (fromStored && !fromShared) {
        clearSaved();
        try {
          var fresh = await ap.createSession('Untitled');
          creds = { id: fresh.id, token: fresh.token || null };
          writeSaved(creds);
          ensureKey();
          if (typeof ap.setSession === 'function') ap.setSession(creds.id, creds.token || undefined);
          setState({ sessionId: creds.id, token: creds.token || null });
          data = await ap.getSession();
        } catch (err2) {
          booting = false;
          fatal('Could not open a session: ' + errMsg(err2));
          return;
        }
      } else {
        booting = false;
        fatal('Could not open session ' + creds.id + ': ' + errMsg(err));
        return;
      }
    }

    var bundle = normalizeBundle(data);
    var session = bundle.session;
    var files = bundle.files;
    var order = bundle.order;

    // Capabilities -> read-only (no :sandbox/eval) / no-write.
    var caps = decodeCaps(creds.token);
    var readOnly = caps === null ? false : !capsInclude(caps, 'sandbox/eval');
    canWrite = caps === null ? true : capsInclude(caps, 'sandbox/write');

    // Empty sandbox -> seed the default main.py template.
    if (!order.length) {
      if (!readOnly) {
        try {
          await ap.putFile(TEMPLATE_FILE, TEMPLATE_MAIN_PY);
          // the template defines a function: refresh the outline for it
          try {
            var seededFns = await ap.functions();
            if (seededFns && Array.isArray(seededFns.functions)) {
              session.functions = seededFns.functions;
            }
          } catch (_) { /* outline is optional */ }
        } catch (err) {
          logErr('could not seed ' + TEMPLATE_FILE, err);
        }
      }
      files[TEMPLATE_FILE] = TEMPLATE_MAIN_PY;
      order = [TEMPLATE_FILE];
    }

    var functions = Array.isArray(session.functions) ? session.functions : [];
    var lease = (session.lease && typeof session.lease === 'object') ? session.lease : { state: null, remainingMs: 0 };
    var sandbox = (session.sandbox && typeof session.sandbox === 'object')
      ? session.sandbox
      : { mode: '', memoryMb: 0, timeoutMs: 0 };

    setState({
      sessionId: creds.id,
      token: creds.token || null,
      sessionName: session.name || 'Untitled',
      files: files,
      fileOrder: order,
      activeFile: order[0] || null,
      dirty: {},
      status: 'idle',
      lease: lease,
      sandbox: sandbox,
      functions: functions,
      readOnly: readOnly,
      loaded: true
    });
    lastActiveFile = order[0] || null;

    // 4. Editor: mount + load active file (before listeners -> no dirty echo).
    mountEditor();
    var active = order[0] || null;
    if (active) setEditorValue(files[active] || '');
    if (readOnly && SBX.editor && typeof SBX.editor.setReadOnly === 'function') {
      try { SBX.editor.setReadOnly(true); } catch (err) { /* ignore */ }
    }
    // Focus the editor on load so typing works immediately. Never on a
    // read-only share: don't pull focus into a field the user cannot edit.
    if (!readOnly && SBX.editor && typeof SBX.editor.focus === 'function') {
      try { SBX.editor.focus(); } catch (err) { /* ignore */ }
    }

    // 5. Modules (each guarded) — runner.init first, then our editor listeners.
    initModules(functions);
    wireEditor();
    wireGlobals();
    wireNewSession();
    applyReadOnly(readOnly);

    // 6. Chrome: render now and on every store change.
    renderChrome(getState());
    subscribe(function (state) { renderChrome(state || getState()); });

    booted = true;
    booting = false;
  }

  SBX.app = { boot: boot };

  // 8. Kick off on DOMContentLoaded (or immediately if the DOM is already parsed).
  if (doc && doc.readyState === 'loading') {
    doc.addEventListener('DOMContentLoaded', function () { boot(); });
  } else {
    boot();
  }
})(window);
