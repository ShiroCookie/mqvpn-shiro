#!/usr/bin/env bash
# Obergrenze: zwei Pfade ohne Ratenlimit. Server-Config wie vom offiziellen install.sh
# (Hybrid + Reorder an). Varianten per HYB=0/1. Misst Mbit/s und CPU-Zeit der Prozesse.
set -u
M=${MQVPN_BIN:-$(cd "$(dirname "$0")/.." && pwd)/build/mqvpn}; W=$(mktemp -d)
HYB=${HYB:-0}; P=${P:-4}; T=${T:-10}; DIR=${DIR:--R}
cleanup() { pkill -f "$M" 2>/dev/null; pkill iperf3 2>/dev/null; sleep 1; ip netns del ms 2>/dev/null; ip netns del mc 2>/dev/null; }
cleanup
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout $W/k -out $W/c -days 2 -nodes -subj /CN=t 2>/dev/null
PSK=$($M --genkey)
ip netns add ms; ip netns add mc
for p in a b; do ip link add c$p type veth peer name s$p; ip link set c$p netns mc; ip link set s$p netns ms; done
ip -n mc addr add 192.168.10.1/24 dev ca; ip -n ms addr add 192.168.10.2/24 dev sa
ip -n mc addr add 192.168.20.1/24 dev cb; ip -n ms addr add 192.168.20.2/24 dev sb
for n in mc ms; do ip -n $n link set lo up; ip netns exec $n sysctl -qw net.ipv4.conf.all.rp_filter=0 net.ipv4.conf.default.rp_filter=0; done
for i in ca cb; do ip -n mc link set $i up; done; for i in sa sb; do ip -n ms link set $i up; done
ip -n ms addr add 192.168.10.2/32 dev lo 2>/dev/null
ip -n mc route add 192.168.10.2/32 via 192.168.20.2 dev cb metric 50
cat > $W/s.conf <<EOF
[Interface]
TunName = mqvpn0
Listen = 0.0.0.0:4433
Subnet = 10.0.0.0/24
LogLevel = warn
[TLS]
Cert = $W/c
Key = $W/k
[Auth]
Key = $PSK
[Multipath]
Scheduler = wlb
[Hybrid]
Enabled = true
[Reorder]
Enabled = true
EOF
cat > $W/c.conf <<EOF
[Server]
Address = 192.168.10.2:4433
Insecure = true
[Auth]
Key = $PSK
[Interface]
LogLevel = warn
[Multipath]
Scheduler = wlb
Path = ca
Path = cb
EOF
if [ "$HYB" = 1 ]; then printf '[Hybrid]\nEnabled = true\nTcp = auto\n' >> $W/c.conf; fi
ip netns exec ms $M --config $W/s.conf >$W/s.log 2>&1 & SP=$!
sleep 2
ip netns exec mc $M --config $W/c.conf >$W/c.log 2>&1 & CP=$!
for i in $(seq 1 30); do ip netns exec mc ping -c1 -W1 10.0.0.1 >/dev/null 2>&1 && break; sleep 0.5; done
ip netns exec ms iperf3 -s -B 10.0.0.1 -D -1 >/dev/null 2>&1; sleep 0.5
t0s=$(awk '{print $14+$15}' /proc/$SP/stat); t0c=$(awk '{print $14+$15}' /proc/$CP/stat)
R=$(ip netns exec mc iperf3 -c 10.0.0.1 $DIR -P $P -t $T -J 2>/dev/null | python3 -c 'import json,sys;d=json.load(sys.stdin)["end"];print(round(d["sum_received"]["bits_per_second"]/1e6))' 2>/dev/null)
t1s=$(awk '{print $14+$15}' /proc/$SP/stat); t1c=$(awk '{print $14+$15}' /proc/$CP/stat)
HZ=$(getconf CLK_TCK)
echo "HYB=$HYB DIR=${DIR:-upload} P=$P: ${R:-FEHLER} Mbit/s | CPU Server $(( (t1s-t0s)*100/HZ/T ))% Client $(( (t1c-t0c)*100/HZ/T ))% | Threads Server: $(ls /proc/$SP/task | wc -l)"
grep -i -E "error|warn" $W/s.log $W/c.log | head -3
cleanup
