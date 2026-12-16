// mqvpn-shiro: confirm a Wi-Fi login page that only wants the terms accepted
// (hotel "accept", WIFIonICE, supermarket hotspots). Runs in a WebView bound to
// the Wi-Fi, only for portals the user approved. Returns JSON:
//   {action: "clicked" | "needs_input" | "none", checked, detail}
// It never types anything: a page that wants a room number, name, code or
// password is left alone ("needs_input"). It ticks only checkboxes whose label
// is about terms/privacy and never ones about newsletters, ads or payment.
(function () {
  var GO = /(akzept|accept|agree|einverstanden|zustimm|best[äa]tig|verbinden|connect|kostenlos|gratis|free|weiter|continue|los geht|jetzt online|online gehen|surf|log ?in|anmelden|einloggen|start|ok\b)/i;
  var BAD = /(newsletter|werbung|marketing|angebot|partner|sms|bezahl|kauf|buy|pay|premium|abo\b|abonn|registrier|sign ?up|konto erstellen|facebook|google|apple|instagram|ablehnen|decline|reject)/i;
  var TERMS = /(agb|nutzungsbedingung|bedingungen|terms|conditions|datenschutz|privacy|richtlinie|policy|akzept|accept|agree|einverstanden|zustimm|gelesen)/i;

  function visible(el) {
    var r = el.getBoundingClientRect();
    var s = window.getComputedStyle(el);
    return r.width > 0 && r.height > 0 && s.visibility !== "hidden" && s.display !== "none";
  }
  function text(el) {
    return ((el.innerText || el.value || el.getAttribute("aria-label") || el.title || "") + "").replace(/\s+/g, " ").trim();
  }
  function labelOf(cb) {
    var t = "";
    if (cb.id) {
      var l = document.querySelector('label[for="' + cb.id.replace(/"/g, '\\"') + '"]');
      if (l) t += " " + l.innerText;
    }
    var p = cb.closest("label");
    if (p) t += " " + p.innerText;
    if (!t.trim() && cb.parentElement) t = cb.parentElement.innerText || "";
    return t;
  }

  var typing = [].slice.call(document.querySelectorAll("input, textarea, select")).filter(function (i) {
    if (!visible(i) || i.disabled || i.readOnly) return false;
    var tag = i.tagName.toLowerCase();
    var type = (i.type || "text").toLowerCase();
    if (tag === "select") return false;
    if (tag === "textarea") return !i.value;
    return ["text", "email", "password", "tel", "number", "search"].indexOf(type) >= 0 && !i.value;
  });
  if (typing.length) {
    return JSON.stringify({ action: "needs_input", checked: 0, detail: typing.map(function (i) { return i.name || i.type; }).join(",") });
  }

  var checked = 0;
  [].slice.call(document.querySelectorAll('input[type="checkbox"]')).forEach(function (cb) {
    if (cb.checked || cb.disabled) return;
    var l = labelOf(cb);
    if (TERMS.test(l) && !BAD.test(l)) {
      cb.click();
      if (!cb.checked) cb.checked = true;
      cb.dispatchEvent(new Event("change", { bubbles: true }));
      checked++;
    }
  });

  var cands = [].slice.call(document.querySelectorAll(
    'button, input[type="submit"], input[type="button"], input[type="image"], [role="button"], a.button, a.btn, a[class*="btn"], a[class*="button"]'
  )).filter(function (e) { return visible(e) && !e.disabled; });

  var best = null;
  for (var i = 0; i < cands.length && !best; i++) {
    var t = text(cands[i]);
    if (t && !BAD.test(t) && GO.test(t)) best = cands[i];
  }
  if (!best) {
    var subs = cands.filter(function (e) { return (e.type || "").toLowerCase() === "submit" && !BAD.test(text(e)); });
    if (subs.length === 1) best = subs[0];
  }
  if (!best) return JSON.stringify({ action: "none", checked: checked, detail: "" });
  best.click();
  return JSON.stringify({ action: "clicked", checked: checked, detail: text(best).slice(0, 60) });
})();
