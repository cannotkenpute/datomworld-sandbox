/* resources/public/js/settings.js — SBX.settings
 *
 * Replit-style settings sheet (no nested popups beyond the one modal):
 *   - Environment (.env): a key/value grid that reads and writes the workspace
 *     ".env" file; those vars become os.environ in the CPython runtime.
 *   - Model: completion provider (Ollama local / OpenAI-compatible /
 *     Anthropic) with self-provided base URL, API key and model. The key is
 *     held in memory on the server and never returned to the browser.
 *   - Sandbox: read-only runtime info.
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});
  var settings = (SBX.settings = SBX.settings || {});

  var PROVIDERS = [
    { value: 'ollama', label: 'Local (Ollama)', baseUrl: 'http://127.0.0.1:11434', model: 'qwen2.5-coder:0.5b-base', key: false },
    { value: 'openai', label: 'OpenAI-compatible', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini', key: true },
    { value: 'anthropic', label: 'Anthropic', baseUrl: 'https://api.anthropic.com', model: 'claude-3-5-haiku-latest', key: true }
  ];

  var modalEl = null;
  var modalCard = null;
  var lastFocus = null;

  function getState() {
    var s = SBX.store;
    if (!s) return {};
    if (typeof s.get === 'function') {
      try { return s.get() || s.state || {}; } catch (e) { return s.state || {}; }
    }
    return s.state || {};
  }

  function toast(message, kind) {
    var root = document.getElementById('toast-root');
    if (!root) return;
    var node = document.createElement('div');
    node.className = 'toast' + (kind ? ' ' + kind : '');
    node.textContent = String(message);
    root.appendChild(node);
    var remove = function () { if (node.parentNode) node.parentNode.removeChild(node); };
    node.addEventListener('click', remove);
    setTimeout(remove, kind === 'error' ? 5000 : 3000);
  }

  function el(tag, attrs, kids) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (k) {
        var v = attrs[k];
        if (v === null || v === undefined || v === false) return;
        if (k === 'class') node.className = v;
        else if (k === 'text') node.textContent = v;
        else if (k === 'value') node.value = v;
        else if (k === 'placeholder') node.placeholder = v;
        else if (k === 'checked' || k === 'hidden' || k === 'disabled' || k === 'readOnly') node[k] = !!v;
        else node.setAttribute(k, String(v));
      });
    }
    var kidList = (kids === undefined || kids === null) ? []
      : (Array.isArray(kids) ? kids : [kids]);
    kidList.forEach(function (c) {
      if (c === null || c === undefined) return;
      node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c);
    });
    return node;
  }

  var INPUT =
    'width:100%;box-sizing:border-box;font-family:var(--mono);font-size:12px;padding:6px 8px;' +
    'background:var(--panel-2);color:var(--text);border:1px solid var(--border);border-radius:6px;';
  var LABEL = 'display:block;margin:10px 0 3px;font-size:11px;font-weight:600;letter-spacing:.04em;' +
    'text-transform:uppercase;color:var(--muted);';

  function sectionTitle(text, hint) {
    return el('h3', { style: 'margin:0 0 2px;font-size:14px;font-weight:700;color:var(--text);' }, [
      text,
      hint ? el('span', { style: 'display:block;margin-top:2px;font-size:12px;font-weight:400;color:var(--muted);' }, hint) : null
    ]);
  }

  // ---- Environment -----------------------------------------------------------

  function parseEnv(source) {
    var rows = [];
    String(source || '').split(/\r?\n/).forEach(function (line) {
      var t = line.trim();
      if (!t || t.charAt(0) === '#') return;
      var i = t.indexOf('=');
      if (i < 1) return;
      rows.push({ key: t.slice(0, i).trim(), value: t.slice(i + 1).trim() });
    });
    return rows;
  }

  function envRow(rows, key, value) {
    var keyIn = el('input', { type: 'text', value: key, placeholder: 'KEY', spellcheck: 'false', 'aria-label': 'Variable name',
      style: INPUT + 'flex:0 0 34%;' });
    var valIn = el('input', { type: 'text', value: value, placeholder: 'value', spellcheck: 'false', 'aria-label': 'Variable value',
      style: INPUT + 'flex:1 1 auto;' });
    var rm = el('button', { type: 'button', class: 'icon-btn', 'aria-label': 'Remove variable', title: 'Remove', text: '\u00d7',
      style: 'flex:0 0 auto;' });
    var row = el('div', { class: 'env-row', style: 'display:flex;gap:6px;align-items:center;margin-top:6px;' }, [keyIn, el('span', { text: '=', style: 'color:var(--muted);' }), valIn, rm]);
    rm.addEventListener('click', function () { row.parentNode.removeChild(row); });
    return row;
  }

  function renderEnv(host, source) {
    host.innerHTML = '';
    var rows = parseEnv(source);
    if (!rows.length) rows.push({ key: '', value: '' });
    rows.forEach(function (r) { host.appendChild(envRow(rows, r.key, r.value)); });
  }

  function collectEnv(host) {
    var out = [];
    var seen = {};
    host.querySelectorAll('div').forEach(function (row) {
      var ins = row.querySelectorAll('input');
      if (ins.length < 2) return;
      var k = ins[0].value.trim();
      var v = ins[1].value;
      if (!k) return;
      if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(k)) { toast('Invalid variable name: ' + k, 'error'); return; }
      if (seen[k]) return;
      seen[k] = true;
      out.push(k + '=' + v);
    });
    return out.join('\n') + (out.length ? '\n' : '');
  }

  function saveEnv(host) {
    var content = collectEnv(host);
    var api = SBX.api;
    if (!api || !api.setEnv) { toast('API not ready', 'error'); return; }
    api.setEnv(content).then(function () {
      var st = getState();
      var files = st.files || {};
      var next = {};
      for (var k in files) { if (Object.prototype.hasOwnProperty.call(files, k)) next[k] = files[k]; }
      next['.env'] = content;
      var order = (Array.isArray(st.fileOrder) ? st.fileOrder.slice() : []);
      if (order.indexOf('.env') < 0) order.push('.env');
      if (SBX.store && typeof SBX.store.set === 'function') {
        SBX.store.set({ files: next, fileOrder: order });
      }
      if (SBX.files && typeof SBX.files.render === 'function') SBX.files.render();
      toast('Environment saved');
    }).catch(function (e) { toast('Save failed: ' + ((e && e.message) || e), 'error'); });
  }

  // ---- Model ---------------------------------------------------------------

  function buildModelSection(cfg) {
    var provSel = el('select', { style: 'width:100%;box-sizing:border-box;font-family:inherit;font-size:13px;padding:6px 8px;' +
      'background:var(--panel-2);color:var(--text);border:1px solid var(--border);border-radius:6px;' });
    PROVIDERS.forEach(function (p) { provSel.appendChild(el('option', { value: p.value, text: p.label })); });

    var urlIn = el('input', { type: 'text', placeholder: 'https://api.openai.com/v1', spellcheck: 'false', style: INPUT });
    var keyIn = el('input', { type: 'password', placeholder: 'API key (never shown again)', autocomplete: 'off', spellcheck: 'false', style: INPUT });
    var modelIn = el('input', { type: 'text', placeholder: 'model', spellcheck: 'false', style: INPUT });

    function providerFor(v) {
      for (var i = 0; i < PROVIDERS.length; i++) if (PROVIDERS[i].value === v) return PROVIDERS[i];
      return PROVIDERS[0];
    }
    function syncPlaceholders(p) {
      urlIn.placeholder = p.baseUrl;
      modelIn.placeholder = p.model;
      var show = !!p.key;
      keyIn.style.display = show ? '' : 'none';
      if (keyIn.previousSibling) keyIn.previousSibling.style.display = show ? '' : 'none';
      if (keyIn.nextSibling) keyIn.nextSibling.style.display = show ? '' : 'none';
    }

    provSel.value = (cfg && cfg.provider) || 'ollama';
    if (cfg && cfg.baseUrl) urlIn.value = cfg.baseUrl;
    if (cfg && cfg.model) modelIn.value = cfg.model;
    syncPlaceholders(providerFor(provSel.value));

    provSel.addEventListener('change', function () { syncPlaceholders(providerFor(provSel.value)); });

    var save = el('button', { type: 'button', class: 'btn primary', text: 'Save model' });
    save.addEventListener('click', function () {
      var api = SBX.api;
      var cfg2 = {
        provider: provSel.value,
        baseUrl: urlIn.value.trim() || null,
        apiKey: keyIn.value || null,
        model: modelIn.value.trim() || null
      };
      api.setConfig(cfg2).then(function (res) {
        var c = (res && res.config) || cfg2;
        if (SBX.store && typeof SBX.store.set === 'function') {
          SBX.store.set({ completion: { provider: c.provider, model: c.model } });
        }
        toast('Model saved — completions now use ' + (c.provider || cfg2.provider));
      }).catch(function (e) { toast('Save failed: ' + ((e && e.message) || e), 'error'); });
    });

    var keyHint = el('p', { style: 'font-size:11px;color:var(--muted);margin:4px 0 0;' },
      'Stored in memory on the server, sent only to your endpoint, never returned to the browser.');

    return el('div', {}, [
      el('label', { style: LABEL }, 'Provider'), provSel,
      el('label', { style: LABEL }, 'Base URL (self-provided endpoint)'), urlIn,
      el('label', { style: LABEL }, 'API key'), keyIn, keyHint,
      el('label', { style: LABEL }, 'Model'), modelIn,
      el('div', { style: 'margin-top:12px;text-align:right;' }, [save])
    ]);
  }

  // ---- Sandbox info ----------------------------------------------------------

  // Matches lease.js fmtSeconds() so the sheet and the sidebar badge agree.
  function fmtSeconds(ms) {
    var s = ms / 1000;
    if (Math.floor(s) === s) { return s + 's'; }
    return (Math.round(s * 10) / 10) + 's';
  }

  function sandboxInfo() {
    // Store state is flat (see app.js boot()): sandbox and lease live at the
    // top level. lease.js renderSandbox()/renderLeaseBadge() read them the
    // same way — there is no st.session key.
    var st = getState();
    var sbx = (st.sandbox && typeof st.sandbox === 'object') ? st.sandbox : null;
    var lease = (st.lease && typeof st.lease === 'object') ? st.lease : null;

    var modeText = '—';
    if (sbx) {
      modeText = (sbx.mode !== undefined && sbx.mode !== null && String(sbx.mode) !== '')
        ? String(sbx.mode).replace(/^:/, '')
        : 'process';
    }
    var memText = (sbx && typeof sbx.memoryMb === 'number' && sbx.memoryMb > 0)
      ? sbx.memoryMb + ' MB' : '—';
    var timeoutText = (sbx && typeof sbx.timeoutMs === 'number' && sbx.timeoutMs > 0)
      ? fmtSeconds(sbx.timeoutMs) : '—';
    var leaseText = '—';
    if (lease && lease.state) {
      var secs = Math.max(0, Math.ceil((typeof lease.remainingMs === 'number' ? lease.remainingMs : 0) / 1000));
      leaseText = String(lease.state) + ' · ' + secs + 's';
    }

    var rows = [
      ['Runtime', modeText === 'yin.vm' ? 'Yin.VM' : modeText],
      ['Mode', modeText],
      ['Memory', memText],
      ['Timeout', timeoutText],
      ['Lease', leaseText]
    ];
    var box = el('div', { style: 'display:grid;grid-template-columns:auto 1fr;gap:4px 12px;font-size:12px;' });
    rows.forEach(function (r) {
      box.appendChild(el('span', { text: r[0], style: 'color:var(--muted);' }));
      box.appendChild(el('span', { text: r[1], style: 'color:var(--text);font-family:var(--mono);' }));
    });
    return box;
  }

  // ---- Your data: encryption key + purge -----------------------------------

  function buildDataSection() {
    var wrap = el('div', { id: 'settings-data', style: 'display:flex;flex-direction:column;gap:8px;' });
    var keyOut = el('input', {
      type: 'text', readOnly: true, 'aria-label': 'Your file encryption key',
      placeholder: 'Hidden — click Reveal key', 'data-reveal-target': '1',
      style: 'width:100%;height:30px;padding:0 9px;border:1px solid var(--border);border-radius:6px;'
        + 'background:var(--panel-2);color:var(--text);font-family:var(--mono);font-size:12px;',
      hidden: true
    });
    var revealBtn = el('button', { type: 'button', class: 'btn small', text: 'Reveal key', 'aria-pressed': 'false' });
    var copyBtn = el('button', { type: 'button', class: 'btn small', text: 'Copy key' });
    var purgeBtn = el('button', { type: 'button', class: 'btn small', text: 'Purge files' });
    var status = el('p', { class: 'muted', style: 'margin:0;font-size:12px;' });

    function currentKey() {
      var c = SBX.crypto;
      if (!c) return null;
      if (typeof c.getKey === 'function') return c.getKey();
      return null;
    }

    revealBtn.addEventListener('click', function () {
      var k = currentKey();
      if (!k) { status.textContent = 'No key in this browser — it will be created on the next file save.'; return; }
      var showing = revealBtn.getAttribute('aria-pressed') === 'true';
      if (showing) {
        keyOut.hidden = true; keyOut.value = '';
        revealBtn.setAttribute('aria-pressed', 'false');
        revealBtn.textContent = 'Reveal key';
      } else {
        keyOut.value = k; keyOut.hidden = false;
        revealBtn.setAttribute('aria-pressed', 'true');
        revealBtn.textContent = 'Hide key';
      }
    });

    copyBtn.addEventListener('click', function () {
      var k = currentKey();
      if (!k) { status.textContent = 'No key to copy yet.'; return; }
      try {
        navigator.clipboard.writeText(k).then(function () { toast('Key copied'); },
          function () { keyOut.hidden = false; keyOut.value = k; keyOut.select(); });
      } catch (e) { keyOut.hidden = false; keyOut.value = k; keyOut.select(); }
    });

    purgeBtn.addEventListener('click', function () {
      if (!SBX.api || typeof SBX.api.purgeFiles !== 'function') { status.textContent = 'Purge is unavailable.'; return; }
      if (purgeBtn.getAttribute('data-armed') !== '1') {
        purgeBtn.setAttribute('data-armed', '1');
        purgeBtn.textContent = 'Click again to purge';
        setTimeout(function () {
          if (purgeBtn.getAttribute('data-armed') === '1') {
            purgeBtn.setAttribute('data-armed', '0'); purgeBtn.textContent = 'Purge files';
          }
        }, 3000);
        return;
      }
      purgeBtn.setAttribute('data-armed', '0'); purgeBtn.textContent = 'Purge files';
      purgeBtn.disabled = true;
      SBX.api.purgeFiles().then(function (r) {
        status.textContent = 'Purged ' + ((r && r.files) || 0) + ' host-side file(s).';
        toast('Files purged from the host');
      }).catch(function (e) {
        status.textContent = 'Purge failed: ' + ((e && e.message) || e);
      }).then(function () { purgeBtn.disabled = false; });
    });

    wrap.appendChild(el('div', { style: 'display:flex;gap:8px;align-items:center;flex-wrap:wrap;' },
      [revealBtn, copyBtn, purgeBtn]));
    wrap.appendChild(keyOut);
    wrap.appendChild(status);
    wrap.appendChild(el('p', { class: 'muted', style: 'margin:0;font-size:12px;' },
      'Your files sit encrypted on the host. Only this browser holds the key — '
      + 'clearing cookies loses it, so save the key somewhere safe if you want '
      + 'to keep your files.'));
    return wrap;
  }

  // ---- first-run notice ----------------------------------------------------

  function showFirstRunNotice() {
    try {
      if (window.localStorage && window.localStorage.getItem('sbx_notice_seen') === '1') return;
    } catch (e) { return; }
    var root = document.getElementById('modal-root');
    if (!root) return;
    var ok = el('button', { type: 'button', class: 'btn primary', text: 'I understand' });
    var card = el('div', {
      class: 'modal-card', role: 'dialog', 'aria-modal': 'true',
      'aria-labelledby': 'sbx-notice-title', style: 'max-width:460px;'
    }, [
      el('h2', { id: 'sbx-notice-title', text: 'Your files are on this host', style: 'margin:0 0 8px;font-size:16px;' }),
      el('p', { class: 'muted', style: 'margin:0 0 10px;font-size:13px;line-height:1.5;' },
        'Files you write here are stored encrypted on the sandbox host. The key '
        + 'is kept in this browser\'s cookie, so only this browser can read them — '
        + 'not the host, and not another browser. Clearing cookies loses the key, '
        + 'so those files can no longer be decrypted. You can reveal the key or '
        + 'purge the files in Settings.'),
      el('div', { class: 'modal-actions' }, [ok])
    ]);
    var backdrop = el('div', { class: 'modal modal-backdrop', style: 'display:flex;align-items:center;justify-content:center;' }, [card]);
    root.appendChild(backdrop);
    ok.addEventListener('click', function () {
      try { if (window.localStorage) window.localStorage.setItem('sbx_notice_seen', '1'); } catch (e) {}
      backdrop.remove();
    });
  }

  // ---- modal ---------------------------------------------------------------

  function close() {
    if (!modalEl) return;
    document.removeEventListener('keydown', onKey);
    modalEl.remove();
    modalEl = null;
    modalCard = null;
    if (lastFocus && lastFocus.focus) { try { lastFocus.focus(); } catch (e) {} }
    lastFocus = null;
  }

  // True when a node is actually rendered (not hidden by itself or an ancestor).
  function isVisible(node) {
    var cur = node;
    while (cur && cur.nodeType === 1) {
      if (cur.hidden) return false;
      if (cur.style && cur.style.display === 'none') return false;
      if (cur.style && cur.style.visibility === 'hidden') return false;
      if (cur.getAttribute && cur.getAttribute('aria-hidden') === 'true') return false;
      cur = cur.parentNode;
    }
    return true;
  }

  function focusables() {
    if (!modalEl) return [];
    var nodes = modalEl.querySelectorAll('a[href], button, input, select, textarea, [tabindex]');
    var out = [];
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      if (n.disabled) continue;
      if (n.type === 'hidden') continue;
      var ti = n.getAttribute ? n.getAttribute('tabindex') : null;
      if (ti !== null && ti !== undefined && ti !== '' && Number(ti) < 0) continue;
      if (!isVisible(n)) continue;
      out.push(n);
    }
    return out;
  }

  function focusNode(node) {
    if (!node || typeof node.focus !== 'function') return;
    try { node.focus(); } catch (e) {}
  }

  function onKey(e) {
    if (e.key === 'Escape' || e.key === 'Esc' || e.keyCode === 27) {
      e.preventDefault();
      close();
      return;
    }
    if (e.key !== 'Tab' && e.keyCode !== 9) return;
    // Focus trap: keep Tab/Shift+Tab cycling inside the dialog.
    var items = focusables();
    if (!items.length) {
      e.preventDefault();
      focusNode(modalCard);
      return;
    }
    var first = items[0];
    var last = items[items.length - 1];
    var active = document.activeElement;
    var idx = items.indexOf(active);
    if (e.shiftKey) {
      if (idx <= 0) { e.preventDefault(); focusNode(last); }
    } else if (idx < 0 || idx === items.length - 1) {
      e.preventDefault();
      focusNode(first);
    }
  }

  function open() {
    if (modalEl) { close(); }
    lastFocus = document.activeElement;

    var envHost = el('div', { id: 'settings-env' });
    var modelHost = el('div', { id: 'settings-model' });
    var infoHost = el('div', { id: 'settings-info' });

    var addBtn = el('button', { type: 'button', class: 'btn small', text: '+ Add variable' });
    var saveBtn = el('button', { type: 'button', class: 'btn small primary', text: 'Save environment' });
    var closeBtn = el('button', { type: 'button', class: 'icon-btn', 'aria-label': 'Close settings', title: 'Close', text: '\u00d7' });
    var doneBtn = el('button', { type: 'button', class: 'btn', text: 'Done' });

    var card = el('div', {
      class: 'modal-card',
      role: 'dialog',
      'aria-modal': 'true',
      'aria-labelledby': 'settings-title',
      tabindex: '-1',
      style: 'max-width:520px;max-height:88vh;overflow:auto;'
    }, [
      el('div', { style: 'display:flex;align-items:center;justify-content:space-between;gap:12px;margin:0 0 12px;' }, [
        el('h2', { id: 'settings-title', text: 'Settings', style: 'margin:0;font-size:16px;' }),
        closeBtn
      ]),
      sectionTitle('Environment (.env)',
        'Edit KEY = value pairs in .env. Yin.VM does not expose host environment variables.'),
      envHost,
      el('div', { style: 'display:flex;gap:8px;margin-top:8px;align-items:center;' }, [addBtn, saveBtn]),
      el('hr', { style: 'border:none;border-top:1px solid var(--border);margin:16px 0;' }),
      sectionTitle('Model (code completion)',
        'Choose where inline completions come from. Default is a local Ollama model; point at your own OpenAI or Anthropic endpoint.'),
      modelHost,
      el('hr', { style: 'border:none;border-top:1px solid var(--border);margin:16px 0;' }),
      sectionTitle('Sandbox'),
      infoHost,
      el('hr', { style: 'border:none;border-top:1px solid var(--border);margin:16px 0;' }),
      sectionTitle('Your data',
        'Your files are encrypted on the host with a key only this browser holds.'),
      buildDataSection(),
      el('div', { style: 'margin-top:16px;text-align:right;' }, [doneBtn])
    ]);

    modalEl = el('div', { class: 'modal-backdrop', style: 'display:flex;align-items:center;justify-content:center;' }, [card]);
    modalCard = card;
    document.getElementById('modal-root').appendChild(modalEl);
    document.addEventListener('keydown', onKey);

    // bind buttons
    addBtn.addEventListener('click', function () { envHost.appendChild(envRow([], '', '')); });
    saveBtn.addEventListener('click', function () { saveEnv(envHost); });
    closeBtn.addEventListener('click', close);
    doneBtn.addEventListener('click', close);
    modalEl.addEventListener('click', function (e) {
      if (e.target === modalEl) close();
    });

    // load
    var api = SBX.api;
    if (api && api.getEnv) {
      api.getEnv().then(function (r) { renderEnv(envHost, (r && r.source) || ''); })
        .catch(function () { renderEnv(envHost, ''); });
    }
    if (api && api.getConfig) {
      api.getConfig().then(function (r) { modelHost.appendChild(buildModelSection((r && r.config) || {})); })
        .catch(function () { modelHost.appendChild(buildModelSection({})); });
    }
    infoHost.appendChild(sandboxInfo());

    // move focus into the dialog
    var initial = focusables();
    focusNode(initial.length ? initial[0] : card);
  }

  function init() {
    var btn = document.getElementById('btn-settings');
    if (btn) btn.addEventListener('click', function (e) { e.preventDefault(); open(); });
    showFirstRunNotice();
  }

  settings.init = init;
  settings.open = open;
  settings.close = close;
})();
