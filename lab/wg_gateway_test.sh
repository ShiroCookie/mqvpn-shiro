#!/usr/bin/env bash
# WireGuard-Gateway: „Tablet“ (netns lt, boringtun-cli = WireGuard-App) hängt am
# „Hotspot“ des „Handys“ (lc, mqvpn-Client mit Gateway) und geht durch dessen
# gebündelten Tunnel. Vergleich: Handy selbst vs. Tablet über WireGuard.
#
#   lab/wg_gateway_test.sh      (RATE_A/B, DELAY_A/B wie setup.sh; T=Sekunden)
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
T=${T:-15}
export RATE_A=${RATE_A:-80mbit} DELAY_A=${DELAY_A:-10} RATE_B=${RATE_B:-50mbit} DELAY_B=${DELAY_B:-20}
PSK=$(cat /tmp/psk 2>/dev/null || $M --genkey)

pkill -x mqvpn 2>/dev/null; pkill -x boringtun-cli 2>/dev/null; ip netns del lt 2>/dev/null; sleep 1
bash "$D/setup.sh" >/tmp/wgg_setup.log 2>&1 || { cat /tmp/wgg_setup.log; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf 2>/dev/null

# Hotspot: lc hs0 10.50.0.1  <->  lt hs1 10.50.0.2
ip netns add lt; ip -n lt link set lo up
ip link add hs0 type veth peer name hs1
ip link set hs0 netns lc; ip link set hs1 netns lt
ip -n lc addr add 10.50.0.1/24 dev hs0; ip -n lc link set hs0 up
ip -n lt addr add 10.50.0.2/24 dev hs1; ip -n lt link set hs1 up

GK=$(wg genkey); TK=$(wg genkey)
ip netns exec ls $M --config /tmp/lat_s.conf >/tmp/wgg_server.log 2>&1 &
sleep 1
cfg=/tmp/wgg_client.conf
printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n\n[Auth]\nKey = %s\n\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n\n[Multipath]\nScheduler = %s\nPath = ca\nPath = cb\n%b\n\n[Hybrid]\nEnabled = true\n' \
    "$PSK" "${SCHED:-minrtt}" "${CLIENT_EXTRA:-}" >$cfg
ip -n lc route replace 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
ip -n lc route replace 10.9.9.9/32 via 192.168.20.254 dev cb metric 200
ip netns exec lc env MQVPN_WG_LISTEN=10.50.0.1:51820 MQVPN_WG_KEY="$GK" \
    MQVPN_WG_PEERS="$(echo "$TK" | wg pubkey)" $M --config $cfg >/tmp/wgg_client.log 2>&1 &
for i in $(seq 1 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
ip -n lc route replace 45.10.0.0/24 dev mqvpn0
sleep 2

# Tablet: WireGuard wie in der App (MTU 1280, Keepalive 25)
ip netns exec lt boringtun-cli -f --disable-drop-privileges wgt >/tmp/wgg_bt.log 2>&1 &
sleep 1
ip netns exec lt wg set wgt private-key <(echo "$TK") peer "$(echo "$GK" | wg pubkey)" \
    endpoint 10.50.0.1:51820 allowed-ips 0.0.0.0/0 persistent-keepalive 25
ip -n lt addr add 10.66.66.2/24 dev wgt
ip -n lt link set wgt mtu 1280 up
ip -n lt route add 45.10.0.0/24 dev wgt
sleep 1

ipf() { # ns, extra args → Mbit/s
    ip netns exec "$1" iperf3 -c 45.10.0.10 -t "$T" -O 2 "${@:2}" -J 2>/dev/null | python3 -c '
import json,sys
d=json.load(sys.stdin)["end"]
s=d.get("sum_received") or d["sum"]
print(round(s["bits_per_second"]/1e6,1))' 2>/dev/null || echo FEHLER
}
pkill -f "iperf3 [-]s" 2>/dev/null; sleep 0.3; ip netns exec li iperf3 -s -D; sleep 0.3

echo "A $RATE_A ${DELAY_A}ms + B $RATE_B ${DELAY_B}ms, Scheduler ${SCHED:-minrtt}, TCP boost an"
echo "Ping Tablet → Gateway (10.66.66.1): $(ip netns exec lt ping -c 3 -i 0.2 -q 10.66.66.1 | tail -1)"
echo "Ping Tablet → Ziel:   $(ip netns exec lt ping -c 10 -i 0.2 -q 45.10.0.10 | tail -1)"
echo "Ping Handy  → Ziel:   $(ip netns exec lc ping -c 10 -i 0.2 -q 45.10.0.10 | tail -1)"
printf 'Download TCP  Handy %s | Tablet %s Mbit/s\n' "$(ipf lc -R -P 4)" "$(ipf lt -R -P 4)"
printf 'Upload   TCP  Handy %s | Tablet %s Mbit/s\n' "$(ipf lc -P 4)" "$(ipf lt -P 4)"
printf 'Download UDP 60M  Handy %s | Tablet %s Mbit/s\n' "$(ipf lc -u -b 60M -R)" "$(ipf lt -u -b 60M -R)"
echo "Gateway-Log: $(grep -i 'wireguard' /tmp/wgg_client.log | head -3 | tr '\n' ' ')"
if [ "${KEEP:-0}" != 1 ]; then
    pkill -x boringtun-cli; pkill -f "[m]qvpn --config $cfg"; pkill -x mqvpn; ip netns del lt
fi
