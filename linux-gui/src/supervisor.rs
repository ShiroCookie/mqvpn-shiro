//! Root side: `mqvpn-gui supervise`, started once by the GUI through pkexec.
//!
//! Reads JSON commands on stdin, writes JSON events on stdout. Runs mqvpn with
//! a config for the wanted, usable interfaces and restarts it when that set
//! changes (an interface appeared, was re-created, or the selection changed).
//! An interface that only loses carrier/address stays in the running set:
//! mqvpn re-activates the path itself when it comes back. Closing stdin (GUI
//! quit or crash) stops mqvpn and ends the supervisor.

use crate::bypass::{self, Bypass};
use crate::config::{write_private, Settings};
use crate::ifaces::{self, Iface};
use crate::routes;
use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Write};
use std::net::ToSocketAddrs;
use std::os::unix::fs::MetadataExt;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant};

pub const MAX_PATHS: usize = 8;
const RUN_CONFIG: &str = "/run/mqvpn-gui/client.conf";
/// A changed interface set must hold this long before mqvpn is restarted.
const SETTLE: Duration = Duration::from_secs(3);

#[derive(Debug, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum Cmd {
    Apply { settings: Settings },
    Stop,
    /// Download, verify and install a signed release (see update.rs).
    Update { update: crate::update::Available },
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(tag = "ev", rename_all = "snake_case")]
pub enum Event {
    Status { state: State, paths: Vec<String>, msg: String },
    Log { line: String },
    /// Result of Cmd::Update: the installed tag, or why it failed.
    Updated { ok: bool, tag: String, msg: String },
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Stopped,
    Waiting,
    Connecting,
    Connected,
    Reconnecting,
    Error,
}

/// Usable interfaces the settings want, sorted, at most [MAX_PATHS].
pub fn desired(s: &Settings, list: &[Iface]) -> Vec<String> {
    let mut v: Vec<String> = list
        .iter()
        .filter(|i| i.usable && s.wants(&i.name, i.physical))
        .map(|i| i.name.clone())
        .collect();
    v.sort();
    v.truncate(MAX_PATHS);
    v
}

/// Why the running mqvpn (with `running` = (name, ifindex) at start) no longer
/// fits; None while it does.
pub fn restart_reason(s: &Settings, list: &[Iface], running: &[(String, u32)]) -> Option<String> {
    let want = desired(s, list);
    for (name, idx) in running {
        match list.iter().find(|i| &i.name == name) {
            Some(i) if !s.wants(name, i.physical) => return Some(format!("{name} abgewählt")),
            Some(i) if i.index != *idx && i.usable => return Some(format!("{name} neu angelegt")),
            _ => {} // down or unplugged: mqvpn carries on with the other paths
        }
    }
    let added: Vec<&String> = want.iter().filter(|w| !running.iter().any(|(n, _)| n == *w)).collect();
    if !added.is_empty() && running.len() < MAX_PATHS {
        let names: Vec<&str> = added.iter().map(|s| s.as_str()).collect();
        return Some(format!("{} hinzugekommen", names.join(", ")));
    }
    None
}

/// Same connection settings apart from the interface choice?
fn same_connection(a: &Settings, b: &Settings) -> bool {
    let strip = |s: &Settings| Settings {
        selected: vec![],
        excluded: vec![],
        auto_new: false,
        theme: String::new(), // cosmetic
        ..s.clone()
    };
    strip(a) == strip(b)
}

/// mqvpn runs as root: only accept a binary that only root can change.
/// Empty path: the client built into mqvpn-gui (written to a root-only place),
/// or the installed one when nothing is built in. Otherwise the given path.
fn resolve_binary(path: &str) -> Result<String, String> {
    let path = path.trim();
    if !path.is_empty() {
        return Ok(path.to_string());
    }
    if crate::embedded::available() {
        crate::embedded::install()
    } else {
        Ok(crate::config::default_mqvpn_path())
    }
}

fn check_binary(path: &str) -> Result<(), String> {
    let p = Path::new(path);
    if !p.is_absolute() {
        return Err(format!("{path}: absoluter Pfad nötig"));
    }
    let m = std::fs::metadata(p).map_err(|e| format!("{path}: {e}"))?;
    if m.uid() != 0 || m.mode() & 0o022 != 0 {
        return Err(format!("{path}: muss root gehören und darf nur für root schreibbar sein"));
    }
    if m.mode() & 0o111 == 0 {
        return Err(format!("{path}: nicht ausführbar"));
    }
    Ok(())
}

