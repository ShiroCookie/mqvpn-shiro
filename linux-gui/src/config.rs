//! Settings of the GUI (saved as JSON, 0600) and the mqvpn client INI built
//! from them.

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
    /// "wlb" or "minrtt".
    pub scheduler: String,
    pub tcp_boost: bool,
    pub reorder: bool,
    /// Interfaces the user ticked.
    pub selected: Vec<String>,
    /// Also use physical interfaces that are not ticked (and not unticked explicitly).
    pub auto_new: bool,
    /// Interfaces the user unticked while auto_new was on.
    pub excluded: Vec<String>,
    pub mqvpn_path: String,
    pub tun_name: String,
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
            selected: Vec::new(),
            auto_new: true,
            excluded: Vec::new(),
            mqvpn_path: default_mqvpn_path(),
            tun_name: "mqvpn0".into(),
        }
    }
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

    pub fn problems(&self) -> Vec<&'static str> {
        let mut p = Vec::new();
        if self.server.trim().is_empty() {
            p.push("Server fehlt");
        } else if !self.server.trim().rsplit_once(':').is_some_and(|(_, port)| port.parse::<u16>().is_ok()) {
            p.push("Server als host:port angeben (z. B. vpn.example.de:8443)");
        }
        if self.key.trim().is_empty() {
            p.push("Schlüssel fehlt");
        }
        if self.insecure && !self.pin.trim().is_empty() {
            p.push("Pin und \u{201E}Zertifikat nicht prüfen\u{201C} schließen sich aus");
        }
        p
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
        if !self.dns.trim().is_empty() {
            s += &format!("DNS = {}\n", clean(&self.dns));
        }
        s += &format!("\n[Multipath]\nScheduler = {}\n", clean(&self.scheduler));
        for p in paths {
            s += &format!("Path = {}\n", clean(p));
        }
        s += &format!("\n[Hybrid]\nEnabled = {}\n", self.tcp_boost);
        s += &format!("\n[Reorder]\nEnabled = {}\n", self.reorder);
        s
    }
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

    fn s() -> Settings {
        Settings {
            server: "vpn.example.de:8443".into(),
            key: "abc=".into(),
            ..Default::default()
        }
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
    fn problems() {
        assert!(s().problems().is_empty());
        let mut x = s();
        x.server = "vpn.example.de".into();
        assert_eq!(x.problems().len(), 1);
        x.insecure = true;
        x.pin = "p".into();
        assert_eq!(x.problems().len(), 2);
    }
}
