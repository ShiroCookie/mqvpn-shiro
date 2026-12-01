# mqvpn Proxy – Tablet-App

Leitet **das ganze Gerät** (alle Apps, TCP und UDP, DNS) über den SOCKS5-Proxy der
mqvpn-Handy-App – und damit durch den gebündelten Tunnel. Gedacht für ein Tablet
ohne Mobilfunk am Hotspot des Handys.

- Kern in **Rust**: [tun2proxy](https://crates.io/crates/tun2proxy) 0.8.7 hinter einer
  kleinen JNI-Schicht (`rust/src/lib.rs`: `run`, `stop`, `traffic`, `log`).
- Android-Seite: ein `VpnService` (0.0.0.0/0 + ::/0, eigene App ausgenommen, damit die
  Verbindung zum Handy direkt über WLAN geht; Hotspot-Netz bleibt lokal ab Android 13)
  und ein einziger Bildschirm (Kotlin, ohne AndroidX).
- **Proxy-Adresse leer = automatisch**: das IPv4-Gateway des WLANs, also das Handy.
  Wechselt das Hotspot-Netz, findet die App es beim nächsten Einschalten selbst.
- DNS: `over-tcp` an den eingestellten Server (Standard 1.1.1.1), also durch den Proxy.
- App-ID `org.mqvpn.tabproxy`, nur arm64-v8a.

## Bauen

```
android/tabproxy/rust/build.sh            # libtabproxy.so → src/main/jniLibs/arm64-v8a
cd android && ./gradlew :tabproxy:testDebugUnitTest :tabproxy:assembleDebug
```

`build.sh` nimmt das rustup-Ziel `aarch64-linux-android`, wenn installiert, sonst
`-Zbuild-std` (braucht `rust-src`; in der Cloud-Sandbox ist static.rust-lang.org
gesperrt → `library/` aus dem rust-lang/rust-Tag der rustc-Version nach
`$(rustc --print sysroot)/lib/rustlib/src/rust/` kopieren).

## Getestet (Labor, 01.12.2026)

tun2proxy 0.8.7 (x86-Build, gleiche Version) im netns `lc` vor `lab/socks_lane_probe`
(SOCKS5 → Socket-Stream-Lane, 80 + 12 Mbit/s): Download 85,6, Upload 83,6 Mbit/s,
SHA-256 gleich. Bekannt: ein reiner TCP-Halbschluss (Client schickt FIN und wartet
weiter auf Antwort) kommt über tun2proxy nicht an – bei HTTP/TLS egal.
Auf echter Hardware (Tablet) noch ungetestet.
