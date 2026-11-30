#!/usr/bin/env bash
# mqvpn-cert-sync.sh — läuft auf dem PROXMOX-HOST (als root).
#
# Kopiert das von Caddy verwaltete (Wildcard-)Zertifikat aus CT 101 nach CT 112
# (mqvpn) und startet mqvpn-server nur neu, wenn sich das Zertifikat geändert hat.
#
#   mqvpn-cert-sync.sh --once           einmal synchronisieren (kein Timer, nichts installiert)
#   mqvpn-cert-sync.sh                  dasselbe wie --once
#   mqvpn-cert-sync.sh --install        Script nach /usr/local/sbin kopieren,
#                                       täglichen systemd-Timer einrichten, einmal ausführen
#   mqvpn-cert-sync.sh --uninstall      Timer und installiertes Script entfernen
#   mqvpn-cert-sync.sh --list           gefundene Zertifikate in CT 101 anzeigen
set -euo pipefail

# ---- Einstellungen ----------------------------------------------------------
CADDY_CT=101
MQVPN_CT=112
# Leer = automatisch das (einzige) Wildcard-Zertifikat nehmen.
# Sonst Ordnername wie Caddy ihn speichert, z. B. "wildcard_.meine.domain.de"
# oder "vpn.meine.domain.de".
CERT_NAME=""
# Leer = automatisch suchen. Sonst z. B. /var/lib/caddy/.local/share/caddy
CADDY_DATA=""
# -----------------------------------------------------------------------------

INSTALL_PATH=/usr/local/sbin/mqvpn-cert-sync.sh
UNIT=mqvpn-cert-sync

die()  { echo "[x] $*" >&2; exit 1; }
info() { echo "[*] $*"; }

[ "$(id -u)" -eq 0 ] || die "Bitte als root auf dem Proxmox-Host ausführen"
command -v pct >/dev/null || die "pct nicht gefunden — läuft das auf dem Proxmox-Host?"

ct_running() { pct status "$1" 2>/dev/null | grep -q running; }

