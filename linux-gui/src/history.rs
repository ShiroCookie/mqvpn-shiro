//! Session statistics: totals, peak rates and the split per line (interface)
//! of the current session, and the finished sessions on disk.
//!
//! A session runs from the first "connected" to "disconnected" (reconnects
//! in between belong to it). Tunnel totals and peaks come from the TUN
//! device (payload); the per-line numbers from the interface counters while
//! the line carries the tunnel (wire bytes, a few percent more).

use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

/// Sessions kept on disk (the Stats tab shows the newest 7).
pub const KEEP: usize = 50;

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct LineStats {
    pub name: String,
    /// "WLAN", "Mobilfunk", "USB-Tethering", …
    pub kind: String,
    pub rx: u64,
    pub tx: u64,
    pub peak_down_bps: u64,
    pub peak_up_bps: u64,
}

impl LineStats {
    pub fn total(&self) -> u64 {
        self.rx + self.tx
    }
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct SessionRec {
    pub start_unix: u64,
    pub end_unix: u64,
    /// Seconds actually connected (reconnect gaps not counted).
    pub connected_secs: u64,
    pub down: u64,
    pub up: u64,
    pub peak_down_bps: u64,
    pub peak_up_bps: u64,
    pub lines: Vec<LineStats>,
}

impl SessionRec {
    pub fn duration_secs(&self) -> u64 {
        self.end_unix.saturating_sub(self.start_unix)
    }
    pub fn lines_total(&self) -> u64 {
        self.lines.iter().map(LineStats::total).sum()
    }
    /// Lines sorted by traffic, largest first.
    pub fn lines_sorted(&self) -> Vec<LineStats> {
        let mut v = self.lines.clone();
        v.sort_by(|a, b| b.total().cmp(&a.total()));
        v
    }
}

/// One measurement window (about 1 s) for a line or the tunnel: bytes in it.
#[derive(Debug, Clone, Copy, Default)]
pub struct Sample {
    pub d_rx: u64,
    pub d_tx: u64,
}

pub fn now_unix() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

/// Peaks are taken over this many 1 s samples: single-second values include
/// bursts out of buffers and overshoot what the lines can carry.
pub const PEAK_WINDOW: usize = 3;

/// Builds the running session from samples.
#[derive(Debug, Default)]
pub struct Recorder {
    cur: Option<SessionRec>,
    /// Last samples per line ("" = tunnel): (d_rx, d_tx, secs).
    recent: std::collections::HashMap<String, std::collections::VecDeque<(u64, u64, u64)>>,
}

impl Recorder {
    /// Rates over the last [PEAK_WINDOW] samples of `key` after adding this one.
    fn smoothed(&mut self, key: &str, d_rx: u64, d_tx: u64, secs: u64) -> (u64, u64) {
        let q = self.recent.entry(key.to_string()).or_default();
        q.push_back((d_rx, d_tx, secs.max(1)));
        while q.len() > PEAK_WINDOW {
            q.pop_front();
        }
        if q.len() < PEAK_WINDOW {
            return (0, 0); // not a full window yet
        }
        let (r, t, s) = q.iter().fold((0, 0, 0), |a, x| (a.0 + x.0, a.1 + x.1, a.2 + x.2));
        (r * 8 / s, t * 8 / s)
    }
}

impl Recorder {
    pub fn current(&self) -> Option<&SessionRec> {
        self.cur.as_ref()
    }

    pub fn active(&self) -> bool {
        self.cur.is_some()
    }

    pub fn begin(&mut self, now: u64) {
        if self.cur.is_none() {
            self.recent.clear();
            self.cur = Some(SessionRec { start_unix: now, end_unix: now, ..Default::default() });
        }
    }

