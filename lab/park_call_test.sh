#!/usr/bin/env bash
# Anruf, während der Mobilfunk parkt, und man verlässt das WLAN: längste Lücke im Ton.
# cb = „Mobilfunk“; Dateien stehen für Bildschirm und WLAN-Stärke (wie idle_park_test.sh).
#   lab/park_call_test.sh an|aus WARN [KBPS PAKET]   # WARN: so viele s vorher wird das WLAN schwach, 0 = nie
set -u
D=$(cd "$(dirname "$0")" && pwd); M=${MQVPN_BIN:-$D/../build/mqvpn}
SCR=$1; WARN=$2; KBPS=${3:-32}; export CALL_PKT=${4:-80}
W=$(mktemp -d); L=$W/c.log; export RATE_A=100mbit DELAY_A=8 RATE_B=100mbit DELAY_B=18
PSK=$($M --genkey)
bash "$D/setup.sh" >"$W/setup.log" 2>&1 || { cat "$W/setup.log"; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf
ip netns exec ls $M --config /tmp/lat_s.conf >"$W/s.log" 2>&1 & S=$!
sleep 1
printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n[Auth]\nKey = %s\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n[Multipath]\nScheduler = wlb\nPath = ca\nPath = cb\nIdleSleep = true\n[Hybrid]\nEnabled = true\n' "$PSK" >"$W/c.conf"
touch "$W/good"; [ "$SCR" = an ] || touch "$W/off"
ip netns exec lc env MQVPN_SLEEP_AFTER_S=4 MQVPN_SLEEPY_IFACE=cb MQVPN_SCREEN_OFF_FILE=$W/off MQVPN_AWAKE_GOOD_FILE=$W/good $M --config "$W/c.conf" >"$L" 2>&1 & C=$!
for i in $(seq 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
ip -n lc route replace 45.10.0.0/24 dev mqvpn0
for i in $(seq 80); do grep -q "cb sleeps" "$L" && break; sleep 0.5; done
ip netns exec li python3 -I "$D/callsim.py" reflect 7000 25 "$W/r.json" &
sleep 0.5; T0=$(date +%s.%N)
ip netns exec lc python3 -I "$D/callsim.py" call 45.10.0.10 7000 "$KBPS" 20 "$W/k.json" & K=$!
sleep $((12 - WARN)); [ "$WARN" = 0 ] || rm "$W/good"; sleep "$WARN"
B=$(ip -n lc -s link show cb | awk '/RX:/{getline; print $2}')
ip netns exec lra iptables -I INPUT -j DROP; wait $K
python3 -I - "$W/k.json" "$KBPS" "$CALL_PKT" "Bildschirm $SCR, Warnung ${WARN}s vorher" <<'P'
import json, sys
c = json.load(open(sys.argv[1])); ms = 8 * int(sys.argv[3]) / float(sys.argv[2])
got = {s for s, _ in c["down_delays"]}; gap = run = lost = 0
for s in range(c["sent"]):
    run = 0 if s in got else run + 1
    gap = max(gap, run); lost += s not in got
print(f"{sys.argv[4]}: längste Lücke {gap * ms / 1000:.2f} s, verloren {lost} von {c['sent']} ({sys.argv[2]} kbit/s)")
P
grep "idle sleep: waking" "$L" | sed 's/.*waking/    geweckt:/'
kill $C $S; wait 2>/dev/null; bash "$D/teardown.sh" >/dev/null 2>&1
