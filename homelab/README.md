# Homelab: mqvpn-Server im Proxmox-LXC

| Datei | Läuft auf | Zweck |
|---|---|---|
| `mqvpn-lxc-install.sh` | im mqvpn-LXC (CT 112, Debian 13) | Installiert/aktualisiert den Server über den offiziellen Installer, prüft `/dev/net/tun` und IP-Forwarding, LXC-Fallback für systemd-Sandboxing, optional `--lan-dns` (DNS der Clients → Heim-DNS). Erneut ausführen = Update; Key, Zertifikat und Port bleiben. |
| `mqvpn-cert-sync.sh` | Proxmox-Host | Kopiert das Caddy-Zertifikat aus CT 101 nach CT 112 und startet mqvpn nur bei Änderung neu. `--once`, `--list`, `--install` (täglicher Timer), `--uninstall`. Findet das Wildcard-Zertifikat (`wildcard_.<domain>`) selbst. |

## Wichtige Server-Einstellungen (`/etc/mqvpn/server.conf`)

```
Listen = [::]:8443             # IPv4 und IPv6, UDP; Router: UDP 8443 → CT 112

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
pct push 112 mqvpn-server-0.20.0+shiro-x86_64.tar.gz /root/mqvpn-server.tar.gz
pct exec 112 -- bash -c 'tar -xzf /root/mqvpn-server.tar.gz -C /root && bash /root/mqvpn-server/mqvpn-server-update.sh /root/mqvpn-server/mqvpn'
# zurück:   pct exec 112 -- bash /root/mqvpn-server/mqvpn-server-update.sh --rollback
```

Ab 1.7.2 geht es auch direkt aus dem GitHub-Release, im Container als root:

```
curl -fsSLO https://raw.githubusercontent.com/ShiroCookie/mqvpn-shiro/main/homelab/mqvpn-server-update.sh
bash mqvpn-server-update.sh --latest     # neuestes Release holen, prüfen, einspielen
bash mqvpn-server-update.sh --harden     # optional: Server mit deutlich weniger Rechten; --unharden macht es rückgängig
bash mqvpn-server-update.sh --auto-on    # optional: jede Nacht gegen 04:40; --auto-off schaltet es ab
```

Neu gestartet wird nur bei einer neuen Version (der Tunnel ist dann kurz weg). Nach `--rollback`
das automatische Update abschalten, sonst kommt die neue Version in der nächsten Nacht zurück.

Download zu langsam? `mqvpn-server-measure.sh` schreibt eine Minute lang Tempo, Laufzeit, Sendefenster
und Verlust je Leitung mit (Aufruf steht im Kopf des Scripts), am besten gleichzeitig mit „Record a measurement“ in der App.
Ab 1.7.4 (Server und App) stehen diese Werte schon in der Messung der App, das Script braucht es dafür nicht mehr.

`mqvpn-server-update.sh` findet das Programm über die systemd-Unit, sichert es als
`<pfad>.previous`, prüft das neue (Bibliotheken, `--version` → `1.7.4+shiro`, bis 1.7.3 stand dort die Upstream-Nummer), ergänzt
`AllowClientScheduler = true` in `[Multipath]` (damit „Low latency“ auch den Download
betrifft; `--no-config` lässt die Konfig in Ruhe) und startet neu – startet der Dienst
nicht, kommt automatisch das alte Programm zurück. Ein späterer Lauf des offiziellen
Installers setzt wieder die offizielle Version ein.

## IPv6 als Transport (ab exp22)

Die App kann pro Leitung IPv6 zum Server nehmen (Mobilfunk meist reines IPv6 → keine Carrier-NAT dazwischen).
Dafür am Server:

1. (schreiben die Installer ab 1.7.8 bei neuer Config selbst) `Listen = [::]:8443` in `/etc/mqvpn/server.conf` (statt `0.0.0.0:8443`) → ein Socket für IPv4 und IPv6;
   IPv4-Clients laufen unverändert weiter. Neustart: `systemctl restart mqvpn-server`, im Log
   „listening dual-stack“.
2. Firewall/Router: UDP 8443 auf die IPv6-Adresse des CT 112 erlauben (bei IPv6 gibt es kein Port-Forwarding,
   nur eine Freigabe für genau diese Adresse).
3. DNS: AAAA-Eintrag für den Servernamen auf die **stabile** IPv6-Adresse des CT (die, von der er auch antwortet;
   keine Privacy-Adresse).
4. App: Einstellungen → Network → „Prefer IPv6 to the server“. Kommt über IPv6 keine Antwort, nimmt die Leitung
   nach 2 s wieder IPv4. Der Linux-Client macht das ab 1.7.8 von selbst.

## WebUI: Clients, QR-Codes und Stats im Browser

Im Container, als root:

```bash
curl -fsSLO https://raw.githubusercontent.com/ShiroCookie/mqvpn-shiro/main/homelab/mqvpn-webui-install.sh
bash mqvpn-webui-install.sh --host vpn.example.org:443   # so erreichen die Geräte den Server von außen
```

Am Ende stehen Adresse (`https://IP-des-Containers:8444`) und Passwort da. Der Browser warnt einmal vor dem eigenen
Zertifikat; der Installer zeigt den Fingerabdruck zum Vergleichen.

- Erreichbar nur aus dem Heimnetz und (abschaltbar) durch den Tunnel. Mit TCP boost gilt ein Gerät im Tunnel auch über die Heimnetz-Adresse als Tunnel. Andere VPNs auf dem Server (z. B. ein Anbieter) kommen nicht hinein. Andere Absender werden sofort getrennt, Aufrufe über einen
  Proxy wie Caddy abgelehnt. Port 8444 im Router trotzdem nicht freigeben.
- Clients anlegen und löschen wirkt sofort und steht in `/etc/mqvpn/server.conf`; der Rest der Datei bleibt, wie er ist. Die
  vorige Fassung liegt als `server.conf.webui.bak` daneben.
- Fehlt `[Control] Listen`, ergänzt der Installer `127.0.0.1:9090` (belegt, etwa durch Cockpit: den nächsten freien Port) und fragt vor dem einen Neustart des Servers.
- Der Update-Knopf nimmt nur signierte, neuere Releases und stellt den alten Server wieder her, wenn der neue nicht startet.
- `--off`, `--on`, `--reset-password`, `--remove` tun, was sie sagen.
