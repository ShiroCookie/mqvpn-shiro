#!/usr/bin/env bash
# Zwei Regressionen der Leitungs-Logik (behoben in 1.5.1):
#   upload  PathHealth darf eine Leitung nicht parken, die nur hochlädt, während
#           der Download über die andere kommt (zählte nur Datenbytes, keine ACKs).
#   wake    IdleSleep: Aufwecken, während das Schließen noch läuft (3 x PTO), darf
#           die Leitung nicht 24 h liegen lassen. Hohe Laufzeit macht das Fenster groß.
#
#   lab/line_fix_test.sh [upload|wake]
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
W=/tmp/linefix; mkdir -p $W
SCREEN=$W/screen_off
[ -f $W/c.pem ] || openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout $W/k.pem -out $W/c.pem -days 5 -nodes -subj /CN=t 2>/dev/null

up() { # Client-Extra
    pkill -x mqvpn 2>/dev/null; sleep 1
    local psk; psk=$($M --genkey)
    bash "$D/setup.sh" >$W/setup.log 2>&1 || { cat $W/setup.log; exit 1; }
    printf '[Interface]\nTunName = mqvpn0\nListen = 0.0.0.0:4433\nSubnet = 10.0.0.0/24\n[TLS]\nCert = %s\nKey = %s\n[Auth]\nKey = %s\n[Multipath]\nScheduler = minrtt\n[Hybrid]\nEnabled = true\n' $W/c.pem $W/k.pem "$psk" >$W/s.conf
    printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n[Auth]\nKey = %s\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n[Multipath]\nScheduler = minrtt\nPath = ca\nPath = cb\nPathHealth = true\n%b\n[Hybrid]\nEnabled = true\n' "$psk" "${1:-}" >$W/c.conf
    ip netns exec ls $M --config $W/s.conf >$W/s.log 2>&1 &
    sleep 1
    ip netns exec lc env MQVPN_SLEEP_AFTER_S=5 MQVPN_SLEEPY_IFACE=cb MQVPN_SCREEN_OFF_FILE=$SCREEN \
        stdbuf -oL -eL $M --config $W/c.conf >$W/c.log 2>&1 &
    for _ in $(seq 1 60); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep .5; done
    ip -n lc route replace 45.10.0.0/24 dev mqvpn0
}
pkts() { ip -n lc -s link show cb | awk '/RX:/{getline;r=$2}/TX:/{getline;t=$2}END{print r+t}'; }

if [ "${1:-upload}" = upload ]; then
    rm -f $SCREEN
    RATE_A=20mbit DELAY_A=8 RATE_B=40mbit DELAY_B=20 JITTER_B=3 up
    ip netns exec li iperf3 -s -D -p 5202 >/dev/null 2>&1; sleep 8
    ip netns exec lc iperf3 -c 45.10.0.10 -p 5202 -R -b 5M -t 48 >/dev/null 2>&1 &
    sleep 2
    ip netns exec lc iperf3 -c 45.10.0.10 -P 2 -t 40 -J >$W/ul.json 2>&1
    n=$(grep -c "parking" $W/c.log)
    python3 -I -c 'import json,sys;print("Upload neben 5 Mbit/s Download:",round(json.load(open(sys.argv[1]))["end"]["sum_received"]["bits_per_second"]/1e6,1),"Mbit/s (geparkt:",sys.argv[2]+"x)")' $W/ul.json "$n"
    pkill -x iperf3
else
    touch $SCREEN
    RATE_A=40mbit DELAY_A=200 RATE_B=50mbit DELAY_B=200 up "IdleSleep = true"
    ip netns exec lc ping -i 0.5 -q 45.10.0.10 >/dev/null 2>&1 & P=$!
    for _ in $(seq 1 600); do grep -q "cb sleeps" $W/c.log && break; sleep .05; done
    sleep "${WAKE_AFTER:-5}"; rm -f $SCREEN; sleep 10
    a=$(pkts); sleep 20; b=$(pkts)
    echo "Bildschirm an ${WAKE_AFTER:-5} s nach dem Einschlafen: Pfad B $((b - a)) Pakete in 20 s (0 = Fehler)"
    grep -E "idle sleep|screen" $W/c.log | tail -4 | sed 's/^/  /'
    kill $P
fi
pkill -x mqvpn; sleep 1
