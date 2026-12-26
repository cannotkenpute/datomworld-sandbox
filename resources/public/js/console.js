/* console.js — console log + REPL wiring (SBX.console).
 * Classic script; attaches to window.SBX. No imports, no dependencies.
 * Contract (docs/WEB.md §4):
 *   SBX.console = { init(), clear(), append(text, kind), printResult(result), bindRepl(fn) }
 * Lines are <div class="line <kind>"> inside #console-output with kinds:
 *   out | result | error | info | input
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});

  var KINDS = { out: true, result: true, error: true, info: true, input: true };
  var DEFAULT_KIND = 'out';
  var MAX_LINES = 5000;

  // Module-level REPL state: bindRepl(fn) can be called again with a new
  // handler without stacking duplicate DOM listeners.
  var replHandler = null;
  var replListenersBound = false;

  function outputEl() {
    return document.getElementById('console-output');
  }

  function normalizeKind(kind) {
    if (kind === null || kind === undefined) return DEFAULT_KIND;
    var k = String(kind);
    return KINDS[k] === true ? k : DEFAULT_KIND;
  }

  function valueToText(value) {
    if (value === null || value === undefined) return '';
    if (typeof value === 'string') return value;
    if (typeof value === 'object') {
      try {
        var json = JSON.stringify(value);
        if (json !== undefined) return json;
      } catch (e) {
        /* fall through to String(value) */
      }
    }
    return String(value);
  }

  function scrollToBottom(el) {
    // Always follow the tail of the log (docs/WEB.md §4: auto-scroll).
    el.scrollTop = el.scrollHeight;
  }

  function trim(el) {
    while (el.children.length > MAX_LINES && el.firstElementChild) {
      el.removeChild(el.firstElementChild);
    }
  }

  /* Append one logical message as .line.<kind> div(s). Embedded newlines are
   * split into separate lines so multi-line errors/tracebacks stay readable.
   * Text is set via textContent (never innerHTML). Returns the last line node. */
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

  /* Render a pygame frame (base64 PNG) returned with an eval/run result. */
  function appendFrame(b64) {
    var el = outputEl();
    if (!el || !b64) return;
    var wrap = document.createElement('div');
    wrap.className = 'line frame';
    var img = document.createElement('img');
    img.src = 'data:image/png;base64,' + b64;
    img.alt = 'pygame frame';
    img.style.maxWidth = '100%';
    img.style.maxHeight = '360px';
    img.style.imageRendering = 'pixelated';
    img.style.border = '1px solid var(--border)';
    img.style.borderRadius = '6px';
    wrap.appendChild(img);
    el.appendChild(wrap);
    trim(el);
    scrollToBottom(el);
  }

  /* Pick the text to show on the `result` line; null means "no result line".
   * Prefers the backend's valueText and falls back to stringifying `value`. */
  function resultValueText(result) {
    var raw = result.valueText;
    var text = null;
    if (typeof raw === 'string') text = raw;
    else if (raw !== null && raw !== undefined) text = String(raw);

    if (text === null || text === '') {
      if (result.value === null || result.value === undefined) return null;
      text = valueToText(result.value);
      if (text === '') return null;
    }

    // Statement results evaluate to Python None / Clojure nil; a REPL should
    // not echo those (e.g. the value of `print(square(6))`), so skip the line.
    if ((result.value === null || result.value === undefined) &&
        (text === 'None' || text === 'nil' || text === 'null')) {
      return null;
    }
    return text;
  }

  function timingText(result, isError) {
    var parts = [isError ? 'error' : 'ok'];
    var ms = result.ms;
    if (typeof ms === 'number' && isFinite(ms)) {
      var rounded = ms >= 10 ? Math.round(ms) : Math.round(ms * 10) / 10;
      parts.push(rounded + ' ms');
    }
    return parts.join(' · ');
  }

  /* Print one eval result: {status, value, valueText, output:[lines], error, ms}.
   * Order: stdout lines (out) → error (error) or non-null value (result) →
   * status/timing line (info). */
  function printResult(result) {
    if (result === null || result === undefined) {
      append('(no result)', 'info');
      return;
    }
    if (typeof result !== 'object') {
      append(String(result), 'out');
      return;
    }

    var output = result.output;
    if (Array.isArray(output)) {
      for (var i = 0; i < output.length; i++) {
        var item = output[i];
        append(item === null || item === undefined ? '' : String(item), 'out');
      }
    } else if (typeof output === 'string' && output.length > 0) {
      append(output.replace(/\r?\n$/, ''), 'out');
    }

    if (result.frame) {
      appendFrame(result.frame);
    }

    var isError = result.status === 'error' || result.status === 'timeout' ||
                  result.timeout === true || !!result.error;

    if (isError) {
      var msg = result.error;
      if (msg === null || msg === undefined || msg === '') {
        msg = result.timeout === true ? 'evaluation timed out' : 'evaluation failed';
      }
      append(String(msg), 'error');
    } else {
      var vt = resultValueText(result);
      if (vt !== null) append(vt, 'result');
    }

    append(timingText(result, isError), 'info');
  }

  /* ------------------------------- REPL -------------------------------- */

  function errorText(err) {
    if (!err) return 'unknown error';
    if (err.message) return String(err.message);
    return String(err);
  }

  function submitRepl() {
    var input = document.getElementById('repl-input');
    if (!input) return;
    var raw = input.value;
    var code = raw === null || raw === undefined ? '' : String(raw);
    if (SBX.runner && SBX.runner.busy && SBX.runner.busy()) return;
    var answering = SBX.runner && SBX.runner.awaitingInput && SBX.runner.awaitingInput();
    if (!answering && !code.trim()) return;

    if (typeof replHandler !== 'function') {
      append('REPL handler not bound (call SBX.console.bindRepl(fn))', 'error');
      return;
    }

    // Echo, then clear the field so it is ready even if the handler throws.
    append((answering ? '› ' : '▶ repl ') + code, 'input');
    input.value = '';
    if (typeof input.focus === 'function') input.focus();

    var result;
    try {
      result = replHandler(code);
    } catch (err) {
      append('repl error: ' + errorText(err), 'error');
      return;
    }
    if (result && typeof result.then === 'function') {
      result.then(null, function (err) {
        append('repl error: ' + errorText(err), 'error');
      });
    }
  }

  function onKeydown(ev) {
    if (!ev || ev.defaultPrevented) return;
    if (ev.key !== 'Enter' && ev.keyCode !== 13) return;
    if (ev.isComposing || ev.keyCode === 229) return;
    var target = ev.target;
    if (!target || target.id !== 'repl-input') return;
    if (typeof ev.preventDefault === 'function') ev.preventDefault();
    submitRepl();
  }

  function onDocClick(ev) {
    var target = ev && ev.target;
    if (!target) return;
    var btn = null;
    if (target.id === 'btn-repl') {
      btn = target;
    } else if (typeof target.closest === 'function') {
      btn = target.closest('#btn-repl');
    }
    if (!btn) return;
    if (typeof ev.preventDefault === 'function') ev.preventDefault();
    submitRepl();
  }

  function ensureReplListeners() {
    if (replListenersBound) return;
    replListenersBound = true;
    // Delegated on document so the wiring works regardless of when the shell
    // elements (#repl-input, #btn-repl) are created, and so it is idempotent.
    document.addEventListener('keydown', onKeydown);
    document.addEventListener('click', onDocClick);
  }

  function bindRepl(fn) {
    if (typeof fn === 'function') replHandler = fn;
    ensureReplListeners();
  }

  function init() {
    var el = outputEl();
    if (el) {
      if (typeof el.getAttribute === 'function' && !el.getAttribute('role')) {
        el.setAttribute('role', 'log');
      }
      if (typeof el.setAttribute === 'function') {
        el.setAttribute('aria-live', 'polite');
      }
      scrollToBottom(el);
    }
    ensureReplListeners();
  }

  SBX.console = {
    init: init,
    clear: clear,
    append: append,
    printResult: printResult,
    bindRepl: bindRepl
  };
})();