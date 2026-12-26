/* resources/public/js/share.js — SBX.share (agent: share)
 *
 * Classic script (no imports, no npm, no CDN). Attaches to window.SBX.
 * Depends on: store.js (SBX.store), api.js (SBX.api), index.html (#btn-share, #modal-root, #toast-root).
 * Contract: docs/WEB.md §3 (#btn-share, #modal-root, #toast-root), §4 (SBX.share), §2.5 (POST .../share).
 */
(function () {
  'use strict';

  var SBX = (window.SBX = window.SBX || {});

  // Caps strings per §2.5. `on` = checked by default (read only).
  var CAPS = [
    { value: 'sandbox/read', label: 'Read', hint: 'view files, functions and output', on: true },
    { value: 'sandbox/eval', label: 'Eval', hint: 'run code and files', on: false },
    { value: 'sandbox/write', label: 'Write', hint: 'edit files', on: false },
    { value: 'sandbox/snapshot', label: 'Snapshot', hint: 'create and restore snapshots', on: false },
    { value: 'sandbox/lease', label: 'Lease', hint: 'renew, close and share the sandbox', on: false }
  ];

  // TTL select options: 1h / 24h / 7d (seconds, matching ttlSeconds in §2.5).
  var TTLS = [
    { value: 3600, label: '1 hour' },
    { value: 86400, label: '24 hours' },
    { value: 604800, label: '7 days' }
  ];

  var INPUT_STYLE =
    'width:100%;box-sizing:border-box;font-family:var(--mono);font-size:12px;padding:6px 8px;' +
    'background:var(--panel-2);color:var(--text);border:1px solid var(--border);border-radius:6px;' +
    'word-break:break-all;';
  var SELECT_STYLE =
    'font-family:inherit;font-size:13px;padding:4px 8px;background:var(--panel-2);color:var(--text);' +
    'border:1px solid var(--border);border-radius:6px;';

  var modalEl = null; // currently mounted .modal-backdrop (or null)
  var keyHandler = null;
  var lastFocus = null;

  // ---- small helpers -------------------------------------------------------

  function getState() {
    var s = SBX.store;
    if (!s) return {};
    if (typeof s.get === 'function') {
      try {
        return s.get() || s.state || {};
      } catch (e) {
        return s.state || {};
      }
    }
    return s.state || {};
  }

  function errText(err) {
    if (err && err.message) return String(err.message);
    return String(err);
  }

  function el(tag, attrs, kids) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (k) {
        var v = attrs[k];
        if (v === null || v === undefined || v === false) return;
        if (k === 'class') node.className = v;
        else if (k === 'text') node.textContent = v;
        else if (k === 'checked' || k === 'hidden' || k === 'disabled' || k === 'readOnly') node[k] = !!v;
        else node.setAttribute(k, String(v));
      });
    }
    (kids || []).forEach(function (c) {
      if (c === null || c === undefined) return;
      node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c);
    });
    return node;
  }

  // Toast into #toast-root (shell provides .toast styling). Creates the root
  // defensively if the shell has not landed it yet.
  function toast(message, kind) {
    var root = document.getElementById('toast-root');
    if (!root) {
      if (!document.body) return;
      root = document.createElement('div');
      root.id = 'toast-root';
      root.style.position = 'fixed';
      root.style.right = '16px';
      root.style.bottom = '16px';
      root.style.zIndex = '3000';
      root.style.display = 'flex';
      root.style.flexDirection = 'column';
      root.style.gap = '8px';
      document.body.appendChild(root);
    }
    var node = document.createElement('div');
    node.className = 'toast' + (kind ? ' ' + kind : '');
    node.textContent = String(message);
    root.appendChild(node);
    var remove = function () {
      if (node.parentNode) node.parentNode.removeChild(node);
    };
    node.addEventListener('click', remove);
    setTimeout(remove, kind === 'error' ? 4500 : 2800);
  }

  function copyText(text) {
    var clip = (typeof navigator !== 'undefined' && navigator.clipboard) ? navigator.clipboard : null;
    if (clip && typeof clip.writeText === 'function') {
      // On plain-http LAN origins the async clipboard API may reject; fall back.
      return clip.writeText(text).catch(function () { return legacyCopy(text); });
    }
    return legacyCopy(text);
  }

  function legacyCopy(text) {
    return new Promise(function (resolve, reject) {
      try {
        var ta = document.createElement('textarea');
        ta.value = text;
        ta.setAttribute('readonly', '');
        ta.style.position = 'fixed';
        ta.style.top = '-1000px';
        ta.style.opacity = '0';
        (document.body || document.documentElement).appendChild(ta);
        ta.select();
        try { ta.setSelectionRange(0, ta.value.length); } catch (e) { /* ignore */ }
        var ok = document.execCommand('copy');
        if (ta.parentNode) ta.parentNode.removeChild(ta);
        if (ok) resolve(); else reject(new Error('copy command rejected'));
      } catch (e) {
        reject(e);
      }
    });
  }

  function ttlLabel(secs) {
    for (var i = 0; i < TTLS.length; i++) {
      if (TTLS[i].value === secs) return TTLS[i].label;
    }
    return String(secs) + 's';
  }

  // ---- modal DOM -----------------------------------------------------------

  function buildModal() {
    var boxes = [];

    var capRows = CAPS.map(function (cap) {
      var cb = el('input', { type: 'checkbox', value: cap.value, checked: !!cap.on });
      boxes.push(cb);
      return el(
        'label',
        {
          class: 'share-cap',
          style: 'display:flex;align-items:center;gap:8px;padding:3px 0;cursor:pointer;'
        },
        [
          cb,
          el('span', { text: cap.label, style: 'min-width:72px;font-weight:600;font-size:13px;' }),
          el('span', { text: cap.hint, style: 'color:var(--muted);font-size:12px;' })
        ]
      );
    });

    var ttlSelect = el(
      'select',
      { class: 'share-ttl', 'aria-label': 'Link lifetime', style: SELECT_STYLE },
      TTLS.map(function (t) {
        return el('option', { value: String(t.value), text: t.label });
      })
    );
    ttlSelect.value = String(TTLS[0].value);

    var genBtn = el('button', { type: 'button', class: 'btn primary', text: 'Generate link' });
    var cancelBtn = el('button', { type: 'button', class: 'btn', text: 'Close' });
    var copyBtn = el('button', { type: 'button', class: 'btn primary small', text: 'Copy' });
    var xBtn = el('button', { type: 'button', class: 'icon-btn', 'aria-label': 'Close', title: 'Close', text: '×' });

    var tokenField = el('input', {
      type: 'text',
      readOnly: true,
      class: 'share-token',
      'aria-label': 'Share token',
      autocomplete: 'off',
      spellcheck: 'false',
      style: INPUT_STYLE
    });
    var linkField = el('input', {
      type: 'text',
      readOnly: true,
      class: 'share-link',
      'aria-label': 'Share link',
      autocomplete: 'off',
      spellcheck: 'false',
      style: INPUT_STYLE
    });
    var grantedEl = el('div', {
      class: 'share-granted',
      style: 'color:var(--muted);font-size:12px;margin:0 0 4px;'
    });
    var noteEl = el('span', {
      class: 'share-note',
      style: 'color:var(--muted);font-size:12px;margin-left:8px;'
    });

    var field = function (labelText, input) {
      return el('label', { class: 'share-field', style: 'display:block;margin:8px 0 0;' }, [
        el('span', {
          text: labelText,
          style: 'display:block;font-size:12px;color:var(--muted);margin-bottom:4px;'
        }),
        input
      ]);
    };

    var result = el(
      'div',
      {
        class: 'share-result',
        hidden: true,
        style: 'margin-top:14px;padding-top:12px;border-top:1px solid var(--border);'
      },
      [
        grantedEl,
        field('Token', tokenField),
        field('Share link', linkField),
        el('div', { style: 'display:flex;align-items:center;margin-top:10px;' }, [copyBtn, noteEl])
      ]
    );

    var card = el(
      'div',
      {
        class: 'modal-card',
        role: 'dialog',
        'aria-modal': 'true',
        'aria-labelledby': 'share-title'
      },
      [
        el('div', {
          class: 'share-head',
          style: 'display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:6px;'
        }, [
          el('h3', { id: 'share-title', text: 'Share this sandbox', style: 'margin:0;font-size:16px;' }),
          xBtn
        ]),
        el('p', {
          class: 'share-hint',
          text: 'Mint a scoped link. Anyone who opens it can use this sandbox with exactly the capabilities you pick, until it expires.',
          style: 'margin:0 0 10px;color:var(--muted);font-size:12px;line-height:1.5;'
        }),
        el(
          'fieldset',
          {
            class: 'share-caps',
            style: 'border:1px solid var(--border);border-radius:var(--radius);margin:0 0 12px;padding:6px 12px 10px;'
          },
          [
            el('legend', {
              text: 'Capabilities',
              style: 'font-size:11px;letter-spacing:.06em;text-transform:uppercase;color:var(--muted);padding:0 6px;'
            })
          ].concat(capRows)
        ),
        el('label', { class: 'share-ttl-row', style: 'display:flex;align-items:center;gap:8px;' }, [
          el('span', { text: 'Link expires in', style: 'color:var(--muted);font-size:12px;' }),
          ttlSelect
        ]),
        el('div', {
          class: 'share-actions',
          style: 'display:flex;justify-content:flex-end;gap:8px;margin-top:14px;'
        }, [cancelBtn, genBtn]),
        result
      ]
    );

    var backdrop = el('div', { class: 'modal-backdrop fade-in', 'data-share-modal': '1' }, [card]);

    return {
      backdrop: backdrop,
      card: card,
      boxes: boxes,
      ttlSelect: ttlSelect,
      genBtn: genBtn,
      cancelBtn: cancelBtn,
      xBtn: xBtn,
      copyBtn: copyBtn,
      result: result,
      tokenField: tokenField,
      linkField: linkField,
      grantedEl: grantedEl,
      noteEl: noteEl
    };
  }

  // ---- public API ----------------------------------------------------------

  function open() {
    // Re-open cleanly if a modal is already mounted.
    close();

    var root = document.getElementById('modal-root');
    if (!root) {
      toast('Cannot open the share dialog: #modal-root is missing', 'error');
      return;
    }

    var st = getState();
    if (!st.sessionId) {
      toast('No active session to share yet', 'error');
      return;
    }
    if (st.readOnly) {
      toast('This link is read-only; sharing needs the owner session', 'error');
      return;
    }

    lastFocus = document.activeElement;
    var refs = buildModal();
    modalEl = refs.backdrop;
    var myEl = refs.backdrop;
    root.appendChild(modalEl);

    var isCurrent = function () {
      return modalEl === myEl;
    };

    refs.xBtn.addEventListener('click', close);
    refs.cancelBtn.addEventListener('click', close);

    // Close on backdrop press (mousedown on the backdrop itself, not the card).
    refs.backdrop.addEventListener('mousedown', function (ev) {
      if (ev.target === refs.backdrop) close();
    });

    keyHandler = function (ev) {
      if (ev.key === 'Escape' || ev.key === 'Esc') {
        ev.preventDefault();
        close();
      }
    };
    document.addEventListener('keydown', keyHandler);

    var setBusy = function (busy) {
      refs.genBtn.disabled = !!busy;
      refs.genBtn.textContent = busy ? 'Generating…' : 'Generate link';
    };

    refs.genBtn.addEventListener('click', function () {
      var caps = refs.boxes
        .filter(function (cb) { return cb.checked; })
        .map(function (cb) { return cb.value; });
      if (!caps.length) {
        toast('Pick at least one capability', 'error');
        return;
      }

      var ttl = parseInt(refs.ttlSelect.value, 10);
      if (!isFinite(ttl) || ttl <= 0) ttl = TTLS[0].value;

      var api = SBX.api;
      if (!api || typeof api.share !== 'function') {
        toast('Share API is not available', 'error');
        return;
      }

      refs.noteEl.textContent = '';
      setBusy(true);

      Promise.resolve()
        .then(function () {
          return api.share(caps, ttl); // POST /api/sessions/:id/share {caps, ttlSeconds} -> {token, caps}
        })
        .then(function (res) {
          if (!isCurrent()) return;
          if (!res || !res.token) throw new Error('share response did not include a token');
          var cur = getState();
          var id = cur.sessionId || st.sessionId;
          var origin =
            window.location.origin ||
            window.location.protocol + '//' + window.location.host;
          var link = origin + '/?s=' + id + '&token=' + encodeURIComponent(res.token);
          refs.tokenField.value = res.token;
          refs.linkField.value = link;
          var got = Array.isArray(res.caps) ? res.caps : caps;
          refs.grantedEl.textContent =
            'Granted: ' + got.join(', ') + ' · expires in ' + ttlLabel(ttl);
          refs.result.hidden = false;
          refs.linkField.focus();
          try { refs.linkField.select(); } catch (e) { /* ignore */ }
        })
        .catch(function (err) {
          if (isCurrent()) toast('Share failed: ' + errText(err), 'error');
        })
        .then(function () {
          if (isCurrent()) setBusy(false);
        });
    });

    refs.copyBtn.addEventListener('click', function () {
      var text = refs.linkField.value;
      if (!text) return;
      copyText(text)
        .then(function () {
          refs.noteEl.textContent = 'Copied ✓';
          toast('Share link copied', 'ok');
          setTimeout(function () { refs.noteEl.textContent = ''; }, 2000);
        })
        .catch(function () {
          refs.linkField.focus();
          try { refs.linkField.select(); } catch (e) { /* ignore */ }
          toast('Copy failed — select the link and press Ctrl/Cmd+C', 'error');
        });
    });

    // Focus the primary action so Enter/Space works right away.
    try { refs.genBtn.focus(); } catch (e) { /* ignore */ }
  }

  function close() {
    if (keyHandler) {
      document.removeEventListener('keydown', keyHandler);
      keyHandler = null;
    }
    if (modalEl && modalEl.parentNode) {
      modalEl.parentNode.removeChild(modalEl);
    }
    modalEl = null;
    if (lastFocus && typeof lastFocus.focus === 'function') {
      try { lastFocus.focus(); } catch (e) { /* ignore */ }
    }
    lastFocus = null;
  }

  function bindButton() {
    var btn = document.getElementById('btn-share');
    if (!btn) return;
    if (btn.getAttribute('data-sbx-share-bound') === '1') return;
    btn.setAttribute('data-sbx-share-bound', '1');
    btn.addEventListener('click', function (ev) {
      if (ev && typeof ev.preventDefault === 'function') ev.preventDefault();
      open();
    });
  }

  function init() {
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', bindButton, { once: true });
    } else {
      bindButton();
    }
  }

  SBX.share = {
    init: init,
    open: open,
    close: close
  };
})();
