/* dao.sandbox — files module (classic script)
 * SBX.files = { init(), render() }
 * Renders #file-list + #tabs from SBX.store (files / fileOrder / activeFile).
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});
  if (!SBX.files) {
    SBX.files = {};
  }

  var FILES = SBX.files;

  // Last rendered signature so unrelated store patches (e.g. typing into
  // store.files content) do not rebuild the list DOM on every keystroke.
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
        if (Object.prototype.hasOwnProperty.call(patch, k)) {
          SBX.store.state[k] = patch[k];
        }
      }
    }
  }

  function toast(msg, kind) {
    if (SBX.toast && typeof SBX.toast.show === 'function') {
      try { SBX.toast.show(msg, kind); return; } catch (e) { /* ignore */ }
    }
    if (kind === 'error' && window.console) console.warn('[files] ' + msg);
  }

  // Extract a clean file path from user input, or null if unusable.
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
    for (var i = 0; i < order.length; i++) {
      var n = order[i];
      if (!seen[n]) {
        seen[n] = true;
        out.push(n);
      }
    }
    // Any file present in the map but missing from fileOrder is appended.
    var keys = Object.keys(files);
    for (var j = 0; j < keys.length; j++) {
      if (!seen[keys[j]]) {
        seen[keys[j]] = true;
        out.push(keys[j]);
      }
    }
    return out;
  }

  // Load a file's source into the editor and make it active.
  function selectFile(name) {
    var state = getState();
    if (!state) return;
    var files = state.files || {};
    if (!Object.prototype.hasOwnProperty.call(files, name)) return;
    var source = typeof files[name] === 'string' ? files[name] : (files[name] && files[name].source) || '';

    if (SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(source); } catch (e) { /* editor not mounted */ }
    }
    // Only set activeFile when it differs, so re-selecting the active file does
    // not trigger a redundant store notification.
    if (state.activeFile !== name) {
      setState({ activeFile: name });
    } else {
      render();
    }
  }

  function createFile(path) {
    var state = getState();
    if (!state) return;
    if (state.readOnly) {
      toast('Read-only session: cannot create files', 'error');
      return;
    }

    var raw = path || window.prompt('New file name', 'untitled.py');
    if (raw === null) return; // cancelled
    var name = cleanPath(raw);
    if (!name) {
      toast('Invalid file name', 'error');
      return;
    }

    var files = state.files || {};
    var order = Array.isArray(state.fileOrder) ? state.fileOrder.slice() : [];

    if (Object.prototype.hasOwnProperty.call(files, name)) {
      // Already exists — just select it.
      selectFile(name);
      return;
    }

    var nextFiles = {};
    for (var k in files) {
      if (Object.prototype.hasOwnProperty.call(files, k)) nextFiles[k] = files[k];
    }
    nextFiles[name] = '';
    order.push(name);

    setState({ files: nextFiles, fileOrder: order, activeFile: name });

    if (SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(''); } catch (e) { /* ignore */ }
    }

    if (SBX.api && typeof SBX.api.putFile === 'function') {
      Promise.resolve()
        .then(function () { return SBX.api.putFile(name, ''); })
        .catch(function (err) {
          toast('Could not save ' + name + ': ' + (err && err.message ? err.message : err), 'error');
        });
    }
  }

  function deleteFile(name) {
    var state = getState();
    if (!state) return;
    var files = state.files || {};
    if (!Object.prototype.hasOwnProperty.call(files, name)) return;

    if (typeof window.confirm === 'function' && !window.confirm('Delete ' + name + '?')) {
      return;
    }

    var order = (Array.isArray(state.fileOrder) ? state.fileOrder : []).filter(function (n) {
      return n !== name;
    });
    var nextFiles = {};
    for (var k in files) {
      if (Object.prototype.hasOwnProperty.call(files, k) && k !== name) nextFiles[k] = files[k];
    }
    var dirty = {};
    var oldDirty = state.dirty || {};
    for (var d in oldDirty) {
      if (Object.prototype.hasOwnProperty.call(oldDirty, d) && d !== name) dirty[d] = oldDirty[d];
    }

    var nextActive = state.activeFile;
    if (nextActive === name) {
      nextActive = order.length ? order[0] : null;
    }

    setState({
      files: nextFiles,
      fileOrder: order,
      activeFile: nextActive,
      dirty: dirty
    });

    if (nextActive !== null && nextActive !== name) {
      var src = nextFiles[nextActive];
      if (SBX.editor && typeof SBX.editor.setValue === 'function') {
        try { SBX.editor.setValue(typeof src === 'string' ? src : ''); } catch (e) { /* ignore */ }
      }
    } else if (SBX.editor && typeof SBX.editor.setValue === 'function') {
      try { SBX.editor.setValue(''); } catch (e) { /* ignore */ }
    }

    // No DELETE-file endpoint exists on the API. Best-effort clear: PUT an empty
    // source so the runtime sandbox does not keep stale code under this path.
    if (SBX.api && typeof SBX.api.putFile === 'function') {
      Promise.resolve()
        .then(function () { return SBX.api.putFile(name, ''); })
        .catch(function () { /* best-effort only */ });
    }
  }

  function renderList(state, names) {
    var list = document.getElementById('file-list');
    if (!list) return;

    // Preserve the <ul> node itself; replace children.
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

        var del = document.createElement('button');
        del.type = 'button';
        del.className = 'icon-btn file-del';
        del.setAttribute('aria-label', 'Delete ' + name);
        del.title = 'Delete ' + name;
        del.textContent = '\u00d7';
        del.addEventListener('click', function (ev) {
          ev.preventDefault();
          ev.stopPropagation();
          deleteFile(name);
        });
        item.appendChild(del);

        item.addEventListener('click', function (ev) {
          if (ev.target === del || (del.contains && del.contains(ev.target))) return;
          selectFile(name);
        });
        item.addEventListener('keydown', function (ev) {
          if (ev.key === 'Enter' || ev.key === ' ') {
            ev.preventDefault();
            selectFile(name);
          }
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

        tab.addEventListener('click', function () {
          selectFile(name);
        });
        tab.addEventListener('keydown', function (ev) {
          if (ev.key === 'Enter' || ev.key === ' ') {
            ev.preventDefault();
            selectFile(name);
          }
        });

        tabs.appendChild(tab);
      })(names[i]);
    }
  }

  function render() {
    var state = getState();
    if (!state) return;
    var names = orderedNames(state);

    // Signature: filenames in order + active file. Content edits do not change
    // what the list/tabs look like, so we skip redundant DOM rebuilds.
    var sig = names.join('\u0000') + '\u0001' + (state.activeFile === null || state.activeFile === undefined ? '' : state.activeFile);
    if (sig === lastSig) return;
    lastSig = sig;

    var help = document.getElementById('package-help');
    if (help) help.hidden = state.activeFile !== 'requirements.txt';
    renderList(state, names);
    renderTabs(state, names);
  }

  function startRender() {
    lastSig = null; // force rebuild
    render();
  }

  function init() {
    // Bind #btn-new-file once (idempotent init).
    if (!bound) {
      var btn = document.getElementById('btn-new-file');
      if (btn) {
        btn.addEventListener('click', function (ev) {
          ev.preventDefault();
          createFile();
        });
      }

      var packages = document.getElementById('btn-packages');
      if (packages) packages.addEventListener('click', function () {
        createFile('requirements.txt');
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

  // Exposed helpers (extra to contract, harmless).
  FILES.init = init;
  FILES.render = function () { startRender(); };
  FILES.selectFile = selectFile;
  FILES.deleteFile = deleteFile;
  FILES.createFile = createFile;
  FILES._render = render;
})();
