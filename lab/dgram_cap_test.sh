#!/usr/bin/env bash
# DATAGRAM-Rückstau (upstream #447): ein UDP-Strom über der Leitungskapazität
# (iperf3 -u, Download durch den Server) und daneben ein Ping mit 50 Hz.
# Vergleicht die feste Grenze von upstream (CAPS="256") mit der zeitbasierten
# (CAPS="0" = 30 ms der Rate). MQVPN_DGRAM_CAP gilt für Client und Server.
#
#   RATE_A=50mbit DELAY_A=10 RATE_B=20mbit DELAY_B=40 UDP=100M lab/dgram_cap_test.sh
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
T=${T:-20}
UDP=${UDP:-100M}
export RATE_A=${RATE_A:-50mbit} DELAY_A=${DELAY_A:-10} RATE_B=${RATE_B:-20mbit} DELAY_B=${DELAY_B:-40}
PSK=$(cat /tmp/psk 2>/dev/null || $M --genkey)

bash "$D/setup.sh" >/tmp/dcap_setup.log 2>&1 || { cat /tmp/dcap_setup.log; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf 2>/dev/null
echo "A $RATE_A ${DELAY_A}ms + B $RATE_B ${DELAY_B}ms, UDP $UDP runter, ${T}s, Scheduler ${SCHED:-minrtt}"

for cap in ${CAPS:-256 0}; do
    pkill -x mqvpn 2>/dev/null; sleep 1
    ip netns exec ls env MQVPN_DGRAM_CAP=$cap $M --config /tmp/lat_s.conf >/tmp/dcap_server.log 2>&1 &
    sleep 1
    cfg=/tmp/dcap_client.conf
    printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n\n[Auth]\nKey = %s\n\n[Interface]\nTunName = mqvpn0\nLogLevel = warn\nManageRoutes = false\n\n[Multipath]\nScheduler = %s\nPath = ca\nPath = cb\n\n[Hybrid]\nEnabled = true\n' \
        "$PSK" "${SCHED:-minrtt}" >$cfg
    ip -n lc route replace 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
    ip -n lc route replace 10.9.9.9/32 via 192.168.20.254 dev cb metric 200
    ip netns exec lc env MQVPN_DGRAM_CAP=$cap $M --config $cfg >/tmp/dcap_client.log 2>&1 &
    for i in $(seq 1 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
    sleep 3
    ip -n lc route replace 45.10.0.0/24 dev mqvpn0
    ip netns exec lc ping -c $((T * 50 - 100)) -i 0.02 45.10.0.10 >/tmp/dcap_ping.txt 2>&1 &
    pp=$!
    sleep 1
    gp=$(ip netns exec lc iperf3 -c 45.10.0.10 -u -b $UDP -R -t $((T - 3)) -J 2>/dev/null | python3 -c '
import json,sys
j=json.load(sys.stdin)["end"]["sum"]
print("%.1f Mbit/s, UDP-Verlust %.0f %%" % (j["bits_per_second"]/1e6*(1-j["lost_percent"]/100), j["lost_percent"]))' 2>/dev/null)
    wait $pp
    pg=$(python3 -c '
import re,sys
t=open("/tmp/dcap_ping.txt").read()
r=sorted(float(x) for x in re.findall(r"time=([0-9.]+)",t))
loss=re.search(r"([0-9.]+)% packet loss",t)
p=lambda q: r[min(len(r)-1,int(q*len(r)))] if r else 0
print("Ping p50 %.0f p95 %.0f ms, Verlust %s %%" % (p(.5),p(.95),loss.group(1) if loss else "?"))')
    printf '%-10s %s | %s\n' "$([ $cap = 0 ] && echo zeitbasiert || echo fest $cap)" "${gp:-FEHLER}" "$pg"
    pkill -f "[m]qvpn --config $cfg"; sleep 1
done
pkill -x mqvpn
