# Homelab: mqvpn-Server im Proxmox-LXC

| Datei | Läuft auf | Zweck |
|---|---|---|
| `mqvpn-lxc-install.sh` | im mqvpn-LXC (CT 112, Debian 13) | Installiert/aktualisiert den Server über den offiziellen Installer, prüft `/dev/net/tun` und IP-Forwarding, LXC-Fallback für systemd-Sandboxing, optional `--lan-dns` (DNS der Clients → Heim-DNS). Erneut ausführen = Update, Key und Zertifikat bleiben. |
| `mqvpn-cert-sync.sh` | Proxmox-Host | Kopiert das Caddy-Zertifikat aus CT 101 nach CT 112 und startet mqvpn nur bei Änderung neu. `--once`, `--list`, `--install` (täglicher Timer), `--uninstall`. Findet das Wildcard-Zertifikat (`wildcard_.<domain>`) selbst. |

## Wichtige Server-Einstellungen (`/etc/mqvpn/server.conf`)

```
Listen = 0.0.0.0:8443          # UDP; Router: UDP 8443 → CT 112

[Hybrid]
Enabled = true
EgressAllow = 192.168.x.0/24   # Heimnetz! Ohne das scheitert TCP boost zu privaten Zielen

[Auth]
User = handy:<key>             # eigener Key pro Gerät empfohlen (mqvpn --genkey)
```

Voraussetzung im Host: `pct set 112 -dev0 /dev/net/tun`, Container neu starten.

Zertifikat: Caddy holt per DNS-Challenge `*.<domain>`; die App nutzt als
„TLS server name“ eine beliebige Subdomain darunter. DNS-Eintrag der VPN-Adresse
ohne Cloudflare-Proxy, und ohne AAAA-Eintrag oder mit IPv6-Freigabe auf CT 112.

## Bekanntes Boot-Problem (behoben im Script)

Startet mqvpn-server beim Booten, bevor der Container per DHCP/SLAAC seine
Default-Route hat, legt das NAT-Script von mqvpn kein IPv4-NAT an
(`journalctl -u mqvpn-server -b | grep NAT` zeigt
„could not detect default interface, skipping IPv4 NAT rules“). Folge: Clients
erreichen per TCP boost noch alles, aber Ping, DNS und anderes UDP nicht.
`mqvpn-lxc-install.sh` legt deshalb `wait-route.conf` an: vor dem NAT-Setup bis
zu 60 s auf die IPv4- (und mit `Subnet6` bis zu 30 s auf die IPv6-)Default-Route warten.
