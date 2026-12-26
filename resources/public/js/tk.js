/* In-IDE viewer for a single private, offscreen Tk display. */
(function () {
  'use strict';
  var SBX = window.SBX = window.SBX || {};
  var active;
  function dispose() {
    if (!active) return;
    clearTimeout(active.timer);
    active.panel.remove();
    active = null;
  }
  function show(initial) {
    dispose();
    var panel = document.createElement('section');
    panel.className = 'tk-panel';
    panel.setAttribute('aria-label','Tkinter application');
    panel.innerHTML = '<header><strong>Tkinter</strong><span></span>' +
      '<button title="Minimize" aria-label="Minimize">−</button>' +
      '<button title="Maximize" aria-label="Maximize">□</button>' +
      '<button title="Stop program" aria-label="Stop program">×</button></header>' +
      '<img draggable="false" alt="Interactive Tk display" tabindex="0">';
    var title = panel.querySelector('header'), img = panel.querySelector('img');
    var buttons = panel.querySelectorAll('button');
    title.querySelector('span').textContent = SBX.store.get().activeFile || 'Python';
    document.body.appendChild(panel);
    var session = active = {panel: panel}, pending = [], busy = false, closing = false;
    var keys = new Set();
    function paint(result) {
      (result.output || []).forEach(function (line) { SBX.console.append(line,'out'); });
      if (result.status !== 'ok' || !result.value || !result.value.daoGui) {
        dispose();
        SBX.console.printResult(Object.assign({},result,{output:[]}));
        return;
      }
      if (result.value.frame) img.src = 'data:image/jpeg;base64,' + result.value.frame;
    }
    async function update() {
      if (active !== session || busy) return;
      busy = true;
      try {
        var msg = {id: initial.value.daoGui, events: pending.splice(0,128), close: closing};
        var r = await SBX.api.evalCode('# dao:gui ' + JSON.stringify(msg));
        if (active === session) paint(r);
      } catch (err) {
        if (active === session) { dispose(); SBX.console.append(err.message,'error'); }
      } finally {
        busy = false;
        if (active === session) session.timer = setTimeout(update, closing || pending.length ? 0 :
          (panel.classList.contains('tk-small') || document.hidden ? 1800 : 95));
      }
    }
    function enqueue(event) {
      if (closing || active !== session) return;
      if (event[0] === 'move' && pending.length && pending[pending.length-1][0] === 'move') pending.pop();
      pending.push(event);
      if (!busy) { clearTimeout(session.timer); session.timer = setTimeout(update,12); }
    }
    function pointer(kind,e,button) {
      var r=img.getBoundingClientRect();
      enqueue([kind,Math.floor((e.clientX-r.left)*900/r.width),Math.floor((e.clientY-r.top)*570/r.height),button]);
    }
    img.onpointerdown=function(e){ e.preventDefault(); img.focus(); img.setPointerCapture(e.pointerId); pointer('down',e,e.button+1); };
    img.onpointerup=function(e){ pointer('up',e,e.button+1); };
    img.onpointercancel=function(e){ pointer('up',e,1); };
    img.onpointermove=function(e){ pointer('move',e,0); };
    img.oncontextmenu=function(e){ e.preventDefault(); };
    img.onwheel=function(e){ e.preventDefault(); var b=e.deltaY<0?4:5; pointer('down',e,b); pointer('up',e,b); };
    img.onkeydown=img.onkeyup=function(e){
      if (e.metaKey || e.isComposing) return;
      e.preventDefault(); e.stopPropagation();
      var down = e.type === 'keydown';
      if (down) keys.add(e.key); else keys.delete(e.key);
      enqueue(['key',e.key,down]);
    };
    img.onblur=function(){ keys.forEach(function(k){enqueue(['key',k,false]);});keys.clear(); };
    var drag;
    title.onpointerdown=function(e){
      if (e.target.closest('button') || panel.classList.contains('tk-large')) return;
      var r=panel.getBoundingClientRect(); drag=[e.clientX-r.left,e.clientY-r.top];title.setPointerCapture(e.pointerId);
    };
    title.onpointermove=function(e){
      if (!drag) return;
      panel.style.left=Math.max(0,Math.min(innerWidth-panel.offsetWidth,e.clientX-drag[0]))+'px';
      panel.style.top=Math.max(0,Math.min(innerHeight-40,e.clientY-drag[1]))+'px';
      panel.style.right='auto';
    };
    title.onlostpointercapture=function(){ drag=null; };
    buttons[0].onclick=function(){
      panel.classList.remove('tk-large');
      var small=panel.classList.toggle('tk-small');
      buttons[0].textContent=small?'↗':'−';buttons[0].title=small?'Restore':'Minimize';
      if(!small) {img.focus();update();}
    };
    buttons[1].onclick=function(){
      panel.classList.remove('tk-small');buttons[0].textContent='−';
      panel.classList.toggle('tk-large');img.focus();
    };
    buttons[2].onclick=function(){ closing=true;clearTimeout(session.timer);update(); };
    paint(initial);img.focus();session.timer=setTimeout(update,100);
  }
  SBX.tk={show:show,dispose:dispose};
})();
