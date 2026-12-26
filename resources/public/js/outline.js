/* outline.js — functions outline for the dao.sandbox web IDE (SBX.outline).
 *
 * Classic script (no modules, no imports). Contract (docs/WEB.md §4):
 *   SBX.outline = { render(functions) };
 * Fills #outline with one <li> per function showing "name(params)".
 * Tolerant of missing DOM / odd shapes: never throws.
 */
(function (global) {
  'use strict';

  var SBX = (global.SBX = global.SBX || {});

  // Normalise params to an array of plain parameter names.
  function normParams(params) {
    if (params === null || params === undefined) return [];
    if (typeof params === 'string') {
      // Tolerate a single name, or a JSON/CSV-encoded list.
      var trimmed = params.trim();
      if (!trimmed) return [];
      if (trimmed.charAt(0) === '[') {
        try {
          var parsed = JSON.parse(trimmed);
          if (Array.isArray(parsed)) return normParams(parsed);
        } catch (e) { /* fall through */ }
      }
      if (trimmed.indexOf(',') !== -1) {
        return trimmed.split(',').map(function (s) { return s.trim(); }).filter(Boolean);
      }
      return [trimmed];
    }
    if (Array.isArray(params)) {
      var out = [];
      for (var i = 0; i < params.length; i++) {
        var p = params[i];
        var s = '';
        if (p === null || p === undefined) s = '';
        else if (typeof p === 'object') s = (p.name !== undefined ? String(p.name) : '');
        else s = String(p);
        s = s.replace(/^:/, '').trim(); // strip a leading EDN keyword colon
        if (s) out.push(s);
      }
      return out;
    }
    if (typeof params === 'object' && params.name !== undefined) {
      return normParams([params.name]);
    }
    return [];
  }

  // "name(params)" for one function entry ({name, params}).
  function signature(fn) {
    if (fn === null || fn === undefined) return '';
    var name = '';
    var params = [];
    if (typeof fn === 'string') {
      name = fn;
    } else if (typeof fn === 'object') {
      name = (fn.name !== undefined && fn.name !== null) ? String(fn.name) : '';
      params = normParams(fn.params !== undefined ? fn.params : fn.args);
    } else {
      name = String(fn);
    }
    name = name.replace(/^:/, '').trim();
    return name + '(' + params.join(', ') + ')';
  }

  function emptyRow(text) {
    var li = document.createElement('li');
    li.className = 'empty';
    li.textContent = text;
    return li;
  }

  function render(functions) {
    var ul = null;
    try {
      ul = document.getElementById('outline');
    } catch (e) {
      ul = null;
    }
    if (!ul) return; // no DOM yet — nothing to paint

    var list = functions;
    if (!Array.isArray(list)) {
      if (list && typeof list === 'object' && Array.isArray(list.functions)) {
        list = list.functions;
      } else {
        list = [];
      }
    }

    // Replace children, preserving the <ul> node itself.
    while (ul.firstChild) ul.removeChild(ul.firstChild);

    if (!list.length) {
      ul.appendChild(emptyRow('No functions yet'));
      return;
    }

    for (var i = 0; i < list.length; i++) {
      var fn = list[i];
      var name = '';
      var params = [];
      if (typeof fn === 'string') {
        name = fn.replace(/^:/, '').trim();
      } else if (fn && typeof fn === 'object') {
        name = (fn.name !== undefined && fn.name !== null) ? String(fn.name).replace(/^:/, '').trim() : '';
        params = normParams(fn.params !== undefined ? fn.params : fn.args);
      }
      if (!name) continue;

      var li = document.createElement('li');
      li.setAttribute('data-name', name);
      li.title = name + '(' + params.join(', ') + ')';

      var nameEl = document.createElement('span');
      nameEl.className = 'fn-name';
      nameEl.textContent = name;
      li.appendChild(nameEl);

      var paramsEl = document.createElement('span');
      paramsEl.className = 'fn-params';
      paramsEl.textContent = '(' + params.join(', ') + ')';
      li.appendChild(paramsEl);

      ul.appendChild(li);
    }

    // Everything skipped (all nameless entries) → still show the empty hint.
    if (!ul.firstChild) {
      ul.appendChild(emptyRow('No functions yet'));
    }
  }

  SBX.outline = {
    render: render,
    // extras (harmless): pure helpers, handy for tests/tools
    signature: signature
  };
})(window);
