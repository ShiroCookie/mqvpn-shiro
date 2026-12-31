#!/usr/bin/env bash
# mqvpn-server-update.sh — ersetzt das mqvpn-Programm des Servers durch einen Build
# aus diesem privaten Repo (adaptiver Stream-Rückstau usw.), mit Rücksicherung.
# Im Server-Container (CT 112) als root ausführen:
#
#   bash mqvpn-server-update.sh mqvpn-server-x86_64.tar.gz   # oder Pfad zu einem mqvpn-Binary
#   bash mqvpn-server-update.sh --latest                     # neuestes Release von GitHub holen
#   bash mqvpn-server-update.sh --rollback                   # zurück zum vorherigen Programm
#   bash mqvpn-server-update.sh --harden | --unharden        # strengere Rechte an / aus (auch mit --latest)
#   bash mqvpn-server-update.sh --auto-on | --auto-off       # jede Nacht --latest (Timer), aus = Standard
#
# --harden nimmt dem Server alle Root-Rechte, die er nicht braucht (als Drop-in hardening.conf).
# Startet er damit nicht oder fehlen danach Firewall-Regeln, wird es sofort zurückgenommen.
#
# --latest startet den Server nur neu, wenn es wirklich eine neue Version gibt. SHA256SUMS
# kommt aus demselben Release: Das erkennt kaputte Downloads, kein gekapertes GitHub-Konto.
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
REL=https://github.com/ShiroCookie/mqvpn-shiro/releases/latest/download
ASSET=mqvpn-linux-x86_64
SELF=/usr/local/sbin/mqvpn-server-update.sh
TIMER=mqvpn-server-update
SRC=""; ROLLBACK=0; TOUCH_CONF=1; LATEST=0; AUTO=""; HARDEN=""
for a in "$@"; do
    case $a in
        --rollback) ROLLBACK=1 ;;
        --latest) LATEST=1 ;;
        --harden) HARDEN=on ;;
        --unharden) HARDEN=off ;;
        --auto-on) AUTO=on ;;
        --auto-off) AUTO=off ;;
        --no-config) TOUCH_CONF=0 ;;
        -h|--help) sed -n 2,22p "$0"; exit 0 ;;
        *) SRC=$a ;;
    esac
done

if [ "$AUTO" = off ]; then
    systemctl disable --now $TIMER.timer 2>/dev/null || true
    rm -f /etc/systemd/system/$TIMER.service /etc/systemd/system/$TIMER.timer
    systemctl daemon-reload
    info "automatisches Update aus"
    exit 0
elif [ "$AUTO" = on ]; then
    [ "$(readlink -f "$0")" = "$SELF" ] || install -m 755 "$(readlink -f "$0")" "$SELF"
    cat > /etc/systemd/system/$TIMER.service <<EOF
[Unit]
Description=mqvpn-Server auf das neueste Release bringen
Wants=network-online.target
After=network-online.target

[Service]
Type=oneshot
ExecStart=$SELF --latest
EOF
    cat > /etc/systemd/system/$TIMER.timer <<EOF
[Unit]
Description=Nächtliches Update des mqvpn-Servers

[Timer]
OnCalendar=*-*-* 04:40
RandomizedDelaySec=10min

[Install]
WantedBy=timers.target
EOF
    systemctl daemon-reload
    systemctl enable --now $TIMER.timer
    info "automatisches Update an (nachts gegen 04:40), Protokoll: journalctl -u $TIMER"
    exit 0
fi

BIN=$(systemctl show -p ExecStart "$UNIT" 2>/dev/null | grep -o 'path=[^ ;]*' | head -1 | cut -d= -f2 || true)
[ -n "$BIN" ] || BIN=$(command -v mqvpn || true)
[ -n "$BIN" ] && [ -x "$BIN" ] || die "mqvpn-Programm des Servers nicht gefunden (ist $UNIT installiert?)"
BACKUP="$BIN.previous"
info "Server-Programm: $BIN"

restart_or_restore() {
    # Drop-ins (z. B. wait-route.conf) oder ein neuer Installer können die Unit
    # geändert haben – sonst warnt systemd und startet mit der alten Definition.
    systemctl daemon-reload || true
    systemctl reset-failed "$UNIT" 2>/dev/null || true # siehe plain_restart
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
        systemctl reset-failed "$UNIT" 2>/dev/null || true
        systemctl restart "$UNIT" || true
    fi
    die "$UNIT läuft nicht"
}

