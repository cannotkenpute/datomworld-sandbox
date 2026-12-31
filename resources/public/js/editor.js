/* dao.sandbox — code editor (self-contained, no libraries).
 * Classic script: attaches window.SBX.editor per docs/WEB.md §4.
 *
 *   SBX.editor.mount(el)        builds textarea + highlighted <pre> overlay + line gutter inside el
 *   SBX.editor.getValue()       current source text
 *   SBX.editor.setValue(text)   replace text (does NOT fire onChange)
 *   SBX.editor.setReadOnly(b)   lock / unlock editing
 *   SBX.editor.focus()
 *   SBX.editor.onChange(fn)     fn(value) on user edits
 *   SBX.editor.onRun(fn)        fn() on Ctrl/Cmd+Enter
 *
 * Keys: Tab -> two spaces, Enter after ':' -> indent + two spaces,
 *       Enter otherwise keeps current line's indentation, Ctrl/Cmd+Enter -> onRun.
 */
(function () {
  'use strict';

  window.SBX = window.SBX || {};

  // ---------------------------------------------------------------------------
  // Python token tables
  // ---------------------------------------------------------------------------

  var KEYWORDS = {
    def: 1, return: 1, if: 1, elif: 1, else: 1, lambda: 1, True: 1, False: 1, None: 1,
    and: 1, or: 1, not: 1, in: 1, is: 1, for: 1, while: 1, break: 1, continue: 1, pass: 1,
    class: 1, import: 1, from: 1, as: 1, with: 1, try: 1, except: 1, finally: 1, raise: 1,
    yield: 1, global: 1, nonlocal: 1, assert: 1, del: 1, async: 1, await: 1
  };

  var BUILTINS = {
    print: 1, len: 1, range: 1, str: 1, int: 1, float: 1, bool: 1, list: 1, dict: 1, tuple: 1,
    set: 1, abs: 1, min: 1, max: 1, sum: 1, enumerate: 1, zip: 1, map: 1, filter: 1, sorted: 1,
    type: 1, isinstance: 1, input: 1, repr: 1, round: 1, any: 1, all: 1, open: 1
  };

  var STRING_PREFIXES = { r: 1, b: 1, f: 1, u: 1, rb: 1, br: 1, fr: 1, rf: 1 };
  var PUNCT = '()[]{},.:;';

  function isAlpha(ch) {
    return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
  }

  function isDigit(ch) {
    return ch >= '0' && ch <= '9';
  }

  function isWordChar(ch) {
    return isAlpha(ch) || isDigit(ch) || ch === '_' || ch === '$';
  }

  function escapeHtml(s) {
    return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }

  function span(cls, text) {
    return '<span class="' + cls + '">' + escapeHtml(text) + '</span>';
  }

  // Read a single-line or triple-quoted string starting at the quote index q.
  // Returns { end } where end is one past the closing quote (or end of input).
  function readString(src, q) {
    var n = src.length;
    var quote = src.charAt(q);
    var triple = src.substr(q, 3) === quote + quote + quote;
    var i = q + (triple ? 3 : 1);
    while (i < n) {
      var c = src.charAt(i);
      if (c === '\\') { i += 2; continue; }
      if (triple) {
        if (c === quote && src.substr(i, 3) === quote + quote + quote) return { end: i + 3 };
        i++;
      } else {
        if (c === '\n') return { end: i }; // unterminated single-line string
        if (c === quote) return { end: i + 1 };
        i++;
      }
    }
    return { end: n };
  }

  // Turn Python source into HTML. Output text is always identical to input
  // (only wrapped in spans), so the overlay aligns with the textarea.
  function highlight(src) {
    var out = [];
    var i = 0;
    var n = src.length;
    var expectName = false; // next identifier after def / class

    while (i < n) {
      var ch = src.charAt(i);

      // whitespace — copied verbatim, does not clear expectName
      if (ch === ' ' || ch === '\t' || ch === '\n' || ch === '\r') {
        var ws = i;
        while (i < n) {
          var cw = src.charAt(i);
          if (cw !== ' ' && cw !== '\t' && cw !== '\n' && cw !== '\r') break;
          i++;
        }
        out.push(src.slice(ws, i));
        continue;
      }

      var wantName = expectName;
      expectName = false;

      // comment: # to end of line
      if (ch === '#') {
        var ce = src.indexOf('\n', i);
        if (ce === -1) ce = n;
        out.push(span('tok-com', src.slice(i, ce)));
        i = ce;
        continue;
      }

      // string literal
      if (ch === '"' || ch === "'") {
        var q = readString(src, i);
        out.push(span('tok-str', src.slice(i, q.end)));
        i = q.end;
        continue;
      }

      // identifier / keyword / builtin / function name
      if (ch === '_' || ch === '$' || isAlpha(ch)) {
        var j = i + 1;
        while (j < n && isWordChar(src.charAt(j))) j++;
        var word = src.slice(i, j);
        var lower = word.toLowerCase();

        // string prefix (r"...", f'...', rb"..." etc.) directly before a quote
        if (STRING_PREFIXES[lower] && j < n && (src.charAt(j) === '"' || src.charAt(j) === "'")) {
          var sp = readString(src, j);
          out.push(span('tok-str', src.slice(i, sp.end)));
          i = sp.end;
          continue;
        }
        if (wantName) {
          out.push(span('tok-fn', word));
          i = j;
          continue;
        }
        if (KEYWORDS[word]) {
          out.push(span('tok-kw', word));
          if (word === 'def' || word === 'class') expectName = true;
        } else if (BUILTINS[word]) {
          out.push(span('tok-builtin', word));
        } else if (src.charAt(j) === '(') {
          out.push(span('tok-fn', word));
        } else {
          out.push(escapeHtml(word));
        }
        i = j;
        continue;
      }

      // number literal
      if (isDigit(ch) || (ch === '.' && isDigit(src.charAt(i + 1)))) {
        var nm = /^(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|0[oO][0-7_]+|(?:[0-9][0-9_]*\.?[0-9_]*|\.[0-9][0-9_]*)(?:[eE][+-]?[0-9]+)?[jJ]?)/.exec(src.slice(i));
        if (nm && nm[0].length > 0) {
          out.push(span('tok-num', nm[0]));
          i += nm[0].length;
          continue;
        }
      }

      // operators
      var opm = /^(?:==|!=|<=|>=|\/\/|\*\*|->|:=|<<|>>|\+=|-=|\*=|\/=|%=|[+\-*\/%=<>!&|^~@])/.exec(src.slice(i, i + 3));
      if (opm) {
        out.push(span('tok-op', opm[0]));
        i += opm[0].length;
        continue;
      }

      // punctuation
      if (PUNCT.indexOf(ch) !== -1) {
        out.push(span('tok-punc', ch));
        i++;
        continue;
      }

      out.push(escapeHtml(ch));
      i++;
    }

    return out.join('');
  }

  // ---------------------------------------------------------------------------
  // Styles (injected once; scoped under .sbx-editor)
  // ---------------------------------------------------------------------------

  var STYLE_ID = 'sbx-editor-style';

  var CSS = [
    '.sbx-editor{position:relative;display:flex;align-items:stretch;height:100%;min-height:160px;overflow:hidden;box-sizing:border-box;background:var(--panel,#fffdfa);color:var(--text,#1e1816);font-family:var(--mono,"Fragment Mono",ui-monospace,monospace);font-size:13px;line-height:20px;text-align:left;}',
    '.sbx-editor *{box-sizing:border-box;}',
    '.sbx-editor-gutter{flex:0 0 auto;overflow:hidden;user-select:none;-webkit-user-select:none;padding:12px 10px 12px 12px;min-width:3.4em;text-align:right;color:var(--muted,#6e6460);background:var(--panel-2,#f4f1ec);border-right:1px solid var(--border,#e6e0d8);font-family:inherit;font-size:inherit;line-height:inherit;font-variant-ligatures:none;font-feature-settings:"liga" 0;}',
    '.sbx-editor-lines{white-space:pre;will-change:transform;line-height:inherit;font-variant-numeric:tabular-nums;}',
    '.sbx-editor-code{position:relative;flex:1 1 auto;min-width:0;overflow:hidden;}',
    '.sbx-editor-highlight,.sbx-editor-input{margin:0;border:0;border-radius:0;padding:12px 14px;box-sizing:border-box;font-family:inherit;font-size:inherit;font-weight:400;font-style:normal;line-height:inherit;letter-spacing:0;word-spacing:0;tab-size:2;-moz-tab-size:2;white-space:pre;overflow-wrap:normal;word-break:normal;text-align:left;text-transform:none;text-indent:0;font-variant-ligatures:none;font-feature-settings:"liga" 0;}',
    '.sbx-editor-highlight{position:absolute;top:0;left:0;z-index:1;min-width:100%;width:max-content;min-height:100%;overflow:hidden;pointer-events:none;background:transparent;color:var(--text,#1e1816);will-change:transform;}',
    '.sbx-editor-input{position:absolute;top:0;left:0;width:100%;height:100%;z-index:2;resize:none;outline:none;background:transparent;color:transparent;-webkit-text-fill-color:transparent;caret-color:var(--text,#1e1816);overflow:auto;scrollbar-width:thin;}',
    '.sbx-editor-input::selection{background:rgba(255,60,0,0.22);color:transparent;}',
    '.sbx-editor-readonly .sbx-editor-input{caret-color:transparent;}',
    '.sbx-editor .tok-kw{color:#a626a4;}',
    '.sbx-editor .tok-str{color:#50a14f;}',
    '.sbx-editor .tok-com{color:#8a827d;font-style:italic;}',
    '.sbx-editor .tok-num{color:#986801;}',
    '.sbx-editor .tok-fn{color:#3b6ea5;}',
    '.sbx-editor .tok-builtin{color:#c23400;}',
    '.sbx-editor .tok-op{color:#0184bc;}',
    '.sbx-editor .tok-punc{color:#57534e;}'
  ].join('\n');

  function ensureStyle() {
    if (document.getElementById(STYLE_ID)) return;
    var st = document.createElement('style');
    st.id = STYLE_ID;
    st.textContent = CSS;
    (document.head || document.documentElement).appendChild(st);
  }

  // ---------------------------------------------------------------------------
  // Editor state
  // ---------------------------------------------------------------------------

  var state = {
    el: null,
    root: null,
    ta: null,
    hl: null,
    gutter: null,
    lines: null,
    readOnly: false,
    lastEmitted: '',
    changeCbs: [],
    runCbs: []
  };

  // ---------------------------------------------------------------------------
  // Rendering / sync
  // ---------------------------------------------------------------------------

  function renderGutter(value) {
    if (!state.lines) return;
    var count = 1;
    for (var i = 0; i < value.length; i++) {
      if (value.charCodeAt(i) === 10) count++;
    }
    var nums = new Array(count);
    for (var k = 0; k < count; k++) nums[k] = String(k + 1);
    state.lines.textContent = nums.join('\n');
  }

  // The highlighted layer is paint only. Never put unaccepted text in the
  // textarea, the undo stack, autosave or the execution request.
  var ghost = null, ticket = 0, timer = null, anchor = null, inFlight = false;
  var enabled = true;
  try { enabled = localStorage.getItem('dao.inline') !== 'off'; } catch (_) {}

  function badge(label) {
    var btn = document.getElementById('inline-ai');
    if (!btn) return;
    btn.setAttribute('aria-pressed', String(enabled));
    btn.textContent = 'AI complete · ' + (enabled ? (label || 'On') : 'Off');
  }

  function dismiss() {
    ticket++;
    clearTimeout(timer);
    anchor = null;
    if (ghost) { ghost = null; render(); }
    badge();
  }

  function current(a) {
    var ta = state.ta;
    return enabled && a && a.id === ticket && !state.readOnly && ta === document.activeElement &&
      ta.selectionStart === a.pos && ta.selectionEnd === a.pos && ta.value === a.source &&
      a.file === SBX.store.get().activeFile;
  }

  function requestHint(manual) {
    dismiss();
    var ta = state.ta;
    if (!enabled || !ta || !SBX.store || !SBX.api || !SBX.api.complete) return;
    var s = SBX.store.get(), pos = ta.selectionStart, source = ta.value;
    if (s.readOnly || !/\.py$/i.test(s.activeFile || '') || ta.selectionEnd !== pos ||
        !source.slice(0,pos).trim() || (!manual && /[\w]/.test(source.charAt(pos)))) return;
    var a = anchor = {id: ticket, pos: pos, source: source, file: s.activeFile};
    async function ask() {
      if (!current(a)) return;
      if (inFlight) { timer = setTimeout(ask, 100); return; }
      inFlight = true;
      badge('Thinking…');
      try {
        var r = await SBX.api.complete(source.slice(Math.max(0,pos-2400),pos),source.slice(pos,pos+600));
        if (!current(a)) return;
        if (r && r.completion && r.completion.trim()) {
          ghost = {at: a, text: r.completion};
          render();
          badge('Tab to accept');
        } else badge(manual ? 'No suggestion' : 'On');
      } catch (_) { if (current(a)) badge('Unavailable'); }
      finally { inFlight = false; }
    }
    timer = setTimeout(ask, manual ? 0 : 420);
  }

  function render() {
    if (!state.ta || !state.hl) return;
    var v = state.ta.value;
    // trailing newline keeps the overlay's last line as tall as the textarea's
    if (ghost && current(ghost.at)) {
      var pos = ghost.at.pos;
      state.hl.innerHTML = highlight(v.slice(0,pos)) + '<span class="inline-ghost">' +
        escapeHtml(ghost.text) + '</span>' + highlight(v.slice(pos)) + '\n';
    } else state.hl.innerHTML = highlight(v) + '\n';
    renderGutter(v);
  }

  function syncScroll() {
    var ta = state.ta;
    if (!ta) return;
    var x = ta.scrollLeft || 0;
    var y = ta.scrollTop || 0;
    if (state.hl) state.hl.style.transform = 'translate(' + (-x) + 'px,' + (-y) + 'px)';
    if (state.lines) state.lines.style.transform = 'translateY(' + (-y) + 'px)';
  }

  function emitChange() {
    var ta = state.ta;
    if (!ta) return;
    var v = ta.value;
    if (v === state.lastEmitted) return;
    state.lastEmitted = v;
    var cbs = state.changeCbs.slice();
    for (var i = 0; i < cbs.length; i++) {
      try {
        cbs[i](v);
      } catch (err) {
        if (window.console) window.console.error('SBX.editor onChange handler failed', err);
      }
    }
  }

  function fireRun() {
    var cbs = state.runCbs.slice();
    for (var i = 0; i < cbs.length; i++) {
      try {
        cbs[i]();
      } catch (err) {
        if (window.console) window.console.error('SBX.editor onRun handler failed', err);
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Editing helpers
  // ---------------------------------------------------------------------------

  function renderAndEmit() {
    render();
    syncScroll();
    emitChange();
  }

  // Insert text at the current selection, replacing it. Uses execCommand when
  // available so the browser's native undo stack keeps working; otherwise
  // splices the value and restores the caret manually.
  function insertText(text) {
    var ta = state.ta;
    if (!ta) return;
    var start = ta.selectionStart;
    var end = ta.selectionEnd;
    var before = ta.value;
    var ok = false;
    try {
      if (document.execCommand) ok = document.execCommand('insertText', false, text);
    } catch (err) {
      ok = false;
    }
    if (!ok) {
      ta.value = before.slice(0, start) + text + before.slice(end);
      var pos = start + text.length;
      try { ta.selectionStart = ta.selectionEnd = pos; } catch (err2) { /* ignore */ }
      renderAndEmit();
      return;
    }
    // execCommand succeeded: an 'input' event normally fired handleInput already.
    // Re-render only if the value actually changed and nothing emitted it yet.
    if (ta.value !== before) {
      renderAndEmit();
    }
  }

  function leadingIndent(text) {
    var m = /^[ \t]*/.exec(text);
    return m ? m[0] : '';
  }

  function handleEnter() {
    var ta = state.ta;
    if (!ta) return;
    var v = ta.value;
    var start = ta.selectionStart;
    var lineStart = v.lastIndexOf('\n', start - 1) + 1;
    var beforeCaret = v.slice(lineStart, start);
    var indent = leadingIndent(beforeCaret);
    var trimmed = beforeCaret.replace(/[ \t]+$/, '');

    // Does the code before the caret open a block? ("...:" optionally followed by a comment)
    var openBlock = trimmed.charAt(trimmed.length - 1) === ':';
    if (!openBlock && trimmed.indexOf('#') !== -1) {
      var head = trimmed.slice(0, trimmed.indexOf('#')).replace(/[ \t]+$/, '');
      openBlock = head.charAt(head.length - 1) === ':';
    }

    insertText('\n' + indent + (openBlock ? '  ' : ''));
  }

  // ---------------------------------------------------------------------------
  // DOM event handlers (module-level so they can be detached on re-mount)
  // ---------------------------------------------------------------------------

  function handleInput(e) {
    dismiss();
    renderAndEmit();
    if (!e.isComposing && !/^delete/.test(e.inputType || '')) requestHint(false);
  }

  function handleKeyDown(e) {
    var ta = state.ta;
    if (!ta) return;
    if (e.isComposing || e.keyCode === 229) return; // IME composition

    var key = e.key;
    var mod = e.ctrlKey || e.metaKey;

    if (key === 'Escape' && anchor) { e.preventDefault(); dismiss(); return; }
    if (mod && (e.code === 'Space' || key === ' ')) {
      e.preventDefault(); requestHint(true); return;
    }
    if (key === 'Tab' && !mod && !e.shiftKey && !e.altKey && ghost && current(ghost.at)) {
      e.preventDefault();
      var completion = ghost.text;
      dismiss(); insertText(completion); dismiss(); return;
    }
    if (key !== 'Shift' && key !== 'Control' && key !== 'Meta') dismiss();
    // Ctrl/Cmd+Enter -> run
    if (mod && !e.altKey && (key === 'Enter' || key === 'Return' || e.keyCode === 13)) {
      e.preventDefault();
      fireRun();
      return;
    }

    if (mod || e.altKey) return; // leave other shortcuts to the browser
    if (state.readOnly) return;  // native read-only behaviour

    if (key === 'Tab' || e.keyCode === 9) {
      e.preventDefault();
      insertText('  ');
      return;
    }

    if (key === 'Enter' || key === 'Return' || e.keyCode === 13) {
      e.preventDefault();
      handleEnter();
      return;
    }
  }

  // ---------------------------------------------------------------------------
  // Public API
  // ---------------------------------------------------------------------------

  function resolveEl(target) {
    if (!target) return null;
    if (typeof target === 'string') {
      try { return document.querySelector(target); } catch (err) { return null; }
    }
    if (target.nodeType === 1) return target; // element
    return null;
  }

  function mount(target) {
    var el = resolveEl(target);
    if (!el) {
      if (window.console) window.console.error('SBX.editor.mount: element not found:', target);
      return null;
    }

    ensureStyle();

    // Detach listeners from a previously mounted textarea, if any.
    if (state.ta) {
      try {
        state.ta.removeEventListener('input', handleInput);
        state.ta.removeEventListener('scroll', syncScroll);
        state.ta.removeEventListener('keydown', handleKeyDown);
      } catch (err) { /* ignore */ }
    }

    el.textContent = '';

    var root = document.createElement('div');
    root.className = 'sbx-editor';

    var gutter = document.createElement('div');
    gutter.className = 'sbx-editor-gutter';
    gutter.setAttribute('aria-hidden', 'true');
    var lines = document.createElement('div');
    lines.className = 'sbx-editor-lines';
    gutter.appendChild(lines);

    var code = document.createElement('div');
    code.className = 'sbx-editor-code';

    var hl = document.createElement('pre');
    hl.className = 'sbx-editor-highlight';
    hl.setAttribute('aria-hidden', 'true');

    var ta = document.createElement('textarea');
    ta.className = 'sbx-editor-input';
    ta.setAttribute('spellcheck', 'false');
    ta.spellcheck = false;
    ta.setAttribute('autocomplete', 'off');
    ta.setAttribute('autocorrect', 'off');
    ta.setAttribute('autocapitalize', 'off');
    ta.setAttribute('wrap', 'off');
    ta.wrap = 'off';
    ta.setAttribute('aria-label', 'Code editor');
    // Plain tabindex 0: the editor is a primary stop, positioned by DOM order.
    ta.setAttribute('tabindex', '0');

    code.appendChild(hl);
    code.appendChild(ta);
    root.appendChild(gutter);
    root.appendChild(code);
    el.appendChild(root);

    state.el = el;
    state.root = root;
    state.ta = ta;
    state.hl = hl;
    state.gutter = gutter;
    state.lines = lines;

    // apply persisted read-only state to the fresh textarea
    ta.readOnly = state.readOnly;
    ta.setAttribute('aria-readonly', state.readOnly ? 'true' : 'false');
    if (state.readOnly) root.classList.add('sbx-editor-readonly');

    state.lastEmitted = ta.value;

    var toggle = document.getElementById('inline-ai');
    if (toggle) toggle.onclick = function () {
      enabled = !enabled;
      try { localStorage.setItem('dao.inline', enabled ? 'on' : 'off'); } catch (_) {}
      dismiss();
    };
    badge();
    ta.addEventListener('blur', dismiss);
    ta.addEventListener('pointerdown', dismiss);
    ta.addEventListener('selectionchange', function () { if (anchor && !current(anchor)) dismiss(); });
    ta.addEventListener('input', handleInput);
    ta.addEventListener('scroll', syncScroll);
    ta.addEventListener('keydown', handleKeyDown);

    render();
    syncScroll();

    return el;
  }

  function getValue() {
    return state.ta ? state.ta.value : '';
  }

  function setValue(text) {
    dismiss();
    var ta = state.ta;
    if (!ta) return;
    var v = (text === null || text === undefined) ? '' : String(text);
    if (ta.value === v) {
      render();
      return;
    }
    ta.value = v;
    state.lastEmitted = v; // programmatic: never fires onChange
    try {
      // put the caret at the top so a later focus() does not scroll to the end
      ta.selectionStart = 0;
      ta.selectionEnd = 0;
      ta.scrollTop = 0;
      ta.scrollLeft = 0;
    } catch (err) { /* ignore */ }
    render();
    syncScroll();
  }

  function setReadOnly(flag) {
    if (flag) dismiss();
    state.readOnly = !!flag;
    var ta = state.ta;
    if (ta) {
      ta.readOnly = state.readOnly;
      ta.setAttribute('aria-readonly', state.readOnly ? 'true' : 'false');
    }
    if (state.root) {
      if (state.readOnly) state.root.classList.add('sbx-editor-readonly');
      else state.root.classList.remove('sbx-editor-readonly');
    }
  }

  function focus() {
    if (!state.ta) return;
    try { state.ta.focus(); } catch (err) { /* ignore */ }
  }

  function addListener(list, fn) {
    if (typeof fn !== 'function') return function () {};
    list.push(fn);
    return function () {
      var idx = list.indexOf(fn);
      if (idx !== -1) list.splice(idx, 1);
    };
  }

  function onChange(fn) {
    return addListener(state.changeCbs, fn);
  }

  function onRun(fn) {
    return addListener(state.runCbs, fn);
  }

  window.SBX.editor = {
    mount: mount,
    getValue: getValue,
    setValue: setValue,
    setReadOnly: setReadOnly,
    focus: focus,
    onChange: onChange,
    onRun: onRun
  };
})();