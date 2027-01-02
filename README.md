# mqvpn-shiro

**Unofficial personal fork of [mqvpn](https://github.com/mqvpn/mqvpn)**, the multipath QUIC VPN
that bonds Wi-Fi and mobile data. This is not the official project and not affiliated with
its authors. For the real thing, releases and support, go to
[github.com/mqvpn/mqvpn](https://github.com/mqvpn/mqvpn) – the original README is kept as
[README.upstream.md](README.upstream.md).

This fork tracks upstream releases and adds changes for one use case: a phone on the road
(hotel Wi-Fi + 5G) bonded to a small home server, plus a tablet on the phone's hotspot.
Everything here is experimental, comes without support, and may change or break at any time.

## What is different

| Area | Change |
|---|---|
| Android throughput | Native TUN path (packets stay in C instead of passing through Kotlin) – > 100 Mbit/s bonded in the field |
| Calls | Adaptive send backlog (a download no longer delays a call), copies of small UDP/DNS packets on all paths |
| Flaky links | PathHealth parks a dead path instead of losing packets on it |
| Battery | Mobile data path sleeps while the screen is off and the link is idle |
| Hotspot devices | WireGuard gateway, SOCKS5 + HTTP proxy (incl. UDP) with TCP boost, IPv6 for hotspot devices |
| Android app | Wi-Fi login pages work while the VPN runs, terms on approved portals (WIFIonICE, hotel, supermarket hotspots) accepted automatically, apps that bypass the VPN, IPv6 transport per path, session history and statistics, encrypted backup of all settings |
| Linux desktop app | Kill switch, backup lines (failover), import of `mqvpn://` links, client built in, signed auto-update from this repo's releases |
| Tooling | Latency lab with network namespaces (`lab/`), home-server scripts (`homelab/`), local web UI for the server (`webui/`), Linux GUI (`linux-gui/`) |

Details: [ANDROID-EXPERIMENTAL.md](ANDROID-EXPERIMENTAL.md), [lab/README.md](lab/README.md),
[homelab/README.md](homelab/README.md). Notes are partly in German.

## Builds

Android builds install as a separate app (**mqvpn-shiro**, `org.mqvpn.app.exp`) next to the
official one. Releases on this repo contain the APK and a Linux server binary
(`mqvpn --version` names the release, e.g. `mqvpn 1.7.12+shiro (upstream 0.25.0, …)`); they can be tracked with Obtainium. The client stays
compatible with an official mqvpn server; some features (adaptive backlog downlink) need the
server from this fork.

## License

Apache License 2.0, same as upstream ([LICENSE](LICENSE)). Files changed in this fork are
visible in the commit history; upstream copyright notices are kept.
