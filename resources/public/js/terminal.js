/* terminal.js — shell tab wiring for the dao.sandbox web IDE (SBX.terminal).
 * Classic script; attaches to window.SBX. No imports, no dependencies.
 * Contract (docs/TERMINAL.md §3 F):
 *   SBX.terminal = { init(), show(), hide(), toggle(), append(text, kind),
 *                    clear(), run(command), install(packages) }
 *
 * Lines are <div class="line <kind>"> inside #terminal-output with kinds:
 *   out | err | info | cmd
 *
 * Commands go to POST /api/sessions/:id/terminal {command, cwd}; lines that
 * start with `pip install` / `pip3 install` go to POST /api/sessions/:id/install
 * {packages:[...]} instead. The cwd shown in the prompt is the one the backend
 * last reported (`cd` updates it) and is sent as the `cwd` of the next exec.
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});

  var KINDS = { out: true, err: true, info: true, cmd: true };
  var DEFAULT_KIND = 'out';
  var MAX_LINES = 5000;
  var DEFAULT_CWD = '/work';
  var MAX_PACKAGES = 16; // "max 20" per §3F; 16 leaves headroom for the "pip install" prefix in a 200-char line
  var IDLE_PLACEHOLDER = 'Command — Enter to run (pip install X installs a package)';

  // Module state. `wired` keeps init() idempotent; `inFlight` disables the
  // input for the duration of a request and re-enables it in `finally`.
  // `cwd` resets to /work whenever the active session id changes.
  var wired = false;
  var delegatesBound = false;
  var inFlight = false;
  var cwd = DEFAULT_CWD;
  var cwdSession = null;

  /* ----------------------------- DOM helpers ---------------------------- */

  function outputEl() {
    return document.getElementById('terminal-output');
  }

  function inputEl() {
    return document.getElementById('terminal-input');
  }

  function runBtn() {
    return document.getElementById('btn-terminal-run');
  }

  function cwdEl() {
    return document.getElementById('terminal-cwd');
  }

  function panelEl() {
    return document.getElementById('terminal-panel');
  }

  function tabEl() {
    return document.getElementById('tab-terminal');
  }

  /* The static "Console" label inside #console-tabs: a plain span naming the
   * default Output+REPL view (docs/WEB.md §3). It is NOT a tab — no role,
   * no aria-selected, never focusable — so it carries no ARIA state beyond
   * the .active accent class that marks it as the current view. */
  function consoleLabels() {
    var strip = document.querySelector('#console-panel .console-tabs');
    if (!strip) return [];
    var labels = strip.querySelectorAll('.console-tab');
    var out = [];
    for (var i = 0; i < labels.length; i++) {
      if (labels[i].id === 'tab-terminal') continue;
      out.push(labels[i]);
    }
    return out;
  }

  /* Mark which side of the Console / Terminal switch is current. Terminal is
   * the only real tab (#tab-terminal, aria-selected); the Console label just
   * gains or loses the .active accent dot. */
  function setActiveView(terminalActive) {
    var tab = tabEl();
    if (tab) {
      if (terminalActive) tab.classList.add('active');
      else tab.classList.remove('active');
      if (typeof tab.setAttribute === 'function') {
        tab.setAttribute('aria-selected', terminalActive ? 'true' : 'false');
      }
    }
    var labels = consoleLabels();
    for (var i = 0; i < labels.length; i++) {
      if (terminalActive) labels[i].classList.remove('active');
      else labels[i].classList.add('active');
    }
  }

  function scrollToBottom(el) {
    el.scrollTop = el.scrollHeight;
  }

  function trim(el) {
    while (el.children.length > MAX_LINES && el.firstElementChild) {
      el.removeChild(el.firstElementChild);
    }
  }

  /* ------------------------------ render -------------------------------- */

  function normalizeKind(kind) {
    if (kind === null || kind === undefined) return DEFAULT_KIND;
    var k = String(kind);
    return KINDS[k] === true ? k : DEFAULT_KIND;
  }

  /* Append one logical message as .line.<kind> div(s). Embedded newlines are
   * split into separate lines. Text is set via textContent (never innerHTML). */
  function append(text, kind) {
    var el = outputEl();
    if (!el) return null;
    var k = normalizeKind(kind);
    var str = text === null || text === undefined ? '' : String(text);
    var parts = str.split(/\r\n|\r|\n/);
    var last = null;
    for (var i = 0; i < parts.length; i++) {
      var line = document.createElement('div');
      line.className = 'line ' + k;
      line.textContent = parts[i];
      el.appendChild(line);
      last = line;
    }
    trim(el);
    scrollToBottom(el);
    return last;
  }

  function clear() {
    var el = outputEl();
    if (!el) return;
    while (el.firstChild) el.removeChild(el.firstChild);
    el.scrollTop = 0;
  }

  function setCwd(next) {
    if (typeof next !== 'string' || !next || next.charAt(0) !== '/') return;
    cwd = next;
    var el = cwdEl();
    if (el) {
      el.textContent = cwd;
      el.title = 'Current directory: ' + cwd;
    }
  }

  /* ------------------------------ tab group ------------------------------ */

  /* Show #terminal-panel and hide the console output + REPL row. */
  function show() {
    if (document.getElementById('tab-terminal')?.hidden) return;
    var panel = panelEl();
    if (!panel) return;
    setActiveView(true);
    panel.hidden = false;
    panel.removeAttribute('hidden');
    var co = document.getElementById('console-output');
    if (co) co.hidden = true;
    var row = document.querySelector('#console-panel .repl-row');
    if (row) row.hidden = true;
    var hint = document.querySelector('#console-panel .console-hint');
    if (hint) hint.textContent = 'stdout · stderr · pip install';
    var input = inputEl();
    if (input && typeof input.focus === 'function' && !input.disabled) input.focus();
  }

  /* Restore the default console view: the Console label active, REPL row visible. */
  function hide() {
    var panel = panelEl();
    if (!panel) return;
    // If focus was inside the terminal, hand it back to the Terminal button
    // rather than leaving it on a hidden node.
    var active = document.activeElement;
    if (active && typeof panel.contains === 'function' && panel.contains(active)) {
      var t = tabEl();
      if (t && typeof t.focus === 'function') t.focus();
    }
    panel.hidden = true;
    panel.setAttribute('hidden', '');
    setActiveView(false);
    var co = document.getElementById('console-output');
    if (co) co.hidden = false;
    var row = document.querySelector('#console-panel .repl-row');
    if (row) row.hidden = false;
    var hint = document.querySelector('#console-panel .console-hint');
    if (hint) hint.textContent = 'stdout · result · error';
  }

  function isVisible() {
    var panel = panelEl();
    return !!panel && panel.hidden !== true && !panel.hasAttribute('hidden');
  }

  function toggle() {
    if (!panelEl()) return;
    if (isVisible()) hide(); else show();
  }

  /* ------------------------------- API ---------------------------------- */

  function storeState() {
    if (SBX.store && typeof SBX.store.get === 'function') return SBX.store.get() || {};
    if (SBX.store && SBX.store.state) return SBX.store.state;
    return {};
  }

  function sessionId() {
    var st = storeState();
    return st && st.sessionId ? st.sessionId : null;
  }

  function token() {
    var st = storeState();
    return st && st.token ? st.token : null;
  }

  function errorText(err) {
    if (!err) return 'unknown error';
    if (err.message) return String(err.message);
    return String(err);
  }

  function setBusy(busy, restoreFocus) {
    inFlight = busy;
    var input = inputEl();
    var btn = runBtn();
    if (input) {
      input.disabled = busy;
      input.placeholder = busy ? 'running…' : IDLE_PLACEHOLDER;
      if (!busy && restoreFocus && typeof input.focus === 'function') input.focus();
    }
    if (btn) btn.disabled = busy;
    var panel = panelEl();
    if (panel) {
      if (busy) panel.setAttribute('aria-busy', 'true');
      else panel.removeAttribute('aria-busy');
    }
  }

  /* POST a JSON body to /api/sessions/:id(:suffix) with the store token.
   * Resolves with the parsed JSON body (or {} when the body is empty). */
  async function post(suffix, body) {
    var id = sessionId();
    if (!id) throw new Error('No active session');
    if (id !== cwdSession) {
      cwdSession = id;
      cwd = DEFAULT_CWD;
      setCwd(DEFAULT_CWD);
    }
    var headers = { 'Accept': 'application/json', 'Content-Type': 'application/json' };
    var tok = token();
    if (tok) headers['Authorization'] = 'Bearer ' + tok;
    var url = '/api/sessions/' + encodeURIComponent(id) + suffix;
    var res;
    try {
      res = await fetch(url, {
        method: 'POST',
        headers: headers,
        body: JSON.stringify(body),
        credentials: 'same-origin',
        cache: 'no-store'
      });
    } catch (netErr) {
      throw new Error('Network error: ' + errorText(netErr));
    }
    var text = '';
    try { text = await res.text(); } catch (readErr) { text = ''; }
    var json = null;
    if (text) {
      try { json = JSON.parse(text); } catch (parseErr) { json = null; }
    }
    if (!res.ok) {
      var msg = (json && json.error) ? json.error : ('HTTP ' + res.status);
      var err = new Error(msg);
      err.status = res.status;
      if (json && json.code) err.code = json.code;
      throw err;
    }
    return json === null ? {} : json;
  }

  /* Parse `pip install ...` / `pip3 install ...` package specs (null when the
   * line is not an install). */
  function parseInstall(line) {
    var m = /^\s*pip3?\s+install(?:\s+(.*))?$/.exec(line);
    if (!m) return null;
    var rest = (m[1] || '').trim();
    if (!rest) return [];
    return rest.split(/\s+/).slice(0, MAX_PACKAGES);
  }

  /* Normalise install()'s argument to a list of package specs. */
  function normalisePackages(packages) {
    var list = [];
    if (Array.isArray(packages)) list = packages.slice();
    else if (typeof packages === 'string') list = packages.split(/\s+/);
    return list.filter(function (p) { return String(p).trim() !== ''; })
               .map(function (p) { return String(p).trim(); })
               .slice(0, MAX_PACKAGES);
  }

  /* ----------------------------- printing ------------------------------- */

  function printInstallResult(res) {
    var r = res || {};
    var out = r.stdout !== undefined && r.stdout !== null ? String(r.stdout) : '';
    if (out) append(out.replace(/\r?\n$/, ''), 'out');
    if (r.status === 'ok') {
      var names = [];
      if (Array.isArray(r.installed)) names = r.installed.slice();
      else if (Array.isArray(r.packages)) names = r.packages.slice();
      append('installed: ' + (names.length ? names.join(' ') : '(already satisfied)'), 'info');
      return;
    }
    var msg = r.error ? String(r.error) : 'install failed';
    append(msg.replace(/\r?\n$/, ''), 'err');
    if (typeof r.exitCode === 'number' && r.exitCode !== 0) {
      append('exit code ' + r.exitCode, 'err');
    }
  }

  function printExecResult(res, command) {
    var r = res || {};
    if (r.status === 'error') {
      if (r.error) append(String(r.error), 'err');
      if (r.stdout) append(String(r.stdout).replace(/\r?\n$/, ''), 'out');
      if (r.stderr) append(String(r.stderr).replace(/\r?\n$/, ''), 'err');
      if (typeof r.exitCode === 'number' && r.exitCode !== 0 && r.exitCode !== 126) {
        append('exit code ' + r.exitCode, 'err');
      }
      if (typeof r.cwd === 'string' && r.cwd) setCwd(r.cwd);
      return;
    }
    if (r.stdout) append(String(r.stdout).replace(/\r?\n$/, ''), 'out');
    if (r.stderr) append(String(r.stderr).replace(/\r?\n$/, ''), 'err');
    if (typeof r.exitCode === 'number' && r.exitCode !== 0) {
      append('exit code ' + r.exitCode, 'err');
    }
    if (r.timedOut === true) append('timed out', 'err');
    if (typeof r.cwd === 'string' && r.cwd) setCwd(r.cwd);
    // `export FOO=bar` never persists across execs (each is a new `sh -c`).
    if (/^\s*export\s+\S/.test(command)) {
      append('export only affects this command; it does not persist between terminal commands', 'info');
    }
  }

  /* ----------------------------- commands ------------------------------- */

  /* Run one command line: echo a prompt line, route `pip install` to /install
   * and everything else to /terminal, print stdout
   * as `out` and every error (stderr, non-zero exit, refused command, HTTP or
   * JSON failure) as `err`. Never rejects. The in-flight state is shown by
   * setBusy() (disabled input + 'running…' placeholder), never as a log line. */
  async function run(command) {
    var line = command === null || command === undefined ? '' : String(command);
    if (!line.trim() || inFlight) return null;
    append(cwd + ' $ ' + line, 'cmd');
    var packages = parseInstall(line);
    setBusy(true, false);
    try {
      var res;
      if (packages !== null) {
        if (packages.length === 0) {
          append('pip install: specify at least one package', 'err');
          return null;
        }
        res = await post('/install', { packages: normalisePackages(packages) });
        printInstallResult(res);
      } else {
        res = await post('/terminal', { command: line, cwd: cwd });
        printExecResult(res, line);
      }
      return res;
    } catch (err) {
      append(errorText(err), 'err');
      return null;
    } finally {
      setBusy(false, true);
    }
  }

  /* Install packages via POST /api/sessions/:id/install {packages:[...]}.
   * `packages` is an array of specs or a whitespace-separated string.
   * Resolves with the response body (null on an empty list); rejects on
   * HTTP/JSON error after rendering it as an `err` line. */
  async function install(packages) {
    var list = normalisePackages(packages);
    if (!list.length) {
      append('install: no packages given', 'err');
      return null;
    }
    if (inFlight) return null;
    append(cwd + ' $ pip install ' + list.join(' '), 'cmd');
    setBusy(true, false);
    try {
      var res = await post('/install', { packages: list });
      printInstallResult(res);
      return res;
    } catch (err) {
      append(errorText(err), 'err');
      throw err;
    } finally {
      setBusy(false, true);
    }
  }

  /* ------------------------------- wiring ------------------------------- */

  function submitLine() {
    var input = inputEl();
    if (!input || input.disabled || inFlight) return;
    var v = input.value;
    var line = v === null || v === undefined ? '' : String(v);
    if (!line.trim()) return;
    input.value = '';
    run(line);
  }

  function onKeydown(ev) {
    if (!ev || ev.defaultPrevented) return;
    if (ev.key !== 'Enter' && ev.keyCode !== 13) return;
    if (ev.isComposing || ev.keyCode === 229) return;
    var target = ev.target;
    if (!target || target.id !== 'terminal-input') return;
    if (typeof ev.preventDefault === 'function') ev.preventDefault();
    submitLine();
  }

  /* Ctrl/Cmd + ` switches between the Console view and the Terminal. */
  function onDocumentKeydown(ev) {
    if (!ev || ev.defaultPrevented || !ev.ctrlKey || ev.metaKey || ev.altKey) return;
    if (ev.key !== '`' && ev.code !== 'Backquote') return;
    var target = ev.target;
    var tag = target && target.tagName ? String(target.tagName).toUpperCase() : '';
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
    if (typeof ev.preventDefault === 'function') ev.preventDefault();
    toggle();
  }

  function onClick(ev) {
    var target = ev && ev.target;
    if (!target) return;
    var id = target.id;
    if (id !== 'btn-terminal-run' && id !== 'terminal-clear' && id !== 'tab-terminal') {
      if (typeof target.closest !== 'function') return;
      var btn = target.closest('#btn-terminal-run, #terminal-clear, #tab-terminal');
      if (!btn) return;
      target = btn;
      id = target.id;
    }
    if (id === 'btn-terminal-run') {
      if (typeof ev.preventDefault === 'function') ev.preventDefault();
      submitLine();
    } else if (id === 'terminal-clear') {
      clear();
      var input = inputEl();
      if (input && typeof input.focus === 'function' && !input.disabled) input.focus();
    } else if (id === 'tab-terminal') {
      if (isVisible()) hide(); else show();
    }
  }

  /* Bare delegated listeners, bound at script load: the document click and
   * keydown wiring must work even if no shell code calls init() (app.js only
   * inits the modules it knows about). init() stays idempotent and adds the
   * tab-role/aria attributes and the cwd display on top.
   *
   * #tab-terminal is a real <button type="button" role="tab">, so Enter/Space
   * already produce a click that reaches onClick() below; the click is the
   * single source of truth for toggling (no extra keydown handling needed). */
  function bindDelegates() {
    if (delegatesBound) return;
    if (!document || typeof document.addEventListener !== 'function') return;
    delegatesBound = true;
    document.addEventListener('keydown', onKeydown);
    document.addEventListener('keydown', onDocumentKeydown);
    document.addEventListener('click', onClick);
  }

  function init() {
    bindDelegates();
    if (wired) return;
    var panel = panelEl();
    if (!panel) return; // terminal markup not in this page
    wired = true;

    var el = outputEl();
    if (el) {
      if (typeof el.getAttribute === 'function' && !el.getAttribute('role')) {
        el.setAttribute('role', 'log');
      }
      if (typeof el.setAttribute === 'function') el.setAttribute('aria-live', 'polite');
    }

    var tab = tabEl();
    if (tab) {
      if (typeof tab.getAttribute === 'function' && !tab.getAttribute('role')) {
        tab.setAttribute('role', 'tab');
      }
      if (typeof tab.setAttribute === 'function') {
        tab.setAttribute('aria-controls', 'terminal-panel');
        tab.setAttribute('aria-selected', isVisible() ? 'true' : 'false');
      }
    }
    // The Console label is static: strip any tab/aria state an older markup
    // may have left on it so it is never announced or operated as a tab.
    var labels = consoleLabels();
    for (var i = 0; i < labels.length; i++) {
      if (typeof labels[i].removeAttribute === 'function') {
        if (labels[i].getAttribute('role') === 'tab') labels[i].removeAttribute('role');
        if (labels[i].getAttribute('aria-selected') !== null) {
          labels[i].removeAttribute('aria-selected');
        }
        if (labels[i].getAttribute('tabindex') !== null) {
          labels[i].removeAttribute('tabindex');
        }
      }
    }
    setActiveView(isVisible());

    setCwd(cwd);

    // A session switch starts from /work again.
    if (SBX.store && typeof SBX.store.on === 'function') {
      SBX.store.on(function (state) {
        var id = state && state.sessionId ? state.sessionId : null;
        if (id !== cwdSession) {
          cwdSession = id;
          cwd = DEFAULT_CWD;
          setCwd(DEFAULT_CWD);
        }
      });
    }

    // At boot the shell shows the console view, so keep #terminal-panel
    // hidden until the user picks the Terminal tab.
    if (isVisible()) hide();
  }

  SBX.terminal = {
    init: init,
    show: show,
    hide: hide,
    toggle: toggle,
    append: append,
    clear: clear,
    run: run,
    install: install
  };

  // Bind the delegated click/keydown wiring now so the Terminal tab responds
  // even when the shell never calls init().
  bindDelegates();
})();