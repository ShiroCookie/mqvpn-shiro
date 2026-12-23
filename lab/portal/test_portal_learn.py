#!/usr/bin/env python3
"""Learning mode in Chrome (Playwright): records clicks on a made-up two-page portal
with android/app/src/main/assets/portal_record.js, then replays them with
portal_replay.js the way PortalService does (one page at a time, cursor)."""
import functools, http.server, json, pathlib, sys, tempfile, threading
from playwright.sync_api import sync_playwright

A = pathlib.Path(__file__).resolve().parents[2] / "android/app/src/main/assets"
DOM = (A / "portal_dom.js").read_text() + "\n"
REC = DOM + (A / "portal_record.js").read_text()
REP = DOM + (A / "portal_replay.js").read_text()
ACC = DOM + (A / "portal_accept.js").read_text()
PAGES = {
    "p1.html": """<html><body><style>.box input{opacity:0;position:absolute;width:0;height:0}</style>
<form action="p2.html"><label class="box"><input type="checkbox" name="agb" id="agb"><span>Ich akzeptiere die AGB</span></label>
<label class="box"><input type="checkbox" name="news" id="news"><span>Newsletter</span></label>
<input name="code" id="code" placeholder="optional">
<button type="submit" onclick="if(!document.getElementById('agb').checked){window.blocked=1;return false}">Weiter</button>
</form></body></html>""",
    "p2.html": """<html><body><p>Fast geschafft</p><a href="ok.html">Jetzt kostenlos surfen</a> <a href="#">Impressum</a></body></html>""",
    # like a supermarket portal: built by a script, no real buttons, same page throughout
    "spa.html": """<html><body><div id=root></div><script>
var root=document.getElementById('root').attachShadow({mode:'open'});
function scene(t,next){root.innerHTML='<div class=b style="cursor:pointer"><p>'+t+'</p></div>';
 root.querySelector('.b').addEventListener('click',next);}
setTimeout(()=>scene('Akzeptieren',()=>setTimeout(()=>scene('Jetzt online gehen',()=>{root.innerHTML='fertig';window.online=1}),300)),300);
</script></body></html>""",
    "ok.html": "<html><body>online</body></html>",
}

d = tempfile.mkdtemp()
for n, h in PAGES.items():
    pathlib.Path(d, n).write_text(h)
srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(http.server.SimpleHTTPRequestHandler, directory=d))
threading.Thread(target=srv.serve_forever, daemon=True).start()
base = f"http://127.0.0.1:{srv.server_port}/"

fail = 0
def check(name, ok, extra=""):
    global fail
    print(("OK   " if ok else "FAIL ") + name + (f": {extra}" if extra else ""))
    fail += not ok

