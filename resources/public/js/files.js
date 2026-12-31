/* dao.sandbox — files module (classic script)
 * SBX.files = { init(), render() } (+ selectFile, deleteFile, renameFile, createFile)
 * Replit-style tree interactions — no modals:
 *   - New file: an inline input row appears at the top of the file list; type a
 *     name (".env", "foo.json", "bar.py", …), Enter creates, Esc/blur cancels.
 *     A starter template is inferred from the extension.
 *   - Rename: the file's label becomes an inline <input>; Enter commits, Esc
 *     cancels, blur commits.
 *   - Delete: two-step inline confirm (first click arms the button for ~3s,
 *     second click deletes), then a toast with Undo that re-inserts the file
 *     at its original position.
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});
  var FILES = (SBX.files = SBX.files || {});

  var lastSig = null;
  var bound = false;

  function getState() {
    var store = SBX.store;
    if (!store) return null;
    if (typeof store.get === 'function') return store.get() || store.state || {};
    return store.state || {};
  }

  function setState(patch) {
    if (SBX.store && typeof SBX.store.set === 'function') {
      SBX.store.set(patch);
    } else if (SBX.store && SBX.store.state) {
      for (var k in patch) {
        if (Object.prototype.hasOwnProperty.call(patch, k)) SBX.store.state[k] = patch[k];
      }
    }
  }

  // Paint a toast directly into #toast-root when we need a click handler; the
  // shared SBX.toast.show contract has no action support.
  function actionToast(msg, kind, onClick) {
    var root = document.getElementById('toast-root');
    if (!root) return false;
    var el = document.createElement('div');
    el.className = 'toast' + (kind ? ' ' + kind : '');
    el.setAttribute('role', kind === 'error' ? 'alert' : 'status');
    el.style.cursor = 'pointer';
    el.textContent = String(msg);
    root.appendChild(el);
    var ttl = kind === 'error' ? 4500 : 6500;
    var timer = window.setTimeout(function () {
      if (el.parentNode) el.parentNode.removeChild(el);
    }, ttl);
    el.addEventListener('click', function () {
      window.clearTimeout(timer);
      if (el.parentNode) el.parentNode.removeChild(el);
      try { onClick(); } catch (e) { /* ignore */ }
    });
    return true;
  }

  function toast(msg, kind, onClick) {
    if (typeof onClick === 'function' && actionToast(msg, kind, onClick)) return;
    if (SBX.toast && typeof SBX.toast.show === 'function') {
      try { SBX.toast.show(msg, kind); return; } catch (e) { /* ignore */ }
    }
    if (kind === 'error' && window.console) console.warn('[files] ' + msg);
  }

  // ---- cookie-key status -------------------------------------------------------
  //
  // Files are sealed at rest by the server (X-Sandbox-Key header); the API still
  // hands back plaintext sources, so nothing here encrypts. What we do own is the
  // UX for the key being gone: clearing cookies mid-session leaves files that the
  // server can no longer verify as belonging to us. Warn once per page load.

  var MISSING_KEY_MSG = 'Encryption key cookie missing \u2014 this session\u2019s files cannot be verified as yours. New sessions create a fresh key.';

  var keyWarned = false;        // one-shot toast per page load
  var lastKeyStatus = null;     // last reported status, so we warn once per transition

  // Returns 'missing' | 'no-session' | 'present'. Never creates a key —
  // crypto.js owns that, and files.js must not touch the encryption contract.
  function keyStatus() {
    var state = getState();
    if (!state || !state.sessionId) return 'no-session';
    var c = SBX.crypto;
    if (!c || typeof c.getKey !== 'function') return 'missing';
    try {
      var k = c.getKey();
      return (typeof k === 'string' && k !== '') ? 'present' : 'missing';
    } catch (e) {
      return 'missing';
    }
  }

  // Reflect key state on #sidebar's title (tooltip only, no new DOM).
  function displayKeyStatus() {
    var status = keyStatus();
    var sidebar = document.getElementById('sidebar');
    if (sidebar) {
      if (status === 'missing') sidebar.title = MISSING_KEY_MSG;
      else sidebar.removeAttribute('title');
    }
    if (status === lastKeyStatus) return status;
    lastKeyStatus = status;
    if (status === 'missing' && !keyWarned) {
      keyWarned = true;
      toast(MISSING_KEY_MSG, 'error');
      if (window.console && console.warn) console.warn('[files] ' + MISSING_KEY_MSG);
    }
    return status;
  }

  function cleanPath(raw) {
    if (typeof raw !== 'string') return null;
    var p = raw.trim().replace(/^\/+/, '');
    if (!p) return null;
    if (p.indexOf('..') !== -1) return null;
    return p;
  }

  function orderedNames(state) {
    var files = state.files || {};
    var order = Array.isArray(state.fileOrder) ? state.fileOrder : [];
    var seen = {};
    var out = [];
    var i, n;
    for (i = 0; i < order.length; i++) {
      n = order[i];
      if (!seen[n]) { seen[n] = true; out.push(n); }
    }
    var keys = Object.keys(files);
    for (i = 0; i < keys.length; i++) {
      if (!seen[keys[i]]) { seen[keys[i]] = true; out.push(keys[i]); }
    }
    return out;
  }

  // Starter content inferred from the filename. Unknown extensions start empty.
  function templateFor(name) {
    var dot = name.lastIndexOf('.');
    var ext = dot >= 0 ? name.slice(dot + 1).toLowerCase() : '';
    if (name === '.env') return 'KEY=value\n';
    if (name === 'requirements.txt') return '';
    switch (ext) {
      case 'clj': case 'cljc': return '(println (* 6 7))\n';
      case 'php': return '<?php\n$x = 7;\nprint($x * 6);\n';
      case 'py': return 'print(6 * 7)\n';
      case 'json': return '{\n  \n}\n';
      case 'md': return '# ' + name.replace(/\.md$/i, '') + '\n\n';
      case 'txt': return '';
      case 'html': return '<!doctype html>\n<html lang="en">\n  <head>\n    <meta charset="utf-8">\n    <title>' + name.replace(/\.html$/i, '') + '</title>\n  </head>\n  <body>\n\n  </body>\n</html>\n';
      case 'css': return '/* ' + name + ' */\n\n';
      case 'yaml': case 'yml': return '# ' + name + '\n';
      default: return '';
    }
  }

  function selectFile(name) {
    var state = getState();
    if (!state) return;
    var files = state.files || {};
    if (!Object.prototype.hasOwnProperty.call(files, name)) return;
    var source = typeof files[name] === 'string' ? files[name] : (files[name] && files[name].source) || '';
    if (SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(source); } catch (e) { /* editor not mounted */ }
    }
    if (state.activeFile !== name) {
      setState({ activeFile: name });
    } else {
      render();
    }
  }

  // ---- inline "new file" ------------------------------------------------------

  function startCreate(ext) {
    var state = getState();
    if (!state) return;
    if (state.readOnly) { toast('Read-only session: cannot create files', 'error'); return; }

    var list = document.getElementById('file-list');
    if (!list) return;

    var li = document.createElement('li');
    li.className = 'file-new';
    var input = document.createElement('input');
    input.type = 'text';
    input.className = 'file-new-input';
    input.placeholder = 'filename (e.g. .env, app.py)';
    input.spellcheck = false;
    if (ext) input.value = 'main.' + ext;
    li.appendChild(input);
    list.insertBefore(li, list.firstChild);
    input.focus();
    if (ext) input.setSelectionRange(0, 4);

    var done = false;
    function finish() {
      if (done) return;
      done = true;
      if (li.parentNode) li.parentNode.removeChild(li);
    }
    function commit() {
      if (done) return;
      var name = cleanPath(input.value);
      if (!name) { finish(); return; }
      var files = (getState() || {}).files || {};
      if (Object.prototype.hasOwnProperty.call(files, name)) {
        toast(name + ' already exists', 'error');
        finish();
        selectFile(name);
        return;
      }
      finish();
      createInStore(name, templateFor(name));
    }
    input.addEventListener('keydown', function (ev) {
      if (ev.key === 'Enter') { ev.preventDefault(); commit(); }
      else if (ev.key === 'Escape') { ev.preventDefault(); finish(); }
    });
    input.addEventListener('blur', function () {
      if (input.value.trim() !== '') commit(); else finish();
    });
  }

  function createInStore(name, template) {
    var state = getState();
    var files = state.files || {};
    var nextFiles = {};
    for (var k in files) { if (Object.prototype.hasOwnProperty.call(files, k)) nextFiles[k] = files[k]; }
    nextFiles[name] = template;
    // Prepend so the new file lands where the inline "new file" input sat
    // (top of the list), not at the bottom.
    var order = [name].concat(Array.isArray(state.fileOrder) ? state.fileOrder : []);

    setState({ files: nextFiles, fileOrder: order, activeFile: name });

    if (SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(template); } catch (e) { /* ignore */ }
    }
    if (SBX.api && typeof SBX.api.putFile === 'function') {
      Promise.resolve()
        .then(function () { return SBX.api.putFile(name, template); })
        .catch(function (err) { toast('Could not save ' + name + ': ' + (err && err.message ? err.message : err), 'error'); });
    }
  }

  // ---- inline rename ----------------------------------------------------------

  function renameFile(name) {
    var state = getState();
    if (!state) return;
    if (state.readOnly) { toast('Read-only session: cannot rename files', 'error'); return; }
    var files = state.files || {};
    if (!Object.prototype.hasOwnProperty.call(files, name)) return;

    var list = document.getElementById('file-list');
    if (!list) return;
    var items = list.querySelectorAll('.file-item');
    var host = null;
    for (var i = 0; i < items.length; i++) {
      var label = items[i].querySelector('.file-name');
      if (label && label.textContent === name) { host = label; break; }
    }
    if (!host) return;

    var input = document.createElement('input');
    input.type = 'text';
    input.className = 'file-name file-rename-input';
    input.value = name;
    input.spellcheck = false;
    host.parentNode.replaceChild(input, host);
    input.focus();
    var sel = input.value.lastIndexOf('.');
    input.setSelectionRange(0, sel > 0 ? sel : input.value.length);

    var done = false;
    function revert() {
      if (done) return;
      done = true;
      if (input.parentNode) {
        var span = document.createElement('span');
        span.className = 'file-name';
        span.textContent = name;
        input.parentNode.replaceChild(span, input);
      }
    }
    function commit() {
      if (done) return;
      var np = cleanPath(input.value);
      var f = (getState() || {}).files || {};
      if (!np || np === name) { revert(); return; }
      if (Object.prototype.hasOwnProperty.call(f, np)) {
        toast('A file named ' + np + ' already exists', 'error');
        revert();
        return;
      }
      done = true;
      applyRename(name, np);
    }
    input.addEventListener('keydown', function (ev) {
      if (ev.key === 'Enter') { ev.preventDefault(); commit(); }
      else if (ev.key === 'Escape') { ev.preventDefault(); revert(); }
    });
    input.addEventListener('blur', function () { if (input.value.trim() !== name) commit(); else revert(); });
  }

  function applyRename(oldName, newName) {
    var s = getState();
    var f = s.files || {};
    if (!Object.prototype.hasOwnProperty.call(f, oldName)) return;
    if (typeof SBX.api.renameFile !== 'function') {
      toast('Rename is not available', 'error');
      return;
    }

    // Mutate local state only after the server confirms, so a rejected rename
    // leaves the workspace consistent instead of discarding the old name.
    SBX.api.renameFile(oldName, newName)
      .then(function () {
        var st = getState();
        var files = st.files || {};
        if (!Object.prototype.hasOwnProperty.call(files, oldName)) return;
        var src = files[oldName];
        var nextFiles = {};
        for (var k in files) {
          if (!Object.prototype.hasOwnProperty.call(files, k)) continue;
          if (k === oldName) nextFiles[newName] = src;
          else nextFiles[k] = files[k];
        }
        var order = (Array.isArray(st.fileOrder) ? st.fileOrder : []).map(function (n) {
          return n === oldName ? newName : n;
        });
        var dirty = {};
        var oldDirty = st.dirty || {};
        for (var d in oldDirty) {
          if (Object.prototype.hasOwnProperty.call(oldDirty, d)) {
            dirty[d === oldName ? newName : d] = oldDirty[d];
          }
        }
        var nextActive = st.activeFile === oldName ? newName : st.activeFile;
        setState({ files: nextFiles, fileOrder: order, activeFile: nextActive, dirty: dirty });
      })
      .catch(function (err) {
        toast('Could not rename ' + oldName + ': ' + (err && err.message ? err.message : err), 'error');
      });
  }

  // ---- delete ----------------------------------------------------------------

  var lastDeleted = null;     // { name, source, index } — most recent delete, for Undo
  var pendingDelete = null;   // { name, btn, timer } — inline two-step confirm state

  function disarmDelete() {
    if (pendingDelete && pendingDelete.timer) window.clearTimeout(pendingDelete.timer);
    if (pendingDelete && pendingDelete.btn) restoreDeleteButton(pendingDelete.btn, pendingDelete.name);
    pendingDelete = null;
  }

  function restoreDeleteButton(btn, name) {
    if (!btn) return;
    btn.textContent = '\u00d7';
    btn.title = 'Delete ' + name;
    btn.classList.remove('file-del-armed');
    btn.style.width = '';
    btn.style.padding = '';
    btn.style.color = '';
    btn.style.background = '';
    btn.style.opacity = '';
  }

  // Inline confirm on the row's delete button: the first click arms it
  // ("Delete?" for ~3s), the second click performs the delete.
  function requestDelete(name, btn) {
    var state = getState();
    if (!state) return;
    if (state.readOnly) { toast('Read-only session: cannot delete files', 'error'); return; }

    if (pendingDelete && pendingDelete.name === name) {
      disarmDelete();
      deleteFile(name);
      return;
    }
    disarmDelete();
    if (btn) {
      btn.textContent = 'Delete?';
      btn.classList.add('file-del-armed');
      btn.title = 'Click again to delete ' + name;
      btn.style.width = 'auto';
      btn.style.padding = '0 6px';
      btn.style.color = 'var(--err)';
      btn.style.background = 'rgba(198, 40, 40, 0.14)';
      btn.style.opacity = '1';
    }
    pendingDelete = {
      name: name,
      btn: btn,
      timer: window.setTimeout(function () {
        if (pendingDelete && pendingDelete.name === name) disarmDelete();
      }, 3000)
    };
  }

  function deleteFile(name) {
    var state = getState();
    if (!state) return;
    var files = state.files || {};
    if (!Object.prototype.hasOwnProperty.call(files, name)) return;
    if (state.readOnly) { toast('Read-only session: cannot delete files', 'error'); return; }
    if (typeof SBX.api.deleteFile !== 'function') {
      toast('Delete is not available', 'error');
      return;
    }

    // Mutate local state only after the server confirms, so a rejected delete
    // leaves the file (and any unsaved editor content) untouched.
    SBX.api.deleteFile(name)
      .then(function () {
        var st = getState();
        var f = st.files || {};
        if (!Object.prototype.hasOwnProperty.call(f, name)) return;

        var deletedSource = f[name];
        var srcOrder = Array.isArray(st.fileOrder) ? st.fileOrder : [];
        var deletedIndex = srcOrder.indexOf(name);
        if (deletedIndex < 0) deletedIndex = 0;

        var order = srcOrder.filter(function (n) { return n !== name; });
        var nextFiles = {};
        for (var k in f) {
          if (Object.prototype.hasOwnProperty.call(f, k) && k !== name) nextFiles[k] = f[k];
        }
        var dirty = {};
        var oldDirty = st.dirty || {};
        for (var d in oldDirty) {
          if (Object.prototype.hasOwnProperty.call(oldDirty, d) && d !== name) dirty[d] = oldDirty[d];
        }
        var nextActive = st.activeFile;
        if (nextActive === name) nextActive = order.length ? order[0] : null;

        setState({ files: nextFiles, fileOrder: order, activeFile: nextActive, dirty: dirty });

        if (nextActive !== null) {
          selectFile(nextActive);
        } else if (SBX.editor && typeof SBX.editor.setValue === 'function') {
          try { SBX.editor.setValue(''); } catch (e) { /* ignore */ }
        }
        lastDeleted = { name: name, source: deletedSource, index: deletedIndex };
        toast('Deleted ' + name + ' \u2014 Undo', 'ok', function () { undo(); });
      })
      .catch(function (err) {
        toast('Could not delete ' + name + ': ' + (err && err.message ? err.message : err), 'error');
      });
  }

  // Restore the most recently deleted file at its original position in
  // fileOrder, then re-save it server-side (same pattern as createInStore).
  function undo() {
    var d = lastDeleted;
    if (!d) return;
    lastDeleted = null;

    var st = getState();
    if (!st) return;
    var files = st.files || {};
    if (Object.prototype.hasOwnProperty.call(files, d.name)) return;

    var nextFiles = {};
    for (var k in files) {
      if (Object.prototype.hasOwnProperty.call(files, k)) nextFiles[k] = files[k];
    }
    nextFiles[d.name] = d.source;

    var order = Array.isArray(st.fileOrder) ? st.fileOrder.slice() : [];
    var idx = d.index;
    if (typeof idx !== 'number' || idx < 0 || idx > order.length) idx = order.length;
    order.splice(idx, 0, d.name);

    var nextActive = st.activeFile == null ? d.name : st.activeFile;
    setState({ files: nextFiles, fileOrder: order, activeFile: nextActive });

    var srcText = typeof d.source === 'string' ? d.source : (d.source && d.source.source) || '';
    if (nextActive === d.name && SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(srcText); } catch (e) { /* ignore */ }
    }
    if (SBX.api && typeof SBX.api.putFile === 'function') {
      Promise.resolve()
        .then(function () { return SBX.api.putFile(d.name, srcText); })
        .catch(function (err) { toast('Could not restore ' + d.name + ': ' + (err && err.message ? err.message : err), 'error'); });
    }
    toast('Restored ' + d.name, 'ok');
  }

  // ---- render -----------------------------------------------------------------

  function renderList(state, names) {
    var list = document.getElementById('file-list');
    if (!list) return;
    disarmDelete();
    while (list.firstChild) list.removeChild(list.firstChild);

    var active = state.activeFile;
    for (var i = 0; i < names.length; i++) {
      (function (name) {
        var li = document.createElement('li');
        var item = document.createElement('div');
        item.className = 'file-item' + (name === active ? ' active' : '');
        item.setAttribute('data-file', name);
        item.setAttribute('role', 'button');
        item.setAttribute('tabindex', '0');
        item.title = name;

        var label = document.createElement('span');
        label.className = 'file-name';
        label.textContent = name;
        item.appendChild(label);

        var ren = document.createElement('button');
        ren.type = 'button';
        ren.className = 'icon-btn file-ren';
        ren.setAttribute('aria-label', 'Rename ' + name);
        ren.title = 'Rename ' + name;
        ren.textContent = '\u270e';
        ren.addEventListener('click', function (ev) {
          ev.preventDefault(); ev.stopPropagation(); renameFile(name);
        });

        var del = document.createElement('button');
        del.type = 'button';
        del.className = 'icon-btn file-del';
        del.setAttribute('aria-label', 'Delete ' + name);
        del.title = 'Delete ' + name;
        del.textContent = '\u00d7';
        del.addEventListener('click', function (ev) {
          ev.preventDefault(); ev.stopPropagation(); requestDelete(name, del);
        });

        item.appendChild(ren);
        item.appendChild(del);

        item.addEventListener('click', function (ev) {
          if ((ren.contains && ren.contains(ev.target)) || (del.contains && del.contains(ev.target))) return;
          selectFile(name);
        });
        item.addEventListener('keydown', function (ev) {
          if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); selectFile(name); }
        });

        li.appendChild(item);
        list.appendChild(li);
      })(names[i]);
    }
  }

  function renderTabs(state, names) {
    var tabs = document.getElementById('tabs');
    if (!tabs) return;
    while (tabs.firstChild) tabs.removeChild(tabs.firstChild);

    var active = state.activeFile;
    for (var i = 0; i < names.length; i++) {
      (function (name) {
        var tab = document.createElement('div');
        tab.className = 'tab' + (name === active ? ' active' : '');
        tab.setAttribute('data-file', name);
        tab.setAttribute('role', 'tab');
        tab.setAttribute('tabindex', '0');
        tab.textContent = name;
        tab.title = name;
        tab.addEventListener('click', function () { selectFile(name); });
        tab.addEventListener('keydown', function (ev) {
          if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); selectFile(name); }
        });
        tabs.appendChild(tab);
      })(names[i]);
    }
  }

  function render() {
    var state = getState();
    if (!state) return;
    var names = orderedNames(state);
    displayKeyStatus();
    var sig = names.join('\u0000') + '\u0001' + (state.activeFile == null ? '' : state.activeFile);
    if (sig === lastSig) return;
    lastSig = sig;

    var help = document.getElementById('package-help');
    var box = state.sandbox && state.sandbox.mode === 'python.box';
    var yin = box || (state.sandbox && state.sandbox.mode === 'yin.vm');
    var select = document.getElementById('yin-new');
    if (select) {
      select.hidden = !yin || box;
      select.disabled = !!state.readOnly;
      ['btn-packages', 'tab-terminal'].forEach(function (id) {
        var el = document.getElementById(id);
        if (el) el.hidden = yin;
      });
      if (yin) {
        var ext = (state.activeFile || '').split('.').pop().toLowerCase();
        var language = {clj:'Clojure', cljc:'Clojure', php:'PHP', py:'Python'}[ext];
        var hint = document.querySelector('.console-hint');
        if (hint) {
          hint.dataset.yin = '';
          hint.textContent = box ? 'Yin.Box · python3:core' : 'Yin.VM · ' + (language || 'No compiler');
        }
      }
    }
    if (help) help.hidden = yin || state.activeFile !== 'requirements.txt';
    renderList(state, names);
    renderTabs(state, names);
  }

  function startRender() {
    lastSig = null;
    render();
  }

  function init() {
    if (!bound) {
      var btn = document.getElementById('btn-new-file');
      if (btn) {
        btn.addEventListener('click', function (ev) { ev.preventDefault(); startCreate(); });
      }
      var select = document.getElementById('yin-new');
      if (select) select.addEventListener('change', function () {
        if (select.value) startCreate(select.value);
        select.value = '';
      });
      var packages = document.getElementById('btn-packages');
      if (packages) packages.addEventListener('click', function () {
        var state = getState();
        if (!state) return;
        if (state.readOnly) { toast('Read-only session: cannot create files', 'error'); return; }
        var files = state.files || {};
        if (Object.prototype.hasOwnProperty.call(files, 'requirements.txt')) {
          selectFile('requirements.txt');
        } else {
          createInStore('requirements.txt', '');
        }
      });

      if (SBX.store && typeof SBX.store.on === 'function') {
        SBX.store.on(function () { render(); });
      } else if (SBX.store && typeof SBX.store.subscribe === 'function') {
        SBX.store.subscribe(function () { render(); });
      }
      bound = true;
    }
    startRender();
  }

  FILES.init = init;
  FILES.render = function () { startRender(); };
  FILES.selectFile = selectFile;
  FILES.deleteFile = deleteFile;
  FILES.renameFile = renameFile;
  FILES.createFile = startCreate;
  FILES.undo = undo;
  FILES.displayKeyStatus = displayKeyStatus;
  FILES._render = render;
})();