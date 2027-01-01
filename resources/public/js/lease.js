/* lease.js — lease polling, lease/sandbox badges, renew button (SBX.lease).
 *
 * Classic script (no modules, no imports, no CDN). Attaches to window.SBX.
 *
 *   SBX.lease = { init(), poll(), refresh() };
 *
 * Contract (docs/WEB.md §4):
 *   - poll() calls SBX.api.lease() every 2000 ms, only while a session exists
 *     (SBX.store.state.sessionId). Chained setTimeout (never setInterval).
 *   - #lease-badge  -> "lease 59s" (granted + remaining seconds) | "reclaimed"
 *                      | "lease released" | "lease —"
 *   - #sandbox-badge -> "process · 192 MB · 3s" from store.sandbox
 *                      (mode, memoryMb, timeoutMs)
 *   - #btn-renew -> SBX.api.renew()
 *   - state "reclaimed": red badge, one toast, store.status -> 'error',
 *     #btn-run and #btn-snapshot disabled (and clicks blocked).
 *   - Errors from lease()/renew() are swallowed quietly; the next poll retries.
 *   - Polling stops on pagehide (resumes on pageshow, e.g. bfcache restore).
 */
(function (global) {
  'use strict';

  var SBX = global.SBX = global.SBX || {};

  var POLL_MS = 2000;
  var TOAST_MS = 4000;
  var RECLAIM_COLOR = '#c62828';
  var RECLAIM_MSG = 'Sandbox lease reclaimed. Run and Snapshot are disabled.';

  var timer = null;
  var inFlight = false;
  var stopped = false;
  var wired = false;
  var renewBound = false;
  var renewBusy = false;
  var lastState = null;        // last lease state we applied side effects for
  var disabledByLease = {};    // button ids disabled because of reclaim

  // ---- small helpers ------------------------------------------------------

  function el(id) {
    var d = global.document;
    return d ? d.getElementById(id) : null;
  }

  function state() {
    if (SBX.store && typeof SBX.store.get === 'function') {
      return SBX.store.get() || {};
    }
    if (SBX.store && SBX.store.state) { return SBX.store.state; }
    return {};
  }

  function setStore(patch) {
    if (SBX.store && typeof SBX.store.set === 'function') {
      SBX.store.set(patch);
      return true;
    }
    return false;
  }

  function api() {
    return SBX.api || null;
  }

  function fmtSeconds(ms) {
    var s = ms / 1000;
    if (Math.floor(s) === s) { return s + 's'; }
    return (Math.round(s * 10) / 10) + 's';
  }

  // Accepts {state, remainingMs, unlimited} or {lease:{...}}.
  function normalizeLease(res) {
    if (!res || typeof res !== 'object') { return null; }
    var raw = (res.lease && typeof res.lease === 'object') ? res.lease : res;
    var st = raw.state;
    var remaining = raw.remainingMs;
    return {
      state: (st === undefined || st === null || st === '') ? null : String(st),
      remainingMs: (typeof remaining === 'number' && isFinite(remaining) && remaining > 0) ? remaining : 0,
      windowMs: (typeof raw.windowMs === 'number' && isFinite(raw.windowMs) && raw.windowMs > 0) ? raw.windowMs : 0,
      unlimited: raw.unlimited === true
    };
  }

  // ---- badges -------------------------------------------------------------

  function renderLeaseBadge(lease) {
    var badge = el('lease-badge');
    if (!badge) { return; }

    var st = (lease && lease.state) ? lease.state : '';
    var remaining = (lease && typeof lease.remainingMs === 'number') ? lease.remainingMs : 0;
    var text;

    if (st === 'reclaimed') {
      text = 'reclaimed';
      if (badge.classList) {
        badge.classList.add('reclaimed');
        badge.classList.add('error');
      }
      badge.style.backgroundColor = RECLAIM_COLOR;
      badge.style.color = '#ffffff';
      badge.style.borderColor = RECLAIM_COLOR;
      badge.title = 'Lease reclaimed — the sandbox was closed.';
    } else {
      if (badge.classList) {
        badge.classList.remove('reclaimed');
        badge.classList.remove('error');
      }
      badge.style.backgroundColor = '';
      badge.style.color = '';
      badge.style.borderColor = '';
      if (st === 'granted') {
        if (lease && lease.unlimited) {
          text = 'lease ∞';
          badge.title = 'Master key — unlimited tenure';
        } else {
          var secs = Math.max(0, Math.ceil(remaining / 1000));
          text = 'lease ' + secs + 's';
          badge.title = 'Lease active — ' + secs + 's remaining';
        }
      } else if (st === 'released') {
        text = 'lease released';
        badge.title = 'Lease released';
      } else {
        text = 'lease —';
        badge.title = 'Lease status unknown';
      }
    }

    if (badge.textContent !== text) { badge.textContent = text; }
    if (badge.setAttribute) { badge.setAttribute('data-state', st); }
  }

  function renderSandbox() {
    var badge = el('sandbox-badge');
    if (!badge) { return; }

    var sb = state().sandbox || {};
    var parts = [];
    var mode = sb.mode;

    if (mode !== undefined && mode !== null && String(mode) !== '') {
      parts.push(String(mode).replace(/^:/, ''));
    }
    if (typeof sb.memoryMb === 'number' && sb.memoryMb > 0) {
      parts.push(sb.memoryMb + ' MB');
    }
    if (typeof sb.timeoutMs === 'number' && sb.timeoutMs > 0) {
      parts.push(fmtSeconds(sb.timeoutMs));
    }
    if (parts.length === 0) { parts.push('sandbox'); }

    badge.title = parts.join(' · ');
    if (sb.pythonActive) parts = ['CPython', sb.cpuCores + ' CPU', sb.storageMb + ' MiB disk'];
    var text = parts.join(' · ');
    if (badge.textContent !== text) { badge.textContent = text; }
    if (badge.setAttribute) {
      badge.setAttribute('data-mode', mode === undefined || mode === null ? '' : String(mode));
    }
  }

  // ---- toast --------------------------------------------------------------

  function toast(message) {
    var d = global.document;
    if (!d) { return; }
    var root = d.getElementById('toast-root') || d.body;
    if (!root) { return; }
    if (root.querySelector && root.querySelector('.toast.lease-toast')) {
      return; // never stack duplicates
    }
    var node = d.createElement('div');
    node.className = 'toast lease-toast';
    if (node.setAttribute) { node.setAttribute('role', 'alert'); }
    node.textContent = message;
    root.appendChild(node);
    global.setTimeout(function () {
      if (node.parentNode) { node.parentNode.removeChild(node); }
    }, TOAST_MS);
  }

  // ---- reclaim side effects ----------------------------------------------

  function disableControls() {
    var ids = ['btn-run', 'btn-snapshot'];
    for (var i = 0; i < ids.length; i++) {
      var b = el(ids[i]);
      if (!b) { continue; }
      if (!b.disabled) {
        b.disabled = true;
        disabledByLease[ids[i]] = true;
      }
      if (b.setAttribute) { b.setAttribute('aria-disabled', 'true'); }
      b.title = 'Lease reclaimed — create a new session to run code.';
    }
  }

  function reenableControls() {
    var readOnly = state().readOnly === true;
    for (var id in disabledByLease) {
      if (!Object.prototype.hasOwnProperty.call(disabledByLease, id)) { continue; }
      var b = el(id);
      if (b) {
        b.disabled = readOnly;
        if (b.removeAttribute) { b.removeAttribute('aria-disabled'); }
        b.title = '';
      }
      delete disabledByLease[id];
    }
  }

  // Idempotent: safe to call from both the poller and the store listener.
  function applyLeaseEffects(leaseState) {
    var st = leaseState ? String(leaseState) : '';
    var was = lastState;
    lastState = st || null; // set before side effects (store.set re-enters)

    if (st === 'reclaimed') {
      disableControls();
      if (state().status !== 'error') {
        setStore({ status: 'error' });
      }
      if (was !== 'reclaimed') { toast(RECLAIM_MSG); }
    } else if (st === 'granted') {
      reenableControls();
    }
  }

  function pushLeaseToStore(lease) {
    var cur = state().lease || {};
    if (cur.state === lease.state && cur.remainingMs === lease.remainingMs
        && !!cur.unlimited === !!lease.unlimited) {
      return;
    }
    setStore({ lease: { state: lease.state, remainingMs: lease.remainingMs, unlimited: !!lease.unlimited } });
  }

  function applyLease(res) {
    var lease = normalizeLease(res);
    if (!lease) { return; }
    // Store first so listeners (and our own onStoreChange) see fresh data;
    // if there is no store, render/effects run directly below.
    pushLeaseToStore(lease);
    renderLeaseBadge(lease);
    applyLeaseEffects(lease.state);
  }

  // ---- store subscription -------------------------------------------------

  function onStoreChange() {
    renderSandbox();
    var s = state();
    var lease = normalizeLease(s.lease);
    renderLeaseBadge(lease);
    if (lease && lease.state && lease.state !== lastState) {
      applyLeaseEffects(lease.state);
    }
  }

  // ---- polling ------------------------------------------------------------

  function scheduleNext() {
    if (timer) {
      global.clearTimeout(timer);
      timer = null;
    }
    if (stopped) { return; }
    timer = global.setTimeout(function () {
      timer = null;
      poll();
    }, POLL_MS);
  }

  function poll() {
    if (stopped) { return Promise.resolve(null); }
    if (inFlight) { return Promise.resolve(null); }
    if (timer) {
      global.clearTimeout(timer);
      timer = null;
    }

    var a = api();
    var sid = state().sessionId;
    if (!sid || !a || typeof a.lease !== 'function') {
      // No session yet: no network call, just check again later.
      scheduleNext();
      return Promise.resolve(null);
    }

    inFlight = true;
    var req;
    try {
      req = a.lease();
    } catch (err) {
      inFlight = false;
      scheduleNext();
      return Promise.resolve(null);
    }

    return Promise.resolve(req).then(function (res) {
      applyLease(res);
      // Auto-renew while connected: a granted lease that is past half its
      // window is extended quietly. If the node is unreachable the renew
      // fails silently and the lease lapses — silence = expiry.
      var lease = normalizeLease(res);
      if (lease && lease.state === 'granted' && lease.remainingMs > 0
          && lease.remainingMs < (lease.windowMs ? lease.windowMs / 2 : 300000)) {
        autoRenew();
      }
      return res;
    }, function () {
      // Quiet failure: keep the last known badge and retry next tick.
      return null;
    }).then(function (out) {
      inFlight = false;
      scheduleNext();
      return out;
    });
  }

  function refresh() {
    if (timer) {
      global.clearTimeout(timer);
      timer = null;
    }
    return poll();
  }

  function stop() {
    stopped = true;
    if (timer) {
      global.clearTimeout(timer);
      timer = null;
    }
  }

  // ---- renew button -------------------------------------------------------

  function onRenew() {
    if (renewBusy) { return; }
    var a = api();
    if (!state().sessionId || !a || typeof a.renew !== 'function') { return; }

    renewBusy = true;
    var btn = el('btn-renew');
    var wasDisabled = !!(btn && btn.disabled);
    if (btn) { btn.disabled = true; }

    var req;
    try {
      req = a.renew();
    } catch (err) {
      req = Promise.reject(err);
    }

    Promise.resolve(req).then(function (res) {
      var lease = normalizeLease(res);
      if (lease && lease.state) {
        renderLeaseBadge(lease);
        applyLeaseEffects(lease.state);
        pushLeaseToStore(lease);
      } else {
        refresh(); // unexpected payload: reconcile via a fresh poll
      }
    }, function () {
      // Quiet failure: next poll reconciles the badge.
    }).then(function () {
      renewBusy = false;
      if (btn) { btn.disabled = wasDisabled; }
    });
  }

  function bindRenew() {
    if (renewBound) { return true; }
    var btn = el('btn-renew');
    if (!btn) { return false; }
    btn.addEventListener('click', function (ev) {
      if (ev && typeof ev.preventDefault === 'function') { ev.preventDefault(); }
      onRenew();
    });
    renewBound = true;
    return true;
  }

  // ---- init / globals -----------------------------------------------------

  function init() {
    stopped = false;

    if (!wired) {
      wired = true;

      if (!bindRenew() && global.document && global.document.addEventListener) {
        global.document.addEventListener('DOMContentLoaded', function () { bindRenew(); });
      }

      if (SBX.store && typeof SBX.store.on === 'function') {
        SBX.store.on(function () { onStoreChange(); });
      }

      // Last line of defence: even if another module re-enables the button
      // (e.g. runner restoring a busy button), block Run/Snapshot while
      // reclaimed. Capture phase on document runs before target handlers.
      if (global.document && global.document.addEventListener) {
        global.document.addEventListener('click', function (ev) {
          if (lastState !== 'reclaimed') { return; }
          var t = ev && ev.target;
          var hit = null;
          if (t && typeof t.closest === 'function') {
            hit = t.closest('#btn-run, #btn-snapshot');
          } else if (t && (t.id === 'btn-run' || t.id === 'btn-snapshot')) {
            hit = t;
          }
          if (hit) {
            if (typeof ev.preventDefault === 'function') { ev.preventDefault(); }
            if (typeof ev.stopImmediatePropagation === 'function') { ev.stopImmediatePropagation(); }
            if (typeof ev.stopPropagation === 'function') { ev.stopPropagation(); }
          }
        }, true);
      }

      if (global.addEventListener) {
        global.addEventListener('pagehide', stop);
        global.addEventListener('pageshow', function () {
          if (stopped) {
            stopped = false;
            poll();
          }
        });
      }
    }

    onStoreChange(); // paint from whatever the store already knows
    return poll();   // then fetch immediately
  }

  // Silent renew: no button state, no toast. Used by the poll-driven
  // auto-renew and by activity (save) hooks. A failure is ignored — the
  // lease then lapses by silence as designed.
  function autoRenew() {
    if (renewBusy) { return Promise.resolve(null); }
    var a = api();
    if (!state().sessionId || !a || typeof a.renew !== 'function') { return Promise.resolve(null); }
    renewBusy = true;
    var req;
    try { req = a.renew(); } catch (err) { renewBusy = false; return Promise.resolve(null); }
    return Promise.resolve(req).then(function (res) {
      var lease = normalizeLease(res);
      if (lease && lease.state) {
        renderLeaseBadge(lease);
        applyLeaseEffects(lease.state);
        pushLeaseToStore(lease);
      }
      return res;
    }, function () { return null; }).then(function (out) {
      renewBusy = false;
      return out;
    });
  }

  SBX.lease = {
    init: init,
    poll: poll,
    refresh: refresh,
    autoRenew: autoRenew
  };
})(window);
