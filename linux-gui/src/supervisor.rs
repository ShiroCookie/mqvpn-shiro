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
use crate::guard::Guard;
use crate::ifaces::{self, Iface};
use crate::routes;
use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Write};
use std::net::ToSocketAddrs;
use std::os::unix::fs::MetadataExt;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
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
    /// The update's download, a few times a second.
    UpdateProgress { progress: crate::update::Progress },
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
        web_ui: String::new(), // only for the browser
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

/// Returns the path to run: symlinks resolved, so nobody can point them elsewhere
/// between this check and the start, and every directory on it is root's too.
fn check_binary(path: &str) -> Result<PathBuf, String> {
    if !Path::new(path).is_absolute() {
        return Err(format!("{path}: absoluter Pfad nötig"));
    }
    let real = std::fs::canonicalize(path).map_err(|e| format!("{path}: {e}"))?;
    for p in real.ancestors() {
        let m = std::fs::symlink_metadata(p).map_err(|e| format!("{}: {e}", p.display()))?;
        if !only_root_writes(m.uid(), m.gid(), m.mode()) {
            return Err(format!("{}: muss root gehören und darf nur für root schreibbar sein", p.display()));
        }
    }
    let m = std::fs::metadata(&real).map_err(|e| format!("{path}: {e}"))?;
    if !m.is_file() || m.mode() & 0o111 == 0 {
        return Err(format!("{path}: nicht ausführbar"));
    }
    Ok(real)
}

fn only_root_writes(uid: u32, gid: u32, mode: u32) -> bool {
    uid == 0 && mode & 0o002 == 0 && (mode & 0o020 == 0 || gid == 0)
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

/// What the client says about one line: "path 2 (wlan0) -> active" or
/// "path wlan0 unusable: <reason>".
#[derive(Debug, Clone, PartialEq)]
pub enum LineNews {
    Active,
    /// Not carrying traffic: being tried, retried or given up.
    Out,
    Unusable(String),
}

pub fn line_from_log(line: &str) -> Option<(String, LineNews)> {
    let rest = line.split_once("] path ")?.1;
    if let Some((name, why)) = rest.split_once(" unusable: ") {
        let why = if why.starts_with("it has no ") {
            let fam = if why.contains("no IPv6") { "IPv6" } else { "IPv4" };
            format!("keine {fam}-Adresse – der Server wird über {fam} erreicht")
        } else if why.starts_with("no route") {
            "keine Default-Route über dieses Interface (NetworkManager: „nur für Ressourcen in diesem Netz“?)".into()
        } else if why.starts_with("rp_filter=1") {
            "der Kernel verwirft die Antworten des Servers (sysctl rp_filter = 1, nötig ist 2)".into()
        } else {
            why.to_string()
        };
        return Some((name.to_string(), LineNews::Unusable(why)));
    }
    let (_, r) = rest.split_once(" (")?;
    let (name, st) = r.split_once(") -> ")?;
    Some((name.to_string(), if st.trim() == "active" || st.trim() == "standby" { LineNews::Active } else { LineNews::Out }))
}

enum Msg {
    Cmd(Cmd),
    UpdateProgress(crate::update::Progress),
    UpdateDone(String, Result<String, String>),
    /// Addresses of this server setting (empty: not found).
    ServerIps(String, Vec<std::net::IpAddr>),
    Log(u64, String),
    InputClosed,
}

struct Proc {
    child: Child,
    gen: u64,
    paths: Vec<(String, u32)>,
    started: Instant,
    /// It had a connection: a failure from here on is a lost one.
    was_up: bool,
}

/// Text for a state the client reports; None keeps the last one.
fn state_msg(st: State, was_up: bool) -> Option<&'static str> {
    match (st, was_up) {
        (State::Connected, _) => Some("Verbunden"),
        (State::Reconnecting, true) => Some("Verbindung verloren, verbinde neu"),
        (State::Reconnecting, false) => Some("Der Server antwortet nicht, neuer Versuch"),
        _ => None,
    }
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
    /// Kill switch from Apply to Stop, also while mqvpn is not running.
    guard: Guard,
    /// Resolved mqvpn server addresses: never turned into exceptions.
    server_ips: Vec<std::net::IpAddr>,
    /// The server setting `server_ips` belongs to; "" while it is looked up.
    server_ips_of: String,
}

