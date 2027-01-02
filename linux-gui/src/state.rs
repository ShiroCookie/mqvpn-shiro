//! Application state that outlives the window: settings, supervisor
//! connection, interface rates, log. The window (gui.rs) mirrors it; the tray
//! shows a summary. Closing the window to the tray keeps the tunnel running.

use crate::client::SupervisorClient;
use crate::config::{self, Settings};
use crate::history::{self, Recorder, Sample, SessionRec};
use crate::ifaces::{self, Iface};
use crate::supervisor::{line_from_log, Event, LineNews, State};
use crate::tray::{TrayHandle, TrayInfo};
use gpui_kit::*;
use std::collections::{HashMap, VecDeque};
use std::time::{Duration, Instant};

const LOG_LINES: usize = 200;

#[derive(Clone)]
pub struct Rate {
    pub at: Instant,
    pub rx: u64,
    pub tx: u64,
    pub down_bps: u64,
    pub up_bps: u64,
    /// Bytes in the window ending with this tick's update (0 when not updated).
    pub d_rx: u64,
    pub d_tx: u64,
}

impl Rate {
    pub fn sample(&self) -> Sample {
        Sample { d_rx: self.d_rx, d_tx: self.d_tx }
    }
}

pub fn rate_text(bps: u64) -> String {
    if bps >= 1_000_000 {
        let v = bps as f64 / 1e6;
        if v >= 100.0 { format!("{v:.0} Mbit/s") } else { format!("{v:.1} Mbit/s") }
    } else {
        format!("{:.0} kbit/s", bps as f64 / 1e3)
    }
}

pub fn state_title(s: State) -> &'static str {
    match s {
        State::Connected => "Verbunden",
        State::Connecting => "Verbinde…",
        State::Reconnecting => "Verbinde neu…",
        State::Waiting => "Warte auf Interface",
        State::Error => "Fehler",
        State::Stopped => "Getrennt",
    }
}

/// What is known about one line of the running tunnel.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Line {
    pub up: bool,
    pub why: Option<String>,
}

impl Line {
    fn hear(&mut self, n: LineNews) {
        match n {
            LineNews::Active => *self = Line { up: true, why: None },
            LineNews::Out => self.up = false, // the reason came before and still holds
            LineNews::Unusable(w) => *self = Line { up: false, why: Some(w) },
        }
    }
}

/// What the click on "Übernehmen" did; the second value: it worked.
pub fn apply_text(changed: bool, running: bool, problems: &[String]) -> (String, bool) {
    if running && !problems.is_empty() {
        return (format!("Nicht übernommen: {}", problems.join(" · ")), false);
    }
    let t = match (running, changed) {
        (true, true) => "Übernommen",
        (true, false) => "Nichts geändert – der Tunnel läuft schon mit diesen Einstellungen",
        (false, _) => "Gespeichert – gilt ab dem nächsten Verbinden",
    };
    (t.into(), true)
}

pub struct AppState {
    pub settings: Settings,
    pub ifaces: Vec<Iface>,
    pub rates: HashMap<String, Rate>,
    pub state: State,
    pub status_msg: String,
    pub active_paths: Vec<String>,
    /// Per line: is it really up, and why not (from the client's log).
    pub lines: HashMap<String, Line>,
    pub log: VecDeque<String>,
    pub note: Option<String>,
    pub window: Option<AnyWindowHandle>,
    pub tray: Option<TrayHandle>,
    sup: Option<SupervisorClient>,
    last_tray: Option<TrayInfo>,
    pub recorder: Recorder,
    /// Finished sessions, newest first.
    pub history: Vec<SessionRec>,
    /// Tunnel rate (down, up) of the last 60 s while connected, oldest first.
    pub rate_hist: VecDeque<(u64, u64)>,
    last_checkpoint: Instant,
    _ticker: Task<()>,
    /// Newer signed release found on GitHub.
    pub update: Option<crate::update::Available>,
    pub update_state: UpdateState,
    update_rx: Option<std::sync::mpsc::Receiver<Result<Option<crate::update::Available>, String>>>,
    next_update_check: Instant,
    /// Outcome of the last check for updates, as text for the settings.
    pub update_note: String,
}

#[derive(Clone, Debug, PartialEq)]
pub enum UpdateState {
    Idle,
    /// None until the download starts.
    Installing(Option<crate::update::Progress>),
    Installed(String),
    Failed(String),
}

fn check_note(found: &Option<crate::update::Available>) -> String {
    match found {
        Some(a) => format!("Neue Version {} gefunden, siehe oben", a.tag),
        None => "Du hast die neueste Version".into(),
    }
}

