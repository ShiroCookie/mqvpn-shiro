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

## Server aus diesem Repo (statt offizieller Version)

Einige Verbesserungen wirken nur, wenn der Server sie auch hat – vor allem der adaptive
Stream-Rückstau (Videocalls/Spiele/Ping, während etwas lädt: Verzögerung ~160 → ~70 ms).
Clients aus diesem Repo bleiben mit dem offiziellen Server kompatibel und umgekehrt.

```
# hier gebaut: mqvpn-server-<version>-x86_64.tar.gz (Binary + Script), in den CT kopieren:
pct push 112 mqvpn-server-0.20.0+private-x86_64.tar.gz /root/mqvpn-server.tar.gz
pct exec 112 -- bash -c 'tar -xzf /root/mqvpn-server.tar.gz -C /root && bash /root/mqvpn-server/mqvpn-server-update.sh /root/mqvpn-server/mqvpn'
# zurück:   pct exec 112 -- bash /root/mqvpn-server/mqvpn-server-update.sh --rollback
```

`mqvpn-server-update.sh` findet das Programm über die systemd-Unit, sichert es als
`<pfad>.previous`, prüft das neue (Bibliotheken, `--version` → `0.20.0+private`), ergänzt
`AllowClientScheduler = true` in `[Multipath]` (damit „Low latency“ auch den Download
betrifft; `--no-config` lässt die Konfig in Ruhe) und startet neu – startet der Dienst
nicht, kommt automatisch das alte Programm zurück. Ein späterer Lauf des offiziellen
Installers setzt wieder die offizielle Version ein.