# --- Strengere Rechte (--harden) ---
# Dieselben Zeilen wie in systemd/mqvpn-server.service.in; dort steht, wofür sie sind.
HARDENING=/etc/systemd/system/$UNIT.service.d/hardening.conf

# Regeln ohne Zähler: mit den neuen Rechten müssen es dieselben sein
fw_rules() {
    local t
    for t in iptables-save ip6tables-save; do
        command -v $t >/dev/null || continue
        $t 2>/dev/null | grep '^-A' | sort || true
    done
}

plain_restart() {
    systemctl daemon-reload || true
    # sonst verweigert systemd nach drei Starts in einer Minute den nächsten
    systemctl reset-failed "$UNIT" 2>/dev/null || true
    systemctl restart "$UNIT" || true
    sleep 3
    systemctl is-active --quiet "$UNIT"
}

set_hardening() { # on|off
    local before after
    if [ "$1" = off ]; then
        [ -f "$HARDENING" ] || { info "strengere Rechte sind nicht gesetzt"; return 0; }
        rm -f "$HARDENING"
        plain_restart || die "$UNIT läuft nicht (journalctl -u $UNIT)"
        info "strengere Rechte sind wieder aus"
        return 0
    fi
    systemctl is-active --quiet "$UNIT" || die "$UNIT läuft nicht, erst das beheben"
    before=$(fw_rules)
    mkdir -p "$(dirname "$HARDENING")"
    cat > "$HARDENING" <<'EOF'
# Von mqvpn-server-update.sh --harden; weg mit --unharden
[Service]
CapabilityBoundingSet=
CapabilityBoundingSet=CAP_NET_ADMIN CAP_NET_RAW CAP_NET_BIND_SERVICE
NoNewPrivileges=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_NETLINK AF_UNIX
DevicePolicy=closed
DeviceAllow=/dev/net/tun rw
RestrictSUIDSGID=yes
ProtectKernelLogs=yes
ProtectClock=yes
ProtectHostname=yes
ProtectProc=invisible
LockPersonality=yes
MemoryDenyWriteExecute=yes
RestrictRealtime=yes
RestrictNamespaces=yes
SystemCallArchitectures=native
SystemCallFilter=@system-service
SystemCallErrorNumber=EPERM
EOF
    if plain_restart; then
        after=$(fw_rules)
        if [ "$before" = "$after" ]; then
            info "strengere Rechte sind aktiv ($HARDENING)"
            return 0
        fi
        echo "Mit den strengeren Rechten sind die Firewall-Regeln anders:" >&2
        diff <(echo "$before") <(echo "$after") >&2 || true
    else
        journalctl -u "$UNIT" -n 15 --no-pager >&2 || true
    fi
    rm -f "$HARDENING"
    plain_restart || die "$UNIT läuft auch ohne die strengeren Rechte nicht (journalctl -u $UNIT)"
    die "strengere Rechte passen hier nicht und sind wieder aus; der Server läuft wie vorher"
}

if [ -n "$HARDEN" ] && [ $LATEST = 0 ] && [ $ROLLBACK = 0 ] && [ -z "$SRC" ]; then
    set_hardening "$HARDEN"
    exit 0
fi

if [ $ROLLBACK = 1 ]; then
    [ -f "$BACKUP" ] || die "keine Sicherung $BACKUP vorhanden"
    cp "$BACKUP" "$BIN.new" && mv -f "$BIN.new" "$BIN"
    info "vorheriges Programm wiederhergestellt"
    restart_or_restore
    exit 0
fi

TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
if [ $LATEST = 1 ]; then
    [ "$(uname -m)" = x86_64 ] || die "das Release gibt es nur für x86_64"
    command -v curl >/dev/null || die "curl fehlt (apt-get install curl)"
    for f in SHA256SUMS $ASSET; do
        curl -fsSL --retry 3 -o "$TMP/$f" "$REL/$f" || die "Download von $f fehlgeschlagen"
    done
    (cd "$TMP" && grep -E "[ *]$ASSET\$" SHA256SUMS | sha256sum -c --status -) \
        || die "Prüfsumme von $ASSET stimmt nicht"
    if cmp -s "$TMP/$ASSET" "$BIN"; then
        info "schon aktuell: $("$BIN" --version 2>&1 | head -1)"
        [ -z "$HARDEN" ] || set_hardening "$HARDEN"
        exit 0
    fi
    SRC="$TMP/$ASSET"
fi
[ -n "$SRC" ] || die "Aufruf: $0 --latest | <mqvpn-server-…tar.gz | mqvpn-Binary> | --rollback"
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
[ -z "$HARDEN" ] || set_hardening "$HARDEN"