impl AppState {
    pub fn new(tray: Option<TrayHandle>, cx: &mut Context<Self>) -> Self {
        let ticker = cx.spawn(async move |this: WeakEntity<Self>, cx: &mut AsyncApp| loop {
            cx.background_executor().timer(Duration::from_secs(1)).await;
            if this.update(cx, |a, cx| a.tick(cx)).is_err() {
                break;
            }
        });
        let mut a = Self {
            settings: config::load(),
            ifaces: Vec::new(),
            rates: HashMap::new(),
            state: State::Stopped,
            status_msg: String::new(),
            active_paths: Vec::new(),
            lines: HashMap::new(),
            log: VecDeque::new(),
            note: None,
            window: None,
            tray,
            sup: None,
            last_tray: None,
            recorder: Recorder::default(),
            history: history::load(),
            rate_hist: VecDeque::new(),
            last_checkpoint: Instant::now(),
            _ticker: ticker,
            update: None,
            update_state: UpdateState::Idle,
            update_rx: None,
            next_update_check: Instant::now() + Duration::from_secs(10),
            update_note: String::new(),
        };
        // a session the last run could not close (crash, power off)
        if let Some(o) = history::take_ongoing() {
            history::push(&mut a.history, o);
            history::save(&a.history);
        }
        a.refresh_ifaces();
        a
    }

    pub fn running(&self) -> bool {
        !matches!(self.state, State::Stopped)
    }

    fn refresh_ifaces(&mut self) {
        self.ifaces = ifaces::list();
        let now = Instant::now();
        let mut names: Vec<String> = self.ifaces.iter().map(|i| i.name.clone()).collect();
        names.push(self.settings.tun_name.clone());
        self.rates.retain(|n, _| names.contains(n));
        for n in names {
            let Some((rx, tx)) = ifaces::counters(&n) else {
                self.rates.remove(&n);
                continue;
            };
            let r = self.rates.entry(n).or_insert(Rate { at: now, rx, tx, down_bps: 0, up_bps: 0, d_rx: 0, d_tx: 0 });
            let dt = now.duration_since(r.at).as_secs_f64();
            r.d_rx = 0;
            r.d_tx = 0;
            if dt >= 0.5 {
                r.d_rx = rx.saturating_sub(r.rx);
                r.d_tx = tx.saturating_sub(r.tx);
                r.down_bps = (rx.saturating_sub(r.rx) as f64 * 8.0 / dt) as u64;
                r.up_bps = (tx.saturating_sub(r.tx) as f64 * 8.0 / dt) as u64;
                r.at = now;
                r.rx = rx;
                r.tx = tx;
            }
        }
    }

    fn tick(&mut self, cx: &mut Context<Self>) {
        self.refresh_ifaces();
        if let Some(sup) = self.sup.as_mut() {
            for ev in sup.drain() {
                match ev {
                    Event::Status { state, paths, msg } => {
                        self.state = state;
                        self.active_paths = paths;
                        self.status_msg = msg;
                    }
                    Event::Log { line } => {
                        if line.contains("path_mgr: path[0] created") {
                            self.lines.clear(); // a new client process
                        }
                        if let Some((name, news)) = line_from_log(&line) {
                            self.lines.entry(name).or_default().hear(news);
                        }
                        if self.log.len() >= LOG_LINES {
                            self.log.pop_front();
                        }
                        self.log.push_back(line);
                    }
                    Event::UpdateProgress { progress } => self.update_state = UpdateState::Installing(Some(progress)),
                    Event::Updated { ok, tag, msg } => {
                        self.update_state = if ok { UpdateState::Installed(tag) } else { UpdateState::Failed(msg) };
                    }
                }
            }
            if let Some(st) = sup.exited() {
                self.sup = None;
                if matches!(self.update_state, UpdateState::Installing(_)) {
                    self.update_state = UpdateState::Failed("abgebrochen".into());
                }
                self.state = State::Stopped;
                self.active_paths.clear();
                self.status_msg = if st.code() == Some(126) || st.code() == Some(127) {
                    "Anmeldung als Administrator abgebrochen".into()
                } else {
                    format!("Hilfsprozess beendet ({st})")
                };
            }
        }
        self.poll_update();
        self.record();
        self.update_tray();
        cx.notify();
    }

