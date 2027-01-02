#!/usr/bin/env bash
# mqvpn-webui-install.sh — kleine Weboberfläche für den mqvpn-Server (Clients, QR-Codes,
# Stats, Update). Nur im Heimnetz und im Tunnel erreichbar, mit Passwort, nie aus dem Internet.
#
#   bash mqvpn-webui-install.sh                   # neuestes Release holen, einrichten, einschalten
#   bash mqvpn-webui-install.sh DATEI             # dasselbe mit einer Datei (mqvpn-webui-linux-x86_64)
#   bash mqvpn-webui-install.sh --off | --on      # aus- / einschalten
#   bash mqvpn-webui-install.sh --reset-password  # neues Passwort ausgeben
#   bash mqvpn-webui-install.sh --remove          # alles wieder entfernen (Server-Konfig bleibt)
#
# Optionen beim Einrichten:  --port 8444   --host vpn.example.org:443 (Adresse für die Links)
#                            --yes  (Server ohne Nachfrage neu starten)
# Eigenes Zertifikat: /etc/mqvpn-webui/cert.pem und key.pem ersetzen, Gruppe mqvpn-webui.
set -euo pipefail

REPO=ShiroCookie/mqvpn-shiro
ASSET=mqvpn-webui-linux-x86_64
NAME=mqvpn-webui
BIN=/usr/local/bin/$NAME
ETC=/etc/$NAME
STATE=/var/lib/$NAME
UNITS=/etc/systemd/system
CONF=/etc/mqvpn/server.conf
SCRIPT=/usr/local/sbin/mqvpn-server-update.sh
SERVER=mqvpn-server
# Öffentlicher Schlüssel (Ed25519) der Releases, derselbe wie im Update-Knopf und in der Linux-App.
# Mit einem neuen UPDATE_SIGNING_KEY auch hier ändern ("Update public key" im Release-Lauf).
PUBKEY=MCowBQYDK2VwAyEAaEtc/YO2+g7HynNHpTVgNlkGdyFtgYa3jGk8mRN7ANs=

info() { echo "[*] $*"; }
ok()   { echo "[+] $*"; }
warn() { echo "[!] $*" >&2; }
die()  { echo "[x] $*" >&2; exit 1; }

DO=install; SRC=""; PORT=""; LINK_HOST=""; YES=0
while [ $# -gt 0 ]; do
    case $1 in
        --off|--on|--remove|--reset-password) DO=${1#--} ;;
        --port|--host) [ $# -ge 2 ] || die "$1: Wert fehlt"
            if [ "$1" = --port ]; then PORT=$2; else LINK_HOST=$2; fi; shift ;;
        --yes) YES=1 ;;
        -h|--help) sed -n 2,15p "$0"; exit 0 ;;
        -*) die "Unbekannte Option: $1" ;;
        *) SRC=$1 ;;
    esac
    shift
done
[ "$(id -u)" = 0 ] || die "Bitte als root ausführen"
[ -z "$PORT" ] || { [[ $PORT =~ ^[0-9]{1,5}$ ]] && [ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ]; } || die "Ungültiger Port: $PORT"
[ -z "$LINK_HOST" ] || [[ $LINK_HOST =~ ^[][A-Za-z0-9.:-]+$ ]] || die "--host: Name oder IP, auf Wunsch mit :Port"

WEB=$NAME.service; SOCK=$NAME-helper.socket; HELPER=$NAME-helper.service
# In $STATE schreibt nur der Benutzer der WebUI, nie root: dort könnten Links liegen
as_user() { setpriv --reuid=$NAME --regid=$NAME --clear-groups -- "$@"; }
set_password() {
    PASS=$("$BIN" new-password)
    printf '%s\n' "$PASS" | as_user "$BIN" set-password --state "$STATE"
}

case $DO in
    off) systemctl disable --now $WEB $SOCK; systemctl stop $HELPER; ok "WebUI aus"; exit 0 ;;
    on)  systemctl enable --now $SOCK $WEB; ok "WebUI an"; exit 0 ;;
    reset-password)
        [ -x $BIN ] || die "die WebUI ist nicht installiert"
        set_password; systemctl try-restart $WEB; ok "Neues Passwort: $PASS"; exit 0 ;;
    remove)
        systemctl disable --now $WEB $SOCK 2>/dev/null || true
        systemctl stop $HELPER 2>/dev/null || true
        rm -f /etc/systemd/system/mqvpn-webui.service /etc/systemd/system/mqvpn-webui-helper.socket \
            /etc/systemd/system/mqvpn-webui-helper.service /usr/local/bin/mqvpn-webui
        rm -rf /etc/systemd/system/mqvpn-webui.service.d /etc/systemd/system/mqvpn-webui-helper.service.d \
            /etc/mqvpn-webui /var/lib/mqvpn-webui /var/lib/mqvpn-webui-update
        systemctl daemon-reload
        userdel $NAME 2>/dev/null || true
        ok "WebUI entfernt. Server, Clients und $CONF sind unverändert"; exit 0 ;;
