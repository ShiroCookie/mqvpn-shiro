//! Settings of the GUI (saved as JSON, 0600) and the mqvpn client INI built
//! from them.

use crate::routes;
use serde::{Deserialize, Serialize};
use std::fs;
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::PathBuf;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    /// host:port, e.g. vpn.example.de:8443
    pub server: String,
    pub key: String,
    /// TLS name to verify, when connecting by IP.
    pub server_name: String,
    /// Server public key pin (from `mqvpn --show-link`), optional.
    pub pin: String,
    pub insecure: bool,
    /// Comma-separated DNS servers.
    pub dns: String,
    /// "wlb", "minrtt" or "failover" (Reserve: Leitungen in `backup` springen nur ein,
    /// wenn keine Hauptleitung mehr geht).
    pub scheduler: String,
    pub tcp_boost: bool,
    pub reorder: bool,
    /// Zickige Leitung automatisch parken ([Multipath] PathHealth).
    pub path_health: bool,
    /// Interfaces the user ticked.
    pub selected: Vec<String>,
    /// Also use physical interfaces that are not ticked (and not unticked explicitly).
    pub auto_new: bool,
    /// Interfaces the user unticked while auto_new was on.
    pub excluded: Vec<String>,
    pub mqvpn_path: String,
    /// Where the server's web UI answers, e.g. 192.168.178.5:8444.
    pub web_ui: String,
    pub tun_name: String,
    /// Split tunnel: networks routed into the tunnel; empty = all traffic.
    pub split_routes: String,
    /// Home networks that go through the tunnel even when the local network has
    /// the same addresses (whole traffic mode; split mode lists its own).
    pub home_nets: String,
    /// Never through the tunnel: IPs, networks, host names (e.g. a WireGuard endpoint).
    pub bypass: String,
    /// "system", "light" or "dark".
    pub theme: String,
    /// Kill-Switch: kein Verkehr am Tunnel vorbei ([Interface] KillSwitch).
    pub kill_switch: bool,
    /// Reserve-Leitungen (Interface-Namen) für Scheduler "failover" → `BackupPath`.
    pub backup: Vec<String>,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            server: String::new(),
            key: String::new(),
            server_name: String::new(),
            pin: String::new(),
            insecure: false,
            dns: "1.1.1.1, 8.8.8.8".into(),
            scheduler: "wlb".into(),
            tcp_boost: true,
            reorder: true,
            path_health: true,
            selected: Vec::new(),
            auto_new: true,
            excluded: Vec::new(),
            // empty = the client built into mqvpn-gui, if there is one
            mqvpn_path: if crate::embedded::available() { String::new() } else { default_mqvpn_path() },
            tun_name: "mqvpn0".into(),
            split_routes: String::new(),
            home_nets: String::new(),
            web_ui: String::new(),
            bypass: String::new(),
            theme: "system".into(),
            kill_switch: false,
            backup: Vec::new(),
        }
    }
}

/// The browser address of the server's web UI from what was typed; HTTPS only.
pub fn web_ui_url(typed: &str) -> Option<String> {
    let t = typed.trim().trim_start_matches("https://").trim_end_matches('/');
    let v6 = |a: &str| a.parse::<std::net::Ipv6Addr>().ok();
    let (host, port) = if let Some(a) = v6(t) {
        (format!("[{a}]"), "8444")
    } else if let Some((a, rest)) = t.strip_prefix('[').and_then(|r| r.split_once(']')) {
        (format!("[{}]", v6(a)?), if rest.is_empty() { "8444" } else { rest.strip_prefix(':')? })
    } else {
        let (h, p) = t.split_once(':').unwrap_or((t, "8444"));
        (h.to_string(), p)
    };
    let name = host.starts_with('[') || !host.is_empty() && host.chars().all(|c| c.is_ascii_alphanumeric() || ".-".contains(c));
    let port: u16 = port.parse().ok().filter(|p| *p > 0)?;
    name.then(|| format!("https://{host}:{port}/"))
}

pub fn default_mqvpn_path() -> String {
    for p in ["/usr/local/bin/mqvpn", "/usr/bin/mqvpn", "/usr/local/sbin/mqvpn", "/usr/sbin/mqvpn"] {
        if std::path::Path::new(p).exists() {
            return p.into();
        }
    }
    "/usr/local/bin/mqvpn".into()
}

