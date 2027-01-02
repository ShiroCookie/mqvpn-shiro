# Latenz-Labor

Misst mqvpn (Linux-Client, derselbe C-Kern wie die Android-App) gegen WireGuard
über zwei Pfade mit Rate, Laufzeit, Jitter und Verlust – ohne `netem`, das in
vielen Sandboxes fehlt. Läuft komplett in Network-Namespaces (root nötig).

```
lc (Client) --ca--> lra (Router a: tbf + UDP-Delay-Relay) --> ls (mqvpn-Server) --> li (iperf3 = „WebDAV“)
            --cb--> lrb (Router b: tbf + UDP-Delay-Relay) -->
```

- `udp_delay_relay.py` – verzögert UDP pro Richtung (FIFO, Jitter, Verlust;
  `UPJ=`/`UPL=` für einen schlechteren Upload). Ersetzt netem.
- `setup.sh` / `teardown.sh` – baut das Labor auf/ab. Parameter per Umgebung:
  `RATE_A=80mbit DELAY_A=12.5 JITTER_A=2 LOSS_A=0`, `RATE_B=12mbit DELAY_B=30
  JITTER_B=10 LOSS_B=0 UP_B="UPJ=80 UPL=3"` (Delay = eine Richtung, ms).
- `run.sh wg` – WireGuard-Referenz (boringtun) über Pfad a.
- `run.sh mq <a|ab> <TCPboost 0|1>` – mqvpn. Umgebung: `TARGET=192.168.50.10`
  (privates Ziel) oder `45.10.0.10` (öffentlich), `CC=cubic`, `P=1` (Streams),
  `DIR=` (leer = Upload, Standard `-R` = Download), `SHYB="EgressAllow = 192.168.50.0/24"`
  (Server-[Hybrid]), `CEXTRA=$'[Multipath]\nAckAnyPath = true'` (Client-Config).
- `MQVPN_SERVER_BIN=` – andere Programmversion nur für den Server (alt gegen neu).
- `bond_test.sh`, `max_test.sh`, `dns_test.sh` – ältere Einzeltests (Bündelung
  ohne Latenz, Obergrenze ohne Limit, `--lan-dns`-Umleitung).

Voraussetzungen: `./build.sh` im Repo-Root (→ `build/mqvpn`, oder `MQVPN_BIN=`),
`iperf3`, `iptables`, für WireGuard `wireguard-tools` + `boringtun-cli`
(in IPv6-losen Kernels braucht boringtun einen kleinen Patch, siehe CLAUDE.md).

Achtung: `pkill -f`-Muster in den Scripts sind so gewählt, dass sie nicht die
eigene Shell treffen – beim Ändern darauf achten.

## buildtools/

`maven_retry_mirror.py` + `mirror.init.gradle`: lokaler Maven-Central-Spiegel,
der sporadische 404/429 der Sandbox-Egress-IP mit Wiederholungen abfängt.

```
python3 -I lab/buildtools/maven_retry_mirror.py &      # 127.0.0.1:8081
./gradlew -I lab/buildtools/mirror.init.gradle --refresh-dependencies …
```

## late_path_probe – Android-Ablauf „Netz kommt später dazu“

`late_path_probe.c` fährt die Android-Ablaufsteuerung (reactor.c) wie die App:
eine Leitung beim Verbinden, nach dem Aufbau eine **neue** Leitung anmelden,
Pfadzustände ausgeben. Bauen (nach `./build.sh`):

```
I="-I third_party/yyjson -I src -I include -I src/platform/mobile -I src/platform/linux -I src/platform/posix -I third_party/lwip/src/include -I src/hybrid/lwip_port"
gcc -O2 -std=gnu11 -Dyyjson_api="" $I lab/late_path_probe.c src/platform/mobile/reactor.c src/platform/mobile/reactor_linux.c src/platform/linux/tun_offload.c -o /tmp/late_path_probe \
  build/libmqvpn.a third_party/xquic/build/libxquic-static.a \
  third_party/xquic/third_party/boringssl/build/libssl.a third_party/xquic/third_party/boringssl/build/libcrypto.a \
  build/liblwip_core.a wg/target/release/libmqvpn_wg.a -lpthread -ldl -lm -lstdc++
ip netns exec lc /tmp/late_path_probe 10.9.9.9 4433 "$PSK" cb ca 1     # BOTH_AT_START=1 / LOCALIP=1 / DBG=1
```

