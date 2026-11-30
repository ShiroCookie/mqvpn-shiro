#!/usr/bin/env bash
# Bonding-Test: zwei Pfade (Hotel-WLAN 15 Mbit, Mobilfunk 50 Mbit) per tbf begrenzt.
set -u
M=${MQVPN_BIN:-$(cd "$(dirname "$0")/.." && pwd)/build/mqvpn}
W=$(mktemp -d)
RA=${RA:-15mbit}; RB=${RB:-50mbit}
cleanup() { pkill -f "$M" 2>/dev/null; pkill iperf3 2>/dev/null; sleep 1
  ip netns del bs 2>/dev/null; ip netns del bc 2>/dev/null; }
cleanup
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout $W/k -out $W/c -days 2 -nodes -subj /CN=t 2>/dev/null
PSK=$($M --genkey)
ip netns add bs; ip netns add bc
for p in a b; do
  ip link add c$p type veth peer name s$p
  ip link set c$p netns bc; ip link set s$p netns bs
done
ip -n bc addr add 192.168.10.1/24 dev ca; ip -n bs addr add 192.168.10.2/24 dev sa
ip -n bc addr add 192.168.20.1/24 dev cb; ip -n bs addr add 192.168.20.2/24 dev sb
for n in bc bs; do ip -n $n link set lo up; done
for i in ca cb; do ip -n bc link set $i up; done
for i in sa sb; do ip -n bs link set $i up; done
for n in bs bc; do ip netns exec $n sysctl -qw net.ipv4.conf.all.rp_filter=0 net.ipv4.conf.default.rp_filter=0; done
shape() { ip netns exec $1 tc qdisc add dev $2 root tbf rate $3 burst 64kb latency 100ms; }
shape bc ca $RA; shape bs sa $RA; shape bc cb $RB; shape bs sb $RB

run() { # $1=label, rest = client path args
  local label=$1; shift
  ip netns exec bs $M --mode server --listen 0.0.0.0:4433 --subnet 10.0.0.0/24 \
     --cert $W/c --key $W/k --auth-key "$PSK" --scheduler wlb --log-level warn >$W/s.log 2>&1 &
  sleep 2
  ip netns exec bc $M --mode client --server 192.168.10.2:4433 --auth-key "$PSK" --insecure \
     "$@" --scheduler ${CS:-wlb} --no-reconnect --log-level warn >$W/c.log 2>&1 &
  for i in $(seq 1 20); do ip netns exec bc ping -c1 -W1 10.0.0.1 >/dev/null 2>&1 && break; sleep 0.5; done
  ip netns exec bs iperf3 -s -B 10.0.0.1 -D -1 >/dev/null 2>&1; sleep 0.5
  local dl; dl=$(ip netns exec bc iperf3 -c 10.0.0.1 -R -P 4 -t 10 -J 2>/dev/null | python3 -c 'import json,sys;print(round(json.load(sys.stdin)["end"]["sum_received"]["bits_per_second"]/1e6,1))' 2>/dev/null)
  ip netns exec bs iperf3 -s -B 10.0.0.1 -D -1 >/dev/null 2>&1; sleep 0.5
  local ul; ul=$(ip netns exec bc iperf3 -c 10.0.0.1 -P 4 -t 10 -J 2>/dev/null | python3 -c 'import json,sys;print(round(json.load(sys.stdin)["end"]["sum_received"]["bits_per_second"]/1e6,1))' 2>/dev/null)
  printf '%-28s Download %6s Mbit/s   Upload %6s Mbit/s\n' "$label" "${dl:-FEHLER}" "${ul:-FEHLER}"
  pkill -f "$M --mode client"; pkill -f "$M --mode server"; pkill iperf3; sleep 2
}
echo "Pfad A (WLAN) = $RA, Pfad B (Mobilfunk) = $RB, 4 Streams, je 10 s"
[ -n "${ONLYBOND:-}" ] || run "nur WLAN" --path ca
# nur Mobilfunk: Server-Adresse über Pfad B erreichbar machen
ip -n bs addr add 192.168.10.2/32 dev lo 2>/dev/null
ip -n bc route add 192.168.10.2/32 via 192.168.20.2 dev cb metric 50
[ -n "${ONLYBOND:-}" ] || run "nur Mobilfunk" --path cb
run "Bonding WLAN+Mobil"  --path ca --path cb
tail -3 $W/c.log
cleanup
