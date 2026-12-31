#!/usr/bin/env bash
# mqvpn-lxc-install.sh — mqvpn-Server in einem Proxmox-LXC (Debian 12/13, Ubuntu 22.04+)
#
# Nutzt den offiziellen mqvpn-Installer (Release-Download mit SHA256-Prüfung)
# und ergänzt die LXC-spezifischen Schritte:
#   - Prüfung von /dev/net/tun und IP-Forwarding im Container
#   - Installation der Abhängigkeiten
#   - optional eigenes TLS-Zertifikat (empfohlen für Hotel-WLAN!)
#   - Fallback, falls systemd-Sandboxing im Container nicht funktioniert
#   - Ausgabe der Werte für die Android-App
#
# Aufruf (im Container, als root):
#   bash mqvpn-lxc-install.sh [--port 443] [--public-port 443] [--host vpn.example.org]
#                             [--cert fullchain.pem --key privkey.pem] [--subnet 10.0.0.0/24]
#                             [--lan-dns 192.168.1.2]
#   bash mqvpn-lxc-install.sh --uninstall | --purge
#
#   --lan-dns IP  leitet alle DNS-Anfragen der VPN-Clients an deinen eigenen
#                 DNS-Server um (Router, Pi-hole, AdGuard ...), damit lokale
#                 Namen auflösen. Die App selbst fragt fest 8.8.8.8/1.1.1.1.
set -euo pipefail

PORT=""             # UDP-Port, auf dem der Server im Container lauscht (Standard: der bisherige, sonst 443)
PUBLIC_PORT=""      # Port, den der Router nach außen freigibt (Standard: = PORT)
PUBLIC_HOST=""      # Domain oder öffentliche IP, die das Handy anwählt
SUBNET="10.0.0.0/24"
CERT=""; KEY=""
LAN_DNS=""
UNINSTALL=""
INSTALLER_URL="https://github.com/mp0rta/mqvpn/releases/latest/download/install.sh"

info() { echo "[*] $*"; }
ok()   { echo "[+] $*"; }
warn() { echo "[!] $*" >&2; }
die()  { echo "[x] $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --port)        PORT="$2"; shift 2 ;;
        --public-port) PUBLIC_PORT="$2"; shift 2 ;;
        --host)        PUBLIC_HOST="$2"; shift 2 ;;
        --subnet)      SUBNET="$2"; shift 2 ;;
        --cert)        CERT="$2"; shift 2 ;;
        --key)         KEY="$2"; shift 2 ;;
        --lan-dns)     LAN_DNS="$2"; shift 2 ;;
        --uninstall)   UNINSTALL="--uninstall"; shift ;;
        --purge)       UNINSTALL="--purge"; shift ;;
        -h|--help)     sed -n 2,21p "$0"; exit 0 ;;
        *) die "Unbekannte Option: $1" ;;
    esac
done
CONF=/etc/mqvpn/server.conf
# „Listen = …:PORT“ in [Interface], nicht in [Control]; wie der Parser des Servers:
# Einrückung und Groß/Klein egal. \1 = alles vor dem Port, \2 = Port
IFACE='/^[[:space:]]*\[Interface\]/I,/^[[:space:]]*\[/'
LISTEN='^\([[:space:]]*Listen[[:space:]]*=.*:\)\([0-9][0-9]*\)[[:space:]]*$'
if [ -z "$PORT" ] && [ -f "$CONF" ]; then
    # Update ohne --port: den eingestellten Port behalten
    PORT=$(sed -n "$IFACE s/$LISTEN/\2/Ip" "$CONF" | head -1)
fi
PORT="${PORT:-443}"
PUBLIC_PORT="${PUBLIC_PORT:-$PORT}"
[[ "$PORT" =~ ^[0-9]+$ ]] && [ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] || die "Ungültiger Port: $PORT"
[ -z "$LAN_DNS" ] || [[ "$LAN_DNS" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || die "--lan-dns braucht eine IPv4-Adresse"
{ [ -n "$CERT" ] && [ -z "$KEY" ]; } || { [ -z "$CERT" ] && [ -n "$KEY" ]; } && die "--cert und --key nur zusammen angeben"

[ "$(id -u)" -eq 0 ] || die "Bitte als root ausführen"
. /etc/os-release
case "$ID" in debian|ubuntu) ;; *) die "Nur Debian/Ubuntu-Container werden unterstützt (gefunden: $ID)" ;; esac