pub fn state_from_log(line: &str) -> Option<State> {
    if let Some(rest) = line.split("state: ").nth(1) {
        let to = rest.rsplit(['→', '>']).next().unwrap_or("").trim();
        return match to.split_whitespace().next().unwrap_or("") {
            "ESTABLISHED" => Some(State::Connected),
            "RECONNECTING" => Some(State::Reconnecting),
            "CONNECTING" | "AUTHENTICATING" | "TUNNEL_READY" => Some(State::Connecting),
            _ => None,
        };
    }
    None
}

enum Msg {
    Cmd(Cmd),
    UpdateDone(String, Result<String, String>),
    Log(u64, String),
    InputClosed,
}

struct Proc {
    child: Child,
    gen: u64,
    paths: Vec<(String, u32)>,
    started: Instant,
}

struct Sup {
    out: std::io::Stdout,
    tx: mpsc::Sender<Msg>,
    settings: Option<Settings>,
    proc: Option<Proc>,
    gen: u64,
    state: State,
    msg: String,
    pending: Option<(String, Instant)>,
    backoff: Duration,
    retry_at: Option<Instant>,
    routes_checked: Instant,
    bypass: Bypass,
    bypass_checked: Option<Instant>,
    /// Resolved mqvpn server addresses: never turned into exceptions.
    server_ips: Vec<std::net::IpAddr>,
}

const BYPASS_CHECK: Duration = Duration::from_secs(5);

/// Seconds between checks that the split-tunnel routes are still there.
const ROUTE_CHECK: Duration = Duration::from_secs(10);

impl Sup {
    /// Split tunnel: put the configured networks on the TUN device.
    fn apply_routes(&mut self, why: &str) {
        let Some(s) = self.settings.clone() else { return };
        let nets = s.split_nets();
        if nets.is_empty() {
            return;
        }
        self.routes_checked = Instant::now();
        let errs = routes::apply(&nets, &s.tun_name);
        let list: Vec<String> = nets.iter().map(|n| n.to_string()).collect();
        if errs.is_empty() {
            self.log(format!("[mqvpn-gui] Routen {why}: {} → {}", list.join(", "), s.tun_name));
        } else {
            self.log(format!("[mqvpn-gui] Routen-Fehler: {}", errs.join("; ")));
        }
    }

    fn send(&mut self, ev: &Event) {
        let mut o = self.out.lock();
        let _ = writeln!(o, "{}", serde_json::to_string(ev).unwrap());
        let _ = o.flush();
    }

    fn status(&mut self, state: State, msg: impl Into<String>) {
        self.state = state;
        self.msg = msg.into();
        let paths = self.proc.as_ref().map(|p| p.paths.iter().map(|(n, _)| n.clone()).collect()).unwrap_or_default();
        let ev = Event::Status { state, paths, msg: self.msg.clone() };
        self.send(&ev);
    }

    fn log(&mut self, line: impl Into<String>) {
        let ev = Event::Log { line: line.into() };
        self.send(&ev);
    }

    fn stop_proc(&mut self) {
        if let Some(mut p) = self.proc.take() {
            let pid = p.child.id() as i32;
            unsafe { libc::kill(pid, libc::SIGTERM) };
            let deadline = Instant::now() + Duration::from_secs(6);
            loop {
                match p.child.try_wait() {
                    Ok(Some(_)) => break,
                    Ok(None) if Instant::now() < deadline => std::thread::sleep(Duration::from_millis(100)),
                    _ => {
                        let _ = p.child.kill();
                        let _ = p.child.wait();
                        break;
                    }
                }
            }
        }
    }