Ergebnis 01.12.2026: neue Leitung nach 1 s ACTIVE – der Kern ist in Ordnung.
Wichtig: `mqvpn_client_set_tun_active()` aufrufen, sonst bleibt der Client in
TUNNEL_READY und befördert validierte Pfade nie (tick_path_recovery braucht ESTABLISHED).

## socks_lane_probe – SOCKS5 über den Socket-Stream-Lane (Android „Stufe 2“)

`socks_lane_probe.c` verbindet wie die App (Android-Reactor, TCP boost an) und
startet einen kleinen SOCKS5-Server ohne Login auf 127.0.0.1. Jede CONNECT-Anfrage
geht per `mqvpn_client_stream_attach()` direkt in einen mqvpn-tcp-Stream – ohne TUN,
Kernel-TCP und lwIP. Bauen wie `late_path_probe` (Dateiname tauschen, zusätzlich
`-include signal.h`), dann:

```
ip netns exec ls build/mqvpn --config /tmp/lat_s.conf &            # Server mit [Hybrid] Enabled
(cd /tmp/www && ip netns exec li python3 -m http.server 8080 &)     # Ziel
STATS=1 ip netns exec lc /tmp/socks_lane_probe 10.9.9.9 4433 "$PSK" 1080 ca cb
ip netns exec lc curl --socks5 127.0.0.1:1080 http://45.10.0.10:8080/big -o /dev/null
```

Ergebnis 01.12.2026 (80 + 12 Mbit/s): Download 85,5, Upload 84,5, 8 parallel 85 Mbit/s;
SHA-256 in beide Richtungen gleich; 200 kurze + 30 abgebrochene Verbindungen →
danach `flows=0`; geschlossener Port → SOCKS-Antwort „refused“.

## engine_loop_probe – Engine-Schleife Kotlin-Art vs. C (`reactor_run`)

Fährt den Client wie die App mit nativem TUN-Pfad (Android-Reactor liest ein echtes
TUN `mq0` im netns `lc`, Route 45.10.0.0/24 darüber). `LOOP=kotlin` bildet den
`MqvpnPoller` nach (Wartezeiten in ganzen ms), `LOOP=native` ruft
`mqvpn_android_reactor_run()` (µs-Wartezeiten per `ppoll`). Bauen wie die anderen
Proben; `SCHED=minrtt` optional; Messung mit `/tmp/measure.sh` (Ping leer, Ping unter
iperf-Download, Durchsatz, CPU).

Ergebnis 01.12.2026, ein Pfad (80 Mbit/s, ~26 ms): Ping leer 28,2–28,6 ms
(mdev 0,9–1,9), unter Last ~54–56 ms, Download 70,4–70,7 Mbit/s, CPU 21–25 % –
**kein messbarer Unterschied**; der UDP-Relay des Labors schwankt selbst um ~1 ms.
Die Probe misst nur die Timer-Genauigkeit, nicht JNI/ART-Kosten des echten Kotlin-Loops.

## flaky_test.sh – Hotel-WLAN unter Abendlast, Path Health

`udp_delay_relay.py` kann jetzt `FLAKY=gut_s,schlecht_s,jitter_ms,verlust_pct`: Phasen
mit Zusatzverzögerung (Warteschlange, FIFO → RTT-Spitzen) und Verlust. `setup.sh` reicht
das per `EXTRA_A` an Pfad A durch. `flaky_test.sh` startet Labor + Server, misst mit dem
Linux-Client (TCP boost) Download (iperf3 -R, 4 Streams) und Ping durch den Tunnel;
`RUNS="5g wlan bond"`, `CLIENT_EXTRA="PathHealth = true"`, `MQVPN_HEALTH_DEBUG=1` loggt
die Messwerte pro Sekunde.

Ergebnis 01.12.2026 (A = WLAN 40 Mbit 8 ms, B = 5G 50 Mbit 18 ms), Download Ø / schlechteste Sekunde, Ping-Verlust:

