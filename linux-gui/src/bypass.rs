//! "Never through the tunnel": host/network routes via the current physical
//! default route, e.g. for the endpoint of another WireGuard tunnel. A /32
//! beats mqvpn's 0.0.0.0/1 + 128.0.0.0/1, so those packets keep using the
//! real uplink. The routes follow the default route when the network changes.

use crate::routes::Net;
use serde::Deserialize;
use std::collections::HashMap;
use std::net::{IpAddr, ToSocketAddrs};
use std::process::Command;
use std::sync::mpsc;
use std::time::{Duration, Instant};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Entry {
    Net(Net),
    Host(String),
}

fn is_hostname(s: &str) -> bool {
    s.contains('.')
        && s.len() <= 253
        && s.split('.').all(|l| {
            !l.is_empty() && l.len() <= 63 && l.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') && !l.starts_with('-')
        })
}

/// IPs, networks (a.b.c.d/n) and host names, separated by comma/space/semicolon.
pub fn parse_list(s: &str) -> Result<Vec<Entry>, String> {
    let mut out = Vec::new();
    for part in s.split(|c: char| c == ',' || c == ';' || c.is_whitespace()).filter(|p| !p.is_empty()) {
        let e = match Net::parse(part) {
            Ok(n) => Entry::Net(n),
            Err(_) if is_hostname(part) && part.parse::<IpAddr>().is_err() => Entry::Host(part.to_ascii_lowercase()),
            Err(e) => return Err(e),
        };
        if !out.contains(&e) {
            out.push(e);
        }
    }
    Ok(out)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Gw {
    pub via: Option<IpAddr>,
    pub dev: String,
}

#[derive(Deserialize)]
struct IpRoute {
    #[serde(default)]
    dst: String,
    #[serde(default)]
    gateway: Option<String>,
    #[serde(default)]
    dev: Option<String>,
    #[serde(default)]
    metric: Option<u32>,
}

/// Picks the default route with the lowest metric that does not use the tunnel.
pub fn parse_defaults(json: &str, tun: &str) -> Option<Gw> {
    let routes: Vec<IpRoute> = serde_json::from_str(json).ok()?;
    routes
        .into_iter()
        .filter(|r| r.dev.as_deref().is_some_and(|d| d != tun))
        .min_by_key(|r| r.metric.unwrap_or(0))
        .map(|r| Gw { via: r.gateway.and_then(|g| g.parse().ok()), dev: r.dev.unwrap() })
}

fn default_gw(v6: bool, tun: &str) -> Option<Gw> {
    let out = Command::new("ip").args([if v6 { "-6" } else { "-4" }, "-j", "route", "show", "default"]).output().ok()?;
    parse_defaults(&String::from_utf8_lossy(&out.stdout), tun)
}

/// The kernel's routes other than default: network, gateway + device.
pub fn parse_routes(json: &str) -> Vec<(Net, Gw)> {
    let routes: Vec<IpRoute> = serde_json::from_str(json).unwrap_or_default();
    routes
        .into_iter()
        .filter_map(|r| Some((Net::parse(&r.dst).ok()?, Gw { via: r.gateway.and_then(|g| g.parse().ok()), dev: r.dev? })))
        .collect()
}

fn kernel_routes() -> Vec<(Net, Gw)> {
    ["-4", "-6"]
        .iter()
        .filter_map(|f| Command::new("ip").args([f, "-j", "route", "show"]).output().ok())
        .flat_map(|o| parse_routes(&String::from_utf8_lossy(&o.stdout)))
        .collect()
}

/// Is `n` on a directly connected network (no gateway)? Then it never went
/// through the tunnel, and a route of ours would replace the kernel's own.
fn connected(n: &Net, kernel: &[(Net, Gw)], installed: &HashMap<Net, Gw>, tun: &str) -> bool {
    kernel.iter().any(|(k, g)| {
        g.via.is_none() && g.dev != tun && installed.get(k) != Some(g) && k.prefix <= n.prefix && k.contains(&n.addr)
    })
}

fn route_cmd(op: &str, n: &Net, gw: &Gw) -> Result<(), String> {
    let fam = if n.addr.is_ipv4() { "-4" } else { "-6" };
    let net = n.to_string();
    let mut args = vec![fam, "route", op, net.as_str()];
    let via;
    if let Some(v) = gw.via {
        via = v.to_string();
        args.extend(["via", via.as_str()]);
    }
    args.extend(["dev", gw.dev.as_str()]);
    let o = Command::new("ip").args(&args).output().map_err(|e| e.to_string())?;
    if o.status.success() {
        Ok(())
    } else {
        Err(String::from_utf8_lossy(&o.stderr).trim().to_string())
    }
}

const RESOLVE_EVERY: Duration = Duration::from_secs(60);

#[derive(Default)]
pub struct Bypass {
    installed: HashMap<Net, Gw>,
    resolved: HashMap<String, Vec<Net>>,
    resolved_at: Option<Instant>,
    /// Lookup on its own thread: without a working DNS one takes 20 s and more,
    /// and the supervisor must keep answering Apply and Stop meanwhile.
    lookup: Option<mpsc::Receiver<Answers>>,
}

type Answers = Vec<(String, Result<Vec<Net>, String>)>;

fn look_up(hosts: Vec<String>) -> Answers {
    hosts
        .into_iter()
        .map(|h| {
            let r = (h.as_str(), 0).to_socket_addrs().map_err(|e| e.to_string()).map(|addrs| {
                let mut nets: Vec<Net> =
                    addrs.map(|a| Net { addr: a.ip(), prefix: if a.is_ipv4() { 32 } else { 128 } }).collect();
                nets.sort_by_key(|n| n.to_string());
                nets.dedup();
                nets
            });
            (h, r)
        })
        .collect()
}

impl Bypass {
    /// A lookup is running: call sync() again soon.
    pub fn waiting(&self) -> bool {
        self.lookup.is_some()
    }

    /// Brings the routes in line with `entries` and the current default
    /// routes. `skip` are addresses never to touch (the mqvpn server: mqvpn
    /// owns its own pin route). Returns log lines for what changed.
    pub fn sync(&mut self, entries: &[Entry], tun: &str, skip: &[IpAddr]) -> Vec<String> {
        let mut log = Vec::new();
        if entries.is_empty() && self.installed.is_empty() {
            return log;
        }
        let hosts: Vec<&String> = entries
            .iter()
            .filter_map(|e| if let Entry::Host(h) = e { Some(h) } else { None })
            .collect();
        match self.lookup.as_ref().map(|rx| rx.try_recv()) {
            Some(Ok(answers)) => {
                self.lookup = None;
                for (h, r) in answers {
                    match r {
                        Ok(nets) => {
                            self.resolved.insert(h, nets);
                        }
                        // keep the last answer while DNS is unreachable
                        Err(e) if !self.resolved.contains_key(&h) => log.push(format!("Ausnahme {h}: nicht auflösbar ({e})")),
                        Err(_) => {}
                    }
                }
                self.resolved.retain(|h, _| hosts.contains(&h));
            }
            Some(Err(mpsc::TryRecvError::Disconnected)) => self.lookup = None,
            Some(Err(mpsc::TryRecvError::Empty)) => {}
            None => {
                let stale = self.resolved_at.is_none_or(|t| t.elapsed() >= RESOLVE_EVERY)
                    || hosts.iter().any(|h| !self.resolved.contains_key(*h));
                if stale && !hosts.is_empty() {
                    self.resolved_at = Some(Instant::now());
                    let (tx, rx) = mpsc::channel();
                    let ask = hosts.iter().map(|h| h.to_string()).collect();
                    std::thread::spawn(move || tx.send(look_up(ask)));
                    self.lookup = Some(rx);
                }
            }
        }

        let mut want: Vec<Net> = Vec::new();
        for e in entries {
            match e {
                Entry::Net(n) => want.push(*n),
                Entry::Host(h) => want.extend(self.resolved.get(h).into_iter().flatten().copied()),
            }
        }
        want.retain(|n| !skip.iter().any(|ip| n.contains(ip)));
        want.dedup();

        // A line that dropped for a moment took its routes along: forget those,
        // so they are set again below.
        let kernel = kernel_routes();
        self.installed.retain(|n, g| {
            let there = kernel.iter().any(|(k, kg)| k == n && kg == g);
            if !there && want.contains(n) {
                log.push(format!("Ausnahme {n}: Route war weg, wird neu gesetzt"));
            }
            there
        });
        want.retain(|n| !connected(n, &kernel, &self.installed, tun));

        let gw4 = default_gw(false, tun);
        let gw6 = default_gw(true, tun);

        // remove what is no longer wanted or whose uplink changed
        let current: Vec<(Net, Gw)> = self.installed.iter().map(|(n, g)| (*n, g.clone())).collect();
        for (n, g) in current {
            let target = if n.addr.is_ipv4() { &gw4 } else { &gw6 };
            if !want.contains(&n) || target.as_ref() != Some(&g) {
                let _ = route_cmd("del", &n, &g);
                self.installed.remove(&n);
                if !want.contains(&n) {
                    log.push(format!("Ausnahme {n} entfernt"));
                }
            }
        }
        for n in want {
            if self.installed.contains_key(&n) {
                continue;
            }
            let Some(g) = (if n.addr.is_ipv4() { gw4.clone() } else { gw6.clone() }) else { continue };
            match route_cmd("replace", &n, &g) {
                Ok(()) => {
                    let via = g.via.map(|v| format!("via {v} ")).unwrap_or_default();
                    log.push(format!("Ausnahme {n} → {via}dev {} (nicht durch den Tunnel)", g.dev));
                    self.installed.insert(n, g);
                }
                Err(e) => log.push(format!("Ausnahme {n}: {e}")),
            }
        }
        log
    }

    pub fn clear(&mut self) -> Vec<String> {
        let mut log = Vec::new();
        for (n, g) in self.installed.drain() {
            let _ = route_cmd("del", &n, &g);
            log.push(format!("Ausnahme {n} entfernt"));
        }
        self.resolved.clear();
        self.resolved_at = None;
        self.lookup = None;
        log
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_ips_nets_and_hosts() {
        let l = parse_list("203.0.113.50, wg.Example.de 10.8.0.0/24;2001:db8::7").unwrap();
        assert_eq!(l.len(), 4);
        assert_eq!(l[1], Entry::Host("wg.example.de".into()));
        assert!(matches!(l[2], Entry::Net(n) if n.to_string() == "10.8.0.0/24"));
        assert!(parse_list("nicht gültig!").is_err());
        assert!(parse_list("localhost").is_err()); // no dot: likely a typo
        assert!(parse_list("1.2.3.4/40").is_err());
    }

    #[test]
    fn own_lan_is_left_alone_and_routes_are_recognised() {
        let j = r#"[
          {"dst":"default","gateway":"192.168.1.1","dev":"wlan0","metric":600},
          {"dst":"192.168.1.0/24","dev":"wlan0","protocol":"kernel","scope":"link"},
          {"dst":"10.0.0.0/24","dev":"mqvpn0","protocol":"kernel","scope":"link"},
          {"dst":"203.0.113.50","gateway":"192.168.1.1","dev":"wlan0"}
        ]"#;
        let k = parse_routes(j);
        assert_eq!(k.len(), 3);
        let gw = Gw { via: Some("192.168.1.1".parse().unwrap()), dev: "wlan0".into() };
        assert!(k.contains(&(Net::parse("203.0.113.50").unwrap(), gw)));
        let none = HashMap::new();
        let n = |s: &str| Net::parse(s).unwrap();
        assert!(connected(&n("192.168.1.0/24"), &k, &none, "mqvpn0"));
        assert!(connected(&n("192.168.1.7"), &k, &none, "mqvpn0"));
        assert!(!connected(&n("192.168.0.0/16"), &k, &none, "mqvpn0"));
        assert!(!connected(&n("10.0.0.5"), &k, &none, "mqvpn0"));
        assert!(!connected(&n("203.0.113.50"), &k, &none, "mqvpn0"));
        // set over another line while away, now at home: the kernel's own route counts again
        let usb = Gw { via: Some("192.168.42.129".parse().unwrap()), dev: "usb0".into() };
        let away = HashMap::from([(n("192.168.1.0/24"), usb)]);
        assert!(connected(&n("192.168.1.0/24"), &k, &away, "mqvpn0"));
    }

    #[test]
    fn default_route_skips_tunnel_and_takes_lowest_metric() {
        let j = r#"[
          {"dst":"default","gateway":"192.168.42.129","dev":"usb0","metric":700},
          {"dst":"default","gateway":"192.168.1.1","dev":"wlp2s0","metric":600},
          {"dst":"default","dev":"mqvpn0","metric":1}
        ]"#;
        assert_eq!(parse_defaults(j, "mqvpn0"), Some(Gw { via: Some("192.168.1.1".parse().unwrap()), dev: "wlp2s0".into() }));
        let ppp = r#"[{"dst":"default","dev":"ppp0"}]"#;
        assert_eq!(parse_defaults(ppp, "mqvpn0"), Some(Gw { via: None, dev: "ppp0".into() }));
        assert_eq!(parse_defaults("[]", "mqvpn0"), None);
    }
}
