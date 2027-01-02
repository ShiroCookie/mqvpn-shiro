//! Password, sessions and the brakes on guessing.

use argon2::password_hash::{PasswordHasher, PasswordVerifier};
use crate::local::sender;
use argon2::Argon2;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io::Write;
use std::net::IpAddr;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

pub const SESSION: Duration = Duration::from_secs(12 * 3600);
const MAX_SESSIONS: usize = 50;
const TRIES: u32 = 5;
/// For a whole IPv6 /64, and for the server's own address that all clients with TCP
/// boost share: one of them must not lock out the others so easily.
const TRIES_SHARED: u32 = 40;
const LOCK: Duration = Duration::from_secs(5 * 60);
pub const MIN_PASSWORD: usize = 10;

/// What the web half keeps on disk.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub password: String,
    /// HOST or HOST:PORT for links, as the clients reach the server.
    pub link_host: String,
    /// The tunnel's clients may open the WebUI.
    pub allow_tunnel: bool,
    /// Names besides the machine's own the browser may use.
    pub hosts: Vec<String>,
}

impl Default for Settings {
    fn default() -> Self {
        Settings { password: String::new(), link_host: String::new(), allow_tunnel: true, hosts: Vec::new() }
    }
}

fn file(dir: &Path) -> PathBuf {
    dir.join("settings.json")
}

impl Settings {
    pub fn load(dir: &Path) -> Result<Settings, String> {
        match std::fs::read(file(dir)) {
            Ok(b) => serde_json::from_slice(&b).map_err(|e| format!("{}: {e}", file(dir).display())),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Settings::default()),
            Err(e) => Err(format!("{}: {e}", file(dir).display())),
        }
    }

    pub fn save(&self, dir: &Path) -> Result<(), String> {
        let new = dir.join("settings.json.new");
        let put = || -> std::io::Result<()> {
            let _ = std::fs::remove_file(&new);
            let mut f = std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&new)?;
            f.write_all(&serde_json::to_vec_pretty(self)?)?;
            f.sync_all()?;
            std::fs::rename(&new, file(dir))
        };
        put().map_err(|e| format!("{}: {e}", file(dir).display()))
    }

    pub fn set_password(&mut self, p: &str) -> Result<(), String> {
        if p.chars().count() < MIN_PASSWORD || p.len() > 256 {
            return Err(format!("das Passwort braucht mindestens {MIN_PASSWORD} Zeichen"));
        }
        self.password = Argon2::default().hash_password(p.as_bytes()).map_err(|e| e.to_string())?.to_string();
        Ok(())
    }

    pub fn password_ok(&self, p: &str) -> bool {
        p.len() <= 256
            && !self.password.is_empty()
            && PasswordVerifier::<str>::verify_password(&Argon2::default(), p.as_bytes(), &self.password).is_ok()
    }
}

/// `n` random bytes in hex.
pub fn random(n: usize) -> String {
    use ring::rand::SecureRandom;
    let mut b = vec![0u8; n];
    ring::rand::SystemRandom::new().fill(&mut b).expect("random numbers from the system");
    hex(&b)
}

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

struct Session {
    csrf: String,
    end: Instant,
}

#[derive(Default)]
pub struct Sessions {
    /// By SHA-256 of the cookie, so a lookup tells nothing about it by its time.
    open: HashMap<String, Session>,
    /// By address, and (true) by network.
    fails: HashMap<(bool, IpAddr), (u32, Instant)>,
}

fn digest(token: &str) -> String {
    hex(ring::digest::digest(&ring::digest::SHA256, token.as_bytes()).as_ref())
}

impl Sessions {
    /// Seconds this address must still wait. `shared`: many devices come from it.
    pub fn locked(&mut self, ip: IpAddr, shared: bool, now: Instant) -> Option<u64> {
        self.fails.retain(|_, (_, t)| now.duration_since(*t) < LOCK);
        let wait = |key, max| {
            let (n, t) = self.fails.get(&key)?;
            (*n >= max).then(|| (LOCK - now.duration_since(*t)).as_secs() + 1)
        };
        wait((false, ip), if shared { TRIES_SHARED } else { TRIES }).max(wait((true, sender(ip)), TRIES_SHARED))
    }

