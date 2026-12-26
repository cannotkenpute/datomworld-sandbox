/* dao.sandbox — files module (classic script)
 * SBX.files = { init(), render() } (+ selectFile, deleteFile, renameFile, createFile)
 * Replit-style tree interactions — no modals:
 *   - New file: an inline input row appears at the top of the file list; type a
 *     name (".env", "foo.json", "bar.py", …), Enter creates, Esc/blur cancels.
 *     A starter template is inferred from the extension.
 *   - Rename: the file's label becomes an inline <input>; Enter commits, Esc
 *     cancels, blur commits.
 *   - Delete: immediate (no confirm popup), with a toast.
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

  function toast(msg, kind) {
    if (SBX.toast && typeof SBX.toast.show === 'function') {
      try { SBX.toast.show(msg, kind); return; } catch (e) { /* ignore */ }
    }
    if (kind === 'error' && window.console) console.warn('[files] ' + msg);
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

  function startCreate() {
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
    li.appendChild(input);
    list.insertBefore(li, list.firstChild);
    input.focus();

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
    var order = (Array.isArray(state.fileOrder) ? state.fileOrder.slice() : []).concat([name]);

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

        var order = (Array.isArray(st.fileOrder) ? st.fileOrder : []).filter(function (n) { return n !== name; });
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
        toast('Deleted ' + name, 'ok');
      })
      .catch(function (err) {
        toast('Could not delete ' + name + ': ' + (err && err.message ? err.message : err), 'error');
      });
  }

  // ---- render -----------------------------------------------------------------

  function renderList(state, names) {
    var list = document.getElementById('file-list');
    if (!list) return;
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
          ev.preventDefault(); ev.stopPropagation(); deleteFile(name);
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
    var sig = names.join('\u0000') + '\u0001' + (state.activeFile == null ? '' : state.activeFile);
    if (sig === lastSig) return;
    lastSig = sig;

    var help = document.getElementById('package-help');
    if (help) help.hidden = state.activeFile !== 'requirements.txt';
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
  FILES._render = render;
})();