    /// Session statistics: sample while connected, close the session once stopped.
    fn record(&mut self) {
        let now = history::now_unix();
        match self.state {
            State::Connected => {
                self.recorder.begin(now);
                let tun = self.rates.get(&self.settings.tun_name).map(Rate::sample);
                let (d, u) = self.rates.get(&self.settings.tun_name).map(|r| (r.down_bps, r.up_bps)).unwrap_or_default();
                if self.rate_hist.len() >= 60 {
                    self.rate_hist.pop_front();
                }
                self.rate_hist.push_back((d, u));
                let lines: Vec<(String, String, Sample)> = self
                    .active_paths
                    .iter()
                    .filter_map(|p| {
                        let r = self.rates.get(p)?;
                        let kind = self.ifaces.iter().find(|i| &i.name == p).map(|i| i.kind.label()).unwrap_or("Sonstiges");
                        Some((p.clone(), kind.to_string(), r.sample()))
                    })
                    .collect();
                self.recorder.sample(now, 1, tun, &lines);
            }
            State::Stopped => {
                self.rate_hist.clear();
                self.finish_session()
            }
            _ => {} // connecting / reconnecting / waiting: same session, nothing to count
        }
        if self.recorder.active() && self.last_checkpoint.elapsed() >= Duration::from_secs(30) {
            self.last_checkpoint = Instant::now();
            history::save_ongoing(self.recorder.current());
        }
    }

    fn finish_session(&mut self) {
        if !self.recorder.active() {
            return;
        }
        if let Some(rec) = self.recorder.end(history::now_unix()) {
            history::push(&mut self.history, rec);
            history::save(&self.history);
        }
        history::save_ongoing(None);
    }

    /// Tooltip/menu lines: tunnel rate and the share per interface.
    pub fn tray_info(&self) -> TrayInfo {
        let mut lines = Vec::new();
        if self.state == State::Connected {
            if let Some(r) = self.rates.get(&self.settings.tun_name) {
                lines.push(format!("↓ {}  ↑ {}", rate_text(r.down_bps), rate_text(r.up_bps)));
            }
            let per: Vec<(String, u64)> = self
                .active_paths
                .iter()
                .filter_map(|p| self.rates.get(p).map(|r| (p.clone(), r.down_bps + r.up_bps)))
                .collect();
            let total: u64 = per.iter().map(|(_, b)| b).sum();
            if total > 50_000 {
                lines.push(
                    per.iter()
                        .map(|(n, b)| format!("{n} {:.0} %", *b as f64 * 100.0 / total as f64))
                        .collect::<Vec<_>>()
                        .join(" · "),
                );
            } else if !self.active_paths.is_empty() {
                lines.push(self.active_paths.join(", "));
            }
        } else if !self.status_msg.is_empty() && self.status_msg != state_title(self.state) {
            lines.push(self.status_msg.clone());
        }
        TrayInfo { state: self.state, title: state_title(self.state).into(), lines }
    }

    fn update_tray(&mut self) {
        let info = self.tray_info();
        if self.last_tray.as_ref() == Some(&info) {
            return;
        }
        if let Some(t) = &self.tray {
            let i = info.clone();
            t.update(move |tray| tray.info = i);
        }
        self.last_tray = Some(info);
    }

    pub fn connect(&mut self, cx: &mut Context<Self>) {
        let problems = self.settings.problems();
        if !problems.is_empty() {
            self.note = Some(problems.join(" · "));
            cx.notify();
            return;
        }
        self.note = None;
        if self.sup.is_none() {
            match SupervisorClient::spawn() {
                Ok(s) => self.sup = Some(s),
                Err(e) => {
                    self.note = Some(e);
                    cx.notify();
                    return;
                }
            }
        }
        if let Some(sup) = self.sup.as_mut() {
            if let Err(e) = sup.apply(&self.settings) {
                self.note = Some(format!("Hilfsprozess: {e}"));
            }
        }
        self.state = State::Connecting;
        self.status_msg = "Starte…".into();
        self.update_tray();
        cx.notify();
    }

    pub fn disconnect(&mut self, cx: &mut Context<Self>) {
        if let Some(sup) = self.sup.as_mut() {
            let _ = sup.stop();
        }
        cx.notify();
    }

    /// New settings from the window; saved, and applied live while running.
    pub fn set_settings(&mut self, s: Settings, apply: bool, cx: &mut Context<Self>) {
        self.settings = s;
        if let Err(e) = config::save(&self.settings) {
            self.note = Some(format!("Einstellungen nicht gespeichert: {e}"));
        }
        // same check as connect(): e.g. kill switch plus split tunnel would block everything else
        let problems = if apply && self.running() { self.settings.problems() } else { Vec::new() };
        if !problems.is_empty() {
            self.note = Some(format!("Nicht übernommen: {}", problems.join(" · ")));
        } else if apply && self.running() {
            if self.note.as_deref().is_some_and(|n| n.starts_with("Nicht übernommen")) {
                self.note = None;
            }
            if let Some(sup) = self.sup.as_mut() {
                let _ = sup.apply(&self.settings);
            }
        }
        cx.notify();
    }

