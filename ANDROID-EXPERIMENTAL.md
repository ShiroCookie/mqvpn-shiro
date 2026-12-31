# mqvpn Android – experimental build (fork)

This branch adds to the upstream Android app:

| Change | Where | Status |
|---|---|---|
| **Native packet path** (now upstream): since upstream #634 the native reactor (`src/platform/mobile/`) always reads the TUN; our switch for the same is gone. The engine loop keeps dropping its 1 ms floor for due timers (with a guard) | `src/platform/mobile/reactor.c`, `MqvpnPoller.kt` | Always on. Field test of our version: bonding over 100 Mbit/s on a 100 Mbit/s DSL + cellular, where the Kotlin path stayed well below |
| **ACKs on fastest path** (switch removed from the app in 1.0.0, slower in every test): `mqvpn_config_set_ack_any_path` → xquic `mp_ack_on_any_path` | `src/mqvpn_conn_settings.c`, INI `[Multipath] AckAnyPath` | Switch, off by default. Lab and field: **not** better (lab bonding 81–82 → 65–76 Mbit/s) |
| **Session history**: every finished session with duration, data, peak/average, latency, loss, reconnects, settings, end reason; survives a killed process (checkpoint every 30 s) | `android/app/.../history/` | On |
| **Interruptions and technical details**: when the tunnel or a line went away and for how long, outages marked in the charts; latency, loss, send window and packets per line | `Interruptions.kt`, `StatsScreen.kt` | On |
| **Wi-Fi / cellular statistics**: live split of the running connection, split bar and per-link down/up/active time per session, usage card for today / 7 / 30 days incl. cellular data | `UsageSummary.kt`, `UsageCards.kt` | On |
| **Measurement recording**: one minute of speed, delay, window and loss per connection plus CPU load, clock and heat of the phone, as text to share; no server, addresses, network names or keys in it | `Measurement.kt`, `MeasurementCard.kt` | On request |
| **Keep speed despite packet loss**: BBR2 slows down only from 10 % loss on, not on every lost packet; the app sets it for uploads and asks the server (1.7.2 or newer, `AllowClientScheduler = true`) to do the same for downloads | `patches/xquic/0002`, `svr_apply_client_cc`, `DemoSettings.lossTolerant` | On |
| **Less CPU for bonded downloads**: data that arrives out of order over two lines is sorted in from the last filled hole instead of from the end of the list; matters most when the lines differ a lot in delay | `patches/xquic/0005` |
| **Less CPU for bonded sending**: an acknowledgement is checked against the packets of its own line only; the sending side needs it (download: server, upload: app) | `patches/xquic/0006` |
| **Fewer writes to the tunnel**: TCP packets of a download that follow each other are handed to Android as one | `src/platform/mobile/reactor.c` |
| **No slowdown while an app reads slowly**: the TCP stack remembers the end of its send queues instead of searching it for every packet | `patches/lwip` |
| **Server figures**: a measurement also records what the server sees of this connection (speed, delay, send window, loss, copies per line; its version, speed control and CPU load), and Statistics → Technical details shows them live. Asked for once a second and only while one of the two runs; numbers of the own connection only. Server and app need 1.7.4 | `src/server_stats.c` (a private capsule on the tunnel stream), `MqvpnManager.serverStats`, `ServerRates.kt` |
| **Speed test to the own server**: Statistics → Quick test (all lines, 5 s each way) or Full test (10 s each way, together and then each line alone). The server makes and discards the data itself, inside the tunnel and only for logged-in devices; the recording runs along and goes into the same text. Uses 1 to 3 GB on fast lines. Needs TCP boost and 1.7.9 on both sides | `TCP_SPEEDTEST_*` in `src/hybrid/tcp_egress.[ch]`, `mqvpn_client_hold_path`, `SpeedTest.kt`, `Measurement.kt`; `lab/speedtest.py` from any computer in the tunnel | On request |
| **BBR3 speed control**: BBR3 instead of BBR2, with the same loss tolerance, in both directions; the server (1.7.3 or newer, `AllowClientScheduler = true`) takes it over for downloads, an older one stays on its own | `patches/xquic/0003`, `svr_apply_client_cc`, `DemoSettings.bbr3` | Off |

The `fork` build (optimized, what the releases ship) and the debug build install as **`org.mqvpn.app.exp`** ("mqvpn-shiro") next to the
F-Droid app.

## Build (no Android Studio)

```
git submodule update --init --recursive
bash scripts/build_android.sh --abi arm64-v8a --ndk $ANDROID_HOME/ndk/28.2.13676358
cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug
# -> android/app/build/outputs/apk/debug/app-debug.apk; what is released: :app:assembleFork
```

Needs JDK 17, Android SDK platform 37.0, NDK 28.2.13676358, CMake 3.22.1.

## Lab notes (Linux client, latency emulated per path)

Wi-Fi 80 Mbit/s / 25 ms, cellular 12 Mbit/s / ~60 ms with jitter and 1 % loss,
one CUBIC download from a host in a private range:

| Setup | Mbit/s |
|---|---|
| WireGuard, Wi-Fi only | 72 |
| mqvpn, Wi-Fi only | 71 |
| mqvpn bonding, TCP boost off | 1.3 |
| mqvpn bonding, TCP boost on, no `EgressAllow` | no connection |
| mqvpn bonding, TCP boost on, `EgressAllow` set | 80.5 |

With TCP boost, the server needs `[Hybrid] EgressAllow = <LAN>` to reach
private addresses (e.g. a home NAS).