const BYPASS_CHECK: Duration = Duration::from_secs(5);

/// Seconds between checks that the split-tunnel routes are still there.
const ROUTE_CHECK: Duration = Duration::from_secs(10);

impl Sup {
    /// Put the configured networks (split tunnel, home networks) on the TUN device.
    fn apply_routes(&mut self, why: &str) {
        let Some(s) = self.settings.clone() else { return };
        let nets = s.tunnel_nets();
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

    fn sync_guard(&mut self) {
        let Some(s) = self.settings.as_ref() else { return };
        let port = s.server.trim().rsplit_once(':').and_then(|(_, p)| p.parse().ok());
        let r = match port {
            Some(port) if s.kill_switch => {
                let tun = s.tun_name.clone();
                self.guard.block(&tun, port)
            }
            _ => {
                if self.guard.active() {
                    self.guard.open();
                }
                Ok(false)
            }
        };
        match r {
            Ok(true) => self.log("[mqvpn-gui] Kill-Switch aktiv, auch während mqvpn neu startet"),
            Ok(false) => {}
            Err(e) => self.log(format!("[mqvpn-gui] Kill-Switch: Sperre zwischen Neustarts nicht möglich ({e})")),
        }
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
        self.sync_guard();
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
        let bin = match check_binary(&bin) {
            Ok(b) => b,
            Err(e) => {
                self.status(State::Error, e);
                self.settings = None;
                return;
            }
        };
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
                self.status(State::Error, format!("{}: {e}", bin.display()));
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
        self.proc = Some(Proc { child, gen, paths, started: Instant::now(), was_up: false });
        self.pending = None;
        self.status(State::Connecting, format!("Verbinde über {}", names.join(", ")));
    }

    fn sync_bypass(&mut self, force: bool) {
        let Some(s) = self.settings.clone() else { return };
        if self.server_ips_of != s.server {
            return; // looked up in the background, Msg::ServerIps comes back here
        }
        if !force && !self.bypass.waiting() && self.bypass_checked.is_some_and(|t| t.elapsed() < BYPASS_CHECK) {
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
                    let nets = s.tunnel_nets();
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
                // On its own thread: without a working DNS this takes 20 s and
                // more, and Apply (and a Stop after it) seemed to do nothing.
                let (server, tx) = (settings.server.clone(), self.tx.clone());
                std::thread::spawn(move || {
                    let ips = server.trim().to_socket_addrs().map(|a| a.map(|a| a.ip()).collect()).unwrap_or_default();
                    let _ = tx.send(Msg::ServerIps(server, ips));
                });
                self.settings = Some(settings);
                self.sync_guard(); // before the old mqvpn (and its own block) goes
                self.sync_bypass(true);
                self.backoff = Duration::from_secs(2);
                self.retry_at = None;
                if full_restart && self.proc.is_some() {
                    self.status(State::Reconnecting, "Einstellungen geändert");
                    self.stop_proc();
                }
                let before = self.gen;
                self.tick();
                if self.gen == before {
                    // nothing restarted: the GUI still wants to know where we are
                    let msg = self.msg.clone();
                    self.status(self.state, msg);
                }
            }
            Msg::ServerIps(server, ips) => {
                // a failed lookup does not take away what is known
                if !ips.is_empty() || self.server_ips_of != server {
                    self.server_ips = ips;
                }
                self.server_ips_of = server;
                self.sync_bypass(true);
            }
            Msg::Cmd(Cmd::Stop) => {
                self.settings = None;
                self.stop_proc();
                self.guard.open();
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
                            let mut was_up = false;
                            if let Some(p) = self.proc.as_mut() {
                                p.was_up |= st == State::Connected;
                                was_up = p.was_up;
                            }
                            let msg = state_msg(st, was_up).map_or_else(|| self.msg.clone(), str::to_string);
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
                    let r = crate::update::install(&update, &mut |p| {
                        let _ = tx.send(Msg::UpdateProgress(p));
                    });
                    let _ = tx.send(Msg::UpdateDone(update.tag.clone(), r));
                });
            }
            Msg::UpdateProgress(progress) => self.send(&Event::UpdateProgress { progress }),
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

static ENDING: AtomicBool = AtomicBool::new(false);

extern "C" fn on_signal(_: libc::c_int) {
    ENDING.store(true, Ordering::Relaxed);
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
        guard: Guard::default(),
        server_ips: Vec::new(),
        server_ips_of: String::new(),
    };
    sup.guard.open(); // left by one that was killed
    sup.status(State::Stopped, "Bereit");
    let mut next_tick = Instant::now() + Duration::from_secs(1);
    // told to end (shutdown, kill): clean up like on a closed stdin
    for sig in [libc::SIGTERM, libc::SIGINT, libc::SIGHUP] {
        unsafe { libc::signal(sig, on_signal as extern "C" fn(libc::c_int) as libc::sighandler_t) };
    }
    while !ENDING.load(Ordering::Relaxed) {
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
    sup.guard.open();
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
    fn binary_must_be_roots_all_the_way() {
        assert!(only_root_writes(0, 0, 0o100755));
        assert!(only_root_writes(0, 0, 0o040775)); // group root
        assert!(!only_root_writes(0, 50, 0o040775)); // group staff
        assert!(!only_root_writes(1000, 1000, 0o040755));
        assert!(!only_root_writes(0, 0, 0o041777)); // /tmp
        assert!(check_binary("usr/bin/env").is_err());
        // a link in a place others can write: the target counts, and it is what runs
        let dir = std::env::temp_dir().join(format!("mqvpn-gui-bin-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let link = dir.join("mqvpn");
        let _ = std::fs::remove_file(&link);
        std::os::unix::fs::symlink("/usr/bin/env", &link).unwrap();
        let real = check_binary(link.to_str().unwrap()).unwrap();
        assert_eq!(real, std::fs::canonicalize("/usr/bin/env").unwrap());
        // a real file there is refused because of the directory
        std::fs::remove_file(&link).unwrap();
        std::fs::copy("/usr/bin/env", &link).unwrap();
        assert!(check_binary(link.to_str().unwrap()).is_err());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn state_lines() {
        assert_eq!(state_from_log("[INF] state: TUNNEL_READY → ESTABLISHED"), Some(State::Connected));
        assert_eq!(state_from_log("[INF] state: ESTABLISHED → RECONNECTING"), Some(State::Reconnecting));
        assert_eq!(state_from_log("[INF] state: IDLE -> CONNECTING"), Some(State::Connecting));
        assert_eq!(state_from_log("[INF] path[0] wlan0 active"), None);
    }

    #[test]
    fn a_first_try_is_not_a_lost_connection() {
        assert!(state_msg(State::Reconnecting, false).unwrap().contains("antwortet nicht"));
        assert!(state_msg(State::Reconnecting, true).unwrap().contains("verloren"));
        assert_eq!(state_msg(State::Connecting, false), None);
    }

    #[test]
    fn line_news_from_the_client_log() {
        let l = |s: &str| line_from_log(s);
        assert_eq!(l("12:00:00.1 [INF] path 2 (wlan0) -> active"), Some(("wlan0".into(), LineNews::Active)));
        assert_eq!(l("12:00:00.1 [INF] path 2 (wlan0) -> pending"), Some(("wlan0".into(), LineNews::Out)));
        for (reason, word) in [
            ("it has no IPv4 address, and the server is contacted over IPv4", "IPv4-Adresse"),
            ("no route to the server through it (no default route on this interface)", "Default-Route"),
            ("rp_filter=1 drops the server's replies on it, as the route back is usb0; set …", "rp_filter"),
        ] {
            let Some((n, LineNews::Unusable(w))) = l(&format!("12:00:00.1 [WRN] path wlan0 unusable: {reason}")) else { panic!() };
            assert!(n == "wlan0" && w.contains(word), "{w}");
        }
        assert_eq!(l("[INF] [lib] [conn:1] path[1] activate: result=OK id=1"), None);
        assert_eq!(l("[INF] path_mgr: path[0] created on wlan0 (fd=7)"), None);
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
