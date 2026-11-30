# 5G Proxy Pro – VPN-Modus (Patches)

Eigenständiges Projekt: https://github.com/tokyoxpa3/5G-Proxy-Pro (MIT).
Die Patches fügen einen **VPN-Modus** hinzu, damit Geräte am Hotspot (z. B. ein
Tablet ohne Mobilfunk mit FreeProxy/Tun2Socks) über den mqvpn-Tunnel des Handys
surfen:

1. `0001` – Schalter „Route through the active VPN“: Ausgang = Standardnetz nur
   solange es eine VPN ist (kein Leak), Listener nie auf Upstream-Interfaces
   (Hotel-WLAN), eigene App-ID `com.tokyoxpa3.androidproxy.vpn`.
2. `0002` – Fix: Android 15+ meldet den Hotspot als lokales Netz
   (`NET_CAPABILITY_LOCAL_NETWORK`) → wurde fälschlich ausgeschlossen.
3. `0003` – versionName `1.8.0-vpn2`.

Status: 0001 auf dem Handy gebaut und gestartet; der Hotspot-Fix (0002) ist auf dem Gerät noch nicht bestätigt.

```
git clone https://github.com/tokyoxpa3/5G-Proxy-Pro.git && cd 5G-Proxy-Pro
git am ../extras/5g-proxy-pro/000*.patch
./gradlew assembleDebug        # JDK 17, compileSdk 34, NDK 26.3.11579264, CMake 3.22.1
```

Basis der Patches: Upstream-Commit `cff797e`.
