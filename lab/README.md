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
