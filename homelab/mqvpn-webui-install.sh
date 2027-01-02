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
# wie der Server: ein BOM am Anfang (Windows-Editor) zählt nicht
conf() { LC_ALL=C sed '1s/^\xef\xbb\xbf//' $CONF; }
! conf | grep '^[[:space:]]*{' >/dev/null || die "$CONF ist JSON, die WebUI kann nur INI"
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

# ---- Benutzer, Zertifikat, Passwort ----
id $NAME >/dev/null 2>&1 || useradd --system --user-group --no-create-home --home-dir $STATE --shell /usr/sbin/nologin $NAME
install -d -m 750 -o root -g $NAME $ETC
install -d -m 700 -o $NAME -g $NAME $STATE
# cert.pem kommt als letztes: gibt es sie, ist beides vollständig
if [ ! -s $ETC/cert.pem ] || [ ! -s $ETC/key.pem ]; then
    SAN="DNS:$(hostname)"
    for a in $(hostname -I 2>/dev/null); do SAN+=",IP:$a"; done
    (umask 077; openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 -subj "/CN=mqvpn WebUI" \
        -addext "subjectAltName=$SAN" -keyout "$TMP/key.pem" -out "$TMP/cert.pem" 2>/dev/null) || die "Zertifikat nicht erstellt"
    install -m 640 -g $NAME "$TMP/key.pem" $ETC/key.pem
    install -m 640 -g $NAME "$TMP/cert.pem" $ETC/cert.pem
fi
chgrp $NAME $ETC/cert.pem $ETC/key.pem; chmod 640 $ETC/cert.pem $ETC/key.pem
PASS=""
if ! as_user grep -Eqs '"password": *"[^"]' $STATE/settings.json; then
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
ExecStart=$BIN helper --user $NAME --config $CONF --mqvpn $MQVPN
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
# Antwortet auf HOST:PORT der mqvpn-Server?
answers() {
    local h=${1%:*} r=""
    h=${h#[}; h=${h%]}
    { exec 3<>"/dev/tcp/$h/${1##*:}"; } 2>/dev/null || return 1
    echo '{"cmd":"get_build_info"}' >&3
    read -r -t 3 r <&3 || true
    exec 3>&-
    [[ $r == *'"ok":true'*'"version"'* ]]
}
CONTROL=$(conf | awk '{ l = tolower($0) } l ~ /^[ \t]*\[/ { c = l ~ /^[ \t]*\[[ \t]*control[ \t]*\]/ }
          c && l ~ /^[ \t]*listen[ \t]*=[ \t]*[^ \t]/ { v = $0; sub(/^[^=]*=[ \t]*/, "", v); sub(/[ \t\r]*$/, "", v) } END { print v }')
if [ -z "$CONTROL" ]; then
    # 9090 nehmen auch Cockpit und Prometheus
    for p in $(seq 9090 9109); do
        (exec 3<>/dev/tcp/127.0.0.1/"$p") 2>/dev/null || { CONTROL=127.0.0.1:$p; break; }
    done
    [ -n "$CONTROL" ] || die "kein freier Port für die Control-API (9090 bis 9109)"
    cp -p $CONF $CONF.webui.bak
    printf '\n[Control]\nListen = %s\n' "$CONTROL" >> $CONF
    info "$CONF: [Control] Listen = $CONTROL ergänzt (Sicherung: $CONF.webui.bak)"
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
        [jJyY]*) up $SERVER || {
            cp -p $CONF.webui.bak $CONF
            if up $SERVER; then die "der Server startete damit nicht, die alte Konfig ist zurück und er läuft wieder"; fi
            die "der Server startet nicht, auch nicht mit der alten Konfig: journalctl -u $SERVER"; } ;;
    esac
fi
answers "$CONTROL" || warn "Auf $CONTROL antwortet der Server noch nicht, Stats und Clients gehen so nicht.
    Erst: systemctl restart $SERVER   Hilft das nicht, ist der Port belegt: [Control] Listen in $CONF ändern"

echo
ok "WebUI läuft:"
for a in $(hostname -I 2>/dev/null); do case $a in *:*) ;; *) echo "      https://$a:$PORT" ;; esac; done
[ -z "$PASS" ] || echo "    Passwort: $PASS   (im Browser änderbar)"
echo "    Der Browser warnt einmal vor dem eigenen Zertifikat. Es ist das richtige mit diesem Fingerabdruck:"
echo "    $(openssl x509 -in $ETC/cert.pem -noout -fingerprint -sha256 | cut -d= -f2)"
echo "    Den Port $PORT im Router nicht freigeben."