impl Settings {
    /// Is `name` wanted (ignoring whether it is currently usable)?
    pub fn wants(&self, name: &str, physical: bool) -> bool {
        if self.selected.iter().any(|s| s == name) {
            return true;
        }
        self.auto_new && physical && !self.excluded.iter().any(|s| s == name)
    }

    /// Ticks/unticks an interface in the UI.
    pub fn set_wanted(&mut self, name: &str, physical: bool, on: bool) {
        self.selected.retain(|s| s != name);
        self.excluded.retain(|s| s != name);
        if on {
            if !(self.auto_new && physical) {
                self.selected.push(name.to_string());
            }
        } else if self.auto_new && physical {
            self.excluded.push(name.to_string());
        }
    }

    pub fn is_backup(&self, name: &str) -> bool {
        self.backup.iter().any(|b| b == name)
    }

    pub fn set_backup(&mut self, name: &str, on: bool) {
        self.backup.retain(|b| b != name);
        if on {
            self.backup.push(name.to_string());
        }
    }

    /// Settings from an `mqvpn://` link: server, key and pin; drops the TLS name
    /// and "insecure", which a pinned link does not need. Returns the server.
    pub fn apply_link(&mut self, link: &str) -> Result<String, String> {
        let l = parse_link(link)?;
        let host = if l.host.contains(':') { format!("[{}]", l.host) } else { l.host };
        self.server = format!("{host}:{}", l.port);
        self.key = l.key;
        self.pin = l.pin;
        self.server_name.clear();
        self.insecure = false;
        Ok(self.server.clone())
    }

    pub fn problems(&self) -> Vec<String> {
        let mut p = Vec::new();
        if self.server.trim().is_empty() {
            p.push("Server fehlt".into());
        } else if !self.server.trim().rsplit_once(':').is_some_and(|(_, port)| port.parse::<u16>().is_ok()) {
            p.push("Server als host:port angeben (z. B. vpn.example.de:8443)".into());
        }
        if self.key.trim().is_empty() {
            p.push("Schlüssel fehlt".into());
        }
        if self.insecure && !self.pin.trim().is_empty() {
            p.push("Pin und \u{201E}Zertifikat nicht prüfen\u{201C} schließen sich aus".into());
        }
        if self.kill_switch && !self.split_routes.trim().is_empty() {
            p.push("Kill-Switch und Split-Tunnel schließen sich aus: der Kill-Switch sperrt alles außerhalb des Tunnels".into());
        }
        if self.kill_switch && !self.bypass.trim().is_empty() {
            p.push("Kill-Switch und Ausnahmen schließen sich aus: der Kill-Switch sperrt auch die Ausnahmen".into());
        }
        match routes::parse_list(&self.split_routes) {
            Err(e) => p.push(format!("Netze: {e}")),
            Ok(nets) => {
                let host = self.server.trim().rsplit_once(':').map(|(h, _)| h.trim_matches(['[', ']'])).unwrap_or("");
                if let Ok(ip) = host.parse::<std::net::IpAddr>() {
                    if let Some(n) = nets.iter().find(|n| n.contains(&ip)) {
                        p.push(format!("Netze: {n} enthält die Server-Adresse – das ergäbe eine Schleife"));
                    }
                }
            }
        }
        match routes::parse_list(&self.home_nets) {
            Err(e) => p.push(format!("Heimnetz: {e}")),
            Ok(nets) => {
                if let Some(n) = self.server_ip().and_then(|ip| nets.into_iter().find(|n| n.contains(&ip))) {
                    p.push(format!("Heimnetz: {n} enthält die Server-Adresse – das ergäbe eine Schleife"));
                }
            }
        }
        match crate::bypass::parse_list(&self.bypass) {
            Err(e) => p.push(format!("Ausnahmen: {e}")),
            Ok(list) => {
                if let Some(ip) = self.server_ip() {
                    if list.iter().any(|e| matches!(e, crate::bypass::Entry::Net(n) if n.contains(&ip))) {
                        p.push("Ausnahmen: die Server-Adresse selbst gehört nicht in die Liste (mqvpn routet sie schon direkt)".into());
                    }
                }
            }
        }
        p
    }

    /// Server address when it is given as an IP literal.
    pub fn server_ip(&self) -> Option<std::net::IpAddr> {
        let host = self.server.trim().rsplit_once(':').map(|(h, _)| h.trim_matches(['[', ']']))?;
        host.parse().ok()
    }

