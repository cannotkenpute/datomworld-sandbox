/* runner.js — Run button, editor Ctrl/Cmd+Enter and REPL runner (SBX.runner).
 * Classic script; attaches to window.SBX. No imports, no dependencies beyond
 * SBX.store / SBX.api / SBX.console / SBX.editor populated by sibling modules.
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});
  var busy = false;
  var wired = false;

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

  function acquireBusy() {
    var btn = runButton();
    if (btn) {
      btn.dataset.sbxPrevDisabled = btn.disabled ? '1' : '0';
      btn.disabled = true;
    }
    busy = true;
  }

  function releaseBusy() {
    busy = false;
    var btn = runButton();
    if (!btn) return;
    var wasDisabled = btn.dataset.sbxPrevDisabled === '1';
    delete btn.dataset.sbxPrevDisabled;
    // Stay disabled if it was already disabled (e.g. read-only mode or a
    // reclaimed lease disabled it before we started).
    btn.disabled = wasDisabled || storeState().readOnly === true;
  }

  // Refresh the functions outline after a successful eval: new `def`s in the
  // run file only show up once the server re-scans the sandbox files.
  async function refreshOutline() {
    try {
      if (SBX.api && typeof SBX.api.functions === 'function'
          && SBX.store && typeof SBX.store.set === 'function') {
        var r = await SBX.api.functions();
        if (r && Array.isArray(r.functions)) SBX.store.set({ functions: r.functions });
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
    acquireBusy();
    setStatus('running');
    try {
      var result = await fn();
      setStatus(result && result.status === 'ok' ? 'idle' : 'error');
      printResult(result);
      if (result && result.status === 'ok') refreshOutline();
      return result;
    } catch (err) {
      setStatus('error');
      append(errMessage(err), 'error');
      return null;
    } finally {
      releaseBusy();
    }
  }

  async function runActiveFile() {
    var state = storeState();
    var activeFile = state.activeFile;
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
    runRepl: runRepl
  };
})();