    pub fn failed(&mut self, ip: IpAddr, now: Instant) {
        for key in [(false, ip), (true, sender(ip))] {
            let e = self.fails.entry(key).or_insert((0, now));
            *e = (e.0 + 1, now);
        }
    }

    /// (cookie, CSRF token) of a new session.
    pub fn open(&mut self, ip: IpAddr, now: Instant) -> (String, String) {
        self.fails.remove(&(false, ip));
        self.open.retain(|_, s| s.end > now);
        if self.open.len() >= MAX_SESSIONS {
            if let Some(k) = self.open.iter().min_by_key(|(_, s)| s.end).map(|(k, _)| k.clone()) {
                self.open.remove(&k);
            }
        }
        let (token, csrf) = (random(32), random(32));
        self.open.insert(digest(&token), Session { csrf: csrf.clone(), end: now + SESSION });
        (token, csrf)
    }

    /// The session's CSRF token.
    pub fn csrf(&self, token: &str, now: Instant) -> Option<&str> {
        self.open.get(&digest(token)).filter(|s| s.end > now).map(|s| &s.csrf[..])
    }

    pub fn close(&mut self, token: &str) {
        self.open.remove(&digest(token));
    }

    pub fn close_all(&mut self) {
        self.open.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn password() {
        let mut s = Settings::default();
        assert!(!s.password_ok("")); // none set: nobody gets in
        assert!(s.set_password("kurz").is_err());
        s.set_password("ein gutes Passwort").unwrap();
        assert!(s.password.starts_with("$argon2id$"));
        assert!(s.password_ok("ein gutes Passwort") && !s.password_ok("ein gutes passwort") && !s.password_ok(""));
        let d = std::env::temp_dir().join(format!("webui-auth-{}", std::process::id()));
        std::fs::create_dir_all(&d).unwrap();
        s.save(&d).unwrap();
        assert!(Settings::load(&d).unwrap().password_ok("ein gutes Passwort"));
        std::fs::write(file(&d), "{}").unwrap();
        assert!(Settings::load(&d).unwrap().allow_tunnel);
        std::fs::write(file(&d), "kaputt").unwrap();
        assert!(Settings::load(&d).is_err()); // not: no password
    }

    #[test]
    fn sessions_and_lock() {
        let (mut s, now, ip) = (Sessions::default(), Instant::now(), "192.168.1.9".parse().unwrap());
        for _ in 0..TRIES {
            assert_eq!(s.locked(ip, false, now), None);
            s.failed(ip, now);
        }
        assert!(s.locked(ip, false, now).is_some() && s.locked("192.168.1.10".parse().unwrap(), false, now).is_none());
        assert!(s.locked(ip, true, now).is_none()); // shared: more tries
        assert_eq!(s.locked(ip, false, now + LOCK), None);
        let v6 = |i: u32| format!("2001:db8::{i:x}").parse().unwrap();
        (0..TRIES).for_each(|_| s.failed(v6(1), now));
        assert!(s.locked(v6(1), false, now).is_some() && s.locked(v6(2), false, now).is_none());
        (TRIES..TRIES_SHARED).for_each(|i| s.failed(v6(i), now)); // changes its address each time
        assert!(s.locked(v6(0xfff), false, now).is_some());
        let (t, c) = s.open(ip, now);
        assert_eq!(s.csrf(&t, now), Some(&c[..]));
        assert!(s.csrf(&t, now + SESSION).is_none() && s.csrf("x", now).is_none());
        for _ in 0..MAX_SESSIONS + 5 {
            s.open(ip, now + Duration::from_secs(1));
        }
        assert!(s.open.len() <= MAX_SESSIONS && s.csrf(&t, now).is_none());
        let (t, _) = s.open(ip, now);
        s.close(&t);
        assert!(s.csrf(&t, now).is_none());
    }
}