| Szenario | ohne PathHealth | mit PathHealth |
|---|---|---|
| leicht zickig (4 s gut / 4 s +120 ms, 4 %) | 64,3 / 36, 1 % | 64,6 / 36, 1,5 % (parkt nicht) |
| abends schlecht (10 s gut / 20 s +300 ms, 10 %) | 57,7 / 14, 3,6 % | 49,3 / 20, 0,4 % (stabil ~46) |
| WLAN bricht weg (nach 8 s 100 % Verlust) | 48,2 / 42, **62,5 %** | 49,0 / 42, **8 %** |
| Referenz nur 5G | 43,9 / 35, 0,4 % | |

Ohne PathHealth entfernt xquic den toten Pfad in 40 s nicht; Datagramme (Ping, DNS,
Spiele, Anrufe), die auf ihm festhängen, gehen verloren. Offen (schon vorher so): nachdem
ein Pfad wegfällt, liegt der Ping unter Volllast bei ~290 ms statt ~92 ms wie bei einer
reinen 5G-Verbindung – Ursache noch nicht gefunden.

Nachtrag exp13: Im Feld wurde das **5G** geparkt (dick, aber stark schwankende Laufzeit neben
dünnem WLAN mit niedriger Laufzeit) → Rate brach auf WLAN-Niveau ein. Nachgestellt mit
`RATE_A=15mbit DELAY_A=4 RATE_B=60mbit DELAY_B=22 JITTER_B=120`: vorher 5G zweimal geparkt,
31,6 Mbit/s; jetzt gilt die RTT-Regel unter Last nur für eine Leitung, die weniger als die
Hälfte der besten anderen liefert → kein Parken, 54–62 Mbit/s (ohne PathHealth 56–57).
Die WLAN-Szenarien oben parken weiterhin wie vorher. `setup.sh`: `QLAT_B` = tbf-Latenz von Pfad B.

## Videocall-Test (`callsim.py`, `MEASURE=call`)

`flaky_test.sh` mit `MEASURE=call`: 1,5 Mbit/s UDP in beide Richtungen (`callsim.py`,
Reflektor in `li`, gleiche Uhr → Einweg-Verzögerung), optional `LOAD=1` = 4-Stream-Download
nebenher. Ausgabe je Richtung: Verlust, „zu spät“ (> Minimum + 150 ms, vom Jitter-Puffer
verworfen), Verzögerung p50/p95/p99, Jitter, umsortiert. Duplikate (Redundant) zählen einmal.

Ergebnisse 01./02.12.2026 (WLAN 40 Mbit 8 ms, 5G 50 Mbit 18 ms):

- Ohne Last: Low latency (minrtt) bzw. wlb_udp_pin ~10 ms / Jitter 0,7 ms, Throughput (wlb)
  15–20 ms / Jitter 6 ms (verteilt die Pakete auf beide Leitungen).
- Zickiges WLAN: minrtt + PathHealth am besten (Verlust 0,6 % / 0,02 %), wlb 5–10 %,
  wlb_udp_pin am schlechtesten (hängt am schlechten WLAN, 12–16 % zu spät).
- Download-Durchsatz minrtt = wlb (83,6 / 83,8 Mbit/s), zickig minrtt sogar besser (58,7 vs 50).
- **Mit Download nebenher: Call-Download in allen Modi kaputt** – p50 ~160 ms, 55–60 % zu spät
  (zickig 250 ms, 90 %). Ursache: fester Stream-Rückstau von 1024 Paketen (~1,4 MB) im Sender
  (`max_stream_unsent_packets`), vor dem jedes Datagramm wartet. Fix **AdaptiveBacklog**
  (Rückstau = 30 ms der aktuellen Rate, 128–1024 Pakete, alle 200 ms; xquic-Patch
  `patches/xquic/0001`): p50 69 ms, 0 % zu spät, Durchsatz unverändert (83,8 bei 92 Mbit,
  408 vs 415 bei 500 Mbit). Ping unter Last 149 → 55 ms; nach Pfadverlust 290 → 88 ms.
  Den Download-Teil macht der **Server** – braucht den Server aus diesem Repo.