    /// Networks for the split tunnel; empty when the whole traffic goes through.
    pub fn split_nets(&self) -> Vec<routes::Net> {
        routes::parse_list(&self.split_routes).unwrap_or_default()
    }

    /// Networks the helper routes into the tunnel. Split mode: the listed ones.
    /// Otherwise mqvpn sets 0.0.0.0/1 + 128.0.0.0/1, but the local network's own
    /// route is more specific: the home networks need one that beats it, and so
    /// does a private DNS server (192.168.178.1 is the local router as well).
    pub fn tunnel_nets(&self) -> Vec<routes::Net> {
        let split = self.split_nets();
        if !split.is_empty() {
            return split;
        }
        let mut nets = routes::parse_list(&self.home_nets).unwrap_or_default();
        for d in self.effective_dns() {
            let Ok(ip) = d.parse::<std::net::Ipv4Addr>() else { continue };
            if ip.is_private() && !nets.iter().any(|n| n.contains(&ip.into())) {
                nets.push(routes::Net { addr: ip.into(), prefix: 32 });
            }
        }
        nets
    }

    /// DNS servers to set. In split mode only those inside the routed
    /// networks (e.g. the home router), so the system resolver is not
    /// pointed at a server outside the tunnel for no reason.
    pub fn effective_dns(&self) -> Vec<String> {
        let nets = self.split_nets();
        self.dns
            .split([',', ' ', ';'])
            .map(str::trim)
            .filter(|d| !d.is_empty())
            .filter(|d| {
                nets.is_empty() || d.parse::<std::net::IpAddr>().is_ok_and(|ip| nets.iter().any(|n| n.contains(&ip)))
            })
            .map(String::from)
            .collect()
    }

    /// Why the DNS field does not do what it says, if so.
    pub fn dns_problem(&self) -> Option<String> {
        let all: Vec<&str> = self.dns.split([',', ' ', ';']).map(str::trim).filter(|d| !d.is_empty()).collect();
        // resolvectl also takes 1.1.1.1#name and 1.1.1.1:53
        let ok = |d: &&str| {
            let a = d.split('#').next().unwrap_or("");
            a.parse::<std::net::IpAddr>().is_ok() || a.parse::<std::net::SocketAddr>().is_ok()
        };
        if let Some(bad) = all.iter().find(|d| !ok(d)) {
            return Some(format!("{bad} ist keine IP-Adresse – hier gehören IPs hin, keine Namen"));
        }
        if !all.is_empty() && !self.split_nets().is_empty() && self.effective_dns().is_empty() {
            return Some("Wird nicht gesetzt: mit Split-Tunnel zählen nur DNS-Server, die in den Tunnel-Netzen liegen".into());
        }
        None
    }

    /// Client INI. `paths` become `Path =` lines; empty = mqvpn picks the default route.
    pub fn to_ini(&self, paths: &[String]) -> String {
        let clean = |s: &str| s.replace(['\n', '\r'], "").trim().to_string();
        let mut s = String::from("# written by mqvpn-gui\n\n[Server]\n");
        s += &format!("Address = {}\n", clean(&self.server));
        if !self.server_name.trim().is_empty() {
            s += &format!("ServerName = {}\n", clean(&self.server_name));
        }
        if !self.pin.trim().is_empty() {
            s += &format!("Pin = {}\n", clean(&self.pin));
        }
        if self.insecure {
            s += "Insecure = true\n";
        }
        s += &format!("\n[Auth]\nKey = {}\n", clean(&self.key));
        s += &format!("\n[Interface]\nTunName = {}\nLogLevel = info\nReconnect = true\n", clean(&self.tun_name));
        let nets = self.split_nets();
        if !nets.is_empty() {
            let list: Vec<String> = nets.iter().map(|n| n.to_string()).collect();
            s += &format!("# Split-Tunnel: nur {} durch den Tunnel. mqvpn-gui setzt die Routen selbst;\n", list.join(", "));
            s += "# ohne GUI nach jedem Verbinden:\n";
            for n in &list {
                s += &format!("#   ip route replace {n} dev {}\n", clean(&self.tun_name));
            }
            s += "ManageRoutes = false\n";
        }
        if self.kill_switch {
            s += "KillSwitch = true\n";
        }
        let dns = self.effective_dns();
        if !dns.is_empty() {
            s += &format!("DNS = {}\n", clean(&dns.join(", ")));
        }
        s += &format!("\n[Multipath]\nScheduler = {}\n", clean(&self.scheduler));
        let failover = self.scheduler == "failover";
        if failover {
            // Downloads folgen nur mit Server-Anfrage (Server: AllowClientScheduler = true).
            s += "RequestServerScheduler = true\n";
        }
        // Sind alle Leitungen Reserve, trägt die erste trotzdem den Verkehr.
        let all_backup = paths.iter().all(|p| self.is_backup(p));
        for (i, p) in paths.iter().enumerate() {
            let backup = failover && self.is_backup(p) && !(all_backup && i == 0);
            let key = if backup { "BackupPath" } else { "Path" };
            s += &format!("{key} = {}\n", clean(p));
        }
        s += &format!("PathHealth = {}\n", self.path_health);
        s += &format!("\n[Hybrid]\nEnabled = {}\n", self.tcp_boost);
        s += &format!("\n[Reorder]\nEnabled = {}\n", self.reorder);
        s
    }
}

