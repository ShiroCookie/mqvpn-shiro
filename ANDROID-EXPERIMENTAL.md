# mqvpn Android – experimental build (fork)

This branch adds to the upstream Android app:

| Change | Where | Status |
|---|---|---|
| **Native packet path**: the TUN is read in the native reactor, in the same `poll()` as the path sockets, up to 128 packets per wakeup, backpressure via `MQVPN_ERR_AGAIN`; the engine loop drops its 1 ms floor for due timers (with a guard) | `src/platform/android/reactor.c`, `Session.kt`, `MqvpnPoller.kt` | Switch, off by default. Field test: bonding over 100 Mbit/s on a 100 Mbit/s DSL + cellular, where the Kotlin path stayed well below |
| **ACKs on fastest path**: `mqvpn_config_set_ack_any_path` → xquic `mp_ack_on_any_path` | `src/mqvpn_conn_settings.c`, INI `[Multipath] AckAnyPath` | Switch, off by default. Lab and field: **not** better (lab bonding 81–82 → 65–76 Mbit/s) |
| **Session history**: every finished session with duration, data, peak/average, latency, loss, reconnects, settings, end reason; survives a killed process (checkpoint every 30 s) | `android/app/.../history/` | On |
| **Wi-Fi / cellular statistics**: live split of the running connection, split bar and per-link down/up/active time per session, usage card for today / 7 / 30 days incl. cellular data | `UsageSummary.kt`, `UsageCards.kt` | On |

The debug build installs as **`org.mqvpn.app.exp`** ("mqvpn-shiro") next to the
F-Droid app.

## Build (no Android Studio)

```
git submodule update --init --recursive
bash scripts/build_android.sh --abi arm64-v8a --ndk $ANDROID_HOME/ndk/28.2.13676358
cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug
# -> android/app/build/outputs/apk/debug/app-debug.apk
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
