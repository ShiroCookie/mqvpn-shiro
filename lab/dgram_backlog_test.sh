#!/usr/bin/env bash
# DATAGRAM-Rückstau: kürzere Werte für AdaptiveBacklog (Anlass: upstream #650).
# Je Variante „ms:Mindestpakete“ (MQVPN_DGRAM_MS / MQVPN_DGRAM_MIN, Client + Server)
# ein Download durch den DATAGRAM-Weg und daneben ein Ping mit 50 Hz.
#   LOAD=tcp  TCP ohne Hybrid (staukontrolliert, wie QUIC/YouTube im Tunnel)
#   LOAD=udp  UDP-Flut über der Leitungskapazität (UDP=…), immer runter
# Varianten laufen abwechselnd, RUNS Durchgänge; Zeile = Median der Läufe.
#
#   RATE_A=100mbit DELAY_A=5 PATHS=a VARIANTS="20:64 5:16" lab/dgram_backlog_test.sh
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn} # muss „mqvpn“ heißen (pkill -x)
T=${T:-8}; RUNS=${RUNS:-3}; LOAD=${LOAD:-tcp}; UDP=${UDP:-150M}; P=${P:-1}; PATHS=${PATHS:-ab}; DIR=${DIR:--R}
VARIANTS=${VARIANTS:-20:64 10:32 5:16}
export RATE_A=${RATE_A:-50mbit} DELAY_A=${DELAY_A:-10} JITTER_A=${JITTER_A:-0}
export RATE_B=${RATE_B:-20mbit} DELAY_B=${DELAY_B:-40} JITTER_B=${JITTER_B:-0}
W=$(mktemp -d); trap 'pkill -x mqvpn; rm -rf "$W"' EXIT
pkill -x mqvpn
bash "$D/setup.sh" >"$W/setup" 2>&1 || { cat "$W/setup"; exit 1; }
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout "$W/k.pem" -out "$W/c.pem" -days 5 -nodes -subj /CN=t 2>/dev/null
PSK=$($M --genkey); SCHED=${SCHED:-wlb}
common="[Auth]\nKey = $PSK\n[Multipath]\nScheduler = $SCHED\n"
printf "[Interface]\nTunName = mqvpn0\nListen = 0.0.0.0:4433\nSubnet = 10.0.0.0/24\nLogLevel = info\n[TLS]\nCert = $W/c.pem\nKey = $W/k.pem\n$common[Hybrid]\nEnabled = false\n[Reorder]\nEnabled = true\n" >"$W/s.conf"
printf "[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n$common" >"$W/c.conf"
[[ $PATHS == *a* ]] && echo "Path = ca" >>"$W/c.conf"
[[ $PATHS == *b* ]] && echo "Path = cb" >>"$W/c.conf"
printf "[Hybrid]\nEnabled = false\n[Reorder]\nEnabled = true\n" >>"$W/c.conf"
echo "# $LOAD ${DIR:-hoch} Pfade $PATHS, A $RATE_A ${DELAY_A}+${JITTER_A} ms, B $RATE_B ${DELAY_B}+${JITTER_B} ms, $SCHED, ${RUNS}x${T}s"
for _ in $(seq "$RUNS"); do for v in $VARIANTS; do
    e="MQVPN_DGRAM_MS=${v%:*} MQVPN_DGRAM_MIN=${v#*:}"
    ip netns exec ls env $e "$M" --config "$W/s.conf" >"$W/s.log" 2>&1 &
    sleep 0.5
    ip netns exec lc env $e "$M" --config "$W/c.conf" >"$W/c.log" 2>&1 &
    for _ in $(seq 40); do ip -n lc route replace 45.10.0.0/24 dev mqvpn0 2>/dev/null && break; sleep 0.25; done
    sleep 1.5
    if [ "$LOAD" = udp ]; then
        # nicht -R: kommt die iperf3-Begrüßung nach den ersten Daten an, bricht es ab
        ip netns exec lc iperf3 -s -1 >/dev/null 2>&1 &
        sleep 0.3
        ip netns exec li iperf3 -c 10.0.0.2 -u -b "$UDP" -t $((T + 2)) -O 2 -J >"$W/ip.json" 2>/dev/null &
    else
        ip netns exec lc iperf3 -c 45.10.0.10 $DIR -P "$P" -t $((T + 2)) -O 2 -J >"$W/ip.json" 2>/dev/null &
    fi
    ipf=$!
    sleep 2.2
    ip netns exec lc ping -c $((T * 50 - 25)) -i 0.02 45.10.0.10 >"$W/ping" 2>&1
    wait $ipf
    python3 -I - "$v" "$W" <<'PY' | tee -a "$W/res" >/dev/null
import json, re, sys
v, w = sys.argv[1:]
t = open(w + "/ping").read()
r = sorted(float(x) for x in re.findall(r"time=([0-9.]+)", t))
p = lambda q: r[min(len(r) - 1, int(q * len(r)))] if r else float("nan")
l = re.search(r"([0-9.]+)% packet loss", t)
try:
    e = json.load(open(w + "/ip.json"))["end"]
    if "sum_received" in e and "jitter_ms" not in e.get("sum", {}):
        m = e["sum_received"]["bits_per_second"] / 1e6; x = e["sum_sent"].get("retransmits", 0)
    else:
        s = e["sum"]; m = s["bits_per_second"] / 1e6 * (1 - s["lost_percent"] / 100); x = s["lost_percent"]
except Exception:
    m = x = float("nan")
print(v, m, p(.5), p(.95), float(l.group(1)) if l else 100, x)
PY
    [ -z "${MQVPN_BACKLOG_DEBUG:-}" ] || for l in s c; do # Grenzen: letzte drei Werte
        echo "  $v $l: $(grep -o 'backlog caps.*' "$W/$l.log" | tail -3 | tr '\n' ';')"; done
    pkill -x mqvpn; while pgrep -x mqvpn >/dev/null; do sleep 0.1; done
done; done
python3 -I - "$W/res" <<'PY'
import collections, statistics as s, sys
d = collections.OrderedDict()
for z in open(sys.argv[1]):
    v, *n = z.split(); d.setdefault(v, []).append([float(x) for x in n])
print("ms:min    Mbit/s (min-max)      p50 (min-max)    p95  Verlust%  Retr/UDP-Verl%")
for v, a in d.items():
    c = list(zip(*a)); md = [s.median(x) for x in c]
    print(f"{v:8} {md[0]:6.1f} ({min(c[0]):.1f}-{max(c[0]):.1f})  {md[1]:6.1f} ({min(c[1]):.0f}-{max(c[1]):.0f}) {md[2]:6.1f} {md[3]:6.1f} {md[4]:9.1f}")
PY
