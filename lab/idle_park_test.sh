#!/usr/bin/env bash
# Mobilfunk parkt nur im Leerlauf: bei starkem WLAN auch mit Bildschirm an, unter Last nie
# (auch nicht im Hintergrund). cb = „Mobilfunk“, Dateien stehen für Bildschirm und WLAN-Stärke.
#   lab/idle_park_test.sh     # ~120 s
set -u
D=$(cd "$(dirname "$0")" && pwd); M=${MQVPN_BIN:-$D/../build/mqvpn}
W=$(mktemp -d); OFF=$W/screen_off; GOOD=$W/wifi_good; L=$W/c.log
export RATE_A=100mbit DELAY_A=8 RATE_B=100mbit DELAY_B=18
PSK=$($M --genkey); fail=0
bash "$D/setup.sh" >"$W/setup.log" 2>&1 || { cat "$W/setup.log"; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf
ip netns exec ls $M --config /tmp/lat_s.conf >"$W/s.log" 2>&1 & S=$!
sleep 1
printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n[Auth]\nKey = %s\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n[Multipath]\nScheduler = wlb\nPath = ca\nPath = cb\nIdleSleep = true\n[Hybrid]\nEnabled = true\n' "$PSK" >"$W/c.conf"
touch "$GOOD"
ip netns exec lc env MQVPN_SLEEP_AFTER_S=8 MQVPN_SLEEPY_IFACE=cb MQVPN_SCREEN_OFF_FILE=$OFF MQVPN_AWAKE_GOOD_FILE=$GOOD $M --config "$W/c.conf" >"$L" 2>&1 & C=$!
for i in $(seq 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
ip -n lc route replace 45.10.0.0/24 dev mqvpn0
pkts() { ip -n lc -s link show cb | awk '/RX:/{getline; r=$2} /TX:/{getline; t=$2} END{print r+t}'; }
n() { grep -c "$1" "$L"; }
ok() { if [ "$2" = 1 ]; then echo "ok     $1"; else echo "FEHLER $1"; fail=1; fi; }
last() { [ "$(grep "idle sleep" "$L" | tail -1 | grep -c "$1")" = 1 ] && echo 1 || echo 0; }
parked() { local i; for i in $(seq 60); do [ "$(last sleeps)" = 1 ] && { echo 1; return; }; sleep 0.5; done; echo 0; } # an idle client looks only now and then
parked >/dev/null; ok "Bildschirm an, WLAN stark, Leerlauf: parkt" "$(last 'sleeps (screen on')"
sleep 2; a=$(pkts); sleep 10; b=$(pkts); ok "geparkt: $((b-a)) Pakete in 10 s" "$([ $((b-a)) = 0 ] && echo 1)"
a=$(pkts); t0=$(date +%s%N); ip netns exec lc iperf3 -c 45.10.0.10 -R -P 4 -t 14 >"$W/i.txt" 2>&1 & I=$!
for i in $(seq 100); do [ $(($(pkts)-a)) -gt 200 ] && break; sleep 0.05; done
ok "Download weckt: trägt nach $((($(date +%s%N)-t0)/1000000)) ms" "$(last traffic)"
k=$(n sleeps); touch "$OFF"; wait $I
ok "Bildschirm aus unter Last: bleibt wach, $(awk '/receiver/{r=$6} END{print r}' "$W/i.txt") Mbit/s" "$([ "$(n sleeps)" = "$k" ] && echo 1)"
parked >/dev/null; ok "danach Leerlauf: parkt" "$(last 'screen off')"
rm "$OFF"; sleep 3; ok "Bildschirm an bei starkem WLAN: bleibt geparkt" "$(last sleeps)"
ip netns exec lc ping -q -i 0.1 -s 1000 -w 9 45.10.0.10 >/dev/null; ok "gleichmäßig wenig Verkehr (Anruf): wacht auf" "$(last steady)"
k=$(parked); rm "$GOOD"; sleep 1; ip netns exec lc ping -q -c 2 45.10.0.10 >/dev/null # lets the idle client read the file
ok "WLAN wird schwach: wacht auf" "$([ "$k" = 1 ] && last weak)"
sleep 12; ok "WLAN schwach, Bildschirm an: bleibt wach" "$(last weak)"
touch "$GOOD"; k=$(parked); ip netns exec lra iptables -I INPUT -j DROP
p=$(ip netns exec lc ping -i 0.1 -w 8 -O 45.10.0.10 | awk '/bytes from/{print NR/10; exit}'); ok "WLAN verbunden, aber stumm: weiter nach ${p:-nie} s" "$([ "$k" = 1 ] && [ -n "$p" ] && echo 1)"
grep "idle sleep" "$L" | sed 's/^/  log: /'
kill $C $S; wait 2>/dev/null; bash "$D/teardown.sh" >/dev/null 2>&1; exit $fail
