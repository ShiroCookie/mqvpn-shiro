# mqvpn Connect – Tablet-App

Für ein Tablet ohne Mobilfunk am Hotspot des Handys: erkennt das Handy mit laufendem
mqvpn von selbst und schickt dann **alles** durch dessen gebündelten Tunnel. Ersetzt die
WireGuard-App, die man von Hand schalten und bei neuer Hotspot-Adresse anpassen muss.
Am Handy ändert sich nichts: Gegenstelle ist das vorhandene WireGuard-Gateway.

- App-ID `org.mqvpn.tabconnect`, Version = `shiroVersion` aus `android/app/build.gradle.kts`.
- WireGuard: offizielle Bibliothek `com.wireguard.android:tunnel` (wireguard-go).
  QR-Scanner: `zxing-android-embedded`, ohne Google-Dienste.

## Einrichten

1. Handy: mqvpn → Einstellungen → Hotspot devices → „WireGuard for hotspot devices“
   einschalten, Gerät anlegen, „Set up“ zeigt den QR-Code.
   **Eigenes Gerät anlegen** oder das bisherige in der WireGuard-App löschen: derselbe
   Schlüssel darf nicht in zwei Apps gleichzeitig laufen.
2. Tablet: „Scan QR code“ (oder den Text einfügen), Benachrichtigung und VPN erlauben.
   „Connect automatically“ ist danach an.
3. Die WireGuard-App auf dem Tablet ausschalten, auch „Durchgehend aktives VPN“.

## So erkennt sie das Handy

- WLAN oder USB-Tethering kommt hoch → IPv4-Gateway dieses Netzes + Port aus der Konfig.
  Die gespeicherte Endpoint-Adresse ist egal.
- **Probe:** Tunnel nur für diese App und nur zu `10.66.66.1`, ohne DNS. Andere Apps merken
  davon nichts. Erst ein fertiger WireGuard-Handshake (höchstens 6,5 s) beweist das Handy,
  dann kommt der volle Tunnel.
- Niemand da: neue Versuche nach 10 s, 30 s, 90 s, 5 min, danach Ruhe bis zum nächsten Netz,
  Öffnen der App oder Einschalten des Bildschirms (dann ein einzelner Versuch).
- Netz weg: Tunnel aus. Netz da, Handy antwortet nicht: Tunnel **bleibt** (nichts läuft an ihm
  vorbei), die Benachrichtigung sagt es und hat „Disconnect“.
- „Disconnect“ gilt bis zum nächsten Netz oder „Connect“. Beendet eine andere VPN-App oder
  Android den Tunnel, bleibt die App aus bis „Connect“. Läuft schon ein anderes VPN, rührt sie es nicht an.

Akku: keine Wakelocks, keine Wecker, kein Keepalive. Verbunden und Bildschirm an: alle 30 s ein
Blick, ob etwas ankam, nur sonst ein Ping. Bildschirm aus: nichts. Statistik misst und fragt das Handy
(alle 2 s, UDP `10.66.66.1:61821` im Tunnel) nur, solange sie zu sehen ist.

## Grenzen

- Zwischen „WLAN da“ und „Tunnel steht“ (etwa eine Sekunde, bei verspätetem mqvpn länger)
  läuft Verkehr direkt über den Hotspot. Kein Kill-Switch; „Durchgehend aktives VPN“ ist
  abgeschaltet, weil es fremde WLANs sperren würde.
- Solange „Connect automatically“ an ist, steht eine (leise) Benachrichtigung da: ohne
  Vordergrunddienst darf Android die App beenden und das VPN nicht im Hintergrund starten.
- WLAN und USB-Tethering gleichzeitig: Android wählt den Weg zum Handy selbst, die Suche
  kann dann das falsche Netz treffen.
- Nur IPv4 zum Handy. Bytes sind WireGuard-Bytes (mit Overhead).
- Die Leitungen des Handys (WLAN/Mobilfunk: Tempo, Laufzeit, Anteil jetzt und seit dem Verbinden des Handys) zeigt sie erst mit mqvpn ab 1.6.0
  auf dem Handy, sonst fehlt der Abschnitt. Es ist der ganze Verkehr des Handy-Tunnels, nicht nur der des Tablets.

## Bauen

```
cd android && ./gradlew :tabconnect:testDebugUnitTest :tabconnect:assembleDebug
```

Entscheidungen stehen ohne Android-Klassen in `Connector.kt` (Zustände), `PhoneConfig.kt`
(Probe- und volle Konfig, Gateway-Wahl) und `Rates.kt`; Tests dazu in `src/test`.