esac

[ -f $CONF ] || die "$CONF fehlt: erst den Server einrichten (mqvpn-lxc-install.sh)"
! grep -q '^[[:space:]]*{' $CONF || die "$CONF ist JSON, die WebUI kann nur INI"
for c in curl openssl; do command -v $c >/dev/null || die "$c fehlt (apt-get install curl openssl)"; done
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT

MQVPN=$(systemctl show -p ExecStart $SERVER 2>/dev/null | grep -o 'path=[^ ;]*' | head -1 | cut -d= -f2 || true)
[ -n "$MQVPN" ] && [ -x "$MQVPN" ] || die "das Programm von $SERVER wurde nicht gefunden"

# ---- Programm ----
if [ -z "$SRC" ]; then
    U=https://github.com/$REPO/releases/latest/download
    info "lade $ASSET"
    curl -fsSL -o "$TMP/$ASSET" "$U/$ASSET" || die "Download fehlgeschlagen (hat das neueste Release schon eine WebUI?)"
    curl -fsSL -o "$TMP/sig" "$U/$ASSET.sig" || die "die Signatur fehlt im Release"
    printf '%s\n' '-----BEGIN PUBLIC KEY-----' "$PUBKEY" '-----END PUBLIC KEY-----' > "$TMP/pub.pem"
    openssl pkeyutl -verify -pubin -inkey "$TMP/pub.pem" -rawin -in "$TMP/$ASSET" -sigfile "$TMP/sig" >/dev/null 2>&1 \
        || die "die Signatur stimmt nicht, nichts installiert"
    SRC=$TMP/$ASSET
fi
install -m 755 "$SRC" $BIN.new
$BIN.new --version >/dev/null 2>&1 || { rm -f $BIN.new; die "das Programm startet hier nicht (braucht glibc 2.39, also Debian 13 oder Ubuntu 24.04)"; }
mv -f $BIN.new $BIN
info "$($BIN --version)"

# Das Update im Browser läuft über das vorhandene Skript
HERE=$(dirname "$(readlink -f "$0")")
if [ -f "$HERE/mqvpn-server-update.sh" ] && [ "$HERE" != "$(dirname $SCRIPT)" ]; then
    install -m 755 "$HERE/mqvpn-server-update.sh" $SCRIPT
elif [ ! -x $SCRIPT ]; then
    curl -fsSL -o "$TMP/u.sh" "https://raw.githubusercontent.com/$REPO/main/homelab/mqvpn-server-update.sh" || die "Update-Skript nicht geladen"
    bash -n "$TMP/u.sh" && install -m 755 "$TMP/u.sh" $SCRIPT
fi

# ---- Benutzer, Zertifikat, Passwort ----
id $NAME >/dev/null 2>&1 || useradd --system --user-group --no-create-home --home-dir $STATE --shell /usr/sbin/nologin $NAME
install -d -m 750 -o root -g $NAME $ETC
install -d -m 700 -o $NAME -g $NAME $STATE
if [ ! -f $ETC/cert.pem ]; then
    SAN="DNS:$(hostname)"
    for a in $(hostname -I 2>/dev/null); do SAN+=",IP:$a"; done
    (umask 077; openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 -subj "/CN=mqvpn WebUI" \
        -addext "subjectAltName=$SAN" -keyout $ETC/key.pem -out $ETC/cert.pem 2>/dev/null) || die "Zertifikat nicht erstellt"
    chgrp $NAME $ETC/*.pem; chmod 640 $ETC/*.pem
fi
PASS=""
if [ ! -f $STATE/settings.json ]; then
    [ -z "$LINK_HOST" ] || printf '{"link_host":"%s"}\n' "$LINK_HOST" | as_user sh -c "umask 077; cat > $STATE/settings.json"
    set_password
elif [ -n "$LINK_HOST" ]; then
    warn "--host gilt nur beim ersten Einrichten, sonst im Browser unter „Server“ ändern"
fi

# ---- Dienste ----
[ -n "$PORT" ] || PORT=$(sed -n 's/^ExecStart=.*--listen \[::\]:\([0-9]*\).*/\1/p' $UNITS/$WEB 2>/dev/null || true)
PORT=${PORT:-8444}
CAP=""; [ "$PORT" -ge 1024 ] || CAP=CAP_NET_BIND_SERVICE
cat > $UNITS/$WEB <<EOF
[Unit]
Description=mqvpn WebUI (nur Heimnetz)
After=network.target $SOCK
Wants=$SOCK