#[derive(Debug, PartialEq)]
pub struct Link {
    pub host: String,
    pub port: u16,
    pub key: String,
    pub pin: String,
}

/// `mqvpn://HOST[:PORT]?key=...&pin=...` – the same rules as `mqvpn_link_parse`
/// in libmqvpn: key required, pin optional, only these two parameters,
/// values percent-decoded once, outside escapes only A-Z a-z 0-9 - . _ ~.
/// An IPv6 host is in brackets; the port defaults to 443.
pub fn parse_link(link: &str) -> Result<Link, String> {
    const BAD: &str = "kein gültiger mqvpn://-Link";
    let rest = link.trim().strip_prefix("mqvpn://").ok_or("Link muss mit mqvpn:// beginnen")?;
    let (authority, query) = rest.split_once('?').ok_or("Link ohne ?key=…")?;
    let authority = authority.trim_end_matches('/');
    let (host, port) = if let Some(r) = authority.strip_prefix('[') {
        let (h, after) = r.split_once(']').ok_or(BAD)?;
        let port = match after {
            "" => 443,
            p => p.strip_prefix(':').and_then(|p| p.parse::<u16>().ok()).ok_or(BAD)?,
        };
        if h.parse::<std::net::Ipv6Addr>().is_err() {
            return Err(BAD.into());
        }
        (h.to_string(), port)
    } else {
        match authority.rsplit_once(':') {
            Some((h, p)) => (h.to_string(), p.parse::<u16>().map_err(|_| BAD)?),
            None => (authority.to_string(), 443),
        }
    };
    if host.is_empty() || port == 0 || host.chars().any(|c| !(c.is_ascii_alphanumeric() || "-._:".contains(c))) {
        return Err(BAD.into());
    }
    let decode = |v: &str| -> Result<String, String> {
        let b = v.as_bytes();
        let mut out = Vec::new();
        let mut i = 0;
        while i < b.len() {
            match b[i] {
                b'%' => {
                    let h = v.get(i + 1..i + 3).ok_or(BAD)?;
                    out.push(u8::from_str_radix(h, 16).map_err(|_| BAD)?);
                    i += 3;
                }
                c if c.is_ascii_alphanumeric() || b"-._~".contains(&c) => {
                    out.push(c);
                    i += 1;
                }
                _ => return Err(BAD.into()),
            }
        }
        String::from_utf8(out).map_err(|_| BAD.into())
    };
    let (mut key, mut pin) = (None, None);
    for part in query.split('&') {
        let (n, v) = part.split_once('=').ok_or(BAD)?;
        let slot = match n {
            "key" => &mut key,
            "pin" => &mut pin,
            _ => return Err(format!("unbekannter Parameter im Link: {n}")),
        };
        if slot.is_some() {
            return Err(BAD.into());
        }
        *slot = Some(decode(v)?);
    }
    let key = key.filter(|k| !k.is_empty()).ok_or("Link ohne Schlüssel (key=…)")?;
    Ok(Link { host, port, key, pin: pin.unwrap_or_default() })
}

pub fn config_dir() -> PathBuf {
    let base = std::env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config")))
        .unwrap_or_else(|| PathBuf::from("."));
    base.join("mqvpn-gui")
}

