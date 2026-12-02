#!/usr/bin/env bash
# Hotel-WLAN unter Abendlast: Pfad A (ca) „zickt“ periodisch, Pfad B (cb, 5G) ist stabil.
# Misst mit dem Linux-Client (TCP boost an) Download (iperf3 -R, 4 Streams) und Ping
# durch den Tunnel – nur 5G, nur WLAN, Bonding. Extra-Client-Konfig per CLIENT_EXTRA
# (wird an [Multipath] angehängt), z. B. CLIENT_EXTRA="PathHealth = true".
#
#   FLAKY=4,4,120,4 lab/flaky_test.sh            # 4 s gut, 4 s schlecht: +0..120 ms, 4 % Verlust
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
T=${T:-30}
export RATE_A=${RATE_A:-40mbit} DELAY_A=${DELAY_A:-8} JITTER_A=${JITTER_A:-2}
export RATE_B=${RATE_B:-50mbit} DELAY_B=${DELAY_B:-18} JITTER_B=${JITTER_B:-3}
export EXTRA_A="FLAKY=${FLAKY:-4,4,120,4}"
PSK=$(cat /tmp/psk 2>/dev/null || $M --genkey)

pkill -x mqvpn 2>/dev/null; sleep 1
bash "$D/setup.sh" >/tmp/flaky_setup.log 2>&1 || { cat /tmp/flaky_setup.log; exit 1; }
cat /tmp/flaky_setup.log | tail -1
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf 2>/dev/null
sed -i '/^AdaptiveBacklog/d' /tmp/lat_s.conf
sed -i "s/^\[Multipath\]\$/[Multipath]\nAdaptiveBacklog = ${SRV_BACKLOG:-true}/" /tmp/lat_s.conf
grep -q AllowClientScheduler /tmp/lat_s.conf || sed -i 's/^\[Multipath\]$/[Multipath]\nAllowClientScheduler = true/' /tmp/lat_s.conf
ip netns exec ls env MQVPN_BACKLOG_DEBUG=${BACKLOG_DEBUG:-} $M --config /tmp/lat_s.conf >/tmp/flaky_server.log 2>&1 &
sleep 1

run() { # label, paths...
    local label=$1; shift
    local cfg=/tmp/flaky_client.conf
    {
        printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n\n[Auth]\nKey = %s\n\n' "$PSK"
        printf '[Interface]\nTunName = mqvpn0\nLogLevel = %s\nReconnect = true\nManageRoutes = false\n\n' "${LOGLEVEL:-warn}"
        printf '[Multipath]\nScheduler = %s\n' "${SCHED:-wlb}"
        for p in "$@"; do printf 'Path = %s\n' "$p"; done
        [ -n "${CLIENT_EXTRA:-}" ] && printf '%b\n' "$CLIENT_EXTRA"
        printf "\n[Hybrid]\nEnabled = true\n\n[Reorder]\nEnabled = %s\n" "${REORDER:-true}"
    } >$cfg
    ip -n lc route replace 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
    ip -n lc route replace 10.9.9.9/32 via 192.168.20.254 dev cb metric 200
    ip netns exec lc $M --config $cfg >/tmp/flaky_client_$label.log 2>&1 &
    for i in $(seq 1 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
    sleep 3
    ip -n lc route replace 45.10.0.0/24 dev mqvpn0
    if [ "${MEASURE:-download}" = call ]; then
        # Videocall: 1,5 Mbit/s in beide Richtungen; LOAD=1 = Download nebenher
        ip netns exec li env CALL_PKT=${CALL_PKT:-1000} python3 -I "$D/callsim.py" reflect 5004 $((T + 3)) /tmp/call_refl.json &
        local rp=$!
        sleep 0.5
        [ -n "${LOAD:-}" ] && ip netns exec lc iperf3 -c 45.10.0.10 -R -P 4 -t $((T + 2)) >/dev/null 2>&1 &
        ip netns exec lc env CALL_PKT=${CALL_PKT:-1000} python3 -I "$D/callsim.py" call 45.10.0.10 5004 ${CALL_KBPS:-1500} $T /tmp/call_caller.json
        wait $rp
        printf '%-10s Videocall%s\n' "$label" "${LOAD:+ + Download}"
        python3 -I "$D/callsum.py" /tmp/call_refl.json /tmp/call_caller.json
        grep -E "parking" /tmp/flaky_client_$label.log | head -3 | sed 's/^/           /'
        pkill -f "[m]qvpn --config $cfg"; pkill -x iperf3; ip netns exec li iperf3 -s -D >/dev/null 2>&1; sleep 2
        return
    fi
    ip netns exec lc ping -c $((T * 5)) -i 0.2 -D 45.10.0.10 >/tmp/flaky_ping_$label.txt 2>&1 &
    local pp=$!
    local dl
    dl=$(ip netns exec lc iperf3 -c 45.10.0.10 -R -P 4 -t $T -J 2>/dev/null | python3 -c '
import json,sys
j=json.load(sys.stdin); iv=[round(i["sum"]["bits_per_second"]/1e6) for i in j["intervals"]]
print(round(j["end"]["sum_received"]["bits_per_second"]/1e6,1), "| min/s", min(iv), "| je s:", " ".join(map(str,iv)))' 2>/dev/null)
    wait $pp
    local pg
    pg=$(grep -oE "= [0-9./]+ ms" /tmp/flaky_ping_$label.txt | sed 's/= //')
    printf '%-10s Download %s\n           Ping min/avg/max/mdev %s, Verlust %s\n' "$label" "${dl:-FEHLER}" "${pg:-?}" \
        "$(grep -oE '[0-9.]+% packet loss' /tmp/flaky_ping_$label.txt)"
    pkill -f "[m]qvpn --config $cfg"; sleep 2
}

echo "A (WLAN) $RATE_A ${DELAY_A}ms, zickt: $EXTRA_A | B (5G) $RATE_B ${DELAY_B}ms | ${T}s je Lauf | ${CLIENT_EXTRA:-ohne Extra}"
for what in ${RUNS:-5g wlan bond}; do
    case $what in
        5g) run 5g cb ;;
        wlan) run wlan ca ;;
        bond) run bond ca cb ;;
    esac
done