fetch_installer() {
    command -v curl >/dev/null || { apt-get update -qq; apt-get install -y -qq curl ca-certificates; }
    TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
    curl -fsSL -o "$TMP/install.sh" "$INSTALLER_URL" || die "Download des offiziellen Installers fehlgeschlagen"
}

if [ -n "$UNINSTALL" ]; then
    fetch_installer
    bash "$TMP/install.sh" "$UNINSTALL"
    rm -f /etc/systemd/system/mqvpn-server.service.d/lxc.conf \
          /etc/systemd/system/mqvpn-server.service.d/lan-dns.conf \
          /etc/systemd/system/mqvpn-server.service.d/wait-route.conf \
          /usr/local/lib/mqvpn/wait-default-route.sh
    systemctl daemon-reload
    exit 0
fi

# --- 1. LXC-Voraussetzungen -------------------------------------------------
info "[1/5] Prüfe Container-Voraussetzungen..."
if ! { [ -c /dev/net/tun ] && ( exec 3<>/dev/net/tun ) 2>/dev/null; }; then
    cat >&2 <<'EOF'
[x] /dev/net/tun ist im Container nicht verfügbar.

    Auf dem Proxmox-HOST ausführen (CTID = Nummer des Containers):

      Proxmox VE 8 / 9 (empfohlen):
        pct set <CTID> -dev0 /dev/net/tun

      oder manuell in /etc/pve/lxc/<CTID>.conf ergänzen:
        lxc.cgroup2.devices.allow: c 10:200 rwm
        lxc.mount.entry: /dev/net/tun dev/net/tun none bind,create=file

    Danach den Container neu starten (pct reboot <CTID>) und dieses Script erneut ausführen.
EOF
    exit 1
fi
ok "/dev/net/tun vorhanden"

if ! sysctl -qw net.ipv4.ip_forward=1 2>/dev/null; then
    die "IP-Forwarding lässt sich im Container nicht setzen (net.ipv4.ip_forward)."
fi
ok "IP-Forwarding setzbar"

# --- 2. Abhängigkeiten ------------------------------------------------------
info "[2/5] Installiere Abhängigkeiten..."
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq curl ca-certificates openssl iptables iproute2 procps >/dev/null
apt-get install -y -qq libevent-2.1-7t64 >/dev/null 2>&1 \
    || apt-get install -y -qq libevent-2.1-7 >/dev/null \
    || die "libevent konnte nicht installiert werden"
ok "Abhängigkeiten installiert"

# --- 3. Zertifikat ----------------------------------------------------------
info "[3/5] TLS-Zertifikat..."
mkdir -p /etc/mqvpn
SELF_SIGNED=1
if [ -n "$CERT" ]; then
    [ -r "$CERT" ] && [ -r "$KEY" ] || die "Zertifikat/Schlüssel nicht lesbar"
    install -m 600 "$CERT" /etc/mqvpn/server.crt
    install -m 600 "$KEY"  /etc/mqvpn/server.key
    SELF_SIGNED=0
    ok "Eigenes Zertifikat übernommen"
elif [ -e /etc/mqvpn/server.crt ] && ! openssl x509 -in /etc/mqvpn/server.crt -noout -subject 2>/dev/null | grep -q "CN *= *mqvpn$"; then
    SELF_SIGNED=0
    ok "Vorhandenes Zertifikat wird beibehalten"
else
    warn "Kein Zertifikat angegeben: es wird ein selbstsigniertes erzeugt (siehe Hinweis am Ende)."
fi

# --- 4. Offizieller Installer -----------------------------------------------
info "[4/5] Starte offiziellen mqvpn-Installer..."
fetch_installer
# Bei erneutem Aufruf behält der Installer die alte Config: Port hier nachziehen
# (ohne --port ist es der alte).
NEW=1
if [ -f "$CONF" ]; then
    NEW=0
    sed -i "$IFACE s/$LISTEN/\1$PORT/I" "$CONF"