[Service]
ExecStart=$BIN serve --listen [::]:$PORT
User=$NAME
Group=$NAME
Restart=on-failure
RestartSec=3
MemoryMax=192M
TasksMax=80
UMask=0077
NoNewPrivileges=yes
CapabilityBoundingSet=$CAP
AmbientCapabilities=$CAP
ProtectSystem=strict
ReadWritePaths=$STATE
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectControlGroups=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX AF_NETLINK
RestrictNamespaces=yes
RestrictSUIDSGID=yes
LockPersonality=yes
MemoryDenyWriteExecute=yes
SystemCallArchitectures=native
SystemCallFilter=@system-service

[Install]
WantedBy=multi-user.target
EOF
cat > $UNITS/$SOCK <<EOF
[Unit]
Description=mqvpn WebUI: Helfer

[Socket]
ListenStream=/run/$NAME.sock
SocketUser=root
SocketGroup=$NAME
SocketMode=0660

[Install]
WantedBy=sockets.target
EOF
# Startet das Update-Skript (systemctl, /usr/local/bin): deshalb root und weniger Sperren.
cat > $UNITS/$HELPER <<EOF
[Unit]
Description=mqvpn WebUI: Helfer (Server-Konfig, Links, Update)
Requires=$SOCK

[Service]
ExecStart=$BIN helper --user $NAME --config $CONF --mqvpn $MQVPN --script $SCRIPT
NoNewPrivileges=yes
ProtectHome=yes
PrivateTmp=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX AF_NETLINK
LockPersonality=yes
EOF

# ---- Stats: Control-API des Servers, nur auf diesem Rechner ----
RESTART=""
if ! awk '{ l = tolower($0) } l ~ /^[ \t]*\[/ { c = l ~ /^[ \t]*\[[ \t]*control[ \t]*\]/ }
          c && l ~ /^[ \t]*listen[ \t]*=[ \t]*[^ \t]/ { f = 1 } END { exit !f }' $CONF; then
    cp -p $CONF $CONF.webui.bak
    printf '\n[Control]\nListen = 127.0.0.1:9090\n' >> $CONF
    info "$CONF: [Control] Listen = 127.0.0.1:9090 ergänzt (Sicherung: $CONF.webui.bak)"
    RESTART=1
fi

systemctl daemon-reload
systemctl enable $SOCK $WEB 2>/dev/null
systemctl stop $WEB $HELPER 2>/dev/null || true
systemctl restart $SOCK
up() { systemctl reset-failed "$1" 2>/dev/null || true; systemctl restart "$1" || true; sleep 2; systemctl is-active --quiet "$1"; }
LESS=(PrivateDevices=no ProtectSystem=no ReadWritePaths= ProtectHome=no PrivateTmp=no ProtectKernelTunables=no
    ProtectKernelModules=no ProtectControlGroups=no RestrictNamespaces=no)
for u in $HELPER $WEB; do
    rm -f "$UNITS/$u.d/lxc.conf"
    systemctl daemon-reload
    up $u && continue
    # in manchen Containern geht ein Teil der Sperren nicht: so wenig wie möglich herausnehmen
    mkdir -p "$UNITS/$u.d"
    for n in 1 ${#LESS[@]}; do
        { echo '[Service]'; printf '%s\n' "${LESS[@]:0:n}"; } > "$UNITS/$u.d/lxc.conf"
        systemctl daemon-reload
        up $u && { info "$u läuft mit dieser Ausnahme, mehr lässt der Container nicht zu: ${LESS[*]:0:n}"; continue 2; }
    done
    die "$u startet nicht: journalctl -u $u"
done

if [ -n "$RESTART" ]; then
    A=n
    if [ $YES = 1 ]; then A=j
    elif [ -t 0 ]; then read -r -p "Der Server muss einmal neu starten, alle sind kurz getrennt. Jetzt? [j/N] " A; fi
    case $A in
        [jJyY]*) systemctl restart $SERVER || true; sleep 2
            systemctl is-active --quiet $SERVER || { cp -p $CONF.webui.bak $CONF; systemctl restart $SERVER; die "der Server startete damit nicht, die alte Konfig ist zurück"; } ;;
        *) warn "Stats gehen erst nach: systemctl restart $SERVER" ;;
    esac
fi

echo
ok "WebUI läuft:"
for a in $(hostname -I 2>/dev/null); do case $a in *:*) ;; *) echo "      https://$a:$PORT" ;; esac; done
[ -z "$PASS" ] || echo "    Passwort: $PASS   (im Browser änderbar)"
echo "    Der Browser warnt einmal vor dem eigenen Zertifikat. Es ist das richtige mit diesem Fingerabdruck:"
echo "    $(openssl x509 -in $ETC/cert.pem -noout -fingerprint -sha256 | cut -d= -f2)"
echo "    Den Port $PORT im Router nicht freigeben."