    fn start_proc(&mut self, s: &Settings, list: &[Iface]) {
        let names = desired(s, list);
        if names.is_empty() {
            if self.state != State::Waiting {
                self.status(State::Waiting, "Kein gewähltes Interface mit Verbindung");
            }
            return;
        }
        let bin = match resolve_binary(&s.mqvpn_path) {
            Ok(b) => b,
            Err(e) => {
                self.status(State::Error, e);
                self.settings = None;
                return;
            }
        };
        if let Err(e) = check_binary(&bin) {
            self.status(State::Error, e);
            self.settings = None;
            return;
        }
        if let Err(e) = write_private(Path::new(RUN_CONFIG), &s.to_ini(&names)) {
            self.status(State::Error, format!("{RUN_CONFIG}: {e}"));
            self.settings = None;
            return;
        }
        let mut cmd = Command::new(&bin);
        // mqvpn gets SIGTERM (and tears down routes/DNS) when the supervisor
        // dies in any way, even SIGKILL: no orphaned tunnel.
        unsafe {
            cmd.pre_exec(|| {
                if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
                if libc::getppid() == 1 {
                    return Err(std::io::Error::other("supervisor gone"));
                }
                Ok(())
            });
        }
        let spawned = cmd
            .args(["--config", RUN_CONFIG])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn();
        let mut child = match spawned {
            Ok(c) => c,
            Err(e) => {
                self.status(State::Error, format!("{bin}: {e}"));
                self.settings = None;
                return;
            }
        };
        self.gen += 1;
        let gen = self.gen;
        for r in [child.stdout.take().map(|o| Box::new(o) as Box<dyn std::io::Read + Send>),
                  child.stderr.take().map(|e| Box::new(e) as Box<dyn std::io::Read + Send>)]
            .into_iter()
            .flatten()
        {
            let tx = self.tx.clone();
            std::thread::spawn(move || {
                for line in BufReader::new(r).lines().map_while(Result::ok) {
                    if tx.send(Msg::Log(gen, line)).is_err() {
                        break;
                    }
                }
            });
        }
        let paths = names
            .iter()
            .map(|n| (n.clone(), list.iter().find(|i| &i.name == n).map(|i| i.index).unwrap_or(0)))
            .collect();
        self.proc = Some(Proc { child, gen, paths, started: Instant::now() });
        self.pending = None;
        self.status(State::Connecting, format!("Verbinde über {}", names.join(", ")));
    }

    fn sync_bypass(&mut self, force: bool) {
        let Some(s) = self.settings.clone() else { return };
        if !force && self.bypass_checked.is_some_and(|t| t.elapsed() < BYPASS_CHECK) {
            return;
        }
        self.bypass_checked = Some(Instant::now());
        let entries = bypass::parse_list(&s.bypass).unwrap_or_default();
        let server_ips = self.server_ips.clone();
        for l in self.bypass.sync(&entries, &s.tun_name, &server_ips) {
            self.log(format!("[mqvpn-gui] {l}"));
        }
    }

    fn clear_bypass(&mut self) {
        for l in self.bypass.clear() {
            self.log(format!("[mqvpn-gui] {l}"));
        }
    }

    fn tick(&mut self) {
        let Some(s) = self.settings.clone() else { return };
        self.sync_bypass(false);
        let list = ifaces::list();

        // mqvpn exited by itself?
        if let Some(p) = self.proc.as_mut() {
            if let Ok(Some(st)) = p.child.try_wait() {
                let ran = p.started.elapsed();
                self.proc = None;
                if ran > Duration::from_secs(60) {
                    self.backoff = Duration::from_secs(2);
                }
                self.retry_at = Some(Instant::now() + self.backoff);
                let msg = format!("mqvpn beendet ({st}), neuer Versuch in {} s", self.backoff.as_secs());
                self.backoff = (self.backoff * 2).min(Duration::from_secs(30));
                self.status(State::Error, msg);
                return;
            }
        }

        match &self.proc {
            None => {
                if self.retry_at.is_some_and(|t| Instant::now() < t) {
                    return;
                }
                self.retry_at = None;
                self.start_proc(&s, &list);
            }
            Some(p) => {
                let reason = restart_reason(&s, &list, &p.paths);
                if self.state == State::Connected && self.routes_checked.elapsed() >= ROUTE_CHECK {
                    let nets = s.split_nets();
                    self.routes_checked = Instant::now();
                    if !nets.is_empty() && !routes::present(&nets, &s.tun_name) {
                        self.apply_routes("erneuert");
                    }
                }
                match (reason, self.pending.take()) {
                    (None, _) => {}
                    (Some(r), Some((old, since))) if old == r => {
                        if since.elapsed() >= SETTLE {
                            self.log(format!("[mqvpn-gui] Neustart: {r}"));
                            self.status(State::Reconnecting, format!("Neustart: {r}"));
                            self.stop_proc();
                            self.start_proc(&s, &list);
                        } else {
                            self.pending = Some((old, since));
                        }
                    }
                    (Some(r), _) => self.pending = Some((r, Instant::now())),
                }
            }
        }
    }

