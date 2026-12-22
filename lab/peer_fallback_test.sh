#!/usr/bin/env bash
# Verbindungsaufbau, wenn die eigene Server-Adresse des Pfads (App: „Prefer IPv6 to the server“)
# nicht antwortet: Zeit bis der Tunnel steht. MQVPN_PATH_PEER_<iface> steht für die IPv6-Adresse.
#   lab/peer_fallback_test.sh            # LATE=1: Adresse fällt mitten in der Sitzung aus (~3 min)
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
export RATE_A=40mbit DELAY_A=8 RATE_B=50mbit DELAY_B=18
PSK=$(cat /tmp/psk 2>/dev/null || $M --genkey)
DEAD=${DEAD:-10.9.9.77:4433}
pkill -x mqvpn 2>/dev/null; sleep 1
bash "$D/setup.sh" >/tmp/pf_setup.log 2>&1 || { cat /tmp/pf_setup.log; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf 2>/dev/null
ip netns exec ls $M --config /tmp/lat_s.conf >/tmp/pf_server.log 2>&1 &
sleep 1
run() { # Name, Pfade, env...
    local label=$1 paths=$2 cfg=/tmp/pf_client.conf log="/tmp/pf_$1.log" t0 t1 up=nein; shift 2
    { printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n\n[Auth]\nKey = %s\n\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n\n[Multipath]\nScheduler = minrtt\n' "$PSK"
      for p in $paths; do echo "Path = $p"; done; } >$cfg
    ip -n lc route replace 10.9.9.0/24 via 192.168.10.254 dev ca metric 100
    ip -n lc route replace 10.9.9.0/24 via 192.168.20.254 dev cb metric 200
    ip -n lc route replace 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
    ip -n lc route replace 10.9.9.9/32 via 192.168.20.254 dev cb metric 200
    t0=$(date +%s.%N)
    ip netns exec lc env "$@" $M --config $cfg >$log 2>&1 &
    for i in $(seq 1 400); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && { up=ja; break; }; sleep 0.1; done
    t1=$(date +%s.%N)
    printf '%-22s verbunden: %s nach %.1f s\n' "$label" $up "$(echo "$t1 - $t0" | bc)"
    grep -E "own server address|reconnecting" $log | sed 's/^/    log: /' | head -4
    pkill -f "[m]qvpn --config $cfg"; sleep 2
}
run normal "ca" A=1
if [ "${LATE:-0}" != 1 ]; then
run eigene-ok "ca" MQVPN_PATH_PEER_ca=10.9.9.9:4433
run tot-1-Leitung "ca" MQVPN_PATH_PEER_ca=$DEAD
run nicht-sendbar "ca" MQVPN_PATH_PEER_ca=255.255.255.255:4433
run tot-2-Leitungen "ca cb" MQVPN_PATH_PEER_ca=$DEAD MQVPN_PATH_PEER_cb=$DEAD
fi

# Adresse funktioniert erst und fällt dann aus (ein Pfad): die neue Verbindung muss zurückfallen
if [ "${LATE:-0}" = 1 ]; then
    # zweite Adresse = eigene Relay-Regel, zum Ausfall wieder weg
    R="-i ra1 -p udp -d 10.9.9.10 --dport 4433"
    ip netns exec lra iptables -t nat -A PREROUTING $R -j REDIRECT --to-ports 5000
    cfg=/tmp/pf_client.conf
    sed -i '/^Path = cb/d' $cfg
    ip netns exec lc env MQVPN_PATH_PEER_ca=10.9.9.10:4433 $M --config $cfg >/tmp/pf_late.log 2>&1 &
    sleep 4
    ip netns exec lra iptables -t raw -A PREROUTING $R -j DROP
    for i in $(seq 1 170); do sleep 1; [ "$(grep -c 'tunnel 200 OK' /tmp/pf_late.log)" -ge 2 ] && break; done
    echo "fällt später aus: neue Verbindung nach $i s"
    grep -E "own server address|reconnecting|tunnel 200" /tmp/pf_late.log | sed 's/^/    log: /'
    pkill -f "[m]qvpn --config $cfg"
fi
pkill -x mqvpn
