# Bauauftrag: WebUI für den mqvpn-Server

**Stand 02.01.2027:** gebaut (`webui/`, `homelab/mqvpn-webui-install.sh`). Offen: Client als Dienst.

Dieses Dokument ist Plan und Prompt zugleich: Wer es umsetzt, hat hier Ziel, Vorgaben, Aufbau, Reihenfolge und Prüfungen.

## Ziel

Den Server im Browser bedienen, ohne die INI von Hand zu ändern: sehen, wer verbunden ist, Clients anlegen und löschen, QR-Code und
Link ausgeben, Server aktualisieren. Eine Oberfläche für alles: Desktop-Browser, Handy-Browser und per Knopf aus der Linux-App.

## Feste Vorgaben

- Eigener Port (Standard 8444), Anmeldung mit Passwort, nur lokal erreichbar, nie aus dem Internet.
- Abschaltbar und getrennt vom VPN: Ein Fehler in der WebUI darf den Tunnel nie stören.
- Statistik wird nur abgefragt, solange eine Seite offen und sichtbar ist. Im Hintergrund läuft nichts.
- Bestehende INI-Dateien bleiben gültig. Kommentare und unbekannte Zeilen bleiben beim Speichern erhalten.
- Öffentliches Repo: keine echten Adressen, Domains oder Schlüssel in Code, Tests und Bildern.
- Oberfläche auf Deutsch, Farben wie Linux- und Android-App, hell und dunkel, keine Animationen, nichts von fremden Servern nachladen.

## Was es schon gibt

| Baustein | Wo | Lücke |
|---|---|---|
| Clients im Betrieb anlegen/entfernen, Status, Statistik | Control-API (`docs/control-api.md`, `[Control] Listen`) | keine Anmeldung, nicht dauerhaft, standardmäßig aus |
| Clients dauerhaft | `[Auth] User = NAME:KEY[:IP]` | Datei nur für root, nur von Hand |
| `mqvpn://`-Link | `mqvpn --show-link --link-user NAME --host ADRESSE` | nur im Terminal |
| Server-Update mit Rücksicherung | `homelab/mqvpn-server-update.sh` | prüft nur die Prüfsumme, keine Signatur, kein Fortschritt |
| Signaturprüfung, Fortschritt | `linux-gui/src/update.rs` | nur in der Linux-App |

## Aufbau

Ein Rust-Programm `mqvpn-webui` (neuer Ordner `webui/`), eine Datei mit eingebauten Seiten, zwei Rollen:

```
Browser --HTTPS 8444--> mqvpn-webui (eigener Benutzer, ohne root)
                          |-- Control-API 127.0.0.1 : nur lesen (get_status, get_stats, get_build_info)
                          `-- Unix-Socket --> mqvpn-webui helper (root, feste Befehle)
                                                |-- INI ändern + add_user/remove_user
                                                |-- Link erzeugen
                                                `-- Update
```

- Der Helfer kennt nur: Client anlegen, löschen, Schlüssel erneuern, Link holen, Update prüfen, Update starten. Keine freien Pfade, Argumente
  oder Shell. Er prüft jede Eingabe selbst und nimmt Verbindungen nur vom Benutzer der WebUI an (`SO_PEERCRED`).
- Oberfläche: schlichtes HTML, CSS und JavaScript ohne Framework und ohne Build-Schritt.
- Neue Bibliotheken nur, wo Selberbauen riskant wäre: HTTP, TLS (`rustls` mit `ring`, wie in der Linux-App), Passwort-Hash (Argon2id), QR-Code.

## Seiten

1. **Anmelden**: ein Passwort.
2. **Übersicht**: Server-Version, Zahl der Verbundenen, Gesamttempo. Je Client: Name, seit wann, Tempo runter/hoch, Datenmenge, und je Leitung
   Tempo, Laufzeit, Verlust, Zustand. Abfrage alle 2 s. Das Tempo rechnet die Seite aus den Zählern.
3. **Clients**: alle eingetragenen, verbunden oder nicht.
   - Anlegen: Name, feste Adresse freiwillig, Schlüssel wird erzeugt.
   - Danach QR-Code und „Link kopieren“, mit Hinweis, dass der Link ein Zugang ist.
   - Löschen mit Rückfrage, trennt sofort. Schlüssel erneuern = entfernen und neu anlegen.
   - Der gemeinsame Schlüssel (`Key =`) erscheint als eigener Eintrag. Geräte, die ihn nutzen, lassen sich nicht unterscheiden. Die WebUI
     schlägt eigene Zugänge vor und entfernt ihn nie von selbst.
4. **Server**: installierte und neueste Version, Update-Knopf mit Balken, Tempo und Restzeit, Warnung „Tunnel bricht kurz ab“, Zurück zur
   vorigen Version, Passwort ändern, Adresse für Links.

Breit (Desktop): Tabelle und Details nebeneinander. Schmal (Handy): Karten untereinander, QR-Code groß.

**Linux-App:** In den Einstellungen ein Feld „Adresse der Server-Oberfläche“ und ein Knopf „Server verwalten“, der sie im Browser öffnet.
Keine zweite Oberfläche nachbauen.

## Sicherheit

