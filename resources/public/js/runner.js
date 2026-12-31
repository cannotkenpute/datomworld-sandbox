/* runner.js — Run button, editor Ctrl/Cmd+Enter and REPL runner (SBX.runner).
 * Classic script; attaches to window.SBX. No imports, no dependencies beyond
 * SBX.store / SBX.api / SBX.console / SBX.editor populated by sibling modules.
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});
  var busy = false;
  var wired = false;
  var waiting = null;

  // Render the data-only window returned by the Yin.VM Tk subset.
  function showWindow(view) {
    var output = document.getElementById('console-output');
    var panel = document.createElement('section');
    panel.className = 'yin-window';
    panel.setAttribute('aria-label', 'Tkinter preview');
    var header = document.createElement('header');
    var close = document.createElement('button');
    header.textContent = view.title;
    close.type = 'button';
    close.textContent = '×';
    close.setAttribute('aria-label', 'Close Tkinter preview');
    close.onclick = function () { panel.remove(); };
    header.appendChild(close);
    panel.appendChild(header);
    view.labels.forEach(function (text) {
      var label = document.createElement('div');
      label.textContent = text;
      panel.appendChild(label);
    });
    output.appendChild(panel);
    output.scrollTop = panel.offsetHeight > output.clientHeight ? panel.offsetTop - output.offsetTop : output.scrollHeight;
  }

  function inputMode(question) {
    waiting = question;
    var field = document.getElementById('repl-input');
    var send = document.getElementById('btn-repl');
    var stop = document.getElementById('btn-stop-input');
    var prefix = document.querySelector('.repl-prompt');
    if (!field || !send) return;
    field.placeholder = question ? 'Type your answer and press Enter' : 'Active file expression — Enter to run';
    field.setAttribute('aria-label', question ? 'Program input' : 'Active file expression');
    field.maxLength = question ? 2000 : 524288;
    send.textContent = question ? 'Send' : 'Run';
    send.title = question ? 'Send answer to Python' : 'Evaluate expression';
    if (prefix) prefix.textContent = question ? 'input ›' : '>>>';
    if (stop) stop.hidden = !question;
    if (question) field.focus();
  }

  function reply(line) {
    var id = waiting.daoInput;
    return execute(function () {
      return SBX.api.evalCode('# dao:stdin ' + JSON.stringify({id: id, line: line}));
    });
  }

  function storeState() {
    if (SBX.store && typeof SBX.store.get === 'function') {
      return SBX.store.get() || {};
    }
    return {};
  }

  function setStatus(status) {
    if (SBX.store && typeof SBX.store.set === 'function') {
      SBX.store.set({ status: status });
    }
  }

  function append(text, kind) {
    if (SBX.console && typeof SBX.console.append === 'function') {
      SBX.console.append(text, kind || 'info');
    }
  }

  function printResult(result) {
    if (SBX.console && typeof SBX.console.printResult === 'function') {
      SBX.console.printResult(result);
    }
  }

  function errMessage(err) {
    return err && err.message ? err.message : String(err);
  }

  function runButton() {
    return document.getElementById('btn-run');
  }

  function syncRunButton() {
    var btn = runButton();
    var state = storeState();
    if (btn) btn.disabled = busy || !!state.readOnly || state.activeFile === 'requirements.txt' ||
      String((state.lease || {}).state).replace(/^:/, '') === 'reclaimed';
  }

  // Refresh the functions outline after a successful eval: new `def`s in the
  // run file only show up once the server re-scans the sandbox files.
  async function refreshOutline() {
    try {
      if (SBX.api && typeof SBX.api.getSession === 'function'
          && SBX.store && typeof SBX.store.set === 'function') {
        var snapshot = await SBX.api.getSession();
        var session = snapshot.session || snapshot;
        if (session.sandbox) SBX.store.set({ sandbox: session.sandbox });
        if (Array.isArray(session.functions)) SBX.store.set({ functions: session.functions });
      }
    } catch (_) { /* outline is a nicety; never fail a run over it */ }
  }

  // Shared wrapper: enforce single-flight, flip status running -> idle/error,
  // print the eval result, surface thrown API errors as console error lines.
  async function execute(fn) {
    if (busy) {
      append('already running…', 'info');
      return null;
    }
    busy = true;
    if (SBX.tk) SBX.tk.dispose();
    var lastWindow = document.querySelector('.yin-window');
    if (lastWindow) lastWindow.remove();
    inputMode(null);
    setStatus('running');
    try {
      var result = await fn();
      setStatus(result && result.status === 'ok' ? 'idle' : 'error');
      if (result && result.status === 'ok' && result.value && result.value.yinWindow) {
        printResult(Object.assign({}, result, { value: null, valueText: '' }));
        showWindow(result.value.yinWindow);
      } else if (result && result.status === 'ok' && result.value && result.value.daoGui && SBX.tk) {
        SBX.tk.show(result);
      } else if (result && result.status === 'ok' && result.value && result.value.daoInput) {
        (result.output || []).forEach(function (line) { append(line, 'out'); });
        append(result.value.prompt || 'Waiting for input…', 'info');
        inputMode(result.value);
      } else {
        printResult(result);
      }
      if (result && result.status === 'ok') refreshOutline();
      return result;
    } catch (err) {
      setStatus('error');
      append(errMessage(err), 'error');
      return null;
    } finally {
      busy = false;
      syncRunButton();
    }
  }

  async function runActiveFile() {
    var state = storeState();
    var activeFile = state.activeFile;
    if (activeFile === 'requirements.txt') {
      append('Select a source file to run.', 'info');
      return null;
    }
    if (!activeFile) {
      append('No file selected to run', 'error');
      return null;
    }
    if (!SBX.api || typeof SBX.api.runFile !== 'function') {
      append('SBX.api.runFile is not available', 'error');
      return null;
    }
    return execute(function () {
      return SBX.api.runFile(activeFile);
    });
  }

  async function runRepl(code) {
    var source = code === undefined || code === null ? '' : String(code);
    if (waiting) return reply(source);
    if (!source.trim()) return null;
    if (!SBX.api || typeof SBX.api.evalCode !== 'function') {
      append('SBX.api.evalCode is not available', 'error');
      return null;
    }
    return execute(function () {
      return SBX.api.evalCode(source);
    });
  }

  function init() {
    if (wired) return;
    wired = true;
    var send = document.getElementById('btn-repl');
    if (send) {
      var stop = document.createElement('button');
      stop.id = 'btn-stop-input';
      stop.className = 'btn small';
      stop.type = 'button';
      stop.textContent = 'Stop';
      stop.hidden = true;
      stop.addEventListener('click', function () { if (waiting && !busy) reply(null); });
      send.parentNode.appendChild(stop);
    }
    if (SBX.store && SBX.store.on) SBX.store.on(syncRunButton);
    syncRunButton();

    var btn = runButton();
    if (btn) {
      btn.addEventListener('click', function (ev) {
        if (ev && typeof ev.preventDefault === 'function') ev.preventDefault();
        runActiveFile();
      });
    }

    if (SBX.editor && typeof SBX.editor.onRun === 'function') {
      SBX.editor.onRun(function () {
        runActiveFile();
      });
    }
  }

  SBX.runner = {
    init: init,
    runActiveFile: runActiveFile,
    awaitingInput: function () { return !!waiting; },
    busy: function () { return busy; },
    runRepl: runRepl
  };
})();