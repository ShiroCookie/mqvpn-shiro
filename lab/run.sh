#!/usr/bin/env bash
# run.sh wg|mq  PATHS(a|ab)  HYB(0|1)  [extra client config lines via EXTRA env]
set -u
M=${MQVPN_BIN:-$(cd "$(dirname "$0")/.." && pwd)/build/mqvpn}
MS=${MQVPN_SERVER_BIN:-$M}  # a different server version
KIND=$1; PATHS=${2:-a}; HYB=${3:-1}; T=${T:-15}; P=${P:-1}; DIR=${DIR:--R}
W=/tmp/latw; mkdir -p $W
iperf() { pkill -f "iperf3 [-]s" 2>/dev/null; sleep 0.3; ip netns exec li iperf3 -s -D; sleep 0.3; ip netns exec lc iperf3 -c ${TARGET:-45.10.0.10} ${CC:+-C $CC} $DIR -P $P -t $T -O 2 -J 2>/dev/null |
  python3 -c 'import json,sys;d=json.load(sys.stdin)["end"];print(round(d["sum_received"]["bits_per_second"]/1e6,1))' 2>/dev/null || echo FEHLER; }

if [ "$KIND" = wg ]; then
  SK=$(wg genkey); CK=$(wg genkey)
  ip netns exec ls boringtun-cli -f --disable-drop-privileges wgs > /tmp/bt_s.log 2>&1 &
  ip netns exec lc boringtun-cli -f --disable-drop-privileges wgc > /tmp/bt_c.log 2>&1 &
  sleep 1
  ip netns exec ls wg set wgs private-key <(echo $SK) listen-port 51820 peer $(echo $CK | wg pubkey) allowed-ips 10.8.0.2/32
  ip netns exec lc wg set wgc private-key <(echo $CK) peer $(echo $SK | wg pubkey) endpoint 10.9.9.9:51820 allowed-ips 45.10.0.0/24,192.168.50.0/24
  ip -n ls addr add 10.8.0.1/24 dev wgs; ip -n ls link set wgs up
  ip -n lc addr add 10.8.0.2/24 dev wgc; ip -n lc link set wgc up
  ip -n lc route add 45.10.0.0/24 dev wgc; ip -n lc route add 192.168.50.0/24 dev wgc
  sleep 1
  echo "WireGuard(boringtun) Pfad a, P=$P: $(iperf) Mbit/s"
  ip -n lc route del 45.10.0.0/24 dev wgc 2>/dev/null; ip -n lc route del 192.168.50.0/24 dev wgc 2>/dev/null
  pkill -x boringtun-cli; sleep 0.5
  exit 0
fi

PSK=$($M --genkey)
[ -f $W/c.pem ] || openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout $W/k.pem -out $W/c.pem -days 5 -nodes -subj /CN=t 2>/dev/null
cat > /tmp/lat_s.conf <<EOF
[Interface]
TunName = mqvpn0
Listen = 0.0.0.0:4433
Subnet = 10.0.0.0/24
LogLevel = ${SLOG:-warn}
[TLS]
Cert = $W/c.pem
Key = $W/k.pem
[Auth]
Key = $PSK
[Multipath]
Scheduler = ${SSCHED:-wlb}
[Hybrid]
Enabled = true
${SHYB:-}
[Reorder]
Enabled = true
${SEXTRA:-}
EOF
{
cat <<EOF
[Server]
Address = 10.9.9.9:4433
Insecure = true
[Auth]
Key = $PSK
[Interface]
LogLevel = ${CLOG:-warn}
[Multipath]
Scheduler = ${CSCHED:-wlb}
EOF
case $PATHS in *a*) echo "Path = ca";; esac
case $PATHS in *b*) echo "Path = cb";; esac
if [ "$HYB" = 1 ]; then printf '[Hybrid]\nEnabled = true\nTcp = auto\n'; fi
printf '[Reorder]\nEnabled = true\n'
echo "${CEXTRA:-}"
} > /tmp/lat_c.conf
ip netns exec ls $MS --config /tmp/lat_s.conf > /tmp/lat_s.log 2>&1 &
sleep 1.5
ip netns exec lc $M --config /tmp/lat_c.conf > /tmp/lat_c.log 2>&1 &
for i in $(seq 1 40); do ip -n lc addr show 2>/dev/null | grep -q "10.0.0." && break; sleep 0.25; done
sleep 2
sleep ${PRE_SLEEP:-0}; R=$(iperf)
echo "mqvpn Pfade=$PATHS TCPboost=$HYB Ziel=${TARGET:-45.10.0.10} P=$P: $R Mbit/s"
pkill -f "mqvpn --config [/]tmp/lat_c.conf"; pkill -f "mqvpn --config [/]tmp/lat_s.conf"; sleep 1