    /// One measurement window while connected. `lines` = (name, kind label, sample).
    pub fn sample(&mut self, now: u64, window_secs: u64, tun: Option<Sample>, lines: &[(String, String, Sample)]) {
        if self.cur.is_none() {
            return;
        }
        let tun_peak = tun.map(|t| self.smoothed("", t.d_rx, t.d_tx, window_secs));
        let line_peaks: Vec<(u64, u64)> =
            lines.iter().map(|(n, _, x)| self.smoothed(n, x.d_rx, x.d_tx, window_secs)).collect();
        let s = self.cur.as_mut().unwrap();
        s.end_unix = now;
        s.connected_secs += window_secs;
        if let (Some(t), Some((pd, pu))) = (tun, tun_peak) {
            s.down += t.d_rx;
            s.up += t.d_tx;
            s.peak_down_bps = s.peak_down_bps.max(pd);
            s.peak_up_bps = s.peak_up_bps.max(pu);
        }
        for ((name, kind, x), (pd, pu)) in lines.iter().zip(line_peaks) {
            let l = match s.lines.iter_mut().position(|l| &l.name == name) {
                Some(i) => &mut s.lines[i],
                None => {
                    s.lines.push(LineStats { name: name.clone(), kind: kind.clone(), ..Default::default() });
                    s.lines.last_mut().unwrap()
                }
            };
            l.rx += x.d_rx;
            l.tx += x.d_tx;
            l.peak_down_bps = l.peak_down_bps.max(pd);
            l.peak_up_bps = l.peak_up_bps.max(pu);
        }
    }

