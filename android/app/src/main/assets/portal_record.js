// Learning mode (PortalActivity): remembers what the user clicks on a Wi-Fi login page,
// so mqvpn can do the same next time. Never records anything typed – only that typing
// happened (then the page cannot be done automatically).
(function () {
  if (window.__mqvpnRec) return;
  window.__mqvpnRec = true;
  var TEXTY = /^(text|email|password|tel|number|search|url|date)$/i;
  function txt(el) {
    if ((el.type === 'checkbox' || el.type === 'radio') && el.labels && el.labels.length) {
      return (el.labels[0].innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80);
    }
    var t = el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('title') || '';
    return t.replace(/\s+/g, ' ').trim().slice(0, 80);
  }
  var D = window.__mqvpnDom;
  /** The thing clicked: a real control, else the outermost hand-cursor part, else what was hit if it has a short text. */
  function pick(e) {
    var path = (e.composedPath ? e.composedPath() : [e.target]).filter(function (n) { return n && n.nodeType === 1; });
    var i;
    for (i = 0; i < path.length; i++) {
      if (path[i].matches('button,a,input,label,select,textarea,[role=button],[onclick]')) return path[i];
    }
    var hands = path.filter(D.hand);
    if (hands.length && txt(hands[hands.length - 1])) return hands[hands.length - 1];
    return path.length && txt(path[0]) && D.text(path[0]).length <= 60 ? path[0] : null;
  }
  function onClick(e) {
    var el = pick(e);
    if (!el) return;
    var tag = el.tagName.toLowerCase();
    var type = (el.getAttribute('type') || '').toLowerCase();
    if (tag === 'label' && el.control) return; // the control's own click follows
    if (tag === 'input' && TEXTY.test(type || 'text')) return;
    if (tag === 'select' || tag === 'textarea') return;
    var step = {
      tag: tag, type: type, id: el.id || '', name: el.getAttribute('name') || '',
      text: txt(el), href: tag === 'a' ? (el.getAttribute('href') || '') : '',
      checked: (type === 'checkbox' || type === 'radio') ? !!el.checked : null
    };
    try { MqvpnLearn.click(location.hostname, JSON.stringify(step)); } catch (x) {}
  }
  function onInput(e) {
    var el = (e.composedPath && e.composedPath()[0]) || e.target;
    if (el && (el.tagName === 'TEXTAREA' || (el.tagName === 'INPUT' && TEXTY.test(el.type || 'text')))) {
      try { MqvpnLearn.typed(location.hostname); } catch (x) {}
    }
  }
  // the page, and its own frames (they may come later)
  function attach() {
    D.roots().forEach(function (r) {
      if (r.nodeType !== 9 || r.__mqvpnRec) return;
      r.__mqvpnRec = true;
      r.addEventListener('click', onClick, true);
      r.addEventListener('input', onInput, true);
    });
  }
  attach();
  setInterval(attach, 1000);
})();
