// Shared by the portal_*.js scripts (put in front of them). Login pages built by scripts
// hide their parts from document.querySelectorAll: in shadow roots, in frames, and
// "buttons" that are plain <div>s with a click handler.
window.__mqvpnDom = window.__mqvpnDom || (function () {
  var REAL = 'button, input[type="submit"], input[type="button"], input[type="image"], [role="button"], a.button, a.btn, a[class*="btn"], a[class*="button"]';
  function roots() {
    var out = [];
    (function walk(root) {
      out.push(root);
      [].slice.call(root.querySelectorAll('*')).forEach(function (el) {
        if (el.shadowRoot) walk(el.shadowRoot);
        if (el.tagName === 'IFRAME' || el.tagName === 'FRAME') {
          try { if (el.contentDocument && el.contentDocument.documentElement) walk(el.contentDocument); } catch (e) {}
        }
      });
    })(document);
    return out;
  }
  function all(sel) {
    var out = [];
    roots().forEach(function (r) { out = out.concat([].slice.call(r.querySelectorAll(sel))); });
    return out;
  }
  function style(el) { return (el.ownerDocument.defaultView || window).getComputedStyle(el); }
  function visible(el) {
    var r = el.getBoundingClientRect(), s = style(el);
    return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
  }
  function text(el) {
    var t = el.innerText || el.value || el.getAttribute('aria-label') || el.getAttribute('title') || '';
    return (t + '').replace(/\s+/g, ' ').trim();
  }
  function hand(el) { return !!el && el.nodeType === 1 && style(el).cursor === 'pointer'; }
  /** <div>/<span> … that act as a button: the outermost one with the hand cursor and a short text. */
  function fake() {
    return all('div, span, p, li, h1, h2, h3, h4, td, section, article, svg, img').filter(function (el) {
      if (!hand(el) || hand(el.parentElement) || !visible(el)) return false;
      if (el.closest('a, button, label, [role="button"]') || el.querySelector('a, button, input, select, textarea')) return false;
      var t = text(el);
      return t.length > 0 && t.length <= 60;
    });
  }
  function press(el) {
    if (!el.matches('a, button, input, label, select, [role="button"]')) {
      var w = el.ownerDocument.defaultView || window;
      ['pointerdown', 'mousedown', 'pointerup', 'mouseup'].forEach(function (n) {
        var C = n.indexOf('pointer') === 0 && w.PointerEvent ? w.PointerEvent : w.MouseEvent;
        el.dispatchEvent(new C(n, { bubbles: true, cancelable: true, composed: true, view: w }));
      });
    }
    el.click();
  }
  /** One line for the Wi-Fi login log: what could be pressed here (no other page contents). */
  function describe() {
    var b = all(REAL).filter(visible).concat(fake()).map(function (e) { return text(e).slice(0, 40); }).filter(Boolean);
    var boxes = all('input[type="checkbox"], [role="checkbox"]').length;
    var fields = all('input, textarea').filter(function (i) {
      return visible(i) && !/^(hidden|checkbox|radio|submit|button|image)$/i.test(i.type || '');
    }).length;
    var closed = all('iframe, frame').filter(function (f) { try { return !f.contentDocument; } catch (e) { return true; } })
      .map(function (f) { try { return new URL(f.src).hostname; } catch (e) { return '?'; } });
    return 'buttons [' + b.slice(0, 8).join(' | ') + '], ' + boxes + ' boxes, ' + fields + ' fields' +
      (closed.length ? ', foreign frames [' + closed.slice(0, 3).join(', ') + ']' : '');
  }
  return { REAL: REAL, roots: roots, all: all, visible: visible, text: text, hand: hand, fake: fake, press: press, describe: describe };
})();
