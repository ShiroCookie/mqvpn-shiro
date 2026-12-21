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
  document.addEventListener('click', function (e) {
    var el = e.target && e.target.closest &&
      e.target.closest('button,a,input,label,select,[role=button],[onclick]');
    if (!el) return;
    var tag = el.tagName.toLowerCase();
    var type = (el.getAttribute('type') || '').toLowerCase();
    if (tag === 'label' && el.control) return; // the control's own click follows
    if (tag === 'input' && TEXTY.test(type || 'text')) return;
    if (tag === 'select') return;
    var step = {
      tag: tag, type: type, id: el.id || '', name: el.getAttribute('name') || '',
      text: txt(el), href: tag === 'a' ? (el.getAttribute('href') || '') : '',
      checked: (type === 'checkbox' || type === 'radio') ? !!el.checked : null
    };
    try { MqvpnLearn.click(location.hostname, JSON.stringify(step)); } catch (x) {}
  }, true);
  document.addEventListener('input', function (e) {
    var el = e.target;
    if (el && (el.tagName === 'TEXTAREA' || (el.tagName === 'INPUT' && TEXTY.test(el.type || 'text')))) {
      try { MqvpnLearn.typed(location.hostname); } catch (x) {}
    }
  }, true);
})();