- Rest: ~5–7 % Call-Verlust im Download, solange ein Download die Leitung voll auslastet
  (Engpass-Warteschlange); möglicher nächster Schritt: Datagramme bevorzugen.

## Sprachanruf + Kopien (`CALL_PKT`, `SmallUdpCopies`)

`CALL_PKT=160 CALL_KBPS=64 MEASURE=call RUNS=bond SCHED=minrtt` simuliert einen Sprachanruf
(50 Pakete/s à 160 B). `CLIENT_EXTRA="SmallUdpCopies = true"` schickt solche kleinen
UDP-Pakete auf allen Pfaden. Gemessen (FLAKY=3,3,200,15): hoch Verlust 0,67 % → 0,
„zu spät“ 0,47 % → 0, p99 35 → 21 ms. Die „runter“-Zeile ist mit Kopien nicht
aussagekräftig: der Reflektor schickt jede ankommende Kopie zurück.

## idle_test.sh – Akku: Leerlauf, Mobilfunk schlafen lassen

Zählt die Pakete auf Pfad B (`cb`, steht für Mobilfunk) in 60 s Leerlauf bei
„Bildschirm aus“, ohne und mit `IdleSleep`, und prüft das Wecken durch einen Download
und „Bildschirm an“. Der Linux-Client hat keinen Bildschirm: `MQVPN_SCREEN_OFF_FILE`
(Datei vorhanden = aus) und `MQVPN_SLEEPY_IFACE=cb` ersetzen, was die Android-App meldet.
Ergebnis: 16 → 0 Pakete/min auf B; Download weckt B nach ~1,3 s, Bildschirm an sofort.

## dgram_cap_test.sh – Rückstau für UDP (upstream #447)

UDP-Flut (`iperf3 -u -R`, `UDP=…`) durch den Tunnel und daneben ein Ping mit 50 Hz; vergleicht
die feste Grenze 256 (`CAPS="256"`) mit der zeitbasierten (`CAPS="0"`, 20 ms der Rate).
`MQVPN_DGRAM_CAP` gilt für Client und Server. Ergebnisse siehe CLAUDE.md.

## wg_gateway_test.sh – Tablet über WireGuard am Handy

netns `lt` („Tablet“) hängt per veth als „Hotspot“ an `lc`; dort läuft `boringtun-cli` wie die
WireGuard-App (MTU 1280), der Client in `lc` ist das Gateway (Lab-Hook `MQVPN_WG_LISTEN/_KEY/_PEERS`).
Misst Ping, TCP runter/hoch und UDP für Handy und Tablet. Vorher global
`sysctl -w net.core.rmem_default=4194304`, sonst läuft boringtun-cli im Tablet-netns über.

Seit exp21 kann `socks_lane_probe` auch HTTP-CONNECT (gleicher Port: `curl -p -x http://127.0.0.1:1080 …`)
und UDP ASSOCIATE (in C über `mqvpn_client_udp_assoc_attach`). UDP-Test mit Echo in li:
`ip netns exec li python3 lab/socks_udp_client.py echo 9000 &` und
`ip netns exec lc python3 lab/socks_udp_client.py 127.0.0.1 1080 45.10.0.10 9000 20000 1200 6000`
→ 57,6 Mbit/s hin und zurück, 0 % Verlust (80+50 Mbit/s).

## speedtest.py – der eingebaute Speedtest von jedem Rechner im Tunnel

`python3 lab/speedtest.py [Sekunden] [Verbindungen]`: misst Download und Upload bis zum
mqvpn-Server (ab 1.7.9, TCP boost an), ohne iperf3 oder offenen Port. `late_path_probe`
mit `HOLD=1 BOTH_AT_START=1` prüft das Pausieren einer Leitung, das die App dafür nutzt.

## webui_test.sh – die Weboberfläche am echten Server

`lab/webui_test.sh [Ordner für Bilder]`: wer darf zugreifen, Clients anlegen/verbinden/löschen, neuer Schlüssel, Neustart, INI unverändert, dann
Bedienung in Chromium (Desktop, Handy, 320 px). Vorher `cargo build` in `webui/`. `QR_PY=` = Python mit `zxing-cpp` liest den QR-Code gegen.
