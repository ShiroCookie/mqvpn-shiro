# CLAUDE.md – mqvpn-shiro (inoffizieller Fork von mqvpn)

Mit dem Nutzer **auf Deutsch** sprechen. Für den Upstream-Code gelten zusätzlich
die Regeln in `AGENTS.md` (vom Original-Projekt) – diese Datei ergänzt sie nur.

## Arbeitsweise

- **Mehrere Agenten sind erlaubt** (Wunsch des Nutzers, 23.12.2026), ohne jedes Mal zu fragen – wenn sich Arbeit wirklich
  aufteilen lässt: Upstream-Merge (Änderungen je Bereich durchsehen), unabhängige Fehlersuche an mehreren Stellen, Gegenprüfung
  größerer Änderungen vor einem Release. Kleine oder zusammenhängende Aufgaben direkt selbst erledigen (jeder Agent
  fängt ohne Vorwissen an und kostet Kontingent).
- Schreiben Agenten gleichzeitig Code, dann in getrennten Worktrees. Builds und Labor-Messungen nie parallel (2 Kerne, wenig
  Plattenplatz, das Labor teilt sich Netns und `pkill -x mqvpn`). Commit, Push und Release macht nur die Hauptsitzung.
- **Abhängigkeiten immer prüfen und aktuell halten** (Wunsch des Nutzers, 30.12.2026): vor jedem Release `scripts/check_deps.py` (Gradle),
  Gradle-Wrapper, `cargo update` in `wg/`, `cargo audit` in `wg/` und `linux-gui/` (dort nur gezielt mit `-p`, ein volles Update zieht hunderte
  Pakete). Nur stabile Versionen, danach alle Tests + Release-Build. Ausnahme Kotlin 2.5: wartet auf ein Hilt, das dessen Metadaten liest (> 2.61).

## Was dieses Repo ist

Inoffizieller, privat gepflegter Fork von https://github.com/mqvpn/mqvpn (Multipath-QUIC-VPN, bündelt
WLAN + Mobilfunk) mit eigenen Änderungen an der Android-App, Homelab-Scripts und
einem Latenz-Labor. Ziel: die eigene Bonding-Nutzung (Handy unterwegs, Hotel-WLAN
+ Mobilfunk) schneller und besser messbar machen.

| Ort | Inhalt |
|---|---|
| Upstream-Code + eigene Commits | Android: Session-Historie, Live-Stats + Trennen in der Benachrichtigung, DNS-Feld + MTU-Wahl, Netze am VPN vorbei, eingebauter SOCKS5-Proxy für Hotspot-Geräte (`app/proxy/`), nativer TUN-Pfad, ACK-Schalter, WLAN/Mobilfunk-Statistik – siehe `ANDROID-EXPERIMENTAL.md` |
| `homelab/` | Server-Installation im Proxmox-LXC, Zertifikats-Sync von Caddy |
| `webui/` | Weboberfläche des Servers (Rust + reines HTML/JS), nur lokal erreichbar |
| `lab/` | Latenz-Labor (netns, UDP-Delay-Relay statt netem), Maven-Retry-Spiegel |
| `extras/5g-proxy-pro/` | Patches für 5G Proxy Pro (Hotspot-Proxy durch den VPN-Tunnel) |
| `android/tabconnect/` | Tablet-App „mqvpn Connect“ (`org.mqvpn.tabconnect`, seit 1.5.2): erkennt den Handy-Hotspot per WireGuard-Handshake (Probe-Tunnel nur 10.66.66.1, dann voller Tunnel), verbindet selbst, Statistik; Logik rein in `Connector.kt`. Release hat dadurch zwei APKs → Obtainium-Filter `^mqvpn-[0-9]` (Handy) / `^mqvpn-connect-` (Tablet). Noch nie auf einem Gerät gelaufen; siehe README dort |
| `wg/` | Rust-Staticlib (boringtun) für das WireGuard-Gateway der Android-App (exp20), C-ABI `mqvpn_wgc_*` |
| `linux-gui/` | Rust/GPUI-GUI (gpui-kit 0.11) für den Linux-Client (seit 15.12.2026 auch Kill-Switch, Reserve-Modus Haupt/Reserve je Leitung = `failover`/`BackupPath`, `mqvpn://`-Import, signiertes Auto-Update `src/update.rs`: Secret `UPDATE_SIGNING_KEY` = Ed25519-PEM, Workflow signiert das Desktop-Paket (`.sig`, eigener Job) und baut den Hex-Pubkey + Release-Tag per `MQVPN_UPDATE_PUBKEY`/`MQVPN_RELEASE_TAG` ein; HTTPS über ureq mit System-CA-Bundle): Interfaces wählen, Konfig, Split-Tunnel (Netzliste), Ausnahmen „nie durch den Tunnel“, Dark Mode (System/Hell/Dunkel), Tray-Icon (ksni), Reiter Übersicht/Statistik/Einstellungen (Statuskarte mit 60-s-Verlauf, Leitungskarten mit Schalter, Sitzungen, Spitze, Verteilung pro Leitung), Akzentfarbe Indigo, Lucide-Icons über eigenes `AssetSource`, Root-Supervisor per pkexec, Neustart bei neuen Interfaces – siehe README dort |

## Git

- `origin` = `ShiroCookie/mqvpn-shiro` (öffentlich, Historie anonymisiert am 14.12.2026), `upstream` = `mqvpn/mqvpn`.
  Seit 23.12.2026 (1.2.2) ein **echter GitHub-Fork** (vorher eigenständig, jetzt `mqvpn-shiro-alt` mit den Releases bis 1.2.1):
  Commits bleiben dort auch nach dem Löschen erreichbar → vor jedem Push auf Persönliches achten. PRs ans Original: Branch von
  `upstream/main`, nur die eine Änderung, keine Attribution-/Sitzungszeilen (CONTRIBUTING), Nutzer sieht Text und öffnet selbst;
  eigene PRs nie versehentlich gegen das Original. An sind nur die Workflows „Private release“ und „gitleaks“.
  Das alte private Repo `mqvpn-private` bleibt nur als Backup (ungefilterte Historie) – dort nicht weiterarbeiten.
  **Historie nie komplett umschreiben** (`git filter-repo` über alles entfernt die Signaturen der Upstream-Commits →
  neue Hashes → keine gemeinsame Basis mit upstream mehr; so passiert am 14.12., am 15.12. repariert). Wenn nötig nur
  eigene Commits: `git filter-branch … -- upstream/main..main`.
- **Öffentlich:** keine persönlichen Angaben ins Repo (Gerätemodelle, Hardware, Anschluss, Domains, Schlüssel, echte IPs).
  `README.md` ist die Fork-README, das Original liegt in `README.upstream.md`; `.gitattributes` hat `README.md merge=ours`,
  dafür einmal `git config merge.ours.driver true` setzen (sonst Konflikt bei Upstream-Änderungen an der README;
  dann deren Änderungen nach `README.upstream.md` übernehmen).
- Eigene Änderungen bleiben **einzelne Commits** auf `main`, damit Upstream-Updates
  sauber übernommen werden können:
  ```
  git fetch upstream
  git merge upstream/main        # Konflikte meist in Session.kt, StatsScreen.kt, reactor.c, mqvpn_conn_settings.c
  git submodule update --init --recursive
  ```
