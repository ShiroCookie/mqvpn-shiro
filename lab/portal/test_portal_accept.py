#!/usr/bin/env python3
"""Runs android/app/src/main/assets/portal_accept.js against made-up portal pages
in Chrome (Playwright) and checks what it ticks and clicks."""
import json, pathlib, sys
from playwright.sync_api import sync_playwright

A = pathlib.Path(__file__).resolve().parents[2] / "android/app/src/main/assets"
JS = (A / "portal_dom.js").read_text() + "\n" + (A / "portal_accept.js").read_text()

PAGES = {
    # name: (html, expected action, expected clicked text (substring) or None, expected checked boxes, boxes that must stay unticked)
    "hotsplots (Supermarkt)": ("""
      <form action="#" onsubmit="window.sent=1;return false">
       <label><input type=checkbox id=t name=terms> Ich akzeptiere die Nutzungsbedingungen</label>
       <label><input type=checkbox id=n name=news> Newsletter abonnieren</label>
       <button type=submit>Kostenlos einloggen</button></form>""", "clicked", "Kostenlos einloggen", ["t"], ["n"]),
    "WIFIonICE": ("""
      <div><a href="#">Datenschutz</a><a href="#">Impressum</a>
       <button class="btn" onclick="window.sent=1">Jetzt kostenlos surfen</button></div>""", "clicked", "surfen", [], []),
    "Hotel nur Bestätigen": ("""
      <form onsubmit="window.sent=1;return false"><input type=hidden name=token value=x>
       <input type=checkbox id=agb><label for=agb>Ich habe die AGB gelesen und stimme zu</label>
       <input type=submit value="OK"></form>""", "clicked", "OK", ["agb"], []),
    "Hotel mit Zimmernummer": ("""
      <form><input name=room placeholder=Zimmer><input name=lastname placeholder=Nachname>
       <button type=submit>Anmelden</button></form>""", "needs_input", None, [], []),
    "Social-Login + Weiter": ("""
      <button onclick="window.fb=1">Mit Facebook anmelden</button>
      <button onclick="window.sent=1">Weiter ohne Konto</button>""", "clicked", "Weiter", [], []),
    "Premium vs kostenlos": ("""
      <a class="btn" href="#" onclick="window.pay=1">Premium kaufen</a>
      <a class="btn" href="#" onclick="window.sent=1">Kostenlos weiter</a>""", "clicked", "Kostenlos weiter", [], []),
    "Nur Werbung zustimmen": ("""
      <label><input type=checkbox id=ads> Ich stimme Werbung von Partnern zu</label>
      <button onclick="window.sent=1">Verbinden</button>""", "clicked", "Verbinden", [], ["ads"]),
    "Knopf als <div> (Skript-Seite)": ("""
      <div style="cursor:pointer" onclick="window.imp=1"><span>Impressum</span></div>
      <div id=go style="cursor:pointer"><div><span>Jetzt verbinden</span></div></div>
      <script>document.getElementById('go').addEventListener('click',()=>{window.sent=1})</script>""", "clicked", "Jetzt verbinden", [], []),
    "Schattenbereich": ("""
      <div id=h></div><script>var r=document.getElementById('h').attachShadow({mode:'open'});
      r.innerHTML='<label><input type=checkbox id=s> AGB akzeptieren</label><button>Kostenlos surfen</button>';
      r.querySelector('button').onclick=()=>{if(r.getElementById('s').checked)window.sent=1}</script>""", "clicked", "Kostenlos surfen", [], []),
    "Eingebetteter Rahmen": ("""
      <iframe srcdoc="<button onclick='parent.sent=1'>Weiter</button>"></iframe>""", "clicked", "Weiter", [], []),
    "Fließtext mit Hand": ("""<div style="cursor:pointer">Bitte akzeptieren Sie unsere sehr langen Bedingungen, bevor Sie diesen Dienst hier nutzen können.</div>""", "none", None, [], []),
    "Nichts Passendes": ("""<p>Bitte wenden Sie sich an die Rezeption.</p>""", "none", None, [], []),
}

fail = 0
with sync_playwright() as p:
    b = p.chromium.launch(executable_path="/usr/bin/google-chrome", args=["--no-sandbox"])
    pg = b.new_page()
    for name, (html, act, click, must_check, must_not) in PAGES.items():
        pg.set_content("<html><body>" + html + "</body></html>")
        pg.wait_for_timeout(150)
        r = json.loads(pg.evaluate(JS))
        ok = r["action"] == act
        if click: ok &= click.lower() in r.get("detail", "").lower()
        for cb in must_check: ok &= pg.evaluate(f"document.getElementById('{cb}').checked")
        for cb in must_not: ok &= not pg.evaluate(f"document.getElementById('{cb}').checked")
        if act == "clicked": ok &= bool(pg.evaluate("!!window.sent")) and not pg.evaluate("!!(window.fb||window.pay)")
        print(("OK   " if ok else "FAIL ") + f"{name}: {r}")
        fail += not ok
    b.close()
sys.exit(1 if fail else 0)