    fn handle(&mut self, m: Msg) -> bool {
        match m {
            Msg::Cmd(Cmd::Apply { settings }) => {
                let full_restart = self.settings.as_ref().is_none_or(|old| !same_connection(old, &settings));
                self.server_ips = settings
                    .server
                    .trim()
                    .to_socket_addrs()
                    .map(|a| a.map(|a| a.ip()).collect())
                    .unwrap_or_default();
                self.settings = Some(settings);
                self.sync_bypass(true);
                self.backoff = Duration::from_secs(2);
                self.retry_at = None;
                if full_restart && self.proc.is_some() {
                    self.status(State::Reconnecting, "Einstellungen geändert");
                    self.stop_proc();
                }
                self.tick();
            }
            Msg::Cmd(Cmd::Stop) => {
                self.settings = None;
                self.stop_proc();
                self.clear_bypass();
                self.status(State::Stopped, "Getrennt");
            }
            Msg::Log(gen, line) => {
                let current = self.proc.as_ref().is_some_and(|p| p.gen == gen);
                if current && line.contains("TUN ") && line.contains(" configured:") {
                    self.log(line);
                    self.apply_routes("gesetzt");
                    return true;
                }
                if current {
                    if let Some(st) = state_from_log(&line) {
                        if st != self.state {
                            let msg = match st {
                                State::Connected => "Verbunden".to_string(),
                                State::Reconnecting => "Verbindung verloren, verbinde neu".to_string(),
                                _ => self.msg.clone(),
                            };
                            self.status(st, msg);
                        }
                    }
                }
                self.log(line);
            }
            Msg::Cmd(Cmd::Update { update }) => {
                // In the background: the VPN keeps running while it downloads.
                self.log(format!("[mqvpn-gui] Update auf {} wird geladen und geprüft …", update.tag));
                let tx = self.tx.clone();
                std::thread::spawn(move || {
                    let r = crate::update::install(&update);
                    let _ = tx.send(Msg::UpdateDone(update.tag.clone(), r));
                });
            }
            Msg::UpdateDone(tag, r) => {
                let ev = match r {
                    Ok(t) => {
                        self.log(format!("[mqvpn-gui] Update auf {t} installiert"));
                        Event::Updated { ok: true, tag: t, msg: String::new() }
                    }
                    Err(e) => {
                        self.log(format!("[mqvpn-gui] Update fehlgeschlagen: {e}"));
                        Event::Updated { ok: false, tag, msg: e }
                    }
                };
                self.send(&ev);
            }
            Msg::InputClosed => return false,
        }
        true
    }
}

