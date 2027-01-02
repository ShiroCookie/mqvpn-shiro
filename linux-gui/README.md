# mqvpn-gui – kleine Linux-Oberfläche für den mqvpn-Client

Rust + GPUI (über [gpui-kit](https://crates.io/crates/gpui-kit) 0.11, das GPUI von Zed plus Komponenten).

Drei Reiter:

- **Übersicht**: große Statuskarte mit *Verbinden*/*Trennen*, Dauer, Tunnelrate ↓/↑
  (vom TUN-Gerät, also Nutzdaten) und Verlauf der letzten 60 s. Darunter die
  **Leitungen** als Karten: Typ-Symbol in fester Farbe (WLAN/LAN/USB-Tethering/
  Mobilfunk), IP, Zustand („im Tunnel“, „bereit“, „aus“, „offline“), ↓/↑-Rate,
  Anteil am Tunnelverkehr als Balken und ein Schalter zum Ein-/Ausschalten.
  Ohne Server/Schlüssel erscheint stattdessen eine Willkommenskarte.
- **Statistik**: siehe unten.
- **Einstellungen**: Server (mit **Verbindungslink**), Verbindung (Aufteilung, TCP boost, Reorder,
  zickige Leitung parken, DNS), Routing (Kill-Switch, Split-Tunnel, Ausnahmen), Darstellung,
  Konfig-Export, Protokoll. Schalter wirken sofort, geänderte Textfelder per *Übernehmen*.
- **Verbindungslink**: `mqvpn://host:port?key=…&pin=…` (vom Server mit `sudo mqvpn-server-info`)
  ins Feld einfügen und *Übernehmen* – oder Feld leer lassen, dann kommt der Link aus der
  Zwischenablage. Setzt Adresse, Schlüssel und Pin, leert TLS-Name und „Zertifikat nicht prüfen“.
  Gleiche Regeln wie `mqvpn --connect` (nur `key` und `pin`, Port sonst 443).
- **Reserve-Modus** (Verkehr aufteilen → „Reserve“, `Scheduler = failover`): je Leitung
  „Haupt“/„Reserve“ in der Leitungskarte (`Path`/`BackupPath`). Reserve-Leitungen bleiben ruhig
  (kein Verkehr, kein Keep-alive) und springen ein, wenn keine Hauptleitung mehr geht – gut für
  Mobilfunk mit knappem Volumen. Für Downloads schickt die GUI `RequestServerScheduler = true`;
  der Server braucht dafür `AllowClientScheduler = true` (oder selbst `Scheduler = failover`).
  Labor: beide Leitungen da → 71 Mbit/s nur über die Hauptleitung, Reserve 0 MB; Hauptleitung weg
  → Reserve trägt (10,5 von 12 Mbit/s).
- **Kill-Switch** (`[Interface] KillSwitch`): sperrt allen Verkehr außerhalb des Tunnels, auch
  während des Verbindens/Neuverbindens; das lokale Netz ist dann nicht erreichbar. Schließt sich
  mit Split-Tunnel und Ausnahmen aus (die GUI verweigert die Kombination). Braucht `iptables`
  und `ip6tables`.
- **Server verwalten** (Einstellungen): öffnet die Weboberfläche des Servers im Browser (`homelab/mqvpn-webui-install.sh`).
- **Auto-Update** (nur Release-Builds mit Signatur-Schlüssel): prüft 10 s nach dem Start und dann
  alle 6 h das neueste Release von `ShiroCookie/mqvpn-shiro`, sofort mit *Nach Updates suchen* in den Einstellungen. Ist es neuer und hat ein signiertes
  Desktop-Paket, erscheint oben „Update verfügbar“ mit *Jetzt aktualisieren*. Der Root-Helfer lädt
  Paket und `.sig`, prüft die Ed25519-Signatur gegen den eingebauten Schlüssel, entpackt nach
  `/var/lib/mqvpn-gui/update` (nur root), prüft die Release-Nummer im Paket (nur neuer) und ruft
  dessen `install.sh` auf. Danach *Neu starten* (verbindet wieder, wenn vorher verbunden).
  Von Hand: `mqvpn-gui --check-update`, `mqvpn-gui --verify-update PAKET SIG`,
  `mqvpn-gui --release-tag`. Eigene Builds (ohne `MQVPN_RELEASE_TAG`/`MQVPN_UPDATE_PUBKEY`) haben
  kein Auto-Update.
- **Dynamisch**:
  - neues gewähltes Interface (z. B. Handy per USB-Tethering eingesteckt, Schalter
    „Neue Interfaces automatisch nutzen“) → mqvpn wird nach 3 s stabilem Zustand neu gestartet;
  - Interface neu angelegt (anderer ifindex, z. B. USB neu eingesteckt) → Neustart;
  - Interface verliert nur Verbindung/Adresse → **kein** Neustart, mqvpn hält die
    anderen Pfade und nimmt den Pfad selbst wieder auf (netlink);
  - Haken entfernt → Neustart ohne dieses Interface;
  - mqvpn beendet sich → neuer Versuch mit Backoff (2 s … 30 s).
- **Split-Tunnel** (Feld „Nur diese Netze durch den Tunnel“): z. B.
  `192.168.178.0/24, 10.20.0.0/16`. mqvpn läuft dann mit `ManageRoutes = false`,
  der Hilfsprozess setzt die Netze auf `mqvpn0` – nach jedem Verbinden, nach jedem
  internen Neuaufbau (Logzeile „TUN … configured“) und prüft alle 10 s, ob sie noch
  da sind. Leer = gesamter Verkehr. Als DNS werden dann nur Server gesetzt, die in
  den getunnelten Netzen liegen (z. B. der Heimrouter); sonst bleibt der System-DNS.
  Die GUI warnt, wenn ein Netz mit dem lokalen Netz eines Interfaces kollidiert, und
  lehnt Netze ab, die die Server-Adresse enthalten. Gebündelt wird nur, was durch den
  Tunnel geht.
- **Heimnetz immer durch den Tunnel**: für „gesamter Verkehr“, wenn das WLAN unterwegs dieselben
  Adressen hat wie das Netz zu Hause (`192.168.178.0/24`). Ohne Eintrag gewinnt die Route des
  WLANs, weil sie genauer ist als mqvpns `0.0.0.0/1`. Die Route auf `mqvpn0` hat Metrik 0 und
  schlägt die des NetworkManagers. Ein privater DNS-Server (`192.168.178.1`) bekommt so eine
  Route von selbst. Die Tunnelpakete erreichen den Router vor Ort weiter (Tabelle 28017).
- **Nie durch den Tunnel** (Ausnahmen): IPs, Netze oder Hostnamen, z. B. der Endpoint
  eines anderen WireGuard-Tunnels. Der Hilfsprozess legt dafür `/32`-Routen über die
  aktuelle echte Default-Route (niedrigste Metrik, nicht `mqvpn0`) – die schlagen
  mqvpns `0.0.0.0/1` + `128.0.0.0/1`. Alle 5 s wird nachgezogen (Netzwechsel, oder die Route fiel mit der Leitung weg),
  Hostnamen werden jede Minute neu aufgelöst, beim Trennen wird alles entfernt.
  Netze, an denen der Rechner direkt hängt (eigenes LAN), bleiben unangetastet: die gehen ohnehin nie
  durch den Tunnel. Die mqvpn-Server-Adresse wird nie angefasst (die routet mqvpn selbst direkt).
- **Reiter „Statistik“**: aktuelle (bzw. letzte) Sitzung mit Dauer, Menge ↓/↑,
  Spitzenrate ↓/↑ (gleitend über 3 s, damit Pufferschübe nicht zählen) und pro
  Leitung Menge, Anteil (Balken) und eigene Spitze; darunter die letzten 7 Sitzungen
  mit Verteilung und Summe pro Leitungsart. Farben fest pro Art (WLAN grün,
  USB-Tethering blau, Mobilfunk lila, LAN orange). Gespeichert in
  `~/.config/mqvpn-gui/history.json` (50 Sitzungen); die laufende Sitzung wird alle
  30 s zwischengesichert und nach einem Absturz beim nächsten Start übernommen.
  Tunnelmengen = Nutzdaten (TUN), Leitungsmengen = Bytes auf dem Interface (etwas mehr).
- **Darstellung**: System (folgt Hell/Dunkel des Desktops über xdg-desktop-portal,
  auch beim Umschalten im laufenden Betrieb), Hell oder Dunkel.
- **Tray-Icon** (StatusNotifierItem – KDE direkt, GNOME mit der Erweiterung
  „AppIndicator and KStatusNotifierItem Support“): Farbe zeigt den Zustand
  (grün verbunden, gelb verbindet/wartet, rot Fehler, grau getrennt), Tooltip mit
  Tunnelrate und Anteil je Interface. Klick öffnet das Fenster, Menü: Verbinden/Trennen,
  Fenster öffnen, Beenden. **Fenster schließen lässt mqvpn im Tray weiterlaufen**;
  ganz beenden (und Tunnel trennen) über „Beenden“ im Tray-Menü. Ohne Tray beendet
  das Schließen des Fensters das Programm wie bisher.
  `mqvpn-gui --tray` startet nur das Icon – für den Autostart:
  ```
  mkdir -p ~/.config/autostart
  sed 's|^Exec=.*|Exec=/usr/local/bin/mqvpn-gui --tray|' /usr/share/applications/mqvpn-gui.desktop \
    > ~/.config/autostart/mqvpn-gui.desktop
  ```
- **Konfig als Datei speichern** → `~/mqvpn-client.conf` (0600) für
  `sudo mqvpn --config ~/mqvpn-client.conf` oder systemd. `mqvpn-gui --print-config`
  gibt dieselbe Konfig auf stdout aus.

Einstellungen: `~/.config/mqvpn-gui/settings.json` (0600, enthält den Schlüssel).

## Rechte

Die GUI läuft als normaler Nutzer. Beim ersten *Verbinden* startet sie über
`pkexec` einmal `mqvpn-gui supervise` als root (ein Passwort-Dialog pro Sitzung).
Dieser Hilfsprozess schreibt `/run/mqvpn-gui/client.conf`, startet mqvpn und
überwacht die Interfaces. GUI zu → Hilfsprozess stoppt mqvpn (Routen/DNS werden
zurückgesetzt) und beendet sich; stirbt der Hilfsprozess, bekommt mqvpn per
`PR_SET_PDEATHSIG` ein SIGTERM. Das mqvpn-Programm und alle Verzeichnisse
darüber müssen root gehören und dürfen nur für root schreibbar sein, sonst startet der Hilfsprozess es nicht.

## Bauen und installieren

Abhängigkeiten (Debian/Ubuntu):

```
sudo apt install build-essential pkg-config clang libxkbcommon-dev libxkbcommon-x11-dev \
  libwayland-dev libvulkan-dev libx11-xcb-dev libxcb1-dev libfontconfig-dev libfreetype-dev \
  mesa-vulkan-drivers pkexec
cargo build --release          # erster Build dauert (GPUI), danach schnell
sudo ./install.sh              # /usr/local/bin, Startmenü, polkit-Regel
```

Fedora: `libxkbcommon-x11-devel wayland-devel vulkan-loader-devel libxcb-devel fontconfig-devel`.
Zur Laufzeit braucht GPUI Vulkan (Mesa reicht). Die fertige Binärdatei braucht glibc ≥ 2.39
(Debian 13, Ubuntu 24.04, Fedora 40 oder neuer).

Den mqvpn-Client selbst aus dem Repo-Wurzelverzeichnis: `./build.sh && sudo install -m 755 build/mqvpn /usr/local/bin/`.

**Eingebauter Client:** Mit `MQVPN_EMBED_BIN=/pfad/zu/mqvpn cargo build --release` steckt der Client in
`mqvpn-gui` selbst (so baut es der Release-Workflow). Ist das Feld „mqvpn-Programm“ in den Einstellungen leer,
schreibt der Root-Helfer den eingebauten Client nach `/var/lib/mqvpn-gui/mqvpn` (Verzeichnis nur für root) und
startet ihn von dort. Ein eingetragener Pfad hat Vorrang (z. B. für einen eigenen Build); er muss root gehören und
darf nur für root schreibbar sein. Ohne eingebauten Client heißt „leer“: installiertes mqvpn suchen
(`/usr/local/bin`, `/usr/bin`, …).

## Getestet (Labor `lab/`, netns, 80 + 12 Mbit/s)

| Schritt | Ergebnis |
|---|---|
| nur Pfad a | 70 Mbit/s |
| Pfad b kommt hoch | 1 Neustart „cb hinzugekommen“, gebündelt 83 Mbit/s |
| Pfad a weg | kein Neustart, 10 Mbit/s über b |
| Pfad a zurück | 83 Mbit/s, ohne Neustart |
| Hilfsprozess per SIGKILL beendet | mqvpn beendet sich, TUN weg |
| Ausnahme 45.10.0.10 | Route direkt über `ca`, Rest über `mqvpn0`; Default-Route auf `cb` umgestellt → Ausnahme folgt nach ≤5 s; Trennen → Route entfernt |
| Tray (D-Bus + StatusNotifierWatcher) | `--tray` nur Icon; Klick → Fenster; Fenster zu → läuft weiter; Menü Verbinden → Icon rot bei Fehler; Beenden → alles beendet |
| Ohne Tray | Fenster zu → Programm beendet |
| Statistik | 80+12 Mbit/s: Anteil 87/13 %, Spitze 87,8 Mbit/s (3 s), Leitungsspitzen 79,8/12,0; Trennen → Sitzung in der Liste; hart beendet → beim Neustart übernommen |
| Oberfläche 0.6 (Xvfb, hell + dunkel) | Willkommenskarte ohne Server; Leitungen per Schalter an → Verbinden → 88,8 Mbit/s, Verlauf, Anteile 87/13 %; Übernehmen → Neuaufbau; Trennen → „Getrennt · 2 Leitungen bereit“ |
| Split-Tunnel 45.10.0.0/24 | nur dieses Netz im Tunnel (85 Mbit/s), anderes Netz nicht; Route gelöscht → nach ≤10 s wieder da; Server-Neustart → Route nach Neuaufbau wieder gesetzt |

`cargo test --release` (Interface-Parser, INI, Neustart-Regeln, Protokoll).
