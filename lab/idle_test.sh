#!/usr/bin/env bash
# Akku-Test: Pakete pro Minute auf Pfad B (cb = „Mobilfunk“) im Leerlauf, mit und
# ohne IdleSleep, und wie schnell B bei Verkehr / Bildschirm an zurückkommt.
# Der Linux-Client hat keinen Bildschirm: MQVPN_SCREEN_OFF_FILE (Datei da = aus)
# und MQVPN_SLEEPY_IFACE=cb stehen für das, was die Android-App meldet.
#
#   lab/idle_test.sh            # IDLE=60 s Zählfenster
set -u
D=$(cd "$(dirname "$0")" && pwd)
M=${MQVPN_BIN:-$D/../build/mqvpn}
IDLE=${IDLE:-60}
export RATE_A=40mbit DELAY_A=8 RATE_B=50mbit DELAY_B=18
PSK=$(cat /tmp/psk 2>/dev/null || $M --genkey)
SCREEN=/tmp/mqvpn_screen_off

pkill -x mqvpn 2>/dev/null; sleep 1
bash "$D/setup.sh" >/tmp/idle_setup.log 2>&1 || { cat /tmp/idle_setup.log; exit 1; }
sed -i "s|^Key = .*=\$|Key = $PSK|" /tmp/lat_s.conf 2>/dev/null
ip netns exec ls $M --config /tmp/lat_s.conf >/tmp/idle_server.log 2>&1 &
sleep 1

pkts() { ip -n lc -s link show cb | awk '/RX:/{getline; rx=$2} /TX:/{getline; tx=$2} END{print rx+tx}'; }

run() { # label, IdleSleep true|false
    local label=$1 sleep=$2 cfg=/tmp/idle_client.conf log=/tmp/idle_client_$1.log
    printf '[Server]\nAddress = 10.9.9.9:4433\nInsecure = true\n\n[Auth]\nKey = %s\n\n[Interface]\nTunName = mqvpn0\nLogLevel = info\nManageRoutes = false\n\n[Multipath]\nScheduler = minrtt\nPath = ca\nPath = cb\nPathHealth = true\nIdleSleep = %s\n\n[Hybrid]\nEnabled = true\n' \
        "$PSK" "$sleep" >$cfg
    ip -n lc route replace 10.9.9.9/32 via 192.168.10.254 dev ca metric 100
    ip -n lc route replace 10.9.9.9/32 via 192.168.20.254 dev cb metric 200
    touch $SCREEN
    ip netns exec lc env MQVPN_SLEEP_AFTER_S=30 MQVPN_SLEEPY_IFACE=cb MQVPN_SCREEN_OFF_FILE=$SCREEN $M --config $cfg >$log 2>&1 &
    for i in $(seq 1 30); do ip -n lc link show mqvpn0 >/dev/null 2>&1 && break; sleep 0.5; done
    ip -n lc route replace 45.10.0.0/24 dev mqvpn0
    sleep 40 # Bildschirm aus + 30 s ruhig
    local a b
    a=$(pkts); sleep "$IDLE"; b=$(pkts)
    printf '%-9s Leerlauf, Bildschirm aus: Pfad B %d Pakete in %d s\n' "$label" $((b - a)) "$IDLE"
    if [ "$sleep" = true ]; then
        # Verkehr weckt: Download starten, Zeit bis B wieder Daten trägt
        local t0 t1
        t0=$(date +%s.%N)
        ip netns exec lc iperf3 -c 45.10.0.10 -R -P 4 -t 8 -i 1 >/tmp/idle_iperf.txt 2>&1 &
        local ip=$! before; before=$(pkts)
        for i in $(seq 1 80); do sleep 0.1; [ $(( $(pkts) - before )) -gt 200 ] && break; done
        t1=$(date +%s.%N)
        wait $ip
        printf '          Download geweckt: B trägt wieder nach %.1f s; Download %s Mbit/s\n' \
            "$(echo "$t1 - $t0" | bc)" "$(awk '/receiver/{print $6}' /tmp/idle_iperf.txt | tail -1)"
        sleep 40
        [ "$(grep -c sleeps $log)" -ge 2 ] && echo "          wieder eingeschlafen: ja" || echo "          wieder eingeschlafen: nein"
        before=$(pkts); rm -f $SCREEN
        sleep 1.5
        printf '          Bildschirm an: B nach 1,5 s %d Pakete\n' $(( $(pkts) - before ))
        ip netns exec lc ping -c 5 -i 0.2 -q 45.10.0.10 | tail -1 | sed 's/^/          Ping danach: /'
    fi
    grep "idle sleep" $log | sed 's/^/          log: /' | head -8
    pkill -f "[m]qvpn --config $cfg"; sleep 2
}

run ohne false
run mit true
rm -f $SCREEN