    /// Ends the session; None if none ran or it carried nothing worth keeping.
    pub fn end(&mut self, now: u64) -> Option<SessionRec> {
        let mut s = self.cur.take()?;
        s.end_unix = s.end_unix.max(now.min(s.end_unix + 5));
        (s.connected_secs > 0 || s.down + s.up > 0).then_some(s)
    }
}

/// Newest first, at most [KEEP].
pub fn push(history: &mut Vec<SessionRec>, rec: SessionRec) {
    history.insert(0, rec);
    history.truncate(KEEP);
}

/// Per kind over sessions: (kind, bytes), largest first.
pub fn by_kind(sessions: &[SessionRec]) -> Vec<(String, u64)> {
    let mut m: Vec<(String, u64)> = Vec::new();
    for l in sessions.iter().flat_map(|s| s.lines.iter()) {
        match m.iter_mut().find(|(k, _)| k == &l.kind) {
            Some((_, b)) => *b += l.total(),
            None => m.push((l.kind.clone(), l.total())),
        }
    }
    m.sort_by(|a, b| b.1.cmp(&a.1));
    m
}

fn dir() -> PathBuf {
    crate::config::config_dir()
}

pub fn load() -> Vec<SessionRec> {
    std::fs::read_to_string(dir().join("history.json"))
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

pub fn save(history: &[SessionRec]) {
    let _ = crate::config::write_private(&dir().join("history.json"), &serde_json::to_string(history).unwrap());
}

/// Checkpoint of the running session (every 30 s), so a crash loses little.
pub fn save_ongoing(rec: Option<&SessionRec>) {
    let p = dir().join("session_ongoing.json");
    match rec {
        Some(r) => {
            let _ = crate::config::write_private(&p, &serde_json::to_string(r).unwrap());
        }
        None => {
            let _ = std::fs::remove_file(p);
        }
    }
}

/// A checkpoint left by an instance that did not end cleanly.
pub fn take_ongoing() -> Option<SessionRec> {
    let p = dir().join("session_ongoing.json");
    let r = std::fs::read_to_string(&p).ok().and_then(|s| serde_json::from_str(&s).ok());
    let _ = std::fs::remove_file(p);
    r
}

// --- formatting ---

pub fn fmt_bytes(b: u64) -> String {
    let b = b as f64;
    if b >= 1e9 {
        format!("{:.2} GB", b / 1e9)
    } else if b >= 1e6 {
        format!("{:.0} MB", b / 1e6)
    } else {
        format!("{:.0} kB", b / 1e3)
    }
}

pub fn fmt_duration(secs: u64) -> String {
    let (h, m, s) = (secs / 3600, secs / 60 % 60, secs % 60);
    if h > 0 {
        format!("{h}:{m:02}:{s:02} h")
    } else {
        format!("{m}:{s:02} min")
    }
}

/// Local date and time, e.g. "Di 01.12. 14:05".
pub fn fmt_when(unix: u64) -> String {
    let t = unix as libc::time_t;
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    unsafe { libc::localtime_r(&t, &mut tm) };
    const WD: [&str; 7] = ["So", "Mo", "Di", "Mi", "Do", "Fr", "Sa"];
    format!(
        "{} {:02}.{:02}. {:02}:{:02}",
        WD[(tm.tm_wday as usize) % 7],
        tm.tm_mday,
        tm.tm_mon + 1,
        tm.tm_hour,
        tm.tm_min
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn smp(rx: u64, tx: u64, _d: u64, _u: u64) -> Sample {
        Sample { d_rx: rx, d_tx: tx }
    }

    #[test]
    fn totals_peaks_and_lines() {
        let mut r = Recorder::default();
        r.sample(100, 1, Some(smp(1, 1, 1, 1)), &[]); // no session yet: ignored
        r.begin(100);
        r.sample(101, 1, Some(smp(1_000_000, 50_000, 8_000_000, 400_000)), &[
            ("wlp2s0".into(), "WLAN".into(), smp(800_000, 40_000, 6_400_000, 320_000)),
            ("enx1".into(), "USB-Tethering".into(), smp(250_000, 15_000, 2_000_000, 120_000)),
        ]);
        r.sample(102, 1, Some(smp(3_000_000, 60_000, 24_000_000, 480_000)), &[
            ("wlp2s0".into(), "WLAN".into(), smp(2_000_000, 40_000, 16_000_000, 320_000)),
            ("enx1".into(), "USB-Tethering".into(), smp(1_100_000, 25_000, 8_800_000, 200_000)),
        ]);
        // third second: a lull; the 3 s window averages the burst out
        r.sample(103, 1, Some(smp(500_000, 0, 4_000_000, 0)), &[
            ("wlp2s0".into(), "WLAN".into(), smp(500_000, 0, 4_000_000, 0)),
        ]);
        let s = r.end(104).unwrap();
        assert_eq!((s.down, s.up), (4_500_000, 110_000));
        // (1.0 + 3.0 + 0.5) MB in 3 s = 12 Mbit/s, not the 24 Mbit/s second
        assert_eq!(s.peak_down_bps, 12_000_000);
        assert_eq!(s.connected_secs, 3);
        assert_eq!(s.duration_secs(), 4);
        let w = &s.lines_sorted()[0];
        assert_eq!((w.name.as_str(), w.rx, w.peak_down_bps), ("wlp2s0", 3_300_000, 8_800_000));
        assert_eq!(s.lines_total(), 3_300_000 + 80_000 + 1_350_000 + 40_000);
        assert!(!r.active());
    }

    #[test]
    fn empty_session_is_dropped_and_history_is_capped() {
        let mut r = Recorder::default();
        r.begin(5);
        assert!(r.end(6).is_none());
        let mut h = Vec::new();
        for i in 0..(KEEP as u64 + 5) {
            push(&mut h, SessionRec { start_unix: i, connected_secs: 1, ..Default::default() });
        }
        assert_eq!(h.len(), KEEP);
        assert_eq!(h[0].start_unix, KEEP as u64 + 4); // newest first
    }

    #[test]
    fn by_kind_sums_over_sessions() {
        let l = |n: &str, k: &str, b: u64| LineStats { name: n.into(), kind: k.into(), rx: b, ..Default::default() };
        let s1 = SessionRec { lines: vec![l("wlan0", "WLAN", 100), l("usb0", "USB-Tethering", 50)], ..Default::default() };
        let s2 = SessionRec { lines: vec![l("wlp3s0", "WLAN", 30)], ..Default::default() };
        assert_eq!(by_kind(&[s1, s2]), vec![("WLAN".to_string(), 130), ("USB-Tethering".to_string(), 50)]);
    }

    #[test]
    fn formatting() {
        assert_eq!(fmt_bytes(1_520_000_000), "1.52 GB");
        assert_eq!(fmt_bytes(80_000_000), "80 MB");
        assert_eq!(fmt_duration(3725), "1:02:05 h");
        assert_eq!(fmt_duration(65), "1:05 min");
    }
}
