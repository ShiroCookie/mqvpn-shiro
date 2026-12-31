#!/usr/bin/env python3
"""Root-Helfer der Linux-GUI: „Übernehmen“ und „Trennen“ wirken sofort, auch wenn der DNS nicht antwortet
(vorher blockierte die Namensauflösung ihn ~20 s), und die neue Konfig enthält die neuen Werte.

Eigener Netns lxg, Ersatz-Client statt mqvpn, kein Server nötig. Als root:
  python3 -I lab/gui_apply_test.py MQVPN_GUI
"""
import json, os, shutil, subprocess, sys, threading, time

GUI, NS, D = os.path.abspath(sys.argv[1]), "lxg", "/usr/local/lib/lxg-test"
FAKE = f"""#!/bin/sh
cp "$2" {D}/conf
echo "[INF] state: TUNNEL_READY → ESTABLISHED"
trap 'exit 0' TERM; while :; do sleep 0.1; done
"""
ev, fails = [], 0


def sh(c):
    return subprocess.run(c, shell=True, capture_output=True, text=True)


def check(what, ok, more=""):
    global fails
    fails += not ok
    print(("ok     " if ok else "FEHLER ") + what, more)


def state(want, since, sec=30):
    """Sekunden, bis nach `since` der Zustand kommt."""
    while time.time() - since < sec:
        for t, l in ev:
            if t >= since and l.startswith("{") and json.loads(l).get("state") == want:
                return t - since
        time.sleep(0.02)
    return 99.0


try:
    os.makedirs(D, 0o755)
    os.makedirs(f"/etc/netns/{NS}")
    open(f"{D}/client", "w").write(FAKE)
    os.chmod(f"{D}/client", 0o755)
    # antwortet nie: die Adresse liegt an einem Dummy-Nachbarn
    open(f"/etc/netns/{NS}/resolv.conf", "w").write("nameserver 192.0.2.77\n")
    sh(f"ip netns add {NS}; ip link add lxg0 type veth peer name lxg1; ip link set lxg0 netns {NS}; "
       f"ip link set lxg1 up; ip -n {NS} addr add 192.0.2.2/24 dev lxg0; ip -n {NS} link set lxg0 up; "
       f"ip -n {NS} neigh add 192.0.2.77 lladdr 02:00:00:00:00:77 dev lxg0")
    p = subprocess.Popen(["ip", "netns", "exec", NS, "sh", "-c",
                          f"mkdir -p /run/mqvpn-gui; mount -t tmpfs none /run/mqvpn-gui; exec '{GUI}' supervise"],
                         stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    threading.Thread(target=lambda: [ev.append((time.time(), l.strip())) for l in p.stdout], daemon=True).start()
    S = dict(server="vpn.example.org:8443", key="abc=", dns="1.1.1.1", selected=["lxg0"], auto_new=False,
             mqvpn_path=f"{D}/client", bypass="wg.example.org")

    def send(**m):
        t = time.time()
        p.stdin.write(json.dumps(m) + "\n")
        p.stdin.flush()
        return t

    t = state("connected", send(cmd="apply", settings=S))
    check("verbindet sofort", t < 3, f"{t:.1f} s")
    S["dns"] = "9.9.9.9"
    t0 = send(cmd="apply", settings=S)
    t = state("reconnecting", t0)
    check("Übernehmen wirkt sofort", t < 1, f"{t:.1f} s")
    state("connected", t0)
    check("neuer DNS in der Konfig", "DNS = 9.9.9.9\n" in open(f"{D}/conf").read())
    t = state("stopped", send(cmd="stop"))
    check("Trennen wirkt sofort", t < 1, f"{t:.1f} s")
    p.stdin.close()
    p.wait(40)
finally:
    sh(f"ip netns del {NS}; ip link del lxg1")
    shutil.rmtree(D, True)
    shutil.rmtree(f"/etc/netns/{NS}", True)
sys.exit(fails > 0)