- Stand: Upstream **v0.22.0** (`4ef2775e`) gemergt (07.12.2026, Branch `merge-0.22`). Darin: xquic `b1fbf64`, Reorder schiebt das Fenster statt weit vorauseilende Pakete zu verwerfen (#547), Server verwirft doppelte Redundant-Kopien (`RedundantDedup`, #574), Hybrid verweigert Egress zu den eigenen Server-Adressen (#550), keine verbotenen ICMP-Fehler (#549), Kill-Switch-Fixes, Management-API/`mqvpnctl`/Client als Dienst (#581/#584/#585, später für die Linux-GUI). Neuer Test `test_cli_cfg` + Lint `check_config_docs.sh`: eigene Config-Keys in die Feldtabellen des Tests und in `website/{,ja/}guide/configuration.md` eintragen. `platform_linux.c` hat jetzt `platform_ctx_t *ctx` (Lab-Hooks auf `ctx->`).
- Upstream **v0.23.0-beta1** (`dae14670`) gemergt (09.12.2026, Branch `merge-0.23` auf `merge-0.22`): `bytes_rx` zählt jetzt am Socket für jeden Weg (#593, deshalb kein `c->bytes_rx += len` mehr vor `wg_gateway_takes`), Sende-Fehler je Pfad gedrosselt geloggt (#594), `Negotiated` (Reorder/TCP boost wirklich aktiv, #595) → in der App auf der Stats-Seite, Fehlergründe über Mgmt (#596). Konflikt nur `mqvpn_client.c`.
- Upstream **v0.24.0** gemergt (14.12.2026, Branch `merge-0.24` auf `merge-0.23`, ohne Konflikte): xquic `94eca5a` – wlb behält die Flow-Zuordnung, wenn eine Leitung zurückkommt (#616; vorher landeten alle Flows auf der zurückkehrenden, evtl. schmalen Leitung). Labor `lab/path_return_test.sh` (A 150 + B 30, B schläft per IdleSleep, Download mit 4 Strömen weckt B): alt und neu gleich (~150 Mbit/s), der Fehler tritt bei uns nicht auf – IdleSleep/PathHealth legen beim Zurückkommen einen neuen Pfad an. Upstream heißt jetzt `mqvpn/mqvpn` (Remote umgestellt), xquic `mqvpn/xquic`. Rest: Windows, Doku, CI.
- Upstream-Fix **#636** per Cherry-Pick übernommen (15.12.2026, exp28).
- Upstream **main `09520504`** (v0.24.0 + 50 Commits, noch kein Release) gemergt (21.12.2026, exp33): u. a. #651/#656/#654
  (nicht in schließende Verbindung senden, Pfad-ID-Wächter-Close ohne sendbares CONNECTION_CLOSE beenden, µs-Wecker
  beim Verbinden), **#383 offiziell** (ersetzt unseren Handport; `path_ids_used` bleibt für IdleSleep), #565
  (dgram_fq nach Wartezeit), #657 (xquic `5bd7f8f`, größere Stream-Frames im Hybrid-Lane), #658, #645/#655/#622,
  #663 (= unser exp22-Dual-Stack), Reorder-Fix, **#634 + Reaktor-Umbau**: `src/platform/android/reactor.*` →
  `src/platform/mobile/reactor.c` (Kern) + `reactor_linux.c`/`reactor_darwin.c` (OS-Hälfte, `reactor_os.h`), der
  Reaktor liest das TUN immer selbst (TunnelBridge weg). Unsere Teile dort neu eingehängt: Stream-Lane-Fds
  (SOCKS-Lane, WG-Gateway, SOCKS-UDP) in `reactor_os_wait` (ppoll, µs-Timeout), `mqvpn_mobile_reactor_run`
  (Schalter „Native engine loop“). Unser Schalter „Native packet path“ ist entfallen (`nativeTunPath` bleibt als
  wirkungsloses Feld). Client-Sendehälfte jetzt in `src/dgram_tx.c` (`conn->tx.redundant_tx`, `conn->tx.h3_conn`).
  NDK jetzt **r30** (`30.0.16248370`, auch im Release-Workflow). Labor danach unverändert: Bonding 85–86, SOCKS-Lane
  85,5, WG-Gateway 121/120, Call mit SmallUdpCopies 0 %/p99 21,5 ms, DATAGRAM-Grenze 50+20 Ping p50 64→53.
  Sandbox: `client_reconnects_when_path_ids_run_out_and_its_close_cannot_be_sent` braucht IPv6-Sockets (scheitert nur hier).
- Upstream **main `e562f135`** gemergt (22.12.2026, exp37): nur xquic-Bump auf `e2371c3` (#664; Patch 0001 passt unverändert) + Tests/CI.
  Für uns wichtig: veraltete Kopien (Original doch bestätigt) blockieren das Sendefenster nicht mehr (#1140, Stillstand bei
  Verlust), Verlust-Timer bleibt bei abgelaufener Frist scharf (#1217), ACK-Timer 1 ms früher (#1185), ACKs belasten den Pacer
  nicht (#1128), sendmmsg nach `dgram_write_notify` (#174). Labor alt → neu: zickiges WLAN 8 % Verlust, 4 Läufe
  62,4 → 65,0 Mbit/s, Call gleich, ohne Leitungslimit runter gleich, hoch 4,3 statt 4,4 Gbit/s ohne TCP boost
  (Streuung groß, bei uns ohne Belang). `lab/max_test.sh` & Co. nie mit dem Binärpfad in der eigenen Kommandozeile starten (`pkill -f`).
- Upstream **v0.25.0** (`3bc608d4`) gemergt (23.12.2026, Release 1.2.0): Server schließt bei übergelaufenem CONNECT-IP-Capsule bzw.
  überspringt unbekannte (#672), **255 statt 128 Pfad-IDs** (#668, braucht beide Seiten; `MQVPN_SLEEP_PATH_ID_BUDGET` bleibt 80 wegen
  alter Server), DNS-Feld (#666, gleiches Feld/Key `dnsServers`/`dns_servers` wie unseres → eins: Upstreams `DnsServersField` (max. 4),
  unsere Trennzeichen) samt Leck-Fix (IPv6-DNS bei Tunnel ohne IPv6 ließ IPv6 am VPN vorbei, `blocksIpv6`), xquic `05e3cce` (Absturzschutz
  QPACK). #669 kürzt fast alle Kommentare → 13 Konflikte, nur Kommentare; bei Konflikten Upstreams Kommentar nehmen.
  Neuer Test `test_path_table_seq` (Fake-xquic) braucht `adaptive_backlog 0`. Labor alt/neu und gemischt gleich: 60+50 Mbit 102/102,
  zickiges WLAN ~55 Mbit/s. Labor-Falle: Binärdatei muss `mqvpn` heißen (`pkill -x mqvpn`), sonst misst der nächste Lauf den alten Client.
- Abhängigkeiten (22.12.2026): `cargo audit` → serde_json 1.0.157 (3 Lücken) in linux-gui; curve25519-dalek 4.1.3
  (RUSTSEC-2026-0620) bleibt, nur AVX-512, braucht neues boringtun. **Kotlin 2.5 nicht übernehmen** (Dependabot), bis Hilt es kann.
- **1.7.9: Eingebauter Speedtest** (31.12.2026): Ziel `240.0.0.1:48101` (Download) / `:48102` (Upload, Server meldet alle 256 KiB
  die angekommenen Bytes als 8-Byte-Zahl) durch die TCP-Lane, endet ohne Socket im Server (`tcp_egress.c`). Nicht die Tunnel-Adresse nehmen: Die
  hält der Client aus der Lane heraus. 240/4 lehnt ein alter Server sofort ab. Mit nur einer Leitung schickt „Tcp = auto“ normales TCP an der Lane
  vorbei, der Speedtest nimmt sie trotzdem (`hybrid_tcp_syn_policy`). Einzelleitung messen: `mqvpn_client_hold_path` (Pause mit Zeitlimit, kostet
  je Pause eine Path-ID). Labor 340/300 Mbit/s: Test 314/276/596, iperf3 307/268/603 (a/b/beide). Auf dem Handy noch ungetestet.
- **1.7.9: Strengere Rechte per `mqvpn-server-update.sh --harden`** (31.12.2026): Drop-in mit den Zeilen aus `mqvpn-server.service.in`, vergleicht Firewall-Regeln
  vorher/nachher und nimmt sich sonst zurück. Dabei gefunden: `StartLimitBurst=3` verweigert den vierten Start in 60 s, vor jedem Neustart also `reset-failed`.
- **Labor-Falle:** Ein zweites systemd im Namespace räumt beim Start `/tmp` leer → nur mit eigener Wurzel (Overlay + `pivot_root`) starten.
- **1.7.8: Linux-Client versucht IPv6 und IPv4, Installer hören auf beidem** (31.12.2026): 1.7.7 löste einmal auf und blieb an der einen Adresse
  hängen → „Verbinde…“ ohne Ende, wenn IPv6 nicht antwortet (in der VM nachgestellt; ob das der Laptop des Nutzers war, ist unbestätigt, sein Server
  hört auf `[::]`). Jetzt wie die Handy-App: Verbindungsadresse IPv4 (`mqvpn_pick_server_addr`), eigene AAAA in `server_addr6` (`mqvpn_native_v6`,
  ohne DNS64); eine Leitung mit IPv6-Adresse und -Route bekommt einen Dual-Stack-Socket (`v6_peer`) und `mqvpn_client_set_path_peer` (`netmon_set_v6_peer`,
  auch beim Re-add), nach 2 s ohne Antwort IPv4. Reine IPv6-Leitungen zählen mit, der Kill Switch lässt beide Adressen durch. Nur Linux, nicht macOS.
  Installer (`install.sh`, `mqvpn-server-setup.sh`, `homelab/mqvpn-lxc-install.sh`): neue Config `Listen = [::]:PORT`, ohne IPv6 im Kernel
  `0.0.0.0`; vorhandene Configs bleiben. `--show-link` und `mqvpn-server-info` nehmen bei `[::]` zuerst die IPv4-Adresse. GUI: „verbindet“ statt
  „im Tunnel“, solange nichts steht; „Der Server antwortet nicht“, wenn noch nie eine Verbindung stand.
  IPv6-Test: der Container hat keins, `lab/ipv6_vm_test.sh` startet dafür eine VM (`virtme-ng`, Ping nur mit `-I <tun>` werten, sonst antwortet
  der Server auch ohne Tunnel).
- **WebUI für den Server** (02.01.2027, `webui/`, Plan `docs/webui-plan.md`): ein Programm, zwei Rollen. `serve` ohne Rechte (HTTPS 8444, Stats aus der
  Control-API, Anmeldung Argon2id), `helper` als root (Unix-Socket, feste Befehle: INI `[Auth] User`, Link per `mqvpn --show-link`, Update). Zugriff:
  nur Absender aus einem direkt angeschlossenen privaten Netz oder dem Tunnel, sonst zu vor TLS (`local.rs`); Proxy-Header werden abgewiesen.
  Neuer Schlüssel = `remove_user` + `add_user`, `add_user` allein lässt alte Sitzungen offen. `linux-gui/src/update.rs` wird mitkompiliert.
  Release signiert jetzt auch `mqvpn-linux-x86_64` und `mqvpn-webui-linux-x86_64`; der Update-Knopf geht erst ab einem Release mit beiden.
  Installer `homelab/mqvpn-webui-install.sh`, Test `lab/webui_test.sh`. `PrivateDevices` startet nicht in jedem Container, der Installer nimmt
  dann nur das heraus. Falle: mit TCP boost (`EgressAllow` fürs Heimnetz) wählt der Server selbst für den Client, Absender ist dann seine eigene
  Adresse; `local.rs` zählt eigene Adressen deshalb als Tunnel. Im Labor `Tcp = stream`, `auto` braucht zwei Leitungen. Löschen/neuer Schlüssel: erst der Server, dann die INI.
  Die INI bleibt byteweise erhalten, der letzte Zugang und falsche feste Adressen werden abgelehnt (der Server startet sonst nicht). Falle: rustls
  `complete_io` meldet bei `WouldBlock` Erfolg, ein Zeitablauf muss `TimedOut` sein. Der Installer hat den öffentlichen Update-Schlüssel fest
  drin: bei neuem `UPDATE_SIGNING_KEY` mit ändern. Als Tunnel zählt nur das Gerät mit der ersten Adresse aus `Subnet` (fremde VPNs nicht);
  `mqvpn-server-update.sh` ist in `mqvpn-webui` eingebaut und damit mitsigniert, Änderungen daran wirken im Update-Knopf erst mit neuer WebUI. Später: dieselbe Oberfläche für mqvpn als Client-Dienst (Grundlage `mqvpnctl`).
- **Linux unterwegs im gleichen Adressbereich wie zu Hause, WLAN-Wechsel, DNS** (02.01.2027, `claude/linux-lan-dns`): Drei Fehler.
  (1) Mit nur einer Leitung handelt der Client kein Multipath aus; nach kurzem WLAN-Verlust blieb die neu angelegte Leitung `pending`, der
  Tunnel war tot bis zum Idle-Timeout (1.7.9: über 1 min). `tick_revive_conn` verbindet dann sofort neu, `add_path` zieht einen wartenden
  Neuversuch vor. Falle: eine verworfene Leitung behält `xquic_path_live=1`, maßgeblich ist `transport_attached`. (2) NetworkManager ohne
  systemd-resolved überschreibt resolv.conf: `mqvpn_dns_refresh` (alle 3 s) setzt sie neu, `mqvpn_dns_restore` lässt eine fremde, neuere Datei
  stehen. (3) Voll-Tunnel: die LAN-Route gewinnt gegen `0.0.0.0/1`. GUI-Feld „Heimnetz immer durch den Tunnel“ (`home_nets`, `tunnel_nets()`),
  privater DNS-Server bekommt automatisch eine /32. Getestet mit echtem NetworkManager + resolved in einem Overlay-Root (Paket-Sandboxing der
  Units muss dort aus), nicht auf einem Laptop. Bau-Falle: ein Android-Bau überschreibt `xqc_configure.h` im Quellbaum, danach fehlen
  `XQC_BBR3_*`: `cmake third_party/xquic/build` neu laufen lassen. Dazu: Update-Download der Linux-App mit Balken, Tempo, Restzeit
  (`update::Progress`).
- **1.7.7: Linux-Desktop, WLAN/DNS/„Übernehmen“** (31.12.2026): Tabelle 28017 hat je Leitung einen Nexthop (`server_pin_route_all`,
  `server_pin_refresh` alle 3 s und bei Re-add); vorher verwarf `rp_filter=1` die Antworten auf allen Leitungen außer der Default-Route.
  `warn_unusable_paths` loggt `path X unusable: <Grund>`, die GUI liest das (`line_from_log`), Wortlaut nicht ändern. Server-Adresse: Familie,
  die die meisten Leitungen haben (`mqvpn_resolve_host_for`). DNS: `resolvectl domain <tun> ~.`; nennt resolv.conf nicht 127.0.0.53/54, wird
  sie zusätzlich geschrieben (`resolv_conf_written`). GUI: Leiste unten mit „Übernehmen“; im Root-Helfer nie direkt Namen auflösen (blockiert
  ~20 s), Test `lab/gui_apply_test.py`. Auf echtem systemd-resolved und am Laptop nicht getestet. Netns-Falle: Server mit `Listen = 0.0.0.0`
  und zweiter Adresse antwortet von der falschen; rp_filter-Tests immer gegen seine Hauptadresse.
- **1.7.7: Handy bricht bei langsamer Empfänger-App ein** (31.12.2026): Messung 1.7.6 mit beiden Leitungen (BBR3): erst ~600 (Spitze 686), dann
  ~215 Mbit/s, Takt gleich, nicht heiß, Tunnel-Thread 70 % Rechenzeit + 30 % Warten auf einen Kern, also am Anschlag, fast dreifache Zeit je
  Paket. Ein Teil davon: Nimmt die App Daten langsam ab, stauen sich in lwIP Hunderte Segmente, und `tcp_write`/`tcp_output` liefen für
  jedes Paket die ganze Liste ab. `patches/lwip/0001` merkt sich das Ende (`unsent_tail`/`unacked_tail`, NULL = unbekannt; wer die Listen anders
  ändert, setzt NULL). Labor (16 Verbindungen, gebremste App): `tcp_write` 14 → 1 %, Client 80 → 73 % bei gleichem Tempo. Feld 1.7.7
  (S23 Ultra, Ookla-App, Server 1.7.5, beide Leitungen BBR3): 14 s lang im Mittel ~697 Mbit/s (620–743), kein Einbruch, Tunnel-Thread
  63–75 % + bis 20 % Warten auf einen Kern; 1.7.6 brauchte in der schnellen Phase für ~640 Mbit/s 75–78 %. Je eine Messung.
- **Labor-Falle:** `git checkout` von `third_party/xquic/include` setzt das erzeugte `xqc_configure.h` zurück; mqvpn baut dann ohne BBR3 und nimmt
  still BBR2. Danach immer `cmake third_party/xquic/build`; Vergleiche nur mit gleich gebauten Programmen.
- **1.7.7: Android schrieb jedes TCP-Paket einzeln in den Tunnel** (31.12.2026, `mobile/reactor.c`): Der VpnService-TUN hat
  keinen vnet-Header, das Schreiben war im Labor 35–50 % der Rechenzeit des Clients. Jetzt fasst `mqvpn_gro` (`linux/tun_offload.c`, vorher nur
  Linux) Folgesegmente zu einem Paket bis 15 KiB mit fertiger Prüfsumme zusammen; der Kernel nimmt vom TUN auch Pakete über der MTU.
  Zurückgehaltenes geht vor jedem Warten raus. Lehnt der Kernel ab, wird einzeln weitergeschrieben (eine WRN-Zeile). Gilt nur fürs Handy als
  Endpunkt: Leitet ein gerootetes Gerät Tunnelpakete weiter, passen die großen Pakete nicht. Labor (230/5 + 340/17 ms, 8 Verbindungen,
  `TunOffload = false`, Client 20 % eines Kerns): 323–349 → 392–398 Mbit/s. Labor-Falle: mit TunOffload ist der Linux-Client viel
  günstiger als die App; für Handy-Vergleiche immer `TunOffload = false`. Auf dem Handy nicht getestet.
- **1.7.6 (31.12.2026): Gleiche Bremse beim Sender** (`patches/xquic/0006`): `xqc_send_ctl_on_ack_received` und
  `xqc_send_ctl_detect_lost` liefen je ACK über die offenen Pakete **aller** Pfade. Jetzt hat jeder Pfad seine eigene Liste
  (`ctl_unacked_packets`, Knoten `po_path_unacked`), gepflegt nur in insert/remove_unacked und pre_destroy; beim Kopieren eines Pakets
  Knoten nullen. Die gemeinsame Liste wird nur durchlaufen, wenn `sndq_unacked_done` sagt, dass ein Paket über seine Kopie/sein
  Original erledigt ist; wer `po_acked` oder `DROPPED_DGRAM` setzt, muss das Flag mitsetzen. Labor (300/5 + 500/60 ms, BBR3): Download
  463–478 → 658 Mbit/s (Server 92 → 47 % CPU), Upload 510 → 650–665 (Client 87 → 50 %), 1 % Verlust 491 → 512, eine Leitung gleich.
  Der sendende Teil braucht den Patch: Download = Server, Upload = App. Auf dem Handy noch nicht getestet.
  Die Messung schreibt je Sekunde auch Kern + Takt des vollsten Threads, seine Wartezeit auf einen Kern (`schedstat`) und die Wärme mit.
  Feld mit 1.7.5 (beide Leitungen, BBR3): ~394 Mbit/s Download, obwohl WLAN allein 230 und Mobilfunk allein 320–350 schafft; RTT steigt auf
  beiden Leitungen, Server ≤ 35 % CPU. Ursache offen.
- **1.7.5 (31.12.2026): Bonding kostete Rechenzeit je Listenlänge** (`patches/xquic/0005`): xquic suchte für jedes Paket, das eine
  Lücke füllt, vom Listenende her; bei zwei Leitungen mit weit auseinanderliegender RTT waren das Tausende Einträge. Jetzt merkt sich der
  Stream die letzte Stelle (`insert_hint`; beim Freigeben eines Knotens immer mitprüfen). Labor (300/5 + 500/60 ms, BBR3, Client auf 20 / 30 % eines
  Kerns begrenzt): vorher 201–335 / 284–429, nachher 412–422 / 617–693 Mbit/s; eine Leitung und Upload unverändert.
- **1.7.4 (31.12.2026): Serverwerte in der App** (`src/server_stats.[ch]`, `tests/test_server_stats.c`): privater Capsule-Typ
  `0x2d717631` auf dem CONNECT-IP-Stream, leer = Frage, sonst Antwort (Zahlen + Versionstext, nur die eigene Verbindung). Ältere
  Gegenstellen überlesen ihn. Neue Werte nur hinten anhängen (Kopf oder je Pfad), der Leser füllt Fehlendes mit 0. Halb gesendete Antworten
  gehen in `cb_request_write` weiter, dazwischen darf nichts anderes auf den Stream. App: `MqvpnManager.serverStats` fragt nur, solange
  jemand den Flow sammelt (Messung läuft oder „Technical details“ offen), `ServerRates` rechnet daraus Tempo/Verlust/CPU.
  Labor (340/5 + 300/20 ms, BBR3): jede Sekunde eine Antwort bei 570 Mbit/s; Server 1.7.2 antwortet nie, Tempo gleich.
- **1.7.3 (31.12.2026): BBR3 wählbar** (`patches/xquic/0003`, Entwurf-07-Fassung aus xquic, eigene Verlusttoleranz ab 10 %; ohne sie im Labor schlechter als 1.7.2: 2 % Verlust 105–160 statt 322).
  App: Advanced → Experiments → „BBR3 speed control“ (`DemoSettings.bbr3`, Standard aus), Server/CLI `CC = bbr3`, Kopfzeile `mqvpn-cc: bbr3`; der Server tauscht beim Tunnelaufbau das Verfahren aller Leitungen
  (`mqvpn_apply_cc`, `XQC_CONN_REAPPLY_CC`, ersetzt `XQC_CONN_REAPPLY_BBR2_LOSS`), Server 1.7.2 ignoriert `bbr3`. Labor (340/5 ms + 300/20 ms) BBR2 | BBR3: WLAN-Tempo schwankt, eine Leitung 240–252 | 263–267,
  beide ~513 | 499–528; ruhig beide 571–585 | 558–596; 5 % Verlust eine Leitung 68–86 | 278–302; Upload 1 %, beide 555–561 | 590–597; Ping anderer 2 | 11 ms. WLAN-Ausfall: BBR3 in 2 von 4 Läufen ~1 s nur 122.
  Weniger Reserve/häufigeres Hochtasten in BBR2 brachte nichts. **Verteilungsfehler behoben** (`0004`, `wlb_minrtt_fallback`): Stream-Daten nehmen die Leitung mit kleinster SRTT; eine leere behielt die SRTT ihres
  letzten Staus und bekam nichts mehr (BBR3 beide: 3 von 10 Läufen 409–484, danach 0 von 10). Im Feld noch nicht gemessen.
- **1.7.2 (30.12.2026): BBR2 verträgt Funkverlust** (`patches/xquic/0002`, Server = Download, App = Upload). Stock-BBR2 drosselt je Runde um 30 % bei *jedem* Verlust und bricht
  das Hochtasten ab 2 % ab; jetzt beides erst ab 10 %. Feld S23U, nur WLAN (Anschluss 340): BBR2 232, BBR 321 Mbit/s; beide Leitungen: BBR2 407–415 (einmal 218), BBR 355/190 mit RTT bis 1 s
  → **`CC = bbr` nicht empfehlen**. MTU, Reorder, TCP boost, Native loop waren nicht die Ursache. Labor (340/5 ms + 300/20 ms), eine | beide Leitungen: 0,5 % Verlust stock 67–216 | 541–557,
  neu 310–315 | 564–571; 2 % stock 27–32 | 219–289, neu 303–309 | 570–580; ohne Verlust gleich. Ping anderer unter Last 3 ms (BBR 49). Offen: 5 % auf nur einer Leitung bricht weiter ein (~20);
  Drops bei 3-ms-Puffer 1,8 statt 0,2 %. Upload, eine Leitung, 1 % Verlust: 180 → 310. **Feld mit 1.7.2 (30.12.2026):** nur WLAN 258–265 (Spitze 282; vorher 232, BBR 321),
  beide 389/396 und 353 (WLAN dabei nur 167–184), Halbierung kam in 3 Läufen nicht vor; Mobilfunk-Upload 111 bzw. 53 (vorher 44), einmal Laufzeit 543 ms am Upload-Start. Zweite Bremse beim Download offen;
  Messung dafür: `homelab/mqvpn-server-measure.sh` (Verlust, Fenster, unterwegs je Leitung aus `get_status`). Labor-Falle: Relay mit Schüben ab 4 ms verliert selbst Pakete (alle Verfahren ~25), passt nicht zum Feld.
  Schalter in der Server-Konfig: `[Multipath] CC = bbr2-strict` = Original-BBR2 (Client-Konfig/`--cc` ebenso), `bbr2` = neu.
  App-Schalter „Keep speed despite packet loss“ (`lossTolerant`, Standard an) gilt für beide Richtungen: Client schickt Kopfzeile `mqvpn-cc: bbr2|bbr2-strict`, der Server übernimmt sie bei
  `AllowClientScheduler = true` und eigenem BBR2 (`svr_apply_client_cc`, live, seit 1.7.3 über `XQC_CONN_REAPPLY_CC`), überstimmt also dessen `CC`.
  Server-Update aus dem Release: `homelab/mqvpn-server-update.sh --latest`, Timer mit `--auto-on` (Standard aus). `build_android.sh` baut xquic neu, wenn sich die Patches ändern (`patches.stamp`).
- **1.7.1 (30.12.2026):** Statistik → „Record a measurement“ (`history/Measurement.kt`, `MeasurementCard.kt`): 60 s je Sekunde und Leitung Tempo/RTT/Fenster/Verlust/Pakete + CPU
  (App gesamt, stärkster Thread), Teilen als Text oder Datei, ohne Server/IPs/Netznamen/Schlüssel. Anlass: Feld S23U (WLAN 340, Mobilfunk 200–400, Server 1 Gbit/s): MTU Automatic 400+,
  fest 1280 knapp 200, WireGuard nur WLAN 330 Mbit/s. Labor 340/8 ms + 300/20 ms (C-Relay statt Python, das ist zu langsam): Automatic 552, 1280 528 (1 Strom 545/468), nur WLAN 303/283 –
  die Halbierung tritt dort nicht auf, Ursache offen. „MTU“ in der App ist innen (Automatic 1382, mit PMTUD 1280), die Wahl in den Einstellungen außen (1280 → innen 1182, kein IPv6).
- Upstream **main `34aa4fcb`** zusammengeführt (02.01.2027, Release 1.7.10): #698, #702–#715. Capsule-Leser/-Schreiber
  (`capsule_reader`/`capsule_writer`; unsere Server-Statistik läuft jetzt darüber), Adressliste (`mqvpn-addr-list`), Server-Adressen der Reihe nach und
  neue Namensauflösung vor jedem Wiederverbinden (`server_addrs`, `server_follow`, `server_reresolve`), Schlüsseltausch `X25519MLKEM768`, xquic `de43d34d`.
  Unsere Logik bleibt: je Pfad zuerst IPv6, sonst IPv4; bei an Leitungen gebundenen Pfaden nimmt `arrange` die IPv6-Adressen aus der Liste der
  Bibliothek (ein Tunnel auf IPv6 würde ein WLAN ohne IPv6 dauerhaft aussperren). Kill-Switch folgt beiden Adressen. Labor (340/8 ms + 350/18 ms, BBR3)
  gleich schnell wie 1.7.9, auch gemischt alt/neu; Aufbau bei 10 % Verlust nicht langsamer; IPv6-VM alle Fälle ok. macOS/Windows ungetestet.
  xquics eigene Tests (`run_tests`, brauchen `server.key`/`server.crt` im Arbeitsordner): 1003/1005. Die zwei (`wlb_control_packets_use_minrtt`,
  `wlb_closing_sends_on_evicted_path`) setzen keine `ctl_minrtt` und widersprechen daher Patch 0004, kein Fehler.
  Falle: `mqvpn --version` zeigt den Stand des letzten `cmake`-Laufs, nicht den gebauten.
- Abhängigkeiten vor 1.7.10 (02.01.2027): zbus 5.19.3/6.12.0 in linux-gui (RUSTSEC-2026-0752), cc/find-msvc-tools in wg; Kotlin bleibt 2.4.21.
- **Mobilfunk parkt im Leerlauf auch mit Bildschirm an** (02.01.2027, Release 1.7.11): nur bei starkem WLAN oder Ethernet
  (`NetworkMonitor.isStrong`: ab -67 dBm, bleibt bis -73; erst ab Android 10 bekannt) → `mqvpn_client_set_awake_good`. Vorgabe des Nutzers: Unter Last
  sind beide Leitungen wach, auch im Hintergrund. Schwaches WLAN = altes Verhalten (nur Bildschirm aus). Wecken: > 64 KB/s, mit Bildschirm an auch
  5 s gleichmäßig > 6 KB/s (Anruf), WLAN stumm/weg/schwach. Geparkte Pfade meldet `get_paths` als STANDBY (keine „lost“-Meldung), der Speedtest weckt
  sie vorher. Mit Bildschirm an nur bis 40 verbrauchte Pfad-IDs (Rest für die Nacht). `lab/idle_park_test.sh`: trägt nach 0,6–1,2 s, stummes WLAN nach 2–3 s überbrückt.
- **Anruf bei geparktem Mobilfunk und ausgeschaltetem Bildschirm** (02.01.2027, nach 1.7.11, Branch `claude/park-calls`): Ist das WLAN schwach, wecken auch
  hier 5 s gleichmäßig > 2 KB/s (`steady_traffic`; so ein Fluss zählt auch nicht als Leerlauf). Labor `lab/park_call_test.sh`, WLAN 4 s nach der Warnung stumm:
  längste Lücke im Ton 0,5 s → 0,14–0,18 s. Ohne Warnung unverändert 0,5 s.
- **Aufzeichnung und Speedtest** (02.01.2027): Jeder Speedtest wird aufgezeichnet; neu startet er auch in eine laufende Aufzeichnung hinein (`joining`),
  die Knöpfe brechen auf schmalen Bildschirmen um.
- Upstream **main `6faa8fbc`** gemergt (31.12.2026, nach 1.7.8): #700 (Reorder nimmt einen als ACK-Richtung eingestuften Fluss wieder auf, sobald er
  Daten trägt), #699 (alte IPv6-Adressen auf dauerhaftem TUN), #688 (Android-Build konfiguriert xquic immer neu: `rm -rf build-android/…/xquic` von
  Hand entfällt), #691/#692 (Server), #693 (systemd-Units nur mit nötigen Rechten; Zertifikat und Schlüssel müssen root gehören oder für root lesbar
  sein), #694 (`TunTxQueueLen`). Konflikte nur in `build.sh`, `build_android.sh`, `test_cli_cfg.c`. Offen und interessant: #650, #675, #676, #698.
- Upstream **main `c067d629`** gemergt (30.12.2026, nach 1.7.0): Linux legt statt der Host-Route zum Server eine Policy-Regel an (nur UDP zum
  Server-Port, Prio 32765, Tabelle 28017; #684) → SSH/HTTPS zur Server-Adresse gehen durch den Tunnel. Unser #677 ist drin. Rest macOS/Windows/Doku.
  Sandbox ohne IPv6: `run_killswitch_test.sh` nur mit entfernten IPv6-Teilen (Test 6, `ip6tables-save`).
- Davor: Upstream **v0.21.0** (`e0f1f9a`) gemergt (02.12.2026; vorher `b8e1e12`). Darin: xquic `fd4d7d4`,
  Datagram-Warteschlange pro Flow (`dgram_fq`, #534), Reorder-Gap-Wake (#541), PMTUD-Schalter Android (#542),
  Docker (unwichtig; `test_server_info` scheitert nur in der Sandbox). Upstream-PR #383 (Pfad-IDs aus →
  Reconnect) von Hand übernommen und an den neuen Code angepasst (Watchdog auch für PENDING-Slots);
  PR #395 (CLOCK_BOOTTIME) nicht nötig – Android injiziert BOOTTIME schon.
  Konflikte waren nur angehängte Felder in `MqvpnConfig.kt` / `DemoSettings.kt` –
  beim Auflösen auf die KDoc-Kommentare achten (fehlendes `/**` bricht den Build).
- Commit-Messages enden mit den Attribution-Zeilen, die die Sitzung vorgibt.

## Setup des Nutzers (allgemein)

- Handy mit Android 15+, Tablet ohne Mobilfunk (Android).
- Server: Proxmox auf einem kleinen Heimserver. mqvpn in **CT 112** (Debian 13, unprivilegiert,
  `/dev/net/tun` per `pct set 112 -dev0 /dev/net/tun`), UDP **8443**, Heimanschluss mit öffentlicher IPv4.
- Caddy in **CT 101**, Wildcard-Zertifikat `*.<domain>` per DNS-Challenge;
  `homelab/mqvpn-cert-sync.sh` kopiert es nach CT 112.
- Server-Config: TCP boost (Hybrid) an, **`EgressAllow` = Heimnetz** (sonst scheitern
  Verbindungen zu privaten Zielen wie dem WebDAV-NAS), Reorder an, Scheduler wlb.
- App: „How traffic is split“ = Throughput, TCP boost an (Auto), Reorder an.
  exp14 hat „Use recommended settings“ (`DemoSettings.recommended()`): Low latency + Server-Anfrage,
  TCP boost, Reorder, nativer Pfad, PathHealth.

## Erkenntnisse (gemessen)

| Was | Ergebnis |
|---|---|
| Server-Kern ohne Leitungslimit | ~4,3–4,6 Gbit/s auf einem Kern – nie der Engpass |
| Labor 80/25 ms + 12/60 ms, CUBIC-Sender, privates Ziel | WireGuard 72, mqvpn 1 Pfad 71, Bonding ohne TCP boost **1,3**, mit TCP boost ohne EgressAllow **keine Verbindung**, mit EgressAllow **80,5** Mbit/s |
| Feld: WLAN nur, WebDAV | WireGuard ~80, mqvpn-App (alt) ~40–50 Mbit/s |
| **Nativer TUN-Pfad** (Schalter) | Feld: Bonding **> 100 Mbit/s** auf DSL + Mobilfunk – der Kotlin-Uplink (Reader → Channel → Thread-Hop → JNI pro Paket) war der Engpass |
| ACKs auf schnellstem Pfad (Schalter) | Labor schlechter (81–82 → 65–76), Feld nicht besser → aus lassen |
| TUN-Offload (Linux-Client) | bei 80 Mbit/s ohne Einfluss |
| Server nach Reboot: Ping/DNS/UDP tot, TCP (boost) geht | NAT-Script lief vor DHCP → „could not detect default interface, skipping IPv4 NAT rules“. Fix: Drop-in `wait-route.conf` (wartet auf Default-Route), steckt jetzt in `homelab/mqvpn-lxc-install.sh` |
| Server-IPv6 im CT | Proxmox IPv6 = SLAAC + `net.ipv6.conf.eth0.accept_ra = 2` (Forwarding an → sonst keine RAs) |
| App-MTU 1280 + IPv6 im Tunnel | Verbindung scheitert (−1): IPv6 braucht innen ≥ 1280, 1280 außen ergibt ~1180; 1400 geht |
| 5G Proxy Pro bei aktivem mqvpn: Tablet bekommt Timeout | Android schickt die Antworten des Proxys ins VPN (0.0.0.0/0). Fix: App → Advanced → „Networks that bypass the VPN“ = Hotspot-Bereich (`10.0.0.0/8, 172.16.0.0/12`, Android 13+ `excludeRoute`); Tunnel-Subnetz wird wieder hinzugefügt |
| Android: Start nur Mobilfunk, Hotel-WLAN später → WLAN bleibt „Pending“ | Server-Adresse wird einmal beim Start aufgelöst und gilt für alle Pfade; Mobilfunk lieferte IPv6 (DNS64/AAAA), Hotel-WLAN nur IPv4. Fix exp8: IPv4 bevorzugen (JNI `clientSetServerAddr` + `PathBinder.preferIpv4`). Kern selbst geprüft mit `lab/late_path_probe.c` |
| Engine-Schleife in C (`reactor_run`, µs-Timer) vs. Kotlin-Art, Labor | kein messbarer Unterschied (Ping, Durchsatz, CPU); Lab-Relay-Jitter ~1 ms überdeckt es. Im App-Code als Schalter „Native engine loop“ (exp11), Feldtest offen |
| Empfang im Stapel | schon da: Android-Pfade nutzen UDP-GRO (`ANDROID_UDP_GRO`), Senden GSO/sendmmsg |
| Zickiges WLAN beim Bonding (Labor, `lab/flaky_test.sh`) | Bonding bleibt im Durchsatz meist ≥ 5G allein, aber Einbrüche + hohe Latenz; stirbt das WLAN, entfernt xquic den Pfad 40 s+ nicht → 62 % Ping-Verlust. **PathHealth** (exp12, `mqvpn_config_set_path_health`, INI `[Multipath] PathHealth`, `tick_path_health` in mqvpn_client.c): parkt einen Pfad per `xqc_conn_close_path` (STANDBY ignorieren die WLB-Scheduler), Rückkehr über DEGRADED-Retry nach 10/20/40/60 s, Retry-Budget unberührt (`path_event_ctx_t.hold_us`). Toter Pfad: 8 % statt 62 % Ping-Verlust. exp13: RTT-Regel nicht für die Leitung, die die Last trägt (≥ halb so viel wie die beste andere) – vorher wurde ein dickes, schwankendes 5G neben dünnem WLAN geparkt. Offen: nach Pfadverlust Ping unter Last ~290 statt ~92 ms (schon vorher) |
| Videocall im Labor (`lab/callsim.py`, `MEASURE=call`) | Low latency (minrtt) ~10 ms/Jitter 0,7 vs wlb 15–20/6, gleicher Durchsatz, bei zickigem WLAN am besten. Mit Download nebenher Call-Download kaputt (p50 160 ms, 58 % zu spät) wegen festem Stream-Rückstau 1024 Pakete → **AdaptiveBacklog** (xquic-Patch `patches/xquic/0001` per `scripts/apply_xquic_patches.sh` aus build.sh/build_android.sh, `mqvpn_backlog_tune` in mqvpn_conn_settings.c, Client + Server, Default an): p50 69 ms, 0 % zu spät, Durchsatz gleich (auch 500 Mbit). Wirkt im Download nur mit Server aus diesem Repo (`homelab/mqvpn-server-update.sh`) |
| Akku: Leerlauf, Bildschirm aus (`lab/idle_test.sh`) | xquic pingt alle 15 s auf **jedem** Pfad → Pfad B 16 Pakete/min (Funk kaum in Ruhe). **IdleSleep** (exp16, `mqvpn_config_set_idle_sleep`, INI `[Multipath] IdleSleep`, `tick_idle_sleep`): Pfade mit `MQVPN_PATH_FLAG_SLEEPY` (Android: Mobilfunk) werden bei Bildschirm aus + 30 s (seit exp17: 2 min) < 6 KB/s geschlossen (Hold 24 h, `path_fsm_end_hold` beendet ihn) → **0 Pakete/min**; Wecken bei Bildschirm an (`mqvpn_client_set_screen_on`, schickt auch PING auf alle Pfade), > 64 KB/s Verkehr (B trägt nach ~1,3 s) oder wenn der wache Pfad hängt/fehlt. Lab-Hooks: `MQVPN_SLEEPY_IFACE`, `MQVPN_SCREEN_OFF_FILE` |
| Sprachanruf, zickiges WLAN (`CALL_PKT=160 CALL_KBPS=64 MEASURE=call`, minrtt) | **SmallUdpCopies** (exp16): UDP ≤ 320 B (DNS jede Größe), ≤ 100 Kopien/s je Flow, über `tun_send_redundant` auf alle Pfade. Hoch: Verlust 0,13–0,67 % → 0, „zu spät“ 0,47 → 0, p99 35 → 21 ms. Runter braucht den Server (Reflektor im Labor spiegelt beide Kopien → „runter“-Werte dort nicht aussagekräftig) |
| Hotel-Login (Captive Portal) | `NetworkMonitor` nimmt nur Netze mit `NET_CAPABILITY_VALIDATED`, also erst nach dem Login; verliert das WLAN die Validierung → `onLost`. exp30: „Wi-Fi login pages bypass the VPN“ (`wifiLoginBypass`, Standard an, `service/WifiLogin.kt`): Androids Anmelde-App (Handler von `ACTION_CAPTIVE_PORTAL_SIGN_IN`, dazu `com.android/google.android.captiveportallogin`) per `addDisallowedApplication` am Tunnel vorbei → Login ohne mqvpn zu beenden; `WifiLoginWatcher` meldet „Wi-Fi needs a login“ (`NET_CAPABILITY_CAPTIVE_PORTAL`) und „done“. exp31: **Auto-Accept** für reine Bestätigungs-Portale (Hotel, WIFIonICE, Supermarkt): `PortalService` im eigenen Prozess `:portal` bindet sich per `bindProcessToNetwork` ans WLAN (VPN-Eigentümer darf das), lädt `http://connectivitycheck.gstatic.com/generate_204` in einer unsichtbaren WebView und führt `assets/portal_accept.js` aus (hakt nur AGB/Datenschutz-Kästchen an, nie Newsletter/Werbung, drückt den Akzeptieren-Knopf, tippt nie etwas – Zimmernummer/Name/Code → „needs you“). Nur für freigegebene Portal-Domains (`WifiLoginPrefs`, SharedPreferences `wifi_login`, Start: `wifionice.de`, `iceportal.de`); neue Portale fragt die Benachrichtigung „Always accept here“ (`WifiLoginReceiver`). Erfolg = WLAN validiert. Schalter „Accept Wi-Fi terms automatically“ unter dem Bypass-Schalter, Liste mit Remove. Skript-Test gegen nachgebaute Portale: `python3 lab/portal/test_portal_accept.py` (Playwright + Chrome). exp32: **eigene Portal-Prüfung** (`CaptiveProbe`: Google 204, Apple, Firefox über das WLAN, ohne Redirects folgen; irgendeine Portal-Antwort gewinnt) 3 s und 30 s nach jedem von Android validierten WLAN – REWE-WLAN ließ Androids Google-Prüfung durch, Android meldete „Verbunden“, keine Login-Meldung. Erfolg = Prüfseiten kommen durch (nicht VALIDATED). Login von Hand über `PortalActivity` (sichtbare WebView im `:portal`-Prozess, ans WLAN gebunden) aus der Benachrichtigung, weil der Browser sonst durch den VPN ginge. exp34 (REWE ging mit exp33 trotzdem nicht, Ursache unbekannt → Protokoll): **Portal-Protokoll** `PortalLog` (Datei `portal_log.txt`, beide Prozesse; Einstellungen → „Wi-Fi login log“ mit Copy), eigene Prüfung jetzt für **jedes** WLAN (3/12/30 s, auch unvalidiert), Portal **an Stelle der Prüfseite** (DNS biegt captive.apple.com um) wird erkannt (`IN_PLACE_JS`), „Open Wi-Fi login page“ in den Einstellungen, **Lernmodus**: `PortalActivity` zeichnet Klicks auf (`assets/portal_record.js`, nie Eingetipptes – Tippen sperrt das Lernen), nach erfolgreichem Login „Do this by itself next time?“ → `PortalRecipes` (`portal_recipes.json`, Schlüssel = Site), `PortalService` spielt sie nachrangig vor dem generischen Skript ab (`assets/portal_replay.js`: Kästchen setzen, dann höchstens ein Knopf pro Seite, Cursor über Seitenwechsel). Test: `python3 lab/portal/test_portal_learn.py`. **exp35: Grund für alle Fehlschläge seit exp31** – die App erlaubte kein Klartext-HTTP (Android-Standard ab targetSdk 28): WebView `net::ERR_CLEARTEXT_NOT_PERMITTED`, `CaptiveProbe` scheiterte still → `res/xml/network_security_config.xml` mit `cleartextTrafficPermitted=true` (gilt pro App, nicht pro Prozess). Ladefehler der Seite und Prüffehler stehen jetzt im Protokoll. exp36 (Code-Durchsicht, Feldtest offen): unsichtbare WebView bekam nie eine Größe (0 px breit → Knöpfe „unsichtbar“, „no accept button found“) → `measure/layout`; nach dem Login `reportNetworkConnectivity` (`PortalNet.recheck`), sonst prüft Android erst Minuten später neu und das WLAN kommt nicht in den Tunnel; Bindung ans WLAN gilt pro Prozess → `PortalNet` zählt Nutzer (Service-Ende löste sonst die offene Login-Seite vom WLAN); „Open Wi-Fi login page“ fragt erst alle Prüfseiten (nur Google → leere Seite bei REWE) und nimmt nie das VPN-Netz; Ladefehler/späte Knöpfe werden wiederholt; Zertifikatsfehler: Seite fragt, Automatik bricht ab; Rezepte ohne Port im Host; Watcher startet schon vor dem Tunnel; `MqvpnApplication` startet den SessionRecorder nur im Hauptprozess (der `:portal`-Prozess schloss sonst die laufende Sitzung in der Historie). Grenze: strenges Private DNS am Handy blockiert Portale (steht seit exp37 im Protokoll). exp37: WLAN, das Android schon vor dem Login validiert (REWE), wurde nach 6 Fehlversuchen für immer CLOSED → `:portal` meldet den Login per `WifiLoginReceiver` (`ACTION_LOGGED_IN`) an `WifiLoginWatcher.running` → `MqvpnVpnService.renewNetwork` (Pfad ab + neu); Zertifikatsfehler zählen nur für Hosts der Seite selbst (`pageHosts`), nicht für Schriften/Tracker (exp36 brach dort ab bzw. fragte jedes Mal); auch die Automatik fragt erst alle Prüfseiten; Login-Fenster hält Abstand zu Systemleisten/Tastatur und überlebt Drehen |
| UDP 443 statt 8443 | verworfen: Caddy belegt 443, und L4-Passthrough nach SNI geht nicht – nur das erste Paket der Verbindung trägt SNI, weitere Multipath-Pfade nicht |
| DATAGRAM-Grenze fest 256 (upstream #447) vs zeitbasiert (`lab/dgram_cap_test.sh`, UDP-Flut runter + 50-Hz-Ping) | **AdaptiveBacklog** stellt jetzt auch `max_dgram_unsent_packets` nach (20 ms der Rate, 64–1024; xquic-Patch 0001 `xqc_conn_set_max_dgram_unsent_packets`; `MQVPN_DGRAM_CAP=<n>` pinnt im Labor). 300+200 Mbit: 214 → 360 Mbit/s, Ping-Verlust 51 → 15 %; 100+60: gleich, Ping 38 → 40 ms, Verlust 0,4 → 0 %; 50+20: Ping p50 63 → 50 ms. 30 ms war bei 160 Mbit schlechter (Ping 50 ms) |
| Pfad-IDs | jede Neuanlage eines Pfads (Netzwechsel, PathHealth-Park, IdleSleep) kostet eine ID für immer, Server gibt ~128 je Verbindung → danach kam der Pfad nie wieder. #383-Port: nach 15 s ohne Grant Reconnect. IdleSleep schläft nur bis 80 benutzte IDs (`MQVPN_SLEEP_PATH_ID_BUDGET`) und erst nach **2 min** Ruhe (Labor: `MQVPN_SLEEP_AFTER_S`) |
| WireGuard-Gateway (`lab/wg_gateway_test.sh`, Tablet = netns `lt` mit boringtun-cli am „Hotspot“ von `lc`) | Tablet über WireGuard = Handy selbst: TCP runter 121/121, hoch 120/121 Mbit/s, Ping gleich, UDP 60/60. Erst 92 (1 Strom 48–64): Labor-Artefakt, boringtun-cli im Tablet-netns lief mit `rmem_default` 208 KB über (`UdpRcvbufErrors`) → global `sysctl net.core.rmem_default=4194304` vor dem Test |
| `VpnStats.bytesRx/Tx` (Tunnel-Summe) | zählt **nur DATAGRAM-Verkehr** – TCP-boost-Downloads fehlen; für Raten/Mengen die Pfadzähler (`PathInfo`) nehmen. exp18: Sitzungs-Historie (Summen, Schnitt, Spitze) und Stats-Seite nehmen das Maximum aus Tunnel- und Pfadzählern |

SOCKS5 (exp9): `SocksServer` lauscht nur auf Tethering-Adressen (Interfaces, die kein eigenes Netz sind; Android 15: LOCAL_NETWORK-Netz zählt als Tethering), Listener + angenommene Sockets per `VpnService.protect()` am VPN vorbei, ausgehende Sockets normal → Tunnel/TCP boost. UDP ASSOCIATE über `UdpRelay`. Stufe 2 (exp10): mit TCP boost übergibt `SocksServer` jede CONNECT-Anfrage (nach Login + DNS in Kotlin) per `MqvpnVpnService.attachProxyStream` an den C-Kern: `mqvpn_client_stream_attach()` (libmqvpn.h, „Socket stream lane“, `MQVPN_SOCK_LANE` in mqvpn_client.c) öffnet einen mqvpn-tcp-Stream wie der TCP-Lane und relayt Socket ↔ Stream selbst; der Android-Reactor pollt die Sockets (`mqvpn_client_stream_pollfds/_on_ready`). Ohne TCP boost/Tunnel → Kotlin-Fallback. Labor: `lab/socks_lane_probe.c`, 85 Mbit/s von 92. Server bleibt unverändert (nur IP-Ziele, DNS macht das Handy).

exp11: Einstellungen neu gegliedert (Server, Protection, Bonding, Hotspot proxy, Network ▸, Performance (experimental) ▸); neue Schalter „Native engine loop“ (`MqvpnConfig.nativeEngineLoop`, braucht nativen TUN-Pfad), „High-priority engine“ (`THREAD_PRIORITY_AUDIO`), „Send QUIC over TCP“ (Proxy verwirft UDP 443 → TCP → C-Lane).

exp37 (Akku): „Native engine loop“ weckte alle 100 ms, auch im Leerlauf → `QuietDetector`: ohne Verkehr seit der letzten Probe
wartet die Kotlin-Schleife bis zum nächsten Timer/Paket. `SessionRecorder` wartet im Leerlauf bis zu 4 s statt 1 s (unter der
5-s-Lücke des Accumulators), die Benachrichtigung bei Bildschirm aus 15 s statt 2 s. Die Statistik-Probe der Engine selbst weckt
im Leerlauf nicht (`StatsSampler`: nur nach Verkehr).

exp15: Einstellungen auch während einer Sitzung änderbar (`isEditable` nur noch während der Connect-Übergabe false).
`ConnectGate.active` = Config der laufenden Sitzung, `applyKind()` → NONE/PROXY/RECONNECT; Apply-Leiste über der
Navigation (`ApplyBar` in AppShell), „Apply changes automatically“ (`autoApply`, Standard an, 2,5 s nach der
letzten Änderung). RECONNECT = `MqvpnManager.restart` → `ACTION_RESTART` → `MqvpnVpnService.restartTunnel`
(`isRestarting`: das Disconnected dazwischen beendet den Dienst nicht); PROXY = `MqvpnManager.deliver` →
`MyVpnService.ACTION_UPDATE_PROXY` (nur SOCKS neu). Verbindungen (Paths) auch ohne vorhandenes Netz schaltbar.

exp16: „Let mobile data sleep“ (`idleSleep`, Mobilfunk-Pfade mit `PATH_FLAG_SLEEPY`, Bildschirm-Receiver in
`MqvpnVpnService` → `clientSetScreenOn`) und „Copy call and DNS packets“ (`smallUdpCopies`), beide Standard an und in
`recommended()`.

exp19: „Apps that bypass the VPN“ (Network ▸, `AppsBypassScreen`, `DemoSettings.excludedApps` → `MqvpnConfig.excludedApps`
→ `Builder.addDisallowedApplication` in `MyVpnService`; `QUERY_ALL_PACKAGES`, weil Android Auto kein Launcher-Icon hat).

exp20: **WireGuard-Gateway für Hotspot-Geräte** (Tablet mit der normalen WireGuard-App statt SOCKS5).
`wg/` = Rust-Staticlib (boringtun-Noise, C-ABI `mqvpn_wgc_*`, roher 32-Byte-Schlüssel), `src/bind/wg_gateway.c` =
UDP-Socket, NAT (endpunktunabhängig je Proto/Adresse/Port → Tunnel-Adresse, Ports 61000–65535 = über Androids
Ephemeral-Bereich; TCP/UDP/ICMP-Echo, ICMP-Fehler mit Zitat zurückgeNATet; Netz 10.66.66.0/24, Handy .1 antwortet auf
Ping, Gerät i = .(2+i)), bis 8 Geräte. Kern: `mqvpn_client_wg_start/_stop/_on_readable/_peer_info`, `mqvpn_wg_public_key`;
Abwärts über `wg_gateway_takes()` vor jedem `tun_output`, aufwärts per `mqvpn_client_on_tun_packet` (TCP boost greift
wie beim Handy); Socket über `mqvpn_client_stream_pollfds` (Android-Reactor) bzw. libevent (Linux-Lab-Hook
`MQVPN_WG_LISTEN/_KEY/_PEERS`). Build: build.sh baut `wg/` wenn cargo da (`-DMQVPN_WG_LIB`), build_android.sh mit
`-Zbuild-std` → `prebuilt/<abi>/libmqvpn_wg.a`, `-DMQVPN_WG=ON`; ohne Rust: Gateway ausgebaut (Start schlägt fehl).
App: Einstellungen → Hotspot devices → „WireGuard for hotspot devices“ (`WgGatewayScreen`: Schalter, Port 51820,
Geräte anlegen → QR/Text/Teilen, Status je Gerät aus `MyVpnService.wgStatus`); Felder `MqvpnConfig.wgPort/wgPrivateKey/
wgPeers` zählen wie SOCKS als PROXY-Änderung (kein Reconnect); Start/Stop mit `startSocks/stopSocks`, Socket
0.0.0.0:Port per `Os.socket` + `protect()`. Endpoint im QR = aktuelle Hotspot-Adresse des Handys (ändert sie sich,
Endpoint in der WireGuard-App anpassen). sansio-Lint meckert schon seit exp10 (SOCKS-Lane) über fd-APIs.

exp21: **HTTP-Proxy + SOCKS-UDP in C.** Der Proxy-Port spricht SOCKS5 *und* HTTP (erstes Byte ≠ 0x05 →
`HttpProxySession`: Basic-Auth mit denselben Zugangsdaten, `CONNECT` → C-Lane mit Flag `MQVPN_STREAM_HTTP_REPLY`
(„200 Connection established“ bzw. 403/502 aus dem Kern), Fallback in Kotlin; `GET http://…` → Origin-Form,
`Connection: close`). SOCKS UDP ASSOCIATE: `UdpRelay` gibt den gebundenen UDP-Socket per `NativeUdp` →
`MqvpnVpnService.attachUdpAssoc` → `mqvpn_client_udp_assoc_attach` an `src/bind/socks_udp.c` (nur IPv4-Ziele, eigener Port
65000+Slot je Assoziation, Antworten per `wg_gateway_takes()`-Haken vor `tun_output`), sonst Kotlin wie bisher.
WireGuard-NAT dafür auf 61000–64999 verkleinert. Labor (`lab/socks_lane_probe.c` kann jetzt HTTP CONNECT + UDP ASSOCIATE,
`lab/socks_udp_client.py`): UDP-Echo 57,6 Mbit/s ohne Verlust, HTTP CONNECT ~97 Mbit/s auf 80+50.
Browser schicken über Proxys kein UDP (QUIC aus) – SOCKS-UDP nützt nur Programmen, die es selbst können. Die Tablet-App „mqvpn Proxy“ (`android/tabproxy/`, tun2proxy) ist seit 22.12.2026 entfernt: das Tablet nutzt das WireGuard-Gateway (exp20). Letzter Stand: Commit `ee0000b7`.

exp22: **IPv6 als Transport pro Leitung + SOCKS-UDP mit IPv6-Zielen.** Kern: `mqvpn_client_set_path_peer(handle, addr)`
(eigene Server-Adresse je Pfad; xquic sieht weiter die Verbindungsadresse – beim Empfang wird der Absender durch
`c->server_addr` ersetzt; nach 6 s ohne ACTIVE Rückfall auf die Verbindungsadresse, bei IPv6-Socket als ::ffff:v4;
`path_peer[]` je Slot im Client-Struct, nicht in `path_entry_t`). Labor ohne IPv6 (Sandbox-Kernel `ipv6.disable=1`):
Mechanik mit zweiter v4-Adresse geprüft (Lab-Hook `MQVPN_PATH_PEER_<iface>=ip:port`; eigene Adresse → „works“, 119 Mbit/s
gebündelt; tote Adresse → nach 6 s Rückfall, 118 Mbit/s). Server: `Listen = [::]:8443` → dual-stack (`IPV6_V6ONLY` 0;
IPv4-Clients als ::ffff:…, Dashboard entpackt das schon), konkrete v6-Adresse bleibt v6-only. Android: Schalter
„Prefer IPv6 to the server“ (Network ▸, `ipv6Transport`, Standard aus): `PathBinder.bindAndDetachUdpPreferV6` nimmt pro
Netz die echte AAAA (`nativeIpv6`: keine 64:ff9b::/96, kein eingebettetes A-Record = DNS64), Dual-Stack-Socket,
`PathManager` setzt die Pfad-Adresse vor `connect`. SOCKS-UDP: ATYP 4 ↔ IPv6/UDP (Pseudo-Header-Prüfsumme),
`tests/test_socks_udp.c`. Feld offen: Server-Antworten kommen von der Quelladresse, die der Kernel wählt (kein
`IPV6_PKTINFO`) – mit nur einer stabilen v6-Adresse im CT ist das die AAAA.

exp23: WireGuard-Gerätekonfig mit `Address = …/32, fd66:66::x/128`, `AllowedIPs = 0.0.0.0/0, ::/0`, nur IPv4-DNS:
Android-Tethering kann Hotspot-Geräten IPv6 geben → deren IPv6 lief sonst am Tunnel vorbei. Mit nur einer ULA nutzt
Android kein IPv6 (keine AAAA), was doch kommt, landet im WireGuard und das Gateway verwirft es. Echtes IPv6 fürs
Tablet ginge nur per NAT66 auf die globale Tunnel-v6 des Handys (Android braucht eine globale Adresse) – offen.

exp24: **IPv6 fürs Tablet über WireGuard.** NAT aus `wg_gateway.c` herausgelöst nach `src/bind/nat_gw.c` (reiner
Paketcode, IPv4 + IPv6: TCP/UDP/ICMP(v6)-Echo, ICMP-Fehler inkl. Packet Too Big zurückübersetzt, Gateway beantwortet Ping
auf .1 bzw. ::1); Unit-Test `tests/test_nat_gw.c` (Prüfsummen inkl. Pseudo-Header) – geht ohne Kernel-IPv6. Gerät i bekommt
`2001:db8:66:66::(2+i)/128` (global aussehend, damit Android IPv6 nutzt; Doku-Präfix wie im Projekt-Beispiel `Subnet6`),
NAT auf die Tunnel-IPv6 des Handys; Konfig wieder mit v6-DNS. WireGuard-Labor (IPv4) danach unverändert 121/119 Mbit/s.

Offen (exp22, Labor `MQVPN_PATH_PEER_cb=<tote Adresse>`): in den ~6 s bis zum Rückfall bricht der Durchsatz der ganzen Verbindung ein (19–32 statt ~66 Mbit/s), schon vor 0.22 – Pfad im Wartezustand sollte keine Last bekommen.

**1.0.0 (22.12.2026, vorher „expNN“):** eigene Version `shiroVersion` in `android/app/build.gradle.kts` (eine Zeile: Release-Tag,
versionName, versionCode 1.2.3 → 10203; alte exp-Builds höchstens 5237). Patch = Fehler, Minor = Neues. „expNN“ in dieser Datei = ältere
Builds. App-ID bleibt `org.mqvpn.app.exp` (sonst wären Einstellungen weg). Linux-GUI `version_key` kennt beide Formate; GUIs bis exp37
erkennen Tags ohne „-exp“ nicht → einmal von Hand aktualisieren.
Einstellungen: Hauptseite nur Server, Protection, Aufteilung + „More“ (`NavRow`); Rest in `SettingsPages.kt` (Routen `hotspot`, `wifiLogin`,
`network`, `advanced`) und `BackupScreen` (`backup`, aus dem Setup `restore`); `SettingsPage` in AppShell hängt die ApplyBar an jede
Unterseite (sonst griff „Apply automatically“ erst nach dem Zurückgehen). „ACKs on fastest path“ entfernt (`ackOnFastestPath` wirkungslos),
Bluetooth-Schalter nur noch unter Paths. **Neue Einstellung = Feld + Key in `SettingsRepository`**, dann ist sie automatisch im Backup
(`BackupFileTest.everySettingReachesTheOtherPhone` prüft per Reflection jedes Feld).
Backup: `backup/BackupFile.kt` (PBKDF2-SHA256 600k + AES-256-GCM, Kopf authentifiziert), `BackupViewModel`; Inhalt = alle DataStore-Schlüssel,
WLAN-Login (`WifiLoginPrefs`, `PortalRecipes`), Sitzungen; Import mit Vorschau, Sitzungen/Rezepte werden ergänzt, Rest ersetzt.
Home: der große Knopf bricht auch bei Connecting/Reconnecting ab (war gesperrt, ging nur über die Benachrichtigung).

**1.1.0:** Seitenwechsel ohne Animation (NavHost-Standard war 700 ms Überblendung). Server-Name wird in `PathManager` auf dem Netz
des Pfads aufgelöst (`PathBinder.resolve`, IPv4 bevorzugt, IO-Thread) und als IP an `setServerAddr` gegeben (vorher `getaddrinfo` auf dem
Standardnetz im Engine-Thread); `MqvpnManager.serverLookup` → Home zeigt Name + IP beim Verbinden und unten, bzw. „Can't find …“.
**1.1.1:** Anzeige zeigt die Adresse, zu der jede Leitung gerade wirklich sendet (`mqvpn_client_get_path_peer` → `PathInfo.serverIp`; Home +
je Leitung unter Paths „IPv6 to …“; nach dem 6-s-Rückfall IPv4). Androids Zurück-Vorschau (predictive back, verkleinertes Fenster) ist per
`enableOnBackInvokedCallback="false"` aus; Zurück führt von jedem Reiter erst auf Home.
**1.1.2:** Rückfall IPv6 → IPv4 (`tick_path_peer`) lief nur bei stehender Verbindung → erster Aufbau hing ewig an einer toten IPv6-Adresse.
Jetzt in jedem Zustand, 2 s nach dem ersten gesendeten Paket (vor xquics Wiederholung bei 2,25 s, Handshake-Wächter 5 s), sofort bei
Sendefehler; „funktioniert“ = irgendein Paket empfangen; bei Reconnect/Pfad-Neuanlage wird die eigene Adresse neu geprüft, ein Rückfall
bleibt bis zum neuen Netz. Labor `lab/peer_fallback_test.sh`: tote Adresse nie → 2,3 s (die „6 s“ weiter oben sind damit überholt).

**1.2.1:** Server ohne Verbindung wachte seit jeher ~920×/s auf (~0,5 % eines Kerns): xquic stellt ohne Verbindung keinen Timer,
`next_wake_us` blieb 0 → 1 ms. Jetzt 1 s (`SVR_IDLE_WAKE_US`), Client ohne `conn` ebenso (Wartezeit bis zum Reconnect). Mit Client
0,5×/s, unter Last ~7,8 ms CPU/MB runter, ~14 hoch – von exp27 bis 1.2.0 unverändert. Messen: `/proc/PID/schedstat`. Upstream hat den Fehler auch.

**1.3.0 (WLAN-Login, Feldprotokoll REWE = conn4.com):** Seite erkannt, Login ging, aber das WLAN kam nicht in den Tunnel: Android prüft nach einem
Login erst Minuten später neu, und unser Anstoß kam nur aus dem noch offenen Login-Fenster (Androids Login-Meldung antippen half sofort).
Jetzt achtet der Hauptprozess selbst darauf (`WifiLoginWatcher.watchLogin`, alle 5 s, nach 3 min alle 30 s, höchstens 30 min;
`CaptiveProbe.surelyOpen` = kein Portal + mindestens 2 Prüfseiten durch) → `recheck`, nach 8 s noch einmal, nach weiteren 12 s
`NetworkMonitor.admit` (Pfad ohne VALIDATED). `loggedIn` zählt nur für Netze in `waiting`. Klick wurde nicht gelernt (Skript-Seite ohne
echte Knöpfe): gemeinsame `portal_dom.js` (Schattenbereiche, eigene Frames, `<div>` mit Hand-Cursor) vor record/replay/accept; accept drückt
auf derselben Seite weiter (max. 6). Protokoll nennt je Seite Knöpfe/Kästchen/Felder/fremde Frames. `rewe-wlan.conn4.com` ab Werk erlaubt.
Bei fremden Frames (`foreign frames [...]` im Protokoll) kommt das Skript nicht hinein → dann androidx.webkit `addDocumentStartJavaScript`.

**1.4.0:** Abgelaufener WLAN-Login: `WifiStall` (rein, Test `WifiStallTest`) erkennt am Pfad, dass über WLAN 8 s nichts kommt (nicht nutzbar oder
gesendet ohne Antwort), `MyVpnService.watchWifi` → `WifiLoginWatcher.stalled` prüft höchstens 1×/min: Portal → Login beginnt neu; offen, aber
Pfad CLOSED → `renewNetwork` (höchstens alle 5 min, kostet eine Pfad-ID). Auch bei Connecting/Reconnecting. `watchLogin` endet nicht mehr
(nach 30 min alle 2 min). Paths zeigt beim WLAN den Grund (`WifiReason`: Login, Android prüft, kein Internet, Server antwortet nicht) und
„Open login page“. UDP-443-Ausweichport (Router-Weiterleitung neben Caddy) hat der Nutzer abgelehnt.

**1.5.0:** WLAN kommt in den Tunnel, sobald die **eigene** Prüfung es offen sieht (`surelyOpen` → `WifiLoginWatcher.use` → `admit`), ohne auf
Androids VALIDATED zu warten – nach dem Login sofort (vorher bis 20 s), und auch bei WLANs ganz ohne Login. Eigene Prüfung 1/4/12/30 s nach dem
Verbinden, danach jede Minute (10×), solange niemand es für offen hält; `watchLogin` anfangs alle 2 s. `used` merkt sich solche Netze, nach einem
Neustart des Tunnels (neuer `NetworkMonitor`) meldet `useAgain` sie erneut. Android wird trotzdem um eine neue Prüfung gebeten.

**1.5.1 (Code-Prüfung mit mehreren Agenten, 24.12.2026):** PathHealth „stalled“ zählt jetzt Pakete statt Datenbytes (xquic zählt in `path_recv_bytes` nur
STREAM/DATAGRAM, keine ACKs: eine Leitung, die nur hochlädt, wurde geparkt; Labor Upload neben 5 Mbit/s Download 33 → 55 Mbit/s). IdleSleep: Wecken,
während das Schließen noch läuft (3 × PTO), ließ den 24-h-Hold liegen → `park_hold_us` wird dann 1 (beides `lab/line_fix_test.sh upload|wake`).
WireGuard-Gateway: Wecker unter 1 ms wurde zu 1 s. App: `lastConfig` nur noch in `onStartCommand` (Reconnect stellte alte Proxy-/WG-Einstellungen wieder her),
Gateway überlebt einen Reconnect (`wgRunning`); Neustart mit gleichem Server/Schlüssel verbindet endlos neu statt nach 5 s aufzugeben (`resumed`), erster
Aufbau hat einen Versuch je Leitung (`pathCount`). WLAN-Login: nur System-Apps gelten als Login-App, Fenster zeigt den Host, `ACTION_GAVE_UP`.
Linux-GUI 0.7.0: `guard.rs` (eigene Sperre `MQVPN-GUI-KS` von Apply bis Stop, mqvpns Kette liegt davor), `single.rs` (eine Instanz, Socket in
`XDG_RUNTIME_DIR`; Update-Neustart mit `--replace`), Test `lab/gui_supervisor_test.py`. GUI hier bauen/testen:
`CARGO_TARGET_DIR` auf ein vorhandenes target-Verzeichnis legen (Platte knapp).

**1.5.2 (Zug-WLAN, WIFIonICE):** WLAN kam nicht in den Tunnel („contacting“, dann Mobilfunk), auch WireGuard und HTTPS zum Heimserver gingen darüber nicht. Ursache (Feld bestätigt):
**geoip-shell** zu Hause sperrte die IP des Zuges; `geoip-shell configure -t "<Netz>"` gibt sie frei (ersetzt die alte Liste). Also bei „geht nur über Mobilfunk“ zuerst HTTPS zum
Heimserver über dasselbe WLAN testen: geht das auch nicht, liegt es an der Firewall, nicht an Port/UDP/MTU. Ob 8443 im Zug offen ist, wurde nach der Freigabe nicht geprüft; seitdem im Router
zusätzlich UDP 443 außen → CT 112:8443, TCP 443 bleibt bei Caddy. UDP 443 im WLAN prüfen: cloudflare.com/cdn-cgi/trace zeigt `http=http/3`.
Nebenbei behoben: „Error code -1“ bei MTU 1280 = IPv6 im Tunnel braucht innen 1280. `mqvpn_config_set_ipv6_optional` (JNI setzt es immer, sonst aus) lässt IPv6 dann weg statt abzubrechen;
Android sperrt IPv6 selbst, wenn der Tunnel keins hat. Neue MTU-Wahl 1340 (innen 1235, QUIC mit 1200 passt noch; 1280: innen 1175, QUIC im Tunnel fällt auf TCP). Labor, Leitung A verwirft
Pakete > 1340 B: MTU Automatic A 0, A+B 18 Mbit/s; 1340 und 1280 A 43, A+B 74.

Akku beim WireGuard-Gateway (ebenfalls 1.5.2): neue Tablet-Konfigurationen ohne `PersistentKeepalive` (kein NAT zwischen Tablet und Handy; alte Konfigurationen: Feld in der
WireGuard-App leeren). Das Gateway weckte das Handy jede Sekunde, auch ohne Tablet → Timer laufen nur noch bis 20 s nach dem letzten Paket, dann einmal nach 10 min (Schlüssel löschen),
sonst gar nicht (`wg_gw_next_tick`); vor dem ersten Paket nach einer Pause holt `catch_up` den Timerlauf nach (boringtun kennt die Uhrzeit nur daher). Test: `tests/test_wg_gateway.c`.

Hotspot-Proxy (ebenfalls 1.5.2): `cli_sock_pump_up` hörte nach 16 Runden mit vollem Puffer auf → Upload hing für immer (Labor `lab/socks_lane_test.py`, 24 × 24 MB: vorher 0, jetzt
24 fertig); Grenze jetzt nur vor `recv`. `SocksServer`: 15 s für Login + Anfrage, höchstens 256 Verbindungen, `stop()` beendet auch angenommene Sockets. Ziel wird einmal aufgelöst
(`Socks5Session.resolveTarget`), Loopback/0.0.0.0 abgelehnt (SOCKS 2, HTTP 403), private Netze erlaubt. Ende bei langsamem Leser (`cli_sock_on_stream_gone`) nur vorsorglich, im Labor
nie aufgetreten. Kotlin-Proxy ohne SDK testen: kotlin-compiler-embeddable + `org.robolectric:android-all` von `maven-central.storage-download.googleapis.com/maven2`.
**1.5.3 (Sicherheitsprüfung):** Tunnel ohne IPv6 mit TUN-MTU < 1280 (Wahl 1340/1280) + Kill-Switch oder IPv6-DNS ließ IPv6 am VPN vorbei: Linux hat auf so einem Interface kein IPv6,
die `::/0`-Route scheitert, hebt aber Androids eigene Sperre auf. Jetzt dort weder Route noch IPv6-DNS (`MyVpnService.blocksIpv6`/`dnsServers`). Auf einem Gerät mit IPv6-WLAN noch nicht geprüft.

**1.6.0:** mqvpn Connect zeigt die Leitungen des Handys (Tempo, Anteil, Laufzeit). Das Gateway beantwortet UDP `mqs1` an 10.66.66.1:61821 mit Text (`wg_stats` in mqvpn_client.c,
`NAT_STATS`/`nat_gw_stats_reply`); neue Felder nur ans Zeilenende.
Dazu je Leitungsart die Sitzungssumme (`session wifi …`), auch von Leitungen, deren Platz schon neu vergeben ist (`c->gone`, `line_total_add`). Das Tablet fragt alle 2 s, nur solange die Statistik offen ist; ohne Antwort (altes mqvpn) fehlt der Abschnitt.

**1.7.0 (App poliert):** Ausgeliefert wird `assembleFork` statt des Debug-Builds (APK 26,9 → 5,5 MB; Compose unoptimiert und Paketschleife mit -O0 sind weg), Tablet-App `assembleRelease`.
R8 mit `-dontobfuscate`; neue JNI-/WebView-Aufrufe per Namen brauchen eine Keep-Regel. Zähler für die Anzeige über `StateFlow.calm` (1×/s statt 10×/s), Diagramm-Takt steht, wenn die App nicht sichtbar ist
(`setVisible`), Benachrichtigung nur bei geändertem Text. WireGuard-Geräte haben feste Plätze (`wgSlots`; Entfernen verschob vorher die Adressen der folgenden Geräte), `GatewayState` gegen Stopp-während-Start.
Always-on-VPN startet jetzt mit den gespeicherten Einstellungen. Statistik: `SessionRecorder.live` (Sitzungssummen über Reconnects), `InterruptionLog` (Tunnel oder Leitung weg, seit wann, wie lange), Ausfall rot im Diagramm,
„Technical details“ je Leitung (JNI `getPathDetails`). Hotspot einschalten darf nur eine System-App (`TETHER_PRIVILEGED`) → Knopf öffnet die Android-Seite. Farben: WLAN blau, Mobilfunk orange, überall; Text in `okText`/`warnText`/`errText`.
mqvpn Connect: ab 840 dp Breite zweispaltig, Farben und Schrift wie die Handy-App, Anteil als Balken.
Sandbox: `dl.google.com` ist freigegeben, SDK + Gradle laufen; Maven Central über den Google-Spiegel (Init-Skript, das die URL von `mavenCentral()` ersetzt). Bildschirme rendern: Robolectric + compose ui-test, `GraphicsMode.NATIVE`.

Offen, geringe Wirkung: `cli_send_ptb` erreicht WireGuard-Geräte nicht (nur MTU-Wahl 1280 ohne IPv6).

**Wartet auf Upstream** („neues Release“ → prüfen; unser #677 ist seit 30.12.2026 drin): #676 (redundante Kopien im
Download → Anruf-/DNS-Kopien in Empfangsrichtung darauf aufbauen), #650 (Zeitfenster für DATAGRAM-Rückstau, würde den DATAGRAM-Teil von AdaptiveBacklog ersetzen), #675.

Offene Ideen: Keep-alive-Intervall an NAT-Zeitlimits anpassen (Mobilfunk-only im Standby pingt weiter alle 15 s;
braucht Wissen über NAT-Rebinding am Server), Kopien auch in Downlink-Richtung (Server-Änderung); nativen TUN-Pfad als
Upstream-PR vorschlagen (ohne ACK-Schalter, ohne `.exp`-App-ID); Langzeit-Test
(Akku, Netzwechsel, Standby).

## Bauen

Android (ohne Android Studio): JDK 17, SDK `platforms;android-37.0`,
`ndk;30.0.16248370`, `cmake;3.22.1`, Gradle-Wrapper aus dem Repo.

```
git submodule update --init --recursive
bash scripts/build_android.sh --abi arm64-v8a --ndk $ANDROID_HOME/ndk/30.0.16248370
cd android && ./gradlew :app:testDebugUnitTest :sdk-runtime:testDebugUnitTest :app:assembleFork
```

- Build-Typ `fork` (seit 1.7.0, wird ausgeliefert: optimiert, R8 ohne Umbenennen) und Debug-Build = **`org.mqvpn.app.exp`** („mqvpn-shiro“), installiert sich neben der
  F-Droid-App. Seit exp26 zeigt die Fußzeile der Einstellungen die App-Version mit exp-Stand (`versionName` über PackageManager, Kern-Version nur wenn abweichend). Vor jedem Release `shiroVersion` in
  `android/app/build.gradle.kts` hochzählen (zuletzt `1.7.2`).
- **Releases über GitHub** (`.github/workflows/private-release.yml`): nur manuell (Actions → Private release → Run workflow, Branch + Auswahl `all`/`linux`/`android`; Teilbau lädt in das bestehende Release derselben Version hoch, SHA256SUMS wird zusammengeführt); Tag = `shiroVersion` und wird beim Release angelegt → baut exp-APK + gekürztes Linux-Binary (`mqvpn-linux-x86_64`, Server und Client in einem, ubuntu-24.04/glibc 2.39) + `mqvpn-shiro-desktop-linux-x86_64.tar.gz` (linux-gui mit eingebautem Client – `linux-gui/build.rs` + `MQVPN_EMBED_BIN`, `src/embedded.rs`: leeres Pfad-Feld = eingebaut, Root-Helfer schreibt nach `/var/lib/mqvpn-gui/mqvpn` (0700) –, dazu Client fürs Terminal + `install.sh`) und legt ein normales Release an (Tag ohne „v“, z. B. `1.0.0`, gleich der versionName, damit Obtainium Tag und installierte Version vergleichen kann; „v*“ würde upstreams release.yml anstoßen). Obtainium: GitHub-Quelle + bei öffentlichem Repo kein Token nötig. APK wird mit dem **eigenen Fork-Schlüssel** signiert (seit 14.12.2026): Secrets `DEBUG_KEYSTORE_B64` (base64 des mit `keytool -genkeypair` erzeugten Keystores, Name historisch) + `KEYSTORE_PASSWORD` (Key-Passwort = Store-Passwort, PKCS12); signiert wird seit 1.5.1 im eigenen Job `sign` (nur dort liegen die Schlüssel, dort läuft kein Build-Code; `apksigner` ersetzt die Debug-Signatur und prüft das Zertifikat; Desktop: `openssl`), die GUI bekommt nur den öffentlichen Schlüssel aus Job `update-key`. Lokale Sandbox-Builds sind weiter mit dem Android-Debug-Key signiert → installieren sich **nicht** über die Release-APK; APKs für den Nutzer daher nur noch über den Workflow. Die Secrets setzt der Nutzer selbst.
- Linux/Tests: `./build.sh`, dann `cd build && ctest`. Eigene xquic-Änderungen liegen als
  Patch in `patches/xquic/` (Submodul bleibt auf mp0rta/xquic); build.sh/build_android.sh
  wenden sie an. Nach Patch-Änderung `rm third_party/xquic/build/libxquic.so*` (lds).
- Server-Build für CT 112: `build/mqvpn` (glibc 2.39, läuft auf Debian 13) + `homelab/mqvpn-server-update.sh`;
  `mqvpn --version` und die erste Log-Zeile zeigen Release + Commit (`1.7.4+shiro (upstream …, build …)`; bis 1.7.3 nur die Upstream-Nummer).
- Achtung: `third_party/xquic/include/xquic/xqc_configure.h` wird von **beiden** Builds
  im Quellbaum erzeugt (Linux mit `XQC_ENABLE_UNLIMITED`, Android ohne). Nach einem
  Linux-Build für Android `rm -rf build-android/arm64-v8a/xquic` und `build_android.sh`
  neu laufen lassen, sonst „undefined symbol: xqc_unlimited_cc_cb“.
- Linux-GUI: `cd linux-gui && cargo build --release` (erster Build ~15 min mit 2 Kernen; Systempakete siehe README). GUI-Test in der Sandbox: `Xvfb :99` + `mesa-vulkan-drivers`, Screenshot per `xwd | convert`, Klicks per `xdotool`; GUI im netns `lc` des Labors starten.
  Tray-Test ohne Desktop: `dbus-daemon --session --fork --print-address`, eigener StatusNotifierWatcher + Abfragen per `dbus-next` (Python). GPUI beendet auf Linux sonst beim letzten Fenster → `QuitMode::Explicit` ist gesetzt.

Eigenheiten der Cloud-Sandbox (claude.ai):
- Maven Central antwortet über die geteilte Egress-IP sporadisch 404/429 →
  `lab/buildtools/` (Retry-Spiegel + `-I mirror.init.gradle`, ggf. `--refresh-dependencies`).
- Robolectric-Jars (sdk-core/sdk-network-Tests) liefert Central dort oft gar nicht
  (429 „per-IP download limit“) – diese Tests lokal laufen lassen.
- Kein `netem`, kein IPv6, kein Kernel-WireGuard → `lab/` nutzt UDP-Relay und
  boringtun (boringtun braucht dort einen Patch: IPv6-Socket optional machen).
- `pkill -f` mit einem Muster, das in der eigenen Kommandozeile vorkommt, beendet
  die eigene Shell – Muster mit `[x]`-Trick schreiben.
