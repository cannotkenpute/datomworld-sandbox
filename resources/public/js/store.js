/* dao.sandbox web IDE — SBX.store
 *
 * Classic script (no modules, no imports). Creates window.SBX if absent.
 * Owns the single client-side state object plus a tiny pub/sub:
 *
 *   SBX.store.state   live state object
 *   SBX.store.get()   -> state
 *   SBX.store.set(patch)  shallow merge into state, then notifies listeners
 *   SBX.store.on(fn)  subscribe; fn(state, patch) called after every set(); returns unsubscribe fn
 */
(function (global) {
  'use strict';

  var SBX = global.SBX = global.SBX || {};

  // Contract state schema (docs/WEB.md §4).
  var state = {
    sessionId: null,
    token: null,
    sessionName: '',
    files: {},
    fileOrder: [],
    activeFile: null,
    dirty: {},
    output: [],
    status: 'idle',
    lease: { state: null, remainingMs: 0 },
    sandbox: { mode: '', memoryMb: 0, timeoutMs: 0 },
    snapshots: [],
    functions: [],
    readOnly: false,
    loaded: false
  };

  var listeners = [];

  function get() {
    return state;
  }

  function notify(patch) {
    var snapshot = listeners.slice();
    for (var i = 0; i < snapshot.length; i++) {
      try {
        snapshot[i](state, patch);
      } catch (err) {
        // A broken listener must never break the setter or the other listeners.
        if (global.console && global.console.error) {
          global.console.error('[SBX.store] listener error:', err);
        }
      }
    }
  }

  function set(patch) {
    if (patch && typeof patch === 'object') {
      for (var key in patch) {
        if (Object.prototype.hasOwnProperty.call(patch, key)) {
          state[key] = patch[key];
        }
      }
    }
    notify(patch);
    return state;
  }

  function on(fn) {
    if (typeof fn !== 'function') {
      return function () {};
    }
    listeners.push(fn);
    var active = true;
    return function unsubscribe() {
      if (!active) { return; }
      active = false;
      var i = listeners.indexOf(fn);
      if (i !== -1) { listeners.splice(i, 1); }
    };
  }

  SBX.store = {
    state: state,
    get: get,
    set: set,
    on: on
  };
})(window);
