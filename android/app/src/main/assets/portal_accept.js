// mqvpn-shiro: confirm a Wi-Fi login page that only wants the terms accepted
// (hotel "accept", WIFIonICE, supermarket hotspots). Runs in a WebView bound to
// the Wi-Fi, only for portals the user approved. Returns JSON:
//   {action: "clicked" | "needs_input" | "none", checked, detail}
// It never types anything: a page that wants a room number, name, code or
// password is left alone ("needs_input"). It ticks only checkboxes whose label
// is about terms/privacy and never ones about newsletters, ads or payment.
(function () {
  var D = window.__mqvpnDom, visible = D.visible, text = D.text;
  var GO = /(akzept|accept|agree|einverstanden|zustimm|best[äa]tig|verbinden|connect|kostenlos|gratis|free|weiter|continue|los geht|jetzt online|online gehen|surf|log ?in|anmelden|einloggen|start|ok\b)/i;
  var BAD = /(newsletter|werbung|marketing|angebot|partner|sms|bezahl|kauf|buy|pay|premium|abo\b|abonn|registrier|sign ?up|konto erstellen|facebook|google|apple|instagram|ablehnen|decline|reject)/i;
  var TERMS = /(agb|nutzungsbedingung|bedingungen|terms|conditions|datenschutz|privacy|richtlinie|policy|akzept|accept|agree|einverstanden|zustimm|gelesen)/i;

  function labelOf(cb) {
    var t = "";
    if (cb.id) {
      var l = cb.getRootNode().querySelector('label[for="' + cb.id.replace(/"/g, '\\"') + '"]');
      if (l) t += " " + l.innerText;
    }
    var p = cb.closest("label");
    if (p) t += " " + p.innerText;
    if (!t.trim() && cb.parentElement) t = cb.parentElement.innerText || "";
    return t;
  }

  var typing = D.all("input, textarea, select").filter(function (i) {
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
  D.all('input[type="checkbox"]').forEach(function (cb) {
    if (cb.checked || cb.disabled) return;
    var l = labelOf(cb);
    if (TERMS.test(l) && !BAD.test(l)) {
      cb.click();
      if (!cb.checked) cb.checked = true;
      cb.dispatchEvent(new Event("change", { bubbles: true }));
      checked++;
    }
  });

  // real buttons first; __mqvpnPressed: script-built pages stay, so don't press the same one twice
  var cands = D.all(D.REAL).concat(D.fake()).filter(function (e) {
    return visible(e) && !e.disabled && !e.__mqvpnPressed;
  });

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
  best.__mqvpnPressed = true;
  D.press(best);
  return JSON.stringify({ action: "clicked", checked: checked, detail: text(best).slice(0, 60) });
})();