- **Nur lokal:** Absender muss in einem direkt angeschlossenen Netz des Servers oder im Tunnel-Netz liegen, sonst wird die Verbindung vor
  TLS geschlossen. Tunnel-Zugriff ist abschaltbar. Die Prüfung gilt auch, wenn am Router ein Port offen ist.
- **Proxy:** Anfragen mit `Forwarded`, `X-Forwarded-*` oder `Via` werden abgelehnt, damit ein Reverse-Proxy sie nicht versehentlich veröffentlicht.
- **Host-Prüfung** gegen DNS-Rebinding: nur IP-Adressen des Servers und eingetragene Namen.
- **HTTPS immer**, mit eigenem Zertifikat der WebUI (die Web-Rolle bekommt den Schlüssel des VPN-Servers nie). Der Browser warnt einmal, der
  Installer zeigt den Fingerabdruck. Ein eigenes Zertifikat lässt sich eintragen.
- **Anmeldung:** Argon2id-Hash, Sperrzeit nach 5 Fehlversuchen je Absender und insgesamt gebremst. Erstes Passwort erzeugt der Installer und zeigt es einmal.
- **Sitzung:** zufällig, 12 h, `HttpOnly`, `Secure`, `SameSite=Strict`, dazu Origin-Prüfung und Token bei jeder Änderung. Passwortwechsel beendet alle.
- **Schlüssel** nie in Logs, Adresszeilen oder Zwischenspeicher (`no-store`). Strenge Content-Security-Policy. Namen werden als Text eingesetzt, nie als HTML.
- **INI schreiben:** Namen ohne `:`, `#`, `;`, Steuer- und Randzeichen. Sperre, Sicherung, temporäre Datei, umbenennen, Rechte behalten. Anlegen: erst Datei,
  dann Control-API; scheitert die, kommt die alte Datei zurück. Löschen und neuer Schlüssel: erst Control-API.
- **Update:** Das Release signiert künftig auch Server- und WebUI-Datei (Ed25519). Der Helfer prüft die Signatur mit eingebautem Schlüssel, nimmt nur
  neuere Versionen und übergibt dem eingebauten `mqvpn-server-update.sh` die fertige Datei. So deckt die Signatur auch das Skript ab. Der Helfer ist eine eigene Unit und überlebt den Neustart des Servers.
- **systemd:** WebUI ohne Rechte und mit `ProtectSystem=strict`, Helfer mit Schreibrecht nur, wo er es braucht.

## Installation

`homelab/mqvpn-webui-install.sh`: an, aus, entfernen, Passwort neu setzen. Lädt die signierte Datei, legt Benutzer und Units an, trägt
`[Control] Listen = 127.0.0.1:9090` ein, falls es fehlt (einmaliger Server-Neustart, vorher fragen). Ohne den Installer ändert sich am Server nichts.

## Reihenfolge

Je Schritt ein eigener Commit auf `claude/server-webui`, nächster erst bei grünen Tests.

1. Helfer: INI lesen und ändern, Control-API, Link.
2. Web-Teil: HTTPS, lokale Prüfung, Anmeldung, Sitzungen.
3. Übersicht und Clients mit QR-Code.
4. Update mit Signatur und Fortschritt, Release-Workflow.
5. Installer, Units, Anleitung.
6. Knopf in der Linux-App.
7. Sicherheitsprüfung, Korrekturen, Abschlussbericht.

## Prüfungen

- **INI:** Kommentare, Reihenfolge und unbekannte Zeilen bleiben gleich. Böse Namen werden abgelehnt. Abbruch beim Schreiben lässt die alte Datei ganz.
- **Echter Server im Labor:** anlegen, mit dem Link verbinden, löschen trennt, nach Neustart ist der Zustand derselbe.
- **Zugriff:** LAN ja, Tunnel ja/abschaltbar, fremde Adresse nein, Proxy-Header nein, falscher Host nein, ohne Anmeldung nein, Sperre greift.
- **QR-Code** maschinell lesen und mit dem Link vergleichen.
- **Update:** falsche Signatur, ältere Version und abgebrochener Download ändern nichts. Startet der neue Server nicht, kommt der alte zurück.
- **Oberfläche:** Playwright in Desktop- und Handybreite, hell und dunkel, Bildschirmfotos.
- **Kosten:** Speicher und CPU bei offener und geschlossener Seite messen, Tunneltempo mit und ohne WebUI vergleichen.
- Vorhandene Tests (C, Android, Linux-App) bleiben grün. Nichts behaupten, was nicht gemessen wurde.

## Danach: Client als Dienst

Läuft mqvpn als Client-Dienst (Rechner ohne Bildschirm), soll dieselbe WebUI ihn bedienen: Verbindung, Leitungen, Tempo, Trennen und
Verbinden. Grundlage ist der vorhandene Management-Socket (`mqvpnctl`). Anmeldung, lokale Prüfung und Aufbau bleiben gleich.

## Nicht in der ersten Version

Mehrere Benutzer der WebUI, Verlaufsdiagramme über Tage, Bearbeiten aller INI-Werte, Zugriff aus dem Internet. Release (Vorschlag 1.8.0) und
Übernahme in main nur auf ausdrücklichen Wunsch.
