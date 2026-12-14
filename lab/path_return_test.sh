#!/usr/bin/env bash
# Rückkehr einer Leitung bei Scheduler wlb (upstream #616 / xquic 94eca5a):
# A = breit, B = schmal („Mobilfunk“, sleepy). B schläft per IdleSleep ein, dann
# weckt ein Download mit 4 Verbindungen B auf. Vorher hängten sich alle Flows an
# die zurückkehrende Leitung – mit schmalem B bricht der Tunnel auf B ein.
#
#   lab/path_return_test.sh                 # Binary aus build/
#   MQVPN_BIN=/pfad/mqvpn lab/path_return_test.sh
#   HYBRID=false lab/path_return_test.sh    # ohne TCP boost (reine DATAGRAM-Flows)
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
HYBRID=${HYBRID:-true}
T=${T:-30}
export RATE_A=${RATE_A:-150mbit} DELAY_A=${DELAY_A:-8} RATE_B=${RATE_B:-30mbit} DELAY_B=${DELAY_B:-18}
PSK=$(cat /tmp/psk 2>/dev/null || $M --genkey)
SCREEN=/tmp/mqvpn_screen_off
cfg=/tmp/pr_client.conf

pkill -x mqvpn 2>/dev/null; sleep 1
bash "$D/setup.sh" >/tmp/pr_setup.log 2>&1 || { cat /tmp/pr_setup.log; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|; s|^Scheduler = .*|Scheduler = wlb|" /tmp/lat_s.conf
ip netns exec ls $M --config /tmp/lat_s.conf >/tmp/pr_server.log 2>&1 &
sleep 1
printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n\n[Auth]\nKey = %s\n\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n\n[Multipath]\nScheduler = wlb\nPath = ca\nPath = cb\nIdleSleep = true\n\n[Hybrid]\nEnabled = %s\n' \
    "$PSK" "$HYBRID" >$cfg
ip -n lc route replace 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
ip -n lc route replace 10.9.9.9/32 via 192.168.20.254 dev cb metric 200

start_client() {
    ip netns exec lc env MQVPN_SLEEP_AFTER_S=10 MQVPN_SLEEPY_IFACE=cb MQVPN_SCREEN_OFF_FILE=$SCREEN \
        $M --config $cfg >/tmp/pr_client_$1.log 2>&1 &
    for i in $(seq 1 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
    ip -n lc route replace 45.10.0.0/24 dev mqvpn0
}
measure() { # label -> Mittel der Sekunden 10..T, plus B-Anteil
    local b0 b1 f=/tmp/pr_iperf_${1// /_}.txt
    b0=$(ip -n lc -s link show cb | awk '/RX:/{getline; print $1}')
    ip netns exec lc iperf3 -c 45.10.0.10 -R -P 4 -t "$T" -i 1 --forceflush >"$f" 2>&1
    b1=$(ip -n lc -s link show cb | awk '/RX:/{getline; print $1}')
    awk -v t="$T" -v l="$1" -v bb=$((b1 - b0)) '/\[SUM\]/ && /sec/ && !/sender|receiver/ {
            split($2, a, "-"); s = a[1] + 0; if (s >= 10 && s < t) { sum += $6; n++ } }
        END { printf "%-22s Sekunde 10-%d: %5.1f Mbit/s  (über B: %.1f Mbit/s)\n", l, t, n ? sum / n : 0, bb * 8 / t / 1e6 }' \
        "$f"
}

echo "A ${RATE_A} + B ${RATE_B} (B schläft/kehrt zurück), wlb, TCP boost=$HYBRID, $($M --version 2>&1 | head -1)"
# 1) Vergleich: beide Leitungen wach
rm -f $SCREEN; start_client wach; sleep 3
measure "beide wach"
pkill -f "[m]qvpn --config $cfg"; sleep 2
# 2) B schläft, Download weckt B
touch $SCREEN; start_client schlaf; sleep 20
grep -q "idle sleep" /tmp/pr_client_schlaf.log && echo "B schläft: ja" || echo "B schläft: NEIN (Test ungültig)"
measure "B kehrt zurück"
pkill -f "[m]qvpn --config $cfg"; sleep 2
rm -f $SCREEN
pkill -x mqvpn 2>/dev/null