fi
bash "$TMP/install.sh" --port "$PORT" --subnet "$SUBNET"
# Der offizielle Installer lässt nur IPv4 zu. Neue Config: [::] nimmt IPv4 und
# IPv6 an (nur mit IPv6 im Container). Eine vorhandene bleibt, wie sie ist.
if [ "$NEW" -eq 1 ] && [ -s /proc/net/if_inet6 ]; then
    sed -i "$IFACE s/^\([[:space:]]*Listen[[:space:]]*=[[:space:]]*\)0\.0\.0\.0:/\1[::]:/I" "$CONF"
fi

# --- DNS ins Heimnetz umleiten (optional) -----------------------------------
DROPIN_DIR=/etc/systemd/system/mqvpn-server.service.d
if [ -n "$LAN_DNS" ]; then
    TUN=$(sed -n 's/^[[:space:]]*TunName[[:space:]]*=[[:space:]]*\([^[:space:]]*\).*/\1/p' /etc/mqvpn/server.conf | head -1)
    TUN="${TUN:-mqvpn0}"
    mkdir -p "$DROPIN_DIR"
    # DNAT: Port 53 -> eigener DNS. Port 853 (DNS-over-TLS, Androids "Privates DNS")
    # wird abgewiesen, damit das Handy auf normales DNS zurückfällt und die Umleitung greift.
    {
        echo "# Von mqvpn-lxc-install.sh: DNS der VPN-Clients -> $LAN_DNS"
        echo "[Service]"
        for p in udp tcp; do
            echo "ExecStartPost=/usr/sbin/iptables -t nat -A PREROUTING -i $TUN -p $p --dport 53 -j DNAT --to-destination $LAN_DNS -m comment --comment mqvpn-lan-dns"
            echo "ExecStopPost=-/usr/sbin/iptables -t nat -D PREROUTING -i $TUN -p $p --dport 53 -j DNAT --to-destination $LAN_DNS -m comment --comment mqvpn-lan-dns"
        done
        echo "ExecStartPost=/usr/sbin/iptables -I FORWARD -i $TUN -p tcp --dport 853 -j REJECT --reject-with tcp-reset -m comment --comment mqvpn-lan-dns"
        echo "ExecStopPost=-/usr/sbin/iptables -D FORWARD -i $TUN -p tcp --dport 853 -j REJECT --reject-with tcp-reset -m comment --comment mqvpn-lan-dns"
    } > "$DROPIN_DIR/lan-dns.conf"
    systemctl daemon-reload
    ok "DNS der VPN-Clients wird an $LAN_DNS umgeleitet"
fi

# --- Beim Booten auf die Default-Route warten --------------------------------
# Das NAT-Script von mqvpn sucht das Uplink-Interface nur einmal beim Start.
# Startet der Dienst, bevor DHCP/SLAAC fertig ist, legt es KEIN IPv4-NAT an
# ("could not detect default interface, skipping IPv4 NAT rules") – dann geht
# nur TCP boost, Ping/DNS/UDP der Clients nicht. Darum vorher warten.
mkdir -p "$DROPIN_DIR" /usr/local/lib/mqvpn
cat > /usr/local/lib/mqvpn/wait-default-route.sh <<'EOF'
#!/bin/sh
# Wartet bis zu 60 s auf die IPv4-Default-Route und – wenn Subnet6 gesetzt
# ist – bis zu 30 s auf die IPv6-Default-Route. Bricht nie ab (exit 0).
i=0
while [ $i -lt 60 ] && ! ip -4 route show default | grep -q .; do sleep 1; i=$((i+1)); done
if grep -q '^[[:space:]]*Subnet6' /etc/mqvpn/server.conf 2>/dev/null; then
    i=0
    while [ $i -lt 30 ] && ! ip -6 route show default | grep -q .; do sleep 1; i=$((i+1)); done
fi
exit 0
EOF
chmod 755 /usr/local/lib/mqvpn/wait-default-route.sh
cat > "$DROPIN_DIR/wait-route.conf" <<'EOF'
# Von mqvpn-lxc-install.sh: erst auf die Default-Route warten, dann NAT einrichten
[Service]
ExecStartPre=
ExecStartPre=/usr/local/lib/mqvpn/wait-default-route.sh
ExecStartPre=/usr/local/lib/mqvpn/mqvpn-server-nat.sh setup /etc/mqvpn/server.conf
EOF
systemctl daemon-reload

