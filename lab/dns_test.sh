#!/usr/bin/env bash
# Prüft die --lan-dns-Umleitung: Client fragt 8.8.8.8, Antwort muss vom "Heim-DNS" kommen.
set -u
M=${MQVPN_BIN:-$(cd "$(dirname "$0")/.." && pwd)/build/mqvpn}; W=$(mktemp -d)
cleanup() { pkill -f "$M" 2>/dev/null; pkill dnsmasq 2>/dev/null; sleep 1; ip netns del ds 2>/dev/null; ip netns del dc 2>/dev/null; }
cleanup
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout $W/k -out $W/c -days 2 -nodes -subj /CN=t 2>/dev/null
PSK=$($M --genkey)
ip netns add ds; ip netns add dc
ip link add ca type veth peer name sa; ip link set ca netns dc; ip link set sa netns ds
ip -n dc addr add 192.168.10.1/24 dev ca; ip -n ds addr add 192.168.10.2/24 dev sa
for n in dc ds; do ip -n $n link set lo up; done; ip -n dc link set ca up; ip -n ds link set sa up
# "Heim-DNS" im Server-Netz, kennt nas.home
ip netns exec ds dnsmasq --no-daemon --no-resolv --bind-interfaces --listen-address=192.168.10.2 \
   --address=/nas.home/192.168.1.50 >$W/dns.log 2>&1 &
ip netns exec ds $M --mode server --listen 0.0.0.0:4433 --subnet 10.0.0.0/24 --cert $W/c --key $W/k \
   --auth-key "$PSK" --log-level warn >$W/s.log 2>&1 &
sleep 2
# Exakt die Regeln aus dem Drop-in
for p in udp tcp; do ip netns exec ds iptables -t nat -A PREROUTING -i mqvpn0 -p $p --dport 53 -j DNAT --to-destination 192.168.10.2 -m comment --comment mqvpn-lan-dns; done
ip netns exec ds iptables -I FORWARD -i mqvpn0 -p tcp --dport 853 -j REJECT --reject-with tcp-reset -m comment --comment mqvpn-lan-dns
ip netns exec dc $M --mode client --server 192.168.10.2:4433 --auth-key "$PSK" --insecure --no-reconnect --log-level warn >$W/c.log 2>&1 &
for i in $(seq 1 20); do ip netns exec dc ping -c1 -W1 10.0.0.1 >/dev/null 2>&1 && break; sleep 0.5; done
echo "Route zu 8.8.8.8 im Client: $(ip -n dc route get 8.8.8.8 | head -1)"
echo "UDP: nas.home über 8.8.8.8 -> $(ip netns exec dc dig +short +time=2 +tries=1 @8.8.8.8 nas.home)"
echo "TCP: nas.home über 1.1.1.1 -> $(ip netns exec dc dig +tcp +short +time=2 +tries=1 @1.1.1.1 nas.home)"
cleanup
