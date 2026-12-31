/* resources/public/js/providers.js — SBX.providers
 *
 * Classic script (no modules, no imports, no CDN). Renders the resource
 * providers the node knows about: each provider's identity, its live
 * "available compute" (cores / RAM / free disk / load / uptime), and the
 * contracts it currently offers.
 *
 *   SBX.providers = { init(), open(), close(), render(data), refresh() }
 *
 * - open() mounts a modal into #modal-root (.modal-backdrop / .modal-card),
 *   paints a loading line, then calls SBX.api.listProviders().
 * - While open the modal polls every POLL_MS via a setTimeout chain so
 *   capacity stays live; close() clears the timer and the Escape handler.
 * - Every string that reaches innerHTML goes through esc().
 */
(function (global) {
  'use strict';

  var SBX = (global.SBX = global.SBX || {});

  var MODAL_ATTR = 'data-sbx-providers';
  var TITLE_ID = 'sbx-providers-title';
  var POLL_MS = 5000;

  var _wired = false;
  var _pollTimer = null;
  var _escHandler = null;
  var _seq = 0;          // guards against late responses from a closed/old modal
  var _loading = false;  // a request is in flight

  /* ---------- tiny helpers ---------- */

  function api() {
    return SBX.api || null;
  }

  function esc(v) {
    if (v === undefined || v === null) return '';
    return String(v)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function errMsg(err) {
    if (!err) return 'unknown error';
    if (typeof err === 'string') return err;
    return String(err.message || err.error || err);
  }

  function num(v) {
    if (v === undefined || v === null || v === '') return null;
    var n = Number(v);
    return isNaN(n) ? null : n;
  }

  function isNum(v) {
    return num(v) !== null;
  }

  function pad2(n) {
    return (n < 10 ? '0' : '') + n;
  }

  /* Epoch-ms (or ISO string) -> "YYYY-MM-DD HH:MM UTC" */
  function fmtUtc(at) {
    if (at === undefined || at === null || at === '') return '';
    var ms = (typeof at === 'number') ? at : Number(at);
    if (isNaN(ms) || !isFinite(ms)) {
      var parsed = Date.parse(String(at));
      if (isNaN(parsed)) return String(at);
      ms = parsed;
    }
    var d = new Date(ms);
    if (isNaN(d.getTime())) return String(at);
    return d.getUTCFullYear() + '-' + pad2(d.getUTCMonth() + 1) + '-' + pad2(d.getUTCDate()) +
      ' ' + pad2(d.getUTCHours()) + ':' + pad2(d.getUTCMinutes()) + ' UTC';
  }

  /* Seconds -> "3d 4h", "2h 15m", "45m 10s", "12s" */
  function fmtUptime(seconds) {
    var s = num(seconds);
    if (s === null || s < 0) return '';
    s = Math.floor(s);
    var d = Math.floor(s / 86400);
    var h = Math.floor((s % 86400) / 3600);
    var m = Math.floor((s % 3600) / 60);
    var sec = s % 60;
    if (d > 0) return d + 'd ' + h + 'h';
    if (h > 0) return h + 'h ' + m + 'm';
    if (m > 0) return m + 'm ' + sec + 's';
    return sec + 's';
  }

  function fmtNum(v, digits) {
    var n = num(v);
    if (n === null) return '';
    if (digits === undefined) return String(n);
    return n.toFixed(digits);
  }

  function fmtMb(v) {
    var n = num(v);
    if (n === null) return '';
    return String(Math.round(n));
  }

  function firstValue(obj, keys) {
    if (!obj) return null;
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      if (obj[k] !== undefined && obj[k] !== null && obj[k] !== '') return obj[k];
    }
    return null;
  }

  /* The list of providers out of whatever shape /api/providers returned. */
  function providerList(data) {
    if (Array.isArray(data)) return data;
    if (!data || typeof data !== 'object') return [];
    var keys = ['providers', 'nodes', 'items', 'results'];
    for (var i = 0; i < keys.length; i++) {
      if (Array.isArray(data[keys[i]])) return data[keys[i]];
    }
    return [];
  }

  function capacitiesOf(p) {
    var c = p && (p.capacity || p.compute || p.available || p.resources || p.availableCompute);
    return (c && typeof c === 'object') ? c : {};
  }

  /* ---------- rendering ---------- */

  function modalEl() {
    return document.querySelector('[' + MODAL_ATTR + ']');
  }

  function bodyEl() {
    return document.querySelector('[' + MODAL_ATTR + '] .modal-body');
  }

  function paint(html) {
    var body = bodyEl();
    if (!body) return;
    body.innerHTML = html;
  }

  function paintMessage(text, cls) {
    paint('<div class="provider-message ' + (cls || 'muted') + '">' + esc(text) + '</div>');
  }

  function capacityCells(cap) {
    var cores = firstValue(cap, ['cores', 'cpuCores', 'cpu_cores', 'cpus']);
    var ram = firstValue(cap, ['ramMb', 'ram_mb', 'freeRamMb', 'memoryMb', 'memory_mb', 'ram']);
    var disk = firstValue(cap, ['freeDiskMb', 'free_disk_mb', 'diskFreeMb', 'diskFree', 'freeDisk', 'diskMb', 'disk']);
    var load = firstValue(cap, ['loadAverage', 'load_average', 'load', 'load1', 'loadAvg', 'load_avg']);
    var uptime = firstValue(cap, ['uptimeSeconds', 'uptime_seconds', 'uptimeSecs', 'uptimeMs', 'uptime', 'uptimeSec', 'uptime_sec']);

    // A provider may report a scalar load or a [1m,5m,15m] triple.
    var loadText = '';
    if (Array.isArray(load)) {
      loadText = load.map(function (v) { return fmtNum(v, 2); }).join(' / ');
    } else if (isNum(load)) {
      loadText = fmtNum(load, 2);
    }

    var uptimeText = '';
    if (isNum(uptime)) {
      // ms-shaped numbers only make sense above a day in seconds; treat a
      // large value as milliseconds.
      var u = num(uptime);
      uptimeText = fmtUptime(u > 86400 * 365 ? u / 1000 : u);
    } else if (uptime) {
      uptimeText = String(uptime);
    }

    var coresText = isNum(cores)
      ? (num(cores) === Math.floor(num(cores)) ? String(num(cores)) : fmtNum(cores, 2))
      : '';

    var cells = [
      ['Cores', coresText],
      ['RAM (MB)', fmtMb(ram)],
      ['Free disk (MB)', fmtMb(disk)],
      ['Load average', loadText],
      ['Uptime', uptimeText]
    ];

    var out = '';
    for (var i = 0; i < cells.length; i++) {
      out += '<div class="provider-cap">' +
        '<span class="provider-cap-label">' + esc(cells[i][0]) + '</span>' +
        '<span class="provider-cap-value">' + (cells[i][1] ? esc(cells[i][1]) : '<span class="muted">\u2014</span>') + '</span>' +
        '</div>';
    }
    return out;
  }

  function resourcesLine(c) {
    var bits = [];
    if (isNum(c.cpuCores)) bits.push(fmtNum(c.cpuCores, 0) + ' core' + (num(c.cpuCores) === 1 ? '' : 's'));
    if (isNum(c.memoryMb)) bits.push(fmtMb(c.memoryMb) + ' MB RAM');
    if (isNum(c.storageMb)) bits.push(fmtMb(c.storageMb) + ' MB disk');
    if (isNum(c.timeoutMs)) bits.push(fmtNum(c.timeoutMs, 0) + ' ms turn');
    return bits.join(' \u00b7 ');
  }

  function contractRow(c) {
    var name = (c && (c.name || c.id)) || 'contract';
    var address = (c && c.address) || '';
    var res = resourcesLine(c || {});
    var exp = c ? fmtUtc(c.expiresAt) : '';
    return '<li class="provider-contract">' +
      '<span class="provider-contract-name">' + esc(name) + '</span>' +
      (address ? '<code class="provider-contract-address">' + esc(address) + '</code>' : '') +
      '<span class="provider-contract-resources muted">' + esc(res) + '</span>' +
      (exp ? '<span class="provider-contract-expiry muted">expires ' + esc(exp) + '</span>' : '') +
      '</li>';
  }

  function providerCard(p) {
    var label = firstValue(p, ['label', 'name', 'title', 'id']) || 'provider';
    var nodeId = firstValue(p, ['node_id', 'nodeId', 'node', 'id']) || '';
    var host = firstValue(p, ['host', 'hostname', 'host_name', 'address', 'url', 'endpoint']) || '';
    var version = firstValue(p, ['version', 'nodeVersion', 'node_version', 'build']) || '';
    var cap = capacitiesOf(p);
    var contracts = Array.isArray(p && p.contracts) ? p.contracts : [];

    var meta = [];
    if (nodeId) meta.push('<span class="provider-meta"><span class="provider-meta-label">node</span> <code class="mono">' + esc(nodeId) + '</code></span>');
    if (host) meta.push('<span class="provider-meta"><span class="provider-meta-label">host</span> <span class="provider-meta-value">' + esc(host) + '</span></span>');
    if (version) meta.push('<span class="provider-meta"><span class="provider-meta-label">version</span> <span class="provider-meta-value">' + esc(version) + '</span></span>');

    var contractsHtml = contracts.length
      ? '<ul class="provider-contracts" role="list">' + contracts.map(contractRow).join('') + '</ul>'
      : '<div class="provider-contracts-empty muted">No contracts offered.</div>';

    return '<section class="provider-card">' +
      '<div class="provider-head">' +
        '<span class="provider-label">' + esc(label) + '</span>' +
        '<span class="provider-meta">' + meta.join('') + '</span>' +
      '</div>' +
      '<div class="provider-capacity" role="group" aria-label="Available compute">' + capacityCells(cap) + '</div>' +
      contractsHtml +
    '</section>';
  }

  function render(data) {
    if (!modalEl()) return;
    var list = providerList(data);
    if (!list.length) {
      paintMessage('No resource providers are configured.', 'muted');
      return;
    }
    paint(list.map(providerCard).join(''));
  }

  /* ---------- polling / fetching ---------- */

  function clearPoll() {
    if (_pollTimer !== null) {
      clearTimeout(_pollTimer);
      _pollTimer = null;
    }
  }

  function schedulePoll() {
    clearPoll();
    if (!modalEl()) return;
    var seq = _seq;
    _pollTimer = setTimeout(function () {
      _pollTimer = null;
      if (!modalEl() || seq !== _seq) return;
      refresh().then(function () {
        if (seq === _seq && modalEl()) schedulePoll();
      });
    }, POLL_MS);
  }

  function refresh() {
    var a = api();
    if (!a || typeof a.listProviders !== 'function') {
      paintMessage('Providers are unavailable: API not ready.', 'error');
      return Promise.resolve(null);
    }

    var seq = _seq;
    _loading = true;

    var p;
    try {
      p = a.listProviders();
    } catch (e) {
      p = Promise.reject(e);
    }

    return Promise.resolve(p)
      .then(function (data) {
        if (seq !== _seq || !modalEl()) return null; // modal closed or re-opened
        _loading = false;
        render(data);
        return data;
      })
      .catch(function (err) {
        if (seq !== _seq || !modalEl()) return null;
        _loading = false;
        // Keep the last good paint if we already have one; otherwise show the error.
        var body = bodyEl();
        var hasCards = body && body.querySelector('.provider-card');
        if (!hasCards) {
          paintMessage('Could not load providers: ' + errMsg(err), 'error');
        }
        return null;
      });
  }

  /* ---------- modal ---------- */

  function open() {
    var existing = modalEl();
    if (existing) {
      refresh();
      return;
    }

    var root = document.getElementById('modal-root');
    if (!root) {
      root = document.createElement('div');
      root.id = 'modal-root';
      document.body.appendChild(root);
    }

    _seq += 1;
    _loading = false;

    var backdrop = document.createElement('div');
    backdrop.className = 'modal modal-backdrop fade-in';
    backdrop.setAttribute(MODAL_ATTR, '1');
    backdrop.innerHTML =
      '<div class="modal-card provider-modal" role="dialog" aria-modal="true" aria-labelledby="' + TITLE_ID + '">' +
        '<div class="modal-head">' +
          '<span class="modal-title" id="' + TITLE_ID + '">Resource providers</span>' +
          '<button type="button" class="icon-btn provider-x" aria-label="Close" title="Close">\u2715</button>' +
        '</div>' +
        '<div class="modal-body">' +
          '<div class="provider-message muted">Loading providers\u2026</div>' +
        '</div>' +
        '<div class="modal-actions">' +
          '<button type="button" class="btn provider-refresh">Refresh</button>' +
          '<button type="button" class="btn primary provider-close">Close</button>' +
        '</div>' +
      '</div>';

    root.appendChild(backdrop);

    // Backdrop click (outside the card) closes.
    backdrop.addEventListener('click', function (ev) {
      if (ev.target === backdrop) close();
    });
    var xBtn = backdrop.querySelector('.provider-x');
    if (xBtn) xBtn.addEventListener('click', close);
    var closeBtn = backdrop.querySelector('.provider-close');
    if (closeBtn) closeBtn.addEventListener('click', close);
    var refreshBtn = backdrop.querySelector('.provider-refresh');
    if (refreshBtn) {
      refreshBtn.addEventListener('click', function () {
        refresh();
      });
    }

    _escHandler = function (ev) {
      if (ev.key === 'Escape' || ev.key === 'Esc' || ev.keyCode === 27) close();
    };
    document.addEventListener('keydown', _escHandler);

    try {
      if (closeBtn && closeBtn.focus) closeBtn.focus();
    } catch (e) {
      /* ignore */
    }

    // Kick off the first load, then keep it live.
    refresh().then(function () {
      if (modalEl() && _seq > 0) schedulePoll();
    });
  }

  function close() {
    _seq += 1;
    _loading = false;
    clearPoll();

    var nodes = document.querySelectorAll('[' + MODAL_ATTR + ']');
    for (var i = 0; i < nodes.length; i++) {
      if (nodes[i].parentNode) nodes[i].parentNode.removeChild(nodes[i]);
    }
    if (_escHandler) {
      document.removeEventListener('keydown', _escHandler);
      _escHandler = null;
    }
  }

  /* ---------- init ---------- */

  function init() {
    if (_wired) return;
    _wired = true;

    // Delegated: opens the modal from any element carrying data-sbx-providers-open
    // (or the conventional #btn-providers), regardless of when it enters the DOM.
    document.addEventListener('click', function (ev) {
      var el = ev.target;
      while (el && el.nodeType === 1) {
        if (el.id === 'btn-providers' || el.hasAttribute('data-sbx-providers-open')) {
          ev.preventDefault();
          open();
          return;
        }
        el = el.parentElement;
      }
    });
  }

  SBX.providers = {
    init: init,
    open: open,
    close: close,
    render: render,
    refresh: refresh
  };
})(window);
