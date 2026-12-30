#!/usr/bin/env bash
# mqvpn-server-measure.sh — schreibt eine Minute lang mit, was der Server je Leitung sendet:
# Tempo, Laufzeit, Sendefenster, Daten unterwegs, Verlust, dazu die CPU-Last des Servers.
# Gegenstück zu „Record a measurement“ in der App; beim Download weiß nur der Server das.
# Im Server-Container als root:
#
#   bash mqvpn-server-measure.sh --enable    # einmalig: lokale Abfrage einschalten (Neustart)
#   bash mqvpn-server-measure.sh             # 60 s messen (oder Sekunden angeben), Ausgabe + Datei
#   bash mqvpn-server-measure.sh --disable   # Abfrage wieder ausschalten (Neustart)
#
# Die Abfrage hört nur auf 127.0.0.1, hat aber kein Passwort: Wer im Container Programme
# starten darf, kann darüber auch Benutzer ändern. Ausgabe ohne Adressen, Namen und Schlüssel.
set -euo pipefail
die() { echo "FEHLER: $*" >&2; exit 1; }
CONF=${MQVPN_CONF:-/etc/mqvpn/server.conf}
UNIT=mqvpn-server
PORT=9090
MARK="# mqvpn-server-measure"

case ${1:-} in
    -h|--help) sed -n 2,13p "$0"; exit 0 ;;
    --enable)
        grep -q '^\[Control\]' "$CONF" && die "[Control] steht schon in $CONF"
        printf '\n%s\n[Control]\nListen = 127.0.0.1:%s\n' "$MARK" "$PORT" >> "$CONF"
        systemctl restart "$UNIT"; echo "Abfrage an"; exit 0 ;;
    --disable)
        grep -qxF "$MARK" "$CONF" || die "wurde nicht mit --enable eingeschaltet"
        sed -i "/^$MARK\$/,/^Listen = 127.0.0.1:$PORT\$/d" "$CONF"
        systemctl restart "$UNIT"; echo "Abfrage aus"; exit 0 ;;
    ''|*[!0-9]*) [ -z "${1:-}" ] || die "unbekannt: $1 (--help)" ;;
esac
SECS=${1:-60}
OUT=${OUT:-$PWD/mqvpn-server-messung-$(date +%H%M%S).txt}

ask() { # eine Anfrage, eine Zeile Antwort
    exec 3<>"/dev/tcp/127.0.0.1/$PORT" || return 1
    printf '{"cmd":"%s"}\n' "$1" >&3
    timeout 2 cat <&3 || true
    exec 3>&- 3<&-
}
num() { sed -n "s/.*\"$1\":\([0-9]*\).*/\1/p" <<<"$2"; }

(ask get_stats) >/dev/null 2>&1 || die "keine Antwort auf Port $PORT, erst: bash $0 --enable"
PID=$(systemctl show -p MainPID --value "$UNIT" 2>/dev/null || true)
[ "${PID:-0}" != 0 ] || PID=$(pgrep -o -x mqvpn || true)
[ -n "$PID" ] || die "Server-Prozess nicht gefunden"
ticks() { sed 's/.*) //' "/proc/$PID/stat" | awk '{print $12+$13}'; }
HZ=$(getconf CLK_TCK)

declare -A TX SENT LOST
{
    echo "mqvpn server measurement, $SECS s"
    echo "second,line,down_mbps,rtt_ms,lowest_rtt_ms,send_window_kib,on_the_way_kib,packets_sent,packets_lost,resent_kib"
    T0=$(date +%s%N); LAST=$T0; CPU=$(ticks); DROPS=$(num udp_rx_drops "$(ask get_stats)")
    declare -A RE
    for ((i = 0; i <= SECS; i++)); do
        NOW=$(date +%s%N); MS=$(((NOW - LAST) / 1000000)); LAST=$NOW
        ST=$(ask get_status)
        c=0
        while read -r part; do
            case $part in
                '"user"'*) c=$((c + 1)); continue ;;
                '"path_id"'*) ;;
                *) continue ;;
            esac
            id=$c.$(num path_id "$part"); tx=$(num bytes_tx "$part"); s=$(num pkt_sent "$part")
            l=$(num pkt_lost "$part"); re=$(num reinject_tx_bytes "$part")
            if [ -n "${TX[$id]:-}" ] && [ "$MS" -gt 0 ]; then
                printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' "$i" "$id" \
                    $(((tx - TX[$id]) * 8 / MS / 1000)) "$(num srtt_ms "$part")" "$(num min_rtt_ms "$part")" \
                    $(($(num cwnd "$part") / 1024)) $(($(num in_flight "$part") / 1024)) \
                    $((s - SENT[$id])) $((l - LOST[$id])) $(((re - RE[$id]) / 1024))
            fi
            TX[$id]=$tx; SENT[$id]=$s; LOST[$id]=$l; RE[$id]=$re
        done < <(sed 's/{/\n/g' <<<"$ST")
        t=$(ticks); d=$(num udp_rx_drops "$(ask get_stats)")
        [ "$i" = 0 ] || echo "$i,server,cpu $(((t - CPU) * 100000 / HZ / MS))%,udp_drops $((d - DROPS))"
        CPU=$t; DROPS=$d
        NEXT=$((T0 + (i + 1) * 1000000000 - $(date +%s%N)))
        [ "$NEXT" -le 0 ] || sleep "$(printf '%d.%09d' $((NEXT / 1000000000)) $((NEXT % 1000000000)))"
    done
} | tee "$OUT"
echo "gespeichert: $OUT" >&2
