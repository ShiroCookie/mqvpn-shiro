#!/usr/bin/env bash
# Latenz-Labor:  C(client) --a--> RA --> S(mqvpn-server) --> I(iperf3 "WebDAV")
#                          --b--> RB -->
# Pfad a = "WLAN":      RATE_A, one-way DELAY_A ms, JITTER_A ms
# Pfad b = "Mobilfunk": RATE_B, one-way DELAY_B ms, JITTER_B ms
set -eu
D=$(cd "$(dirname "$0")" && pwd)
RATE_A=${RATE_A:-80mbit}; DELAY_A=${DELAY_A:-12.5}; JITTER_A=${JITTER_A:-2}
RATE_B=${RATE_B:-12mbit}; DELAY_B=${DELAY_B:-30};   JITTER_B=${JITTER_B:-10}
LOSS_A=${LOSS_A:-0}; LOSS_B=${LOSS_B:-0}

"$D/teardown.sh" 2>/dev/null || true
for n in lc lra lrb ls li; do ip netns add $n; ip -n $n link set lo up; done
link() { ip link add $2 type veth peer name $4; ip link set $2 netns $1; ip link set $4 netns $3
         ip -n $1 link set $2 up; ip -n $3 link set $4 up; }
link lc ca lra ra1; link lra ra2 ls sa
link lc cb lrb rb1; link lrb rb2 ls sb
link ls si li ii
ip -n lc addr add 192.168.10.1/24 dev ca;  ip -n lra addr add 192.168.10.254/24 dev ra1
ip -n lra addr add 172.16.10.1/24 dev ra2; ip -n ls addr add 172.16.10.2/24 dev sa
ip -n lc addr add 192.168.20.1/24 dev cb;  ip -n lrb addr add 192.168.20.254/24 dev rb1
ip -n lrb addr add 172.16.20.1/24 dev rb2; ip -n ls addr add 172.16.20.2/24 dev sb
ip -n ls addr add 45.10.0.1/24 dev si;     ip -n li addr add 45.10.0.10/24 dev ii
ip -n ls addr add 10.9.9.9/32 dev lo
ip -n ls addr add 192.168.50.1/24 dev si; ip -n li addr add 192.168.50.10/24 dev ii
ip -n li route add default via 45.10.0.1
for n in lc lra lrb ls; do ip netns exec $n sysctl -qw net.ipv4.conf.all.rp_filter=0 net.ipv4.conf.default.rp_filter=0; done
ip netns exec ls sysctl -qw net.ipv4.ip_forward=1
for n in lc lra lrb ls li; do ip netns exec $n sysctl -qw net.core.rmem_max=16777216 net.core.wmem_max=16777216 2>/dev/null || true; done
# client: server reachable over both paths (bound sockets pick by interface)
ip -n lc route add 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
ip -n lc route add 10.9.9.9/32 via 192.168.20.254 dev cb metric 200
# routers: relay UDP to the server (mqvpn 4433, wireguard 51820) with delay
for r in a b; do
  N=lr$r; IN=r${r}1
  ip netns exec $N iptables -t nat -A PREROUTING -i $IN -p udp -d 10.9.9.9 --dport 4433  -j REDIRECT --to-ports 5000
  ip netns exec $N iptables -t nat -A PREROUTING -i $IN -p udp -d 10.9.9.9 --dport 51820 -j REDIRECT --to-ports 5001
done
ip -n lra route add 10.9.9.9/32 via 172.16.10.2
ip -n lrb route add 10.9.9.9/32 via 172.16.20.2
# rate limits (both directions) on the router egress
shape() { ip netns exec $1 tc qdisc add dev $2 root tbf rate $3 burst 64kb latency ${4:-60}ms; }
shape lra ra1 $RATE_A; shape lra ra2 $RATE_A
shape lrb rb1 $RATE_B ${QLAT_B:-60}; shape lrb rb2 $RATE_B ${QLAT_B:-60}
ip netns exec lra python3 -I "$D/udp_delay_relay.py" $DELAY_A $JITTER_A $LOSS_A ${EXTRA_A:-} 5000=10.9.9.9:4433 5001=10.9.9.9:51820 > /tmp/relay_a.log 2>&1 &
ip netns exec lrb python3 -I "$D/udp_delay_relay.py" $DELAY_B $JITTER_B $LOSS_B ${UP_B:-} 5000=10.9.9.9:4433 5001=10.9.9.9:51820 > /tmp/relay_b.log 2>&1 &
# server NAT toward "internet" (raw lane + wireguard)
ip netns exec ls iptables -t nat -A POSTROUTING -s 10.0.0.0/24 -o si -j MASQUERADE
ip netns exec ls iptables -t nat -A POSTROUTING -s 10.8.0.0/24 -o si -j MASQUERADE
# "WebDAV" server
ip netns exec li iperf3 -s -D --logfile /tmp/iperf_li.log
sleep 0.5
echo "lab up: a=$RATE_A ${DELAY_A}ms(+${JITTER_A}) b=$RATE_B ${DELAY_B}ms(+${JITTER_B}) one-way"