pub fn load() -> Settings {
    fs::read_to_string(config_dir().join("settings.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

/// Writes a file readable only by the owner (it holds the key).
pub fn write_private(path: &std::path::Path, content: &str) -> std::io::Result<()> {
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir)?;
    }
    let tmp = path.with_extension("tmp");
    let mut f = fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(&tmp)?;
    f.write_all(content.as_bytes())?;
    f.sync_all()?;
    fs::rename(tmp, path)
}

pub fn save(s: &Settings) -> std::io::Result<()> {
    write_private(&config_dir().join("settings.json"), &serde_json::to_string_pretty(s).unwrap())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn web_ui_address() {
        let u = |s| web_ui_url(s).unwrap_or_default();
        assert_eq!(u("192.168.178.5"), "https://192.168.178.5:8444/");
        assert_eq!(u(" https://vpn.local:9000/ "), "https://vpn.local:9000/");
        assert_eq!(["[fd00::5]", "fd00::5"].map(u), ["https://[fd00::5]:8444/"; 2]);
        assert_eq!(u("[fd00::5]:9000"), "https://[fd00::5]:9000/");
        assert_eq!(["", "http://x", "a b", "file:///etc", "x/y", "x:", "x:99999", "[x]", "[::1]9", "a:b:c"].map(u), [""; 10]);
    }

    #[test]
    fn home_nets_and_private_dns_beat_the_local_network() {
        let nets = |s: &Settings| s.tunnel_nets().iter().map(|n| n.to_string()).collect::<Vec<_>>();
        let mut s = Settings::default();
        assert!(nets(&s).is_empty()); // public DNS only: nothing to add
        s.dns = "192.168.178.1, 1.1.1.1".into();
        assert_eq!(nets(&s), ["192.168.178.1/32"]);
        s.home_nets = "192.168.178.0/24".into();
        assert_eq!(nets(&s), ["192.168.178.0/24"]);
        assert!(!s.to_ini(&[]).contains("ManageRoutes"));
        s.split_routes = "10.20.0.0/16".into();
        assert_eq!(nets(&s), ["10.20.0.0/16"]);
        s.server = "192.168.178.5:443".into();
        assert!(s.problems().iter().any(|p| p.starts_with("Heimnetz:")));
        // settings from before the field
        assert_eq!(serde_json::from_str::<Settings>(r#"{"server":"a:1"}"#).unwrap().home_nets, "");
    }

    fn s() -> Settings {
        Settings {
            server: "vpn.example.de:8443".into(),
            key: "abc=".into(),
            ..Default::default()
        }
    }

    #[test]
    fn dns_problem_names_what_is_ignored() {
        let mut x = Settings { dns: "1.1.1.1, 2606:4700:4700::1111 9.9.9.9#dns.quad9.net;1.0.0.1:53".into(), ..s() };
        assert_eq!(x.dns_problem(), None);
        x.split_routes = "192.168.178.0/24".into();
        assert!(x.dns_problem().unwrap().contains("Split-Tunnel"));
        x.dns = "192.168.178.1".into();
        assert_eq!(x.dns_problem(), None);
        x.dns = "fritz.box".into();
        assert!(x.dns_problem().unwrap().contains("fritz.box"));
        x.dns.clear();
        assert_eq!(x.dns_problem(), None);
    }

    #[test]
    fn ini_has_paths_and_sections() {
        let ini = s().to_ini(&["wlp2s0".into(), "usb0".into()]);
        assert!(ini.contains("[Server]\nAddress = vpn.example.de:8443\n"));
        assert!(ini.contains("Key = abc=\n"));
        assert!(ini.contains("Scheduler = wlb\nPath = wlp2s0\nPath = usb0\n"));
        assert!(ini.contains("[Hybrid]\nEnabled = true"));
        assert!(!ini.contains("Insecure"));
        assert!(!ini.contains("Pin"));
    }

    #[test]
    fn ini_strips_newlines() {
        let mut x = s();
        x.key = "abc\n[Server]\nInsecure = true".into();
        let ini = x.to_ini(&[]);
        assert_eq!(ini.lines().filter(|l| *l == "[Server]").count(), 1);
        assert!(!ini.lines().any(|l| l.starts_with("Insecure")));
    }

    #[test]
    fn wanted_with_and_without_auto() {
        let mut x = s();
        x.auto_new = false;
        assert!(!x.wants("wlan0", true));
        x.set_wanted("wlan0", true, true);
        assert!(x.wants("wlan0", true));

        x.auto_new = true;
        assert!(x.wants("enx1", true)); // new physical iface
        assert!(!x.wants("weird0", false)); // non-physical needs a tick
        x.set_wanted("enx1", true, false);
        assert!(!x.wants("enx1", true));
        assert_eq!(x.excluded, ["enx1"]);
        x.set_wanted("enx1", true, true);
        assert!(x.wants("enx1", true));
        assert!(x.excluded.is_empty());
    }

    #[test]
    fn split_tunnel_ini_and_dns() {
        let mut x = s();
        x.dns = "192.168.178.1, 1.1.1.1".into();
        x.split_routes = "192.168.178.0/24 10.20.0.0/16".into();
        let ini = x.to_ini(&[]);
        assert!(ini.contains("ManageRoutes = false\n"));
        assert!(ini.contains("DNS = 192.168.178.1\n")); // 1.1.1.1 is outside the tunnel
        x.dns = "1.1.1.1".into();
        assert!(!x.to_ini(&[]).contains("DNS ="));
        x.split_routes.clear();
        let full = x.to_ini(&[]);
        assert!(!full.contains("ManageRoutes") && full.contains("DNS = 1.1.1.1"));
    }

    #[test]
    fn split_tunnel_problems() {
        let mut x = s();
        x.split_routes = "192.168.1.0/33".into();
        assert_eq!(x.problems().len(), 1);
        x.server = "203.0.113.7:8443".into();
        x.split_routes = "203.0.113.0/24".into();
        assert!(x.problems()[0].contains("Schleife"));
    }

    #[test]
    fn problems() {
        assert!(s().problems().is_empty());
        let mut x = s();
        x.server = "vpn.example.de".into();
        assert_eq!(x.problems().len(), 1);
        x.insecure = true;
        x.pin = "p".into();
        assert_eq!(x.problems().len(), 2);
    }

    #[test]
    fn link_parse() {
        let l = parse_link("mqvpn://203.0.113.5:8443?key=abc%3D&pin=xyz").unwrap();
        assert_eq!(l, Link { host: "203.0.113.5".into(), port: 8443, key: "abc=".into(), pin: "xyz".into() });
        let l = parse_link(" mqvpn://vpn.example.de?key=k ").unwrap();
        assert_eq!((l.host.as_str(), l.port, l.pin.as_str()), ("vpn.example.de", 443, ""));
        let l = parse_link("mqvpn://[2001:db8::1]:8443?pin=p&key=k").unwrap();
        assert_eq!((l.host.as_str(), l.port), ("2001:db8::1", 8443));
        for bad in [
            "https://x?key=k",
            "mqvpn://x:8443",
            "mqvpn://x?pin=p",
            "mqvpn://x?key=k&KEY=k",
            "mqvpn://x?key=k&key=k",
            "mqvpn://x?key=a+b",
            "mqvpn://x:99999?key=k",
            "mqvpn://[nohost]?key=k",
            "mqvpn://x?key=%zz",
        ] {
            assert!(parse_link(bad).is_err(), "{bad}");
        }
        let mut st = s();
        st.server_name = "x".into();
        st.insecure = true;
        assert_eq!(st.apply_link("mqvpn://[2001:db8::1]?key=k&pin=p").unwrap(), "[2001:db8::1]:443");
        assert!(st.server_name.is_empty() && !st.insecure && st.pin == "p" && st.key == "k");
    }

    #[test]
    fn kill_switch_and_backup_ini() {
        let mut st = s();
        st.kill_switch = true;
        st.scheduler = "failover".into();
        st.set_backup("usb0", true);
        let ini = st.to_ini(&["wlp2s0".into(), "usb0".into()]);
        assert!(ini.contains("KillSwitch = true\n"));
        assert!(ini.contains("Scheduler = failover\nRequestServerScheduler = true\nPath = wlp2s0\nBackupPath = usb0\n"));
        st.scheduler = "wlb".into();
        let ini = st.to_ini(&["wlp2s0".into(), "usb0".into()]);
        assert!(ini.contains("Path = usb0\n") && !ini.contains("BackupPath") && !ini.contains("RequestServerScheduler"));
        st.split_routes = "10.0.0.0/8".into();
        assert!(st.problems().iter().any(|p| p.contains("Kill-Switch")));
    }
}