find_caddy_data() {
    [ -n "$CADDY_DATA" ] && { echo "$CADDY_DATA"; return; }
    # Debian-Paket, als root gestartet, offizielles Docker-Image, sonstige Benutzer
    pct exec "$CADDY_CT" -- sh -c '
        for d in /var/lib/caddy/.local/share/caddy /root/.local/share/caddy /data/caddy \
                 /home/*/.local/share/caddy; do
            [ -d "$d/certificates" ] && { echo "$d"; exit 0; }
        done
        exit 1' || die "Caddy-Datenverzeichnis in CT $CADDY_CT nicht gefunden. CADDY_DATA im Script setzen.
    (Läuft Caddy dort in Docker? Dann den Volume-Pfad auf dem CT angeben.)"
}

list_certs() {   # gibt "<acme-ordner>/<name>" je Zeile aus
    pct exec "$CADDY_CT" -- sh -c "cd '$1/certificates' && for d in */*/; do
        n=\${d%/}; b=\${n##*/}; [ -f \"\$n/\$b.crt\" ] && echo \"\$n\"; done" 2>/dev/null || true
}

do_sync() {
    ct_running "$CADDY_CT" || die "CT $CADDY_CT (Caddy) läuft nicht"
    ct_running "$MQVPN_CT" || die "CT $MQVPN_CT (mqvpn) läuft nicht"

    local data certs sel name tmp
    data=$(find_caddy_data)
    certs=$(list_certs "$data")
    [ -n "$certs" ] || die "Keine Zertifikate unter $data/certificates in CT $CADDY_CT"

    if [ -n "$CERT_NAME" ]; then
        sel=$(printf '%s\n' "$certs" | awk -F/ -v n="$CERT_NAME" '$2==n' | head -1)
        [ -n "$sel" ] || die "Zertifikat '$CERT_NAME' nicht gefunden. Vorhanden:
$(printf '%s\n' "$certs" | sed 's|.*/|    |')"
    else
        sel=$(printf '%s\n' "$certs" | awk -F/ '$2 ~ /^wildcard_\./')
        [ -n "$sel" ] || die "Kein Wildcard-Zertifikat gefunden. CERT_NAME setzen. Vorhanden:
$(printf '%s\n' "$certs" | sed 's|.*/|    |')"
        [ "$(printf '%s\n' "$sel" | wc -l)" -eq 1 ] || die "Mehrere Wildcard-Zertifikate, bitte CERT_NAME setzen:
$(printf '%s\n' "$sel" | sed 's|.*/|    |')"
    fi
    name=${sel##*/}

    tmp=$(mktemp -d); trap 'rm -rf "$tmp"' RETURN
    pct pull "$CADDY_CT" "$data/certificates/$sel/$name.crt" "$tmp/new.crt"
    pct pull "$CADDY_CT" "$data/certificates/$sel/$name.key" "$tmp/new.key"

    # Plausibilität: gültig, passt zum Schlüssel
    openssl x509 -in "$tmp/new.crt" -noout -checkend 0 >/dev/null \
        || die "Zertifikat $name ist ungültig oder abgelaufen"
    [ "$(openssl x509 -in "$tmp/new.crt" -noout -pubkey | sha256sum)" = \
      "$(openssl pkey -in "$tmp/new.key" -pubout | sha256sum)" ] \
        || die "Zertifikat und Schlüssel passen nicht zusammen"

    if pct pull "$MQVPN_CT" /etc/mqvpn/server.crt "$tmp/old.crt" 2>/dev/null \
       && cmp -s "$tmp/new.crt" "$tmp/old.crt"; then
        info "Zertifikat $name unverändert — nichts zu tun"
        return 0
    fi

    pct exec "$MQVPN_CT" -- mkdir -p /etc/mqvpn
    pct push "$MQVPN_CT" "$tmp/new.crt" /etc/mqvpn/server.crt --perms 600
    pct push "$MQVPN_CT" "$tmp/new.key" /etc/mqvpn/server.key --perms 600
    if pct exec "$MQVPN_CT" -- systemctl is-enabled --quiet mqvpn-server 2>/dev/null; then
        pct exec "$MQVPN_CT" -- systemctl restart mqvpn-server
        info "mqvpn-server in CT $MQVPN_CT neu gestartet"
    fi
    info "Zertifikat $name nach CT $MQVPN_CT kopiert ($(openssl x509 -in "$tmp/new.crt" -noout -enddate))"
}

case "${1:-}" in
    ""|--once)
        do_sync ;;
    --list)
        ct_running "$CADDY_CT" || die "CT $CADDY_CT läuft nicht"
        d=$(find_caddy_data); echo "Caddy-Daten: $d"
        list_certs "$d" | sed 's|.*/|  |' ;;
    --install)
        install -m 700 "$(readlink -f "$0")" "$INSTALL_PATH"
        cat > /etc/systemd/system/$UNIT.service <<EOF
[Unit]
Description=Caddy-Zertifikat aus CT $CADDY_CT nach mqvpn-CT $MQVPN_CT kopieren
After=pve-guests.service

[Service]
Type=oneshot
ExecStart=$INSTALL_PATH
EOF
        cat > /etc/systemd/system/$UNIT.timer <<EOF
[Unit]
Description=Täglicher Zertifikats-Sync für mqvpn

[Timer]
OnCalendar=*-*-* 04:17
OnBootSec=10min
Persistent=true

[Install]
WantedBy=timers.target
EOF
        systemctl daemon-reload
        systemctl enable --now $UNIT.timer
        info "Timer eingerichtet (täglich 04:17 und 10 min nach dem Booten)"
        "$INSTALL_PATH" ;;
    --uninstall)
        systemctl disable --now $UNIT.timer 2>/dev/null || true
        rm -f /etc/systemd/system/$UNIT.service /etc/systemd/system/$UNIT.timer "$INSTALL_PATH"
        systemctl daemon-reload
        info "Timer und Script entfernt" ;;
    -h|--help)
        sed -n 2,13p "$0" ;;
    *)
        die "Unbekannte Option: $1 (siehe --help)" ;;
esac
