# mqvpn-gui – kleine Linux-Oberfläche für den mqvpn-Client

Rust + GPUI (über [gpui-kit](https://crates.io/crates/gpui-kit) 0.11, das GPUI von Zed plus Komponenten).

- **Server, Schlüssel, TLS-Name/Pin** eintragen, **Interfaces ankreuzen**, *Verbinden*.
- **Pro Interface live**: Typ (WLAN/LAN/USB-Tethering/Mobilfunk), IP, Zustand
  („im Tunnel“, „bereit“, „ohne Verbindung“), ↓/↑-Rate und Anteil am Tunnelverkehr.
- **Oben**: Status und Tunnelrate (vom TUN-Gerät, also Nutzdaten).
- **Dynamisch**:
  - neues gewähltes Interface (z. B. Handy per USB-Tethering eingesteckt, Schalter
    „Neue Interfaces automatisch nutzen“) → mqvpn wird nach 3 s stabilem Zustand neu gestartet;
  - Interface neu angelegt (anderer ifindex, z. B. USB neu eingesteckt) → Neustart;
  - Interface verliert nur Verbindung/Adresse → **kein** Neustart, mqvpn hält die
    anderen Pfade und nimmt den Pfad selbst wieder auf (netlink);
  - Haken entfernt → Neustart ohne dieses Interface;
  - mqvpn beendet sich → neuer Versuch mit Backoff (2 s … 30 s).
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
`PR_SET_PDEATHSIG` ein SIGTERM. Das mqvpn-Programm muss root gehören und darf
nur für root schreibbar sein, sonst startet der Hilfsprozess es nicht.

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

## Getestet (Labor `lab/`, netns, 80 + 12 Mbit/s)

| Schritt | Ergebnis |
|---|---|
| nur Pfad a | 70 Mbit/s |
| Pfad b kommt hoch | 1 Neustart „cb hinzugekommen“, gebündelt 83 Mbit/s |
| Pfad a weg | kein Neustart, 10 Mbit/s über b |
| Pfad a zurück | 83 Mbit/s, ohne Neustart |
| Hilfsprozess per SIGKILL beendet | mqvpn beendet sich, TUN weg |

`cargo test --release` (Interface-Parser, INI, Neustart-Regeln, Protokoll).