with sync_playwright() as p:
    b = p.chromium.launch(executable_path="/usr/bin/google-chrome", args=["--no-sandbox"])
    # --- learn
    pg = b.new_page()
    steps, typed = [], []
    pg.expose_function("__rec", lambda h, j: steps.append(dict(json.loads(j), host=h)))
    pg.expose_function("__typed", lambda h: typed.append(h))
    pg.add_init_script("window.MqvpnLearn={click:(h,j)=>window.__rec(h,j),typed:h=>window.__typed(h)};")
    pg.on("load", lambda _: pg.evaluate(REC))
    pg.goto(base + "p1.html")
    pg.evaluate(REC)
    pg.click("text=Ich akzeptiere die AGB")      # styled box: the label is what you tap
    pg.click("text=Newsletter"); pg.click("text=Newsletter")  # on and off again
    pg.click("text=Weiter")
    pg.wait_for_url("**/p2.html*")
    pg.evaluate(REC)
    pg.click("text=Jetzt kostenlos surfen")
    pg.wait_for_url("**/ok.html")
    pg.wait_for_timeout(300)
    check("recorded", len(steps) >= 3, json.dumps([(s["tag"], s.get("text") or s.get("name"), s.get("checked")) for s in steps]))
    check("nothing typed", not typed)
    # tidy as PortalRecipes.tidy: one entry per box, last state
    out = []
    for s in steps:
        key = {k: v for k, v in s.items() if k != "checked"}
        same = [i for i, o in enumerate(out) if s.get("checked") is not None and {k: v for k, v in o.items() if k != "checked"} == key]
        if same: out[same[0]] = s
        elif not out or out[-1] != s: out.append(s)
    check("tidy", [(s["name"] or s["text"], s["checked"]) for s in out] ==
          [("agb", True), ("news", False), ("Weiter", None), ("Jetzt kostenlos surfen", None)], str(out))

    # --- replay, PortalService-style
    pg2 = b.new_page()
    pg2.goto(base + "p1.html")
    cursor = 0
    for _ in range(4):
        if cursor >= len(out): break
        r = json.loads(pg2.evaluate(REP.replace("__STEPS__", json.dumps(out[cursor:]))))
        cursor += r["done"]
        pg2.wait_for_load_state("load"); pg2.wait_for_timeout(400)
    check("replayed to the end", pg2.url.endswith("ok.html") and cursor == len(out), f"{pg2.url} cursor {cursor}")

    # --- typing is noticed (never the text)
    pg3 = b.new_page()
    typed.clear()
    pg3.expose_function("__rec", lambda h, j: None)
    pg3.expose_function("__typed", lambda h: typed.append(h))
    pg3.add_init_script("window.MqvpnLearn={click:(h,j)=>window.__rec(h,j),typed:h=>window.__typed(h)};")
    pg3.goto(base + "p1.html"); pg3.evaluate(REC)
    pg3.fill("#code", "1234"); pg3.type("#code", "5")
    pg3.wait_for_timeout(300)
    check("typing noticed", bool(typed))

    # --- page changed: learned button gone
    pg4 = b.new_page()
    pg4.set_content("<button>Anders</button>")
    r = json.loads(pg4.evaluate(REP.replace("__STEPS__", json.dumps(out[2:]))))
    check("missing button = 0 done", r["done"] == 0)

    # --- script-built page without real buttons: learn, replay, and accept without learning
    pg5 = b.new_page()
    spa = []
    pg5.expose_function("__rec", lambda h, j: spa.append(dict(json.loads(j), host=h)))
    pg5.expose_function("__typed", lambda h: None)
    pg5.add_init_script("window.MqvpnLearn={click:(h,j)=>window.__rec(h,j),typed:h=>window.__typed(h)};")
    pg5.goto(base + "spa.html"); pg5.evaluate(REC)
    pg5.click("text=Akzeptieren"); pg5.click("text=Jetzt online gehen"); pg5.wait_for_timeout(300)
    check("script page recorded", [s["text"] for s in spa] == ["Akzeptieren", "Jetzt online gehen"], str([(s["tag"], s["text"]) for s in spa]))
    pg6 = b.new_page(); pg6.goto(base + "spa.html"); pg6.wait_for_timeout(600)
    print("     ", pg6.evaluate(DOM + "window.__mqvpnDom.describe();"))
    cursor = 0
    for _ in range(5):
        if cursor >= len(spa): break
        cursor += json.loads(pg6.evaluate(REP.replace("__STEPS__", json.dumps(spa[cursor:]))))["done"]
        pg6.wait_for_timeout(600)
    check("script page replayed", pg6.evaluate("!!window.online"), f"cursor {cursor}")
    pg7 = b.new_page(); pg7.goto(base + "spa.html"); pg7.wait_for_timeout(600)
    for _ in range(3):
        print("     ", pg7.evaluate(ACC)); pg7.wait_for_timeout(600)
    check("script page accepted without learning", pg7.evaluate("!!window.online"))
    b.close()
srv.shutdown()
sys.exit(1 if fail else 0)
