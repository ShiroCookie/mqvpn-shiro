#!/usr/bin/env bash
# mqvpn-server-update.sh — ersetzt das mqvpn-Programm des Servers durch einen Build
# aus diesem privaten Repo (adaptiver Stream-Rückstau usw.), mit Rücksicherung.
# Im Server-Container (CT 112) als root ausführen:
#
#   bash mqvpn-server-update.sh mqvpn-server-x86_64.tar.gz   # oder Pfad zu einem mqvpn-Binary
#   bash mqvpn-server-update.sh --rollback                   # zurück zum vorherigen Programm
#
# Optionen: --no-config  Server-Konfig nicht anfassen (sonst wird in [Multipath]
#           „AllowClientScheduler = true“ ergänzt, damit Clients „Low latency“ für
#           den Download anfordern können).
# Ein späterer Lauf des offiziellen Installers ersetzt das Programm wieder durch die
# offizielle Version – das ist der Weg zurück, falls dieses Script fehlt.
set -euo pipefail
die() { echo "FEHLER: $*" >&2; exit 1; }
info() { echo "==> $*"; }
[ "$(id -u)" = 0 ] || die "bitte als root ausführen"

UNIT=mqvpn-server
CONF=${MQVPN_CONF:-/etc/mqvpn/server.conf}
SRC=""; ROLLBACK=0; TOUCH_CONF=1
for a in "$@"; do
    case $a in
        --rollback) ROLLBACK=1 ;;
        --no-config) TOUCH_CONF=0 ;;
        -h|--help) sed -n 2,14p "$0"; exit 0 ;;
        *) SRC=$a ;;
    esac
done

BIN=$(systemctl show -p ExecStart "$UNIT" 2>/dev/null | grep -o 'path=[^ ;]*' | head -1 | cut -d= -f2 || true)
[ -n "$BIN" ] || BIN=$(command -v mqvpn || true)
[ -n "$BIN" ] && [ -x "$BIN" ] || die "mqvpn-Programm des Servers nicht gefunden (ist $UNIT installiert?)"
BACKUP="$BIN.previous"
info "Server-Programm: $BIN"

restart_or_restore() {
    # Drop-ins (z. B. wait-route.conf) oder ein neuer Installer können die Unit
    # geändert haben – sonst warnt systemd und startet mit der alten Definition.
    systemctl daemon-reload || true
    systemctl restart "$UNIT" || true
    sleep 2
    if systemctl is-active --quiet "$UNIT"; then
        info "$UNIT läuft: $("$BIN" --version 2>&1 | head -1)"
        return 0
    fi
    journalctl -u "$UNIT" -n 15 --no-pager || true
    if [ -f "$BACKUP" ] && [ "${1:-}" = restore ]; then
        echo "Start fehlgeschlagen – stelle das vorherige Programm wieder her" >&2
        cp "$BACKUP" "$BIN.new" && mv -f "$BIN.new" "$BIN"
        systemctl restart "$UNIT" || true
    fi
    die "$UNIT läuft nicht"
}

if [ $ROLLBACK = 1 ]; then
    [ -f "$BACKUP" ] || die "keine Sicherung $BACKUP vorhanden"
    cp "$BACKUP" "$BIN.new" && mv -f "$BIN.new" "$BIN"
    info "vorheriges Programm wiederhergestellt"
    restart_or_restore
    exit 0
fi

[ -n "$SRC" ] || die "Aufruf: $0 <mqvpn-server-…tar.gz | mqvpn-Binary> | --rollback"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
case $SRC in
    *.tar.gz|*.tgz) tar -xzf "$SRC" -C "$TMP"; NEW=$(find "$TMP" -type f -name mqvpn | head -1) ;;
    *) NEW=$SRC ;;
esac
[ -n "${NEW:-}" ] && [ -f "$NEW" ] || die "kein mqvpn-Programm in $SRC gefunden"
NEW=$(readlink -f "$NEW")
chmod 755 "$NEW"
if ldd "$NEW" 2>/dev/null | grep -q "not found"; then
    ldd "$NEW" | grep "not found" >&2
    die "dem neuen Programm fehlen Bibliotheken (libevent? → apt-get install libevent-2.1-7t64)"
fi
"$NEW" --version >/dev/null 2>&1 || die "das neue Programm startet nicht"
info "neu: $("$NEW" --version 2>&1 | head -1)"

# Dasselbe Programm noch einmal: die Sicherung des Vorgängers nicht überschreiben
RESTORE=""
if cmp -s "$NEW" "$BIN"; then
    info "dieses Programm ist schon installiert, Sicherung bleibt"
else
    cp -p "$BIN" "$BACKUP"
    # copy + rename: works while the old program is still running
    cp "$NEW" "$BIN.new" && chmod 755 "$BIN.new" && mv -f "$BIN.new" "$BIN"
    RESTORE=restore
fi

if [ $TOUCH_CONF = 1 ] && [ -f "$CONF" ] && ! grep -qi '^\s*AllowClientScheduler' "$CONF"; then
    if grep -q '^\[Multipath\]' "$CONF"; then
        sed -i 's/^\[Multipath\]$/[Multipath]\nAllowClientScheduler = true/' "$CONF"
    else
        printf '\n[Multipath]\nAllowClientScheduler = true\n' >> "$CONF"
    fi
    info "$CONF: AllowClientScheduler = true ergänzt"
fi
restart_or_restore "$RESTORE" # nur zurück, wenn sich das Programm geändert hat