    pub fn export(&mut self, cx: &mut Context<Self>) {
        let paths: Vec<String> = self
            .ifaces
            .iter()
            .filter(|i| self.settings.wants(&i.name, i.physical))
            .map(|i| i.name.clone())
            .collect();
        let home = std::env::var_os("HOME").map(std::path::PathBuf::from).unwrap_or_default();
        let file = home.join("mqvpn-client.conf");
        self.note = Some(match config::write_private(&file, &self.settings.to_ini(&paths)) {
            Ok(()) => format!(
                "Gespeichert: {} – starten mit: sudo {} --config {}",
                file.display(),
                if self.settings.mqvpn_path.trim().is_empty() {
                    if crate::embedded::available() { crate::embedded::PATH.to_string() } else { config::default_mqvpn_path() }
                } else {
                    self.settings.mqvpn_path.clone()
                },
                file.display()
            ),
            Err(e) => format!("{}: {e}", file.display()),
        });
        cx.notify();
    }

    /// Asks GitHub for a newer signed release: 10 s after start, then every 6 h.
    fn poll_update(&mut self) {
        if !crate::update::enabled() {
            return;
        }
        if let Some(rx) = &self.update_rx {
            match rx.try_recv() {
                Ok(Ok(found)) => {
                    self.update_note = check_note(&found);
                    self.update = found;
                    self.update_rx = None;
                }
                Ok(Err(e)) => {
                    eprintln!("mqvpn-gui: Update-Prüfung: {e}");
                    self.update_note = format!("Prüfung fehlgeschlagen: {e}");
                    self.update_rx = None;
                }
                Err(std::sync::mpsc::TryRecvError::Empty) => {}
                Err(_) => {
                    self.update_rx = None;
                    self.update_note = "Prüfung fehlgeschlagen".into();
                }
            }
            return;
        }
        if Instant::now() < self.next_update_check || self.update_state != UpdateState::Idle {
            return;
        }
        self.next_update_check = Instant::now() + Duration::from_secs(6 * 3600);
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let _ = tx.send(crate::update::check());
        });
        self.update_rx = Some(rx);
    }

    /// A check is running, or an install that one must not disturb.
    pub fn update_busy(&self) -> bool {
        self.update_rx.is_some() || matches!(self.update_state, UpdateState::Installing(_) | UpdateState::Installed(_))
    }

    /// "Nach Updates suchen": the 6 h check, now.
    pub fn check_update(&mut self, cx: &mut Context<Self>) {
        if self.update_busy() {
            return;
        }
        self.update_state = UpdateState::Idle; // also away from a failed install
        self.next_update_check = Instant::now();
        self.update_note = "Suche nach Updates …".into();
        self.poll_update();
        cx.notify();
    }

    /// Lets the root supervisor download, verify and install the update.
    pub fn install_update(&mut self, cx: &mut Context<Self>) {
        let Some(a) = self.update.clone() else { return };
        if self.sup.is_none() {
            match SupervisorClient::spawn() {
                Ok(s) => self.sup = Some(s),
                Err(e) => {
                    self.update_state = UpdateState::Failed(e);
                    cx.notify();
                    return;
                }
            }
        }
        if let Some(sup) = self.sup.as_mut() {
            self.update_state = match sup.update(&a) {
                Ok(()) => UpdateState::Installing(None),
                Err(e) => UpdateState::Failed(format!("Hilfsprozess: {e}")),
            };
        }
        cx.notify();
    }

    /// Before quitting: stop mqvpn and the supervisor (routes/DNS restored).
    pub fn shutdown(&mut self) {
        self.finish_session();
        self.sup = None; // Drop: stop + close stdin + wait
    }
}

#[cfg(test)]
mod tests {
    // not *: gpui_kit has a `test` of its own
    use super::{apply_text, Line, LineNews};

    #[test]
    fn a_line_keeps_its_reason_until_it_is_up() {
        let mut l = Line::default();
        l.hear(LineNews::Unusable("keine Default-Route".into()));
        l.hear(LineNews::Out); // the client keeps trying
        assert_eq!(l, Line { up: false, why: Some("keine Default-Route".into()) });
        l.hear(LineNews::Active);
        assert_eq!(l, Line { up: true, why: None });
        l.hear(LineNews::Out);
        assert_eq!(l, Line { up: false, why: None });
    }

    #[test]
    fn apply_always_says_what_happened() {
        assert!(apply_text(true, true, &[]).0.starts_with("Übernommen"));
        assert!(apply_text(false, true, &[]).0.starts_with("Nichts geändert"));
        assert!(apply_text(true, false, &["Server fehlt".into()]).0.starts_with("Gespeichert"));
        let (t, ok) = apply_text(true, true, &["Schlüssel fehlt".into()]);
        assert!(!ok && t.contains("Schlüssel fehlt"));
    }
}