pub fn run() -> i32 {
    if unsafe { libc::geteuid() } != 0 {
        eprintln!("mqvpn-gui supervise muss als root laufen (die GUI startet es über pkexec)");
        return 1;
    }
    let (tx, rx) = mpsc::channel();
    let tx_in = tx.clone();
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines().map_while(Result::ok) {
            if line.trim().is_empty() {
                continue;
            }
            match serde_json::from_str::<Cmd>(&line) {
                Ok(c) => {
                    if tx_in.send(Msg::Cmd(c)).is_err() {
                        return;
                    }
                }
                Err(e) => eprintln!("bad command: {e}"),
            }
        }
        let _ = tx_in.send(Msg::InputClosed);
    });

    let mut sup = Sup {
        out: std::io::stdout(),
        tx,
        settings: None,
        proc: None,
        gen: 0,
        state: State::Stopped,
        msg: String::new(),
        pending: None,
        backoff: Duration::from_secs(2),
        retry_at: None,
        routes_checked: Instant::now(),
        bypass: Bypass::default(),
        bypass_checked: None,
        server_ips: Vec::new(),
    };
    sup.status(State::Stopped, "Bereit");
    let mut next_tick = Instant::now() + Duration::from_secs(1);
    loop {
        let wait = next_tick.saturating_duration_since(Instant::now());
        match rx.recv_timeout(wait) {
            Ok(m) => {
                if !sup.handle(m) {
                    break;
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        }
        if Instant::now() >= next_tick {
            sup.tick();
            next_tick = Instant::now() + Duration::from_secs(1);
        }
    }
    sup.stop_proc();
    sup.clear_bypass();
    let _ = std::fs::remove_file(RUN_CONFIG);
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ifaces::Kind;

    fn iface(name: &str, index: u32, usable: bool) -> Iface {
        Iface { name: name.into(), index, kind: Kind::Other, usable, addrs: vec![], physical: true }
    }

    fn settings(auto: bool, selected: &[&str]) -> Settings {
        Settings {
            auto_new: auto,
            selected: selected.iter().map(|s| s.to_string()).collect(),
            ..Default::default()
        }
    }

    #[test]
    fn desired_takes_usable_wanted() {
        let l = [iface("wlan0", 3, true), iface("usb0", 9, false), iface("eth0", 2, true)];
        assert_eq!(desired(&settings(true, &[]), &l), ["eth0", "wlan0"]);
        assert_eq!(desired(&settings(false, &["wlan0", "usb0"]), &l), ["wlan0"]);
    }

    #[test]
    fn no_restart_when_a_path_only_goes_down() {
        let s = settings(false, &["wlan0", "usb0"]);
        let running = vec![("wlan0".to_string(), 3), ("usb0".to_string(), 9)];
        let l = [iface("wlan0", 3, true), iface("usb0", 9, false)];
        assert_eq!(restart_reason(&s, &l, &running), None);
        // unplugged entirely: mqvpn keeps going on the rest
        assert_eq!(restart_reason(&s, &[iface("wlan0", 3, true)], &running), None);
    }

    #[test]
    fn restart_when_interface_appears_or_is_recreated() {
        let s = settings(false, &["wlan0", "usb0"]);
        let running = vec![("wlan0".to_string(), 3)];
        let l = [iface("wlan0", 3, true), iface("usb0", 9, true)];
        assert_eq!(restart_reason(&s, &l, &running).as_deref(), Some("usb0 hinzugekommen"));

        let running = vec![("wlan0".to_string(), 3), ("usb0".to_string(), 9)];
        let replugged = [iface("wlan0", 3, true), iface("usb0", 12, true)];
        assert_eq!(restart_reason(&s, &replugged, &running).as_deref(), Some("usb0 neu angelegt"));
        // re-created but not up yet: wait
        let not_yet = [iface("wlan0", 3, true), iface("usb0", 12, false)];
        assert_eq!(restart_reason(&s, &not_yet, &running), None);
    }

    #[test]
    fn restart_when_unticked() {
        let s = settings(false, &["wlan0"]);
        let running = vec![("wlan0".to_string(), 3), ("usb0".to_string(), 9)];
        let l = [iface("wlan0", 3, true), iface("usb0", 9, true)];
        assert_eq!(restart_reason(&s, &l, &running).as_deref(), Some("usb0 abgewählt"));
    }

    #[test]
    fn state_lines() {
        assert_eq!(state_from_log("[INF] state: TUNNEL_READY → ESTABLISHED"), Some(State::Connected));
        assert_eq!(state_from_log("[INF] state: ESTABLISHED → RECONNECTING"), Some(State::Reconnecting));
        assert_eq!(state_from_log("[INF] state: IDLE -> CONNECTING"), Some(State::Connecting));
        assert_eq!(state_from_log("[INF] path[0] wlan0 active"), None);
    }

    #[test]
    fn protocol_roundtrip() {
        let c: Cmd = serde_json::from_str(r#"{"cmd":"stop"}"#).unwrap();
        assert!(matches!(c, Cmd::Stop));
        let e = Event::Status { state: State::Connected, paths: vec!["wlan0".into()], msg: "ok".into() };
        let j = serde_json::to_string(&e).unwrap();
        assert!(j.contains(r#""ev":"status""#) && j.contains(r#""state":"connected""#));
    }
}