# --- 5. Dienst starten (mit LXC-Fallback) -----------------------------------
info "[5/5] Starte mqvpn-server..."
systemctl enable mqvpn-server >/dev/null 2>&1
systemctl restart mqvpn-server || true
sleep 2
if ! systemctl is-active --quiet mqvpn-server; then
    if journalctl -u mqvpn-server -n 30 --no-pager 2>/dev/null | grep -qE "NAMESPACE|226/"; then
        warn "systemd-Sandboxing wird im Container nicht unterstützt (meist: nesting=0). Lockere es für diesen Dienst."
        warn "Alternative: auf dem Host 'pct set <CTID> -features nesting=1' und diesen Drop-in wieder löschen."
        mkdir -p /etc/systemd/system/mqvpn-server.service.d
        cat > /etc/systemd/system/mqvpn-server.service.d/lxc.conf <<'EOF'
# Von mqvpn-lxc-install.sh: systemd-Sandboxing im LXC ohne nesting nicht verfügbar
[Service]
ProtectHome=no
ProtectSystem=no
PrivateTmp=no
ProtectKernelModules=no
ProtectControlGroups=no
EOF
        systemctl daemon-reload
        systemctl restart mqvpn-server || true
        sleep 2
    fi
fi
systemctl is-active --quiet mqvpn-server \
    || die "mqvpn-server läuft nicht. Log: journalctl -u mqvpn-server -n 50"
ok "mqvpn-server läuft"

# --- Ausgabe für die App ----------------------------------------------------
AUTH_KEY=$(sed -n '/^\[Auth\]/,/^\[/{ s/^[[:space:]]*Key[[:space:]]*=[[:space:]]*\(.*\)/\1/p; }' /etc/mqvpn/server.conf | head -1 | tr -d '[:space:]')
LXC_IP=$(ip -4 route get 1.1.1.1 2>/dev/null | grep -oP 'src \K\S+' || hostname -I | awk '{print $1}')
if [ -z "$PUBLIC_HOST" ]; then
    PUBLIC_HOST=$(curl -fsS -4 --max-time 5 https://ifconfig.me 2>/dev/null || echo "<deine-öffentliche-IP-oder-DynDNS>")
fi

cat <<EOF

==================================================================
 mqvpn-Server läuft
==================================================================
 Router: Portweiterleitung einrichten
   UDP ${PUBLIC_PORT} (extern)  ->  ${LXC_IP}:${PORT} (Container)
   Für IPv6 zusätzlich: UDP ${PORT} auf die IPv6-Adresse des Containers erlauben
   und diese als AAAA-Eintrag im DNS hinterlegen (ohne beides läuft alles über IPv4)

 Android-App (mqvpn aus F-Droid):
   Server address : ${PUBLIC_HOST}:${PUBLIC_PORT}
   Access key     : ${AUTH_KEY}
EOF
if [ "$SELF_SIGNED" -eq 1 ]; then
cat <<'EOF'
   Trust self-signed certificate : EIN  (nötig bei selbstsigniertem Zertifikat)

 [!] WICHTIG für Hotel-WLAN: Mit selbstsigniertem Zertifikat prüft die App
     den Server NICHT. Ein Angreifer im selben WLAN könnte sich dazwischen-
     schalten und den Access key abgreifen. Für den Alltag ein echtes
     Zertifikat (z. B. Let's Encrypt für deine DynDNS-Domain) verwenden und
     das Script mit --host <domain> --cert ... --key ... erneut ausführen.
     Das selbstsignierte Zertifikat läuft nach 365 Tagen ab.
EOF
else
cat <<'EOF'
   Trust self-signed certificate : AUS
   (Server address muss zum Namen im Zertifikat passen)
EOF
fi
cat <<'EOF'

 Für Bonding in der App:  "How traffic is split" -> "Throughput"
 (Standard "Low latency" bündelt den Upload nicht.)

 Konfiguration : /etc/mqvpn/server.conf
 Log           : journalctl -u mqvpn-server -f
 Deinstallieren: bash mqvpn-lxc-install.sh --uninstall
==================================================================
EOF
