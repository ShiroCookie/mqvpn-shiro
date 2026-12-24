#!/usr/bin/env python3
"""Root-Helfer der Linux-GUI im Labor (netns lc): gleiches Apply meldet den Status,
Ausnahme-Route kommt nach einem Leitungsabriss zurück, Kill-Switch ohne Lücke beim Neustart.

  lab/setup.sh + Server laufen (Schlüssel = PSK), Default-Routen in lc gesetzt, dann:
  python3 -I lab/gui_supervisor_test.py MQVPN_GUI MQVPN PSK
"""
import json, subprocess, sys, threading, time

GUI, MQVPN, PSK = sys.argv[1:4]
ev, t0, fails = [], time.time(), 0


def ns(cmd):
    return subprocess.run(["ip", "netns", "exec", "lc", "sh", "-c", cmd], capture_output=True, text=True).stdout.strip()


def check(what, ok, more=""):
    global fails
    fails += not ok
    print(("ok     " if ok else "FEHLER ") + what, more)


p = subprocess.Popen(["ip", "netns", "exec", "lc", GUI, "supervise"], stdin=subprocess.PIPE,
                     stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
threading.Thread(target=lambda: [ev.append((time.time() - t0, l.strip())) for l in p.stdout], daemon=True).start()
S = dict(server="10.9.9.9:4433", key=PSK, server_name="", pin="", insecure=True, dns="", scheduler="wlb",
         tcp_boost=True, reorder=True, path_health=True, selected=["ca", "cb"], auto_new=False, excluded=[],
         mqvpn_path=MQVPN, tun_name="mqvpn0", split_routes="", bypass="203.0.113.50, 192.168.10.0/24",
         theme="system", kill_switch=False, backup=[])


def apply(**kw):
    S.update(kw)
    p.stdin.write(json.dumps(dict(cmd="apply", settings=S)) + "\n")
    p.stdin.flush()


def status():
    return [json.loads(l) for _, l in ev if l.startswith("{") and '"status"' in l]


def wait_connected(sec=20):
    for _ in range(sec * 10):
        if status() and status()[-1]["state"] == "connected":
            return True
        time.sleep(0.1)
    return False


apply()
check("verbunden", wait_connected(), "" if status()[-1]["state"] == "connected" else str(ev[-6:]))
n = len(status())
apply()
time.sleep(2)
check("gleiches Apply meldet den Status", len(status()) > n and status()[-1]["state"] == "connected")

R = "ip route show 203.0.113.50"
check("eigenes LAN bleibt unangetastet", "via" not in ns("ip route show 192.168.10.0/24"))
d = ns("ip route show default dev ca")
ns(f"ip link set ca down; ip link set ca up; ip route replace {d} dev ca")
gone = not ns(R)
time.sleep(8)
check("Ausnahme-Route nach Leitungsabriss wieder da", gone and "dev ca" in ns(R), ns(R))

apply(bypass="", kill_switch=True)
time.sleep(1)
wait_connected()
time.sleep(1)
# Zähler im Router: kommt etwas an, das nicht zum Server geht?
subprocess.run("ip netns exec lra iptables -I PREROUTING -t mangle -i ra1 -d 172.16.10.2", shell=True)
leak = "ip netns exec lra iptables -t mangle -nvxL PREROUTING | awk '/172.16.10.2/{print $1}'"
ns("(for i in $(seq 1 200); do ping -c1 -W1 -I ca 172.16.10.2 >/dev/null 2>&1 & sleep 0.05; done) >/dev/null 2>&1 &")
time.sleep(1)
apply(scheduler="minrtt")  # voller Neustart
time.sleep(12)
got = int(subprocess.run(leak, shell=True, capture_output=True, text=True).stdout.split()[0])
check("Kill-Switch: nichts am Tunnel vorbei beim Neustart", got == 0, f"({got} Pakete)")
check("danach wieder verbunden", wait_connected())
check("Verkehr im Tunnel geht", "1 received" in ns("ping -c1 -W2 -I mqvpn0 10.0.0.1"))

p.stdin.write('{"cmd":"stop"}\n')
p.stdin.flush()
time.sleep(4)
check("nach Trennen ist die Sperre weg", "MQVPN" not in ns("iptables -S"))
apply()
wait_connected()
pid = subprocess.run(["pgrep", "-f", GUI + " supervise"], capture_output=True, text=True).stdout.split()[-1]
subprocess.run(["kill", pid])
time.sleep(5)
check("Helfer per SIGTERM beendet: aufgeräumt", "MQVPN" not in ns("iptables -S") and not ns("ip -br link show mqvpn0 2>/dev/null"))
for l in [l for _, l in ev if "Kill-Switch" in l or "Ausnahme" in l][:8]:
    print("  ", l[:150])
sys.exit(fails > 0)
