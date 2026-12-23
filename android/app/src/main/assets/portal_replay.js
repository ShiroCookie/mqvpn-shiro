// Replays learned clicks (PortalService). __STEPS__ = steps for this page, in order.
// Ticks boxes, then presses at most one button/link (it may load the next page).
// Returns JSON {done: n} – how many steps were found and done here.
(function (steps) {
  var D = window.__mqvpnDom;
  function txt(el) {
    if ((el.type === 'checkbox' || el.type === 'radio') && el.labels && el.labels.length) {
      return (el.labels[0].innerText || '').replace(/\s+/g, ' ').trim().slice(0, 80);
    }
    var t = el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('title') || '';
    return t.replace(/\s+/g, ' ').trim().slice(0, 80);
  }
  function visible(el) {
    return D.visible(el) ||
      (el.type === 'checkbox' || el.type === 'radio'); // styled boxes are often hidden
  }
  function find(s) {
    if (s.id) {
      var byId = document.getElementById(s.id);
      if (byId && byId.tagName.toLowerCase() === s.tag) return byId;
    }
    var list = D.all(s.tag);
    var m = list.filter(function (el) {
      if (s.type && (el.getAttribute('type') || '').toLowerCase() !== s.type) return false;
      if (s.name && el.getAttribute('name') !== s.name) return false;
      if (s.text && txt(el) !== s.text) return false;
      if (!s.name && !s.text && s.href && el.getAttribute('href') !== s.href) return false;
      return true;
    }).filter(visible);
    // a <div> acting as button: the innermost match, the click bubbles up
    var plain = !/^(button|a|input|label)$/.test(s.tag);
    return m.length ? m[plain ? m.length - 1 : 0] : null;
  }
  var done = 0;
  for (var i = 0; i < steps.length; i++) {
    var s = steps[i], el = find(s);
    if (!el) break;
    if (s.checked !== null && s.checked !== undefined) {
      if (el.checked !== s.checked) el.click();
      done++;
    } else {
      D.press(el);
      done++;
      break; // may load the next page: the rest waits for it
    }
  }
  return JSON.stringify({ done: done });
})(__STEPS__);
