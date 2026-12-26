/* resources/public/js/snapshots.js — SBX.snapshots (agent: snapshots)
 * Classic script. No imports, no npm, no CDN.
 * Contract: docs/WEB.md §3 / §4.
 *   SBX.snapshots = { init(), open(), close(), create(), render(list) }
 *   #btn-snapshot   -> create snapshot, toast, refresh list, open modal
 *   open()/close()  -> modal in #modal-root (.modal-backdrop / .modal-card)
 *   render(list)    -> fills the snapshot list (short hash, time, Restore)
 * Toasts go into #toast-root with class .toast.
 */
(function (global) {
  'use strict';

  var SBX = (global.SBX = global.SBX || {});

  var MODAL_ATTR = 'data-sbx-snapshots';
  var _wired = false;
  var _busy = false;
  var _restoring = false;
  var _escHandler = null;

  /* ---------- tiny helpers ---------- */

  function store() {
    return SBX.store || null;
  }

  function api() {
    return SBX.api || null;
  }

  function state() {
    var s = store();
    return s && s.state ? s.state : {};
  }

  function setState(patch) {
    var s = store();
    if (s && typeof s.set === 'function') s.set(patch);
  }

  function errMsg(err) {
    if (!err) return 'unknown error';
    if (typeof err === 'string') return err;
    return String(err.message || err.error || err);
  }

  function shortHash(hash) {
    var h = hash == null ? '' : String(hash);
    if (!h) return '(no hash)';
    return h.length > 10 ? h.slice(0, 10) : h;
  }

  function timeValue(at) {
    if (at == null) return 0;
    if (typeof at === 'number') return at;
    var n = Number(at);
    if (!isNaN(n)) return n;
    var d = new Date(at);
    return isNaN(d.getTime()) ? 0 : d.getTime();
  }

  function toDate(at) {
    if (at == null) return null;
    var d;
    if (typeof at === 'number' || (typeof at === 'string' && /^\d+$/.test(at))) {
      d = new Date(Number(at));
    } else {
      d = new Date(at);
    }
    return isNaN(d.getTime()) ? null : d;
  }

  function pad2(n) {
    return (n < 10 ? '0' : '') + n;
  }

  function fmtTime(at) {
    var d = toDate(at);
    if (!d) return at == null ? '' : String(at);
    var now = new Date();
    var hhmmss = pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
    var sameDay =
      d.getFullYear() === now.getFullYear() &&
      d.getMonth() === now.getMonth() &&
      d.getDate() === now.getDate();
    if (sameDay) return 'today ' + hhmmss;
    var months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
    var datePart = months[d.getMonth()] + ' ' + d.getDate();
    if (d.getFullYear() !== now.getFullYear()) datePart += ' ' + d.getFullYear();
    return datePart + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  }

  function fmtSize(size) {
    var n = Number(size);
    if (isNaN(n) || n < 0) return '';
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB';
    return (n / (1024 * 1024)).toFixed(1) + ' MB';
  }

  function toast(msg, kind) {
    var root = document.getElementById('toast-root');
    if (!root) return null;
    var el = document.createElement('div');
    el.className = 'toast' + (kind ? ' ' + kind : '');
    el.setAttribute('role', kind === 'error' ? 'alert' : 'status');
    el.textContent = String(msg);
    root.appendChild(el);
    var ttl = kind === 'error' ? 4500 : 2600;
    var timer = setTimeout(function () {
      if (el.parentNode) el.parentNode.removeChild(el);
    }, ttl);
    el.addEventListener('click', function () {
      clearTimeout(timer);
      if (el.parentNode) el.parentNode.removeChild(el);
    });
    return el;
  }

  function modalEl() {
    return document.querySelector('[' + MODAL_ATTR + ']');
  }

  function setButtonBusy(busy) {
    var btn = document.getElementById('btn-snapshot');
    if (!btn) return;
    btn.disabled = !!busy;
    if (busy) {
      btn.setAttribute('data-sbx-busy', '1');
    } else if (btn.getAttribute('data-sbx-busy') === '1') {
      btn.removeAttribute('data-sbx-busy');
    }
  }

  /* ---------- modal ---------- */

  function open() {
    var existing = modalEl();
    if (existing) {
      render(state().snapshots || []);
      refresh();
      return;
    }

    var root = document.getElementById('modal-root');
    if (!root) {
      root = document.createElement('div');
      root.id = 'modal-root';
      document.body.appendChild(root);
    }

    var backdrop = document.createElement('div');
    backdrop.className = 'modal modal-backdrop fade-in';
    backdrop.setAttribute(MODAL_ATTR, '1');
    backdrop.innerHTML =
      '<div class="modal-card snapshot-modal" role="dialog" aria-modal="true" aria-labelledby="sbx-snapshots-title">' +
        '<div class="modal-head">' +
          '<span class="modal-title" id="sbx-snapshots-title">Snapshots</span>' +
          '<button type="button" class="icon-btn snapshot-x" aria-label="Close" title="Close">&times;</button>' +
        '</div>' +
        '<div class="modal-body">' +
          '<ul class="snapshot-list" role="list"></ul>' +
        '</div>' +
        '<div class="modal-actions">' +
          '<button type="button" class="btn primary snapshot-new">New snapshot</button>' +
          '<button type="button" class="btn snapshot-close">Close</button>' +
        '</div>' +
      '</div>';

    root.appendChild(backdrop);

    // click on the backdrop itself (outside the card) closes
    backdrop.addEventListener('click', function (ev) {
      if (ev.target === backdrop) close();
    });
    backdrop.querySelector('.snapshot-x').addEventListener('click', close);
    backdrop.querySelector('.snapshot-close').addEventListener('click', close);

    var newBtn = backdrop.querySelector('.snapshot-new');
    newBtn.addEventListener('click', function () {
      create();
    });
    if (state().readOnly) {
      newBtn.disabled = true;
      newBtn.title = 'Read-only session';
    }

    _escHandler = function (ev) {
      if (ev.key === 'Escape' || ev.key === 'Esc' || ev.keyCode === 27) close();
    };
    document.addEventListener('keydown', _escHandler);

    try {
      if (newBtn && newBtn.focus) newBtn.focus();
    } catch (e) {
      /* ignore */
    }

    // paint what we already have, then refresh from the API
    render(state().snapshots || []);
    refresh();
  }

  function close() {
    var nodes = document.querySelectorAll('[' + MODAL_ATTR + ']');
    for (var i = 0; i < nodes.length; i++) {
      if (nodes[i].parentNode) nodes[i].parentNode.removeChild(nodes[i]);
    }
    if (_escHandler) {
      document.removeEventListener('keydown', _escHandler);
      _escHandler = null;
    }
  }

  /* ---------- list rendering ---------- */

  function renderItem(snap) {
    var hash = (snap && (snap.hash || snap['snapshot/hash'] || snap.id)) || '';
    var at = snap ? (snap.at != null ? snap.at : snap.time) : null;
    var size = snap ? (snap.size != null ? snap.size : snap['snapshot/size']) : null;

    var li = document.createElement('li');
    li.className = 'snapshot-item';
    li.setAttribute('data-hash', String(hash));

    var main = document.createElement('div');
    main.className = 'snapshot-main';

    var code = document.createElement('code');
    code.className = 'snapshot-hash';
    code.textContent = shortHash(hash);
    code.title = String(hash);
    main.appendChild(code);

    var meta = document.createElement('span');
    meta.className = 'snapshot-meta muted';
    var bits = [];
    var t = fmtTime(at);
    if (t) bits.push(t);
    var sz = fmtSize(size);
    if (sz) bits.push(sz);
    meta.textContent = bits.join(' \u00b7 ');
    main.appendChild(meta);

    li.appendChild(main);

    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'btn small snapshot-restore';
    btn.textContent = 'Restore';
    if (!hash) {
      btn.disabled = true;
      btn.title = 'Missing hash';
    } else if (state().readOnly) {
      btn.disabled = true;
      btn.title = 'Read-only session';
    }
    btn.addEventListener('click', function () {
      restore(hash, btn);
    });
    li.appendChild(btn);

    return li;
  }

  function render(list) {
    var arr = [];
    if (Array.isArray(list)) arr = list;
    else if (list && Array.isArray(list.snapshots)) arr = list.snapshots;
    else arr = state().snapshots || [];

    var ul = document.querySelector('[' + MODAL_ATTR + '] .snapshot-list');
    if (!ul) return;
    while (ul.firstChild) ul.removeChild(ul.firstChild);

    if (!arr.length) {
      var empty = document.createElement('li');
      empty.className = 'snapshot-empty muted';
      empty.textContent = 'No snapshots yet. Click \u201cNew snapshot\u201d to save one.';
      ul.appendChild(empty);
      return;
    }

    // newest first (server order is preserved for equal/unknown timestamps)
    var items = arr.slice().sort(function (a, b) {
      var ta = timeValue(a && (a.at != null ? a.at : a.time));
      var tb = timeValue(b && (b.at != null ? b.at : b.time));
      return tb - ta;
    });
    for (var i = 0; i < items.length; i++) {
      ul.appendChild(renderItem(items[i]));
    }
  }

  /* ---------- API-driven actions ---------- */

  function refresh() {
    var a = api();
    if (!a || typeof a.listSnapshots !== 'function') {
      return Promise.resolve(state().snapshots || []);
    }
    var p;
    try {
      p = a.listSnapshots();
    } catch (e) {
      p = Promise.reject(e);
    }
    return Promise.resolve(p)
      .then(function (res) {
        var list = [];
        if (res && Array.isArray(res.snapshots)) list = res.snapshots;
        else if (Array.isArray(res)) list = res;
        setState({ snapshots: list });
        render(list);
        return list;
      })
      .catch(function (err) {
        toast('Could not load snapshots: ' + errMsg(err), 'error');
        return state().snapshots || [];
      });
  }

  function create() {
    if (_busy) return Promise.resolve(null);
    var a = api();
    if (!a || typeof a.snapshot !== 'function') {
      toast('Snapshot failed: API not ready', 'error');
      return Promise.resolve(null);
    }
    if (!state().sessionId) {
      toast('Snapshot failed: no session', 'error');
      return Promise.resolve(null);
    }

    _busy = true;
    setButtonBusy(true);

    var p;
    try {
      p = a.snapshot();
    } catch (e) {
      p = Promise.reject(e);
    }

    return Promise.resolve(p)
      .then(function (res) {
        var hash = res && (res.hash || res['snapshot/hash'] || res.id);
        toast(hash ? 'Snapshot saved \u00b7 ' + shortHash(hash) : 'Snapshot saved', 'ok');
        // open() paints store.snapshots immediately and refreshes from api.listSnapshots
        open();
        return res;
      })
      .catch(function (err) {
        toast('Snapshot failed: ' + errMsg(err), 'error');
        return null;
      })
      .then(function (v) {
        _busy = false;
        setButtonBusy(false);
        return v;
      });
  }

  function reloadSession() {
    var a = api();
    if (!a || typeof a.getSession !== 'function') return Promise.resolve();
    return Promise.resolve(a.getSession()).then(function (res) {
      if (!res) return;
      var session = res.session || {};
      var sources = res.sources || {};
      var files = {};
      var order = [];

      var declared = Array.isArray(session.files) ? session.files : [];
      for (var i = 0; i < declared.length; i++) {
        var p = declared[i];
        if (typeof p === 'string' && order.indexOf(p) === -1) order.push(p);
      }
      Object.keys(sources).forEach(function (path) {
        files[path] = sources[path];
        if (order.indexOf(path) === -1) order.push(path);
      });
      order.forEach(function (path) {
        if (!(path in files)) files[path] = '';
      });

      var cur = state();
      var active = cur.activeFile;
      if (!active || !(active in files)) active = order[0] || null;

      setState({
        files: files,
        fileOrder: order,
        activeFile: active,
        dirty: {},
        functions: Array.isArray(session.functions) ? session.functions : cur.functions || []
      });

      // keep the editor in sync with the reloaded active file
      if (active && SBX.editor && typeof SBX.editor.setValue === 'function') {
        try {
          SBX.editor.setValue(files[active] || '');
        } catch (e) {
          /* ignore */
        }
      }
    });
  }

  function restore(hash, btn) {
    var a = api();
    if (!a || typeof a.restore !== 'function') {
      toast('Restore failed: API not ready', 'error');
      return Promise.resolve();
    }
    if (!hash) {
      toast('Restore failed: missing hash', 'error');
      return Promise.resolve();
    }
    if (_restoring) return Promise.resolve();

    _restoring = true;
    if (btn) {
      btn.disabled = true;
      btn.textContent = 'Restoring\u2026';
    }

    var p;
    try {
      p = a.restore(hash);
    } catch (e) {
      p = Promise.reject(e);
    }

    return Promise.resolve(p)
      .then(function () {
        toast('Restored \u00b7 ' + shortHash(hash), 'ok');
        return reloadSession();
      })
      .then(function () {
        close();
        refresh(); // keep store.snapshots fresh after the restore
      })
      .catch(function (err) {
        toast('Restore failed: ' + errMsg(err), 'error');
        if (btn) {
          btn.disabled = false;
          btn.textContent = 'Restore';
        }
      })
      .then(function () {
        _restoring = false;
      });
  }

  /* ---------- init ---------- */

  function init() {
    if (_wired) return;
    _wired = true;

    // Delegated so it works no matter when #btn-snapshot is in the DOM.
    document.addEventListener('click', function (ev) {
      var el = ev.target;
      while (el && el.nodeType === 1) {
        if (el.id === 'btn-snapshot') {
          ev.preventDefault();
          create();
          return;
        }
        el = el.parentElement;
      }
    });
  }

  SBX.snapshots = {
    init: init,
    open: open,
    close: close,
    create: create,
    render: render
  };
})(window);
