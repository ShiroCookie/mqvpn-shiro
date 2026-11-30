//! Network interfaces: listing (via `ip -j addr`), classification and
//! byte counters from sysfs. Used unprivileged by the GUI and as root by the
//! supervisor.

use serde::Deserialize;
use std::path::Path;
use std::process::Command;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Wifi,
    Ethernet,
    Usb,
    Mobile,
    Other,
}

impl Kind {
    pub fn label(self) -> &'static str {
        match self {
            Kind::Wifi => "WLAN",
            Kind::Ethernet => "LAN",
            Kind::Usb => "USB-Tethering",
            Kind::Mobile => "Mobilfunk",
            Kind::Other => "Sonstiges",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Iface {
    pub name: String,
    pub index: u32,
    pub kind: Kind,
    /// operstate up/unknown and an IPv4 or global IPv6 address.
    pub usable: bool,
    pub addrs: Vec<String>,
    /// Physical or modem/PPP – candidates for "use new interfaces automatically".
    pub physical: bool,
}

#[derive(Deserialize)]
struct IpLink {
    ifindex: u32,
    ifname: String,
    #[serde(default)]
    operstate: String,
    #[serde(default)]
    link_type: String,
    #[serde(default)]
    addr_info: Vec<IpAddr>,
}

#[derive(Deserialize)]
struct IpAddr {
    family: String,
    local: String,
    #[serde(default)]
    scope: String,
}

/// Interfaces never offered: loopback, tunnels, bridges, containers, VMs.
pub fn is_ignored(name: &str) -> bool {
    const PREFIXES: &[&str] = &[
        "lo", "mqvpn", "tun", "tap", "wg", "docker", "br-", "veth", "virbr", "vnet", "tailscale",
        "zt", "lxc", "lxd", "vmnet", "vboxnet", "ifb", "dummy", "sit", "ip6tnl", "gre", "erspan",
        "nlmon", "podman", "cni", "flannel", "cali", "kube",
    ];
    name == "lo" || PREFIXES.iter().any(|p| name.starts_with(p))
}

pub fn classify(name: &str, sys_devtype: Option<&str>, has_wireless_dir: bool) -> Kind {
    match sys_devtype {
        Some("wlan") => return Kind::Wifi,
        Some("wwan") => return Kind::Mobile,
        _ => {}
    }
    if has_wireless_dir || name.starts_with("wl") {
        Kind::Wifi
    } else if name.starts_with("ww") || name.starts_with("ppp") || name.starts_with("rmnet") {
        Kind::Mobile
    } else if name.starts_with("usb") || name.starts_with("enx") || name.starts_with("rndis") {
        // enx<mac>: USB NICs and phones in USB tethering mode
        Kind::Usb
    } else if name.starts_with("en") || name.starts_with("eth") {
        Kind::Ethernet
    } else {
        Kind::Other
    }
}

fn devtype(name: &str) -> Option<String> {
    let s = std::fs::read_to_string(format!("/sys/class/net/{name}/uevent")).ok()?;
    s.lines()
        .find_map(|l| l.strip_prefix("DEVTYPE="))
        .map(|v| v.trim().to_string())
}

/// Parses `ip -j addr` output. `sys` decides kind/physical from sysfs.
pub fn parse_ip_json(json: &str, sys: impl Fn(&str) -> (Kind, bool)) -> Vec<Iface> {
    let links: Vec<IpLink> = serde_json::from_str(json).unwrap_or_default();
    let mut out: Vec<Iface> = links
        .into_iter()
        .filter(|l| l.link_type != "loopback" && !is_ignored(&l.ifname))
        .map(|l| {
            let addrs: Vec<String> = l
                .addr_info
                .iter()
                .filter(|a| a.family == "inet" || (a.family == "inet6" && a.scope == "global"))
                .map(|a| a.local.clone())
                .collect();
            let state_ok = matches!(l.operstate.as_str(), "UP" | "UNKNOWN");
            let (kind, physical) = sys(&l.ifname);
            Iface {
                usable: state_ok && !addrs.is_empty(),
                name: l.ifname,
                index: l.ifindex,
                kind,
                addrs,
                physical,
            }
        })
        .collect();
    out.sort_by(|a, b| a.name.cmp(&b.name));
    out
}

pub fn list() -> Vec<Iface> {
    let out = match Command::new("ip").args(["-j", "addr"]).output() {
        Ok(o) if o.status.success() => o.stdout,
        _ => return Vec::new(),
    };
    parse_ip_json(&String::from_utf8_lossy(&out), |name| {
        let base = Path::new("/sys/class/net").join(name);
        let kind = classify(name, devtype(name).as_deref(), base.join("wireless").exists());
        let physical = base.join("device").exists() || matches!(kind, Kind::Mobile);
        (kind, physical)
    })
}

/// (rx_bytes, tx_bytes) of an interface from sysfs.
pub fn counters(name: &str) -> Option<(u64, u64)> {
    let read = |f: &str| -> Option<u64> {
        std::fs::read_to_string(format!("/sys/class/net/{name}/statistics/{f}"))
            .ok()?
            .trim()
            .parse()
            .ok()
    };
    Some((read("rx_bytes")?, read("tx_bytes")?))
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = r#"[
      {"ifindex":1,"ifname":"lo","operstate":"UNKNOWN","link_type":"loopback","addr_info":[{"family":"inet","local":"127.0.0.1","scope":"host"}]},
      {"ifindex":3,"ifname":"wlp2s0","operstate":"UP","link_type":"ether","addr_info":[{"family":"inet","local":"192.168.1.20","scope":"global"},{"family":"inet6","local":"fe80::1","scope":"link"}]},
      {"ifindex":4,"ifname":"enx0a1b2c3d4e5f","operstate":"UNKNOWN","link_type":"ether","addr_info":[{"family":"inet6","local":"2001:db8::5","scope":"global"}]},
      {"ifindex":5,"ifname":"enp3s0","operstate":"DOWN","link_type":"ether","addr_info":[]},
      {"ifindex":6,"ifname":"docker0","operstate":"UP","link_type":"ether","addr_info":[{"family":"inet","local":"172.17.0.1","scope":"global"}]},
      {"ifindex":7,"ifname":"mqvpn0","operstate":"UNKNOWN","link_type":"none","addr_info":[{"family":"inet","local":"10.0.0.2","scope":"global"}]},
      {"ifindex":8,"ifname":"wlan1","operstate":"DORMANT","link_type":"ether","addr_info":[{"family":"inet","local":"10.1.1.1","scope":"global"}]}
    ]"#;

    #[test]
    fn parses_and_filters() {
        let l = parse_ip_json(SAMPLE, |n| (classify(n, None, false), true));
        let names: Vec<&str> = l.iter().map(|i| i.name.as_str()).collect();
        assert_eq!(names, ["enp3s0", "enx0a1b2c3d4e5f", "wlan1", "wlp2s0"]);
        let get = |n: &str| l.iter().find(|i| i.name == n).unwrap();
        assert!(get("wlp2s0").usable);
        assert_eq!(get("wlp2s0").addrs, ["192.168.1.20"]); // link-local v6 dropped
        assert!(get("enx0a1b2c3d4e5f").usable); // global v6 only, state UNKNOWN
        assert_eq!(get("enx0a1b2c3d4e5f").kind, Kind::Usb);
        assert!(!get("enp3s0").usable);
        assert!(!get("wlan1").usable); // dormant: Wi-Fi not associated
        assert_eq!(get("enp3s0").kind, Kind::Ethernet);
    }

    #[test]
    fn classify_by_devtype_first() {
        assert_eq!(classify("eth1", Some("wwan"), false), Kind::Mobile);
        assert_eq!(classify("foo", Some("wlan"), false), Kind::Wifi);
        assert_eq!(classify("wwan0", None, false), Kind::Mobile);
        assert_eq!(classify("usb0", None, false), Kind::Usb);
    }

    #[test]
    fn garbage_is_empty() {
        assert!(parse_ip_json("not json", |_| (Kind::Other, false)).is_empty());
    }
}
