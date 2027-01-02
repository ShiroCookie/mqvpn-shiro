//! Changes the `User = NAME:KEY[:IP]` lines in the server's INI and leaves every
//! other byte alone. Reads like `mqvpn_config_load` in src/config.c: sections and
//! keys in any case, lines starting with # or ; are comments, no comments behind
//! a value.

use std::net::{IpAddr, Ipv4Addr, SocketAddr};

pub const MAX_USERS: usize = 64; // MQVPN_MAX_USERS

#[derive(Debug, Clone, PartialEq)]
pub struct User {
    pub name: String,
    pub key: String,
    pub ip: Option<Ipv4Addr>,
}

pub struct Ini {
    /// With their line ends.
    lines: Vec<String>,
}

fn key_value(line: &str) -> Option<(&str, &str)> {
    let t = line.trim();
    if t.is_empty() || t.starts_with(['#', ';', '[']) {
        return None;
    }
    let (k, v) = t.split_once('=')?;
    Some((k.trim(), v.trim()))
}

fn section(line: &str) -> Option<&str> {
    line.trim().strip_prefix('[').map(|r| r.split_once(']').map_or("", |(s, _)| s))
}

fn parse_user(v: &str) -> Option<User> {
    let mut p = v.splitn(3, ':').map(str::trim);
    let (name, key) = (p.next()?, p.next()?);
    if name.is_empty() || key.is_empty() {
        return None;
    }
    let ip = match p.next() {
        Some(ip) => Some(ip.parse().ok()?),
        None => None,
    };
    Some(User { name: name.into(), key: key.into(), ip })
}

impl Ini {
    pub fn parse(text: &str) -> Result<Ini, String> {
        if text.trim_start().starts_with('{') {
            return Err("die Server-Konfig ist JSON, die WebUI ändert nur INI-Dateien".into());
        }
        Ok(Ini { lines: text.split_inclusive('\n').map(String::from).collect() })
    }

    pub fn text(&self) -> String {
        self.lines.concat()
    }

    /// (line number, key, value) of every setting in `sec`.
    fn settings<'a>(&'a self, sec: &'static str) -> impl Iterator<Item = (usize, &'a str, &'a str)> {
        let mut inside = false;
        self.lines.iter().enumerate().filter_map(move |(i, l)| {
            if let Some(s) = section(l) {
                inside = s.trim().eq_ignore_ascii_case(sec);
                return None;
            }
            key_value(l).filter(|_| inside).map(|(k, v)| (i, k, v))
        })
    }

    /// The last value wins, as in the server.
    pub fn get(&self, sec: &'static str, key: &str) -> Option<&str> {
        self.settings(sec).filter(|(_, k, _)| k.eq_ignore_ascii_case(key)).map(|(_, _, v)| v).last()
    }

    fn user_lines(&self) -> Vec<(usize, User)> {
        self.settings("Auth")
            .filter(|(_, k, _)| k.eq_ignore_ascii_case("User"))
            .filter_map(|(i, _, v)| Some((i, parse_user(v)?)))
            .collect()
    }

    pub fn users(&self) -> Vec<User> {
        self.user_lines().into_iter().map(|(_, u)| u).collect()
    }

    pub fn has_global_key(&self) -> bool {
        self.get("Auth", "Key").is_some_and(|k| !k.is_empty())
    }

    /// Where the server's control API listens; None = off.
    pub fn control(&self) -> Option<SocketAddr> {
        let v = self.get("Control", "Listen")?;
        let a: SocketAddr = v.parse().ok()?;
        // it may listen on every address: then ask this machine
        Some(match a.ip() {
            IpAddr::V4(i) if i.is_unspecified() => SocketAddr::new(Ipv4Addr::LOCALHOST.into(), a.port()),
            IpAddr::V6(i) if i.is_unspecified() => SocketAddr::new(std::net::Ipv6Addr::LOCALHOST.into(), a.port()),
            _ => a,
        })
    }

    fn eol(&self) -> &'static str {
        if self.lines.first().is_some_and(|l| l.ends_with("\r\n")) { "\r\n" } else { "\n" }
    }

    fn insert(&mut self, at: usize, line: String) {
        let eol = self.eol();
        if at > 0 && !self.lines[at - 1].ends_with('\n') {
            self.lines[at - 1].push_str(eol);
        }
        self.lines.insert(at, line + eol);
    }

    /// Adds the user, or replaces their line.
    pub fn set_user(&mut self, u: &User) -> Result<(), String> {
        check_name(&u.name)?;
        if u.key.is_empty() || u.key.len() > 255 || !u.key.bytes().all(|b| b.is_ascii_graphic() && b != b':') {
            return Err("ungültiger Schlüssel".into());
        }
        let ip = u.ip.map(|i| format!(":{i}")).unwrap_or_default();
        let line = format!("User = {}:{}{ip}", u.name, u.key);
        let all = self.user_lines();
        let old: Vec<usize> = all.iter().filter(|(_, x)| x.name == u.name).map(|(i, _)| *i).collect();
        if let Some((first, again)) = old.split_first() {
            self.lines[*first] = line + self.eol();
            for i in again.iter().rev() {
                self.lines.remove(*i); // the server takes the last one
            }
            return Ok(());
        }
        if all.len() >= MAX_USERS {
            return Err(format!("mehr als {MAX_USERS} Clients kann der Server nicht"));
        }
        // behind the last user, else behind the last setting of [Auth]
        let at = all.last().map(|(i, _)| i + 1).or_else(|| self.settings("Auth").map(|(i, _, _)| i + 1).last());
        let header = self.lines.iter().position(|l| section(l).is_some_and(|s| s.trim().eq_ignore_ascii_case("Auth")));
        match at.or(header.map(|i| i + 1)) {
            Some(i) => self.insert(i, line),
            None => {
                self.insert(self.lines.len(), "[Auth]".into());
                self.insert(self.lines.len(), line);
            }
        }
        Ok(())
    }

    /// Removes every line of this user; false = there was none.
    pub fn remove_user(&mut self, name: &str) -> bool {
        let gone: Vec<usize> = self.user_lines().into_iter().filter(|(_, u)| u.name == name).map(|(i, _)| i).collect();
        for i in gone.iter().rev() {
            self.lines.remove(*i);
        }
        !gone.is_empty()
    }
}

/// Names the INI can hold and a person can tell apart. The server allows more.
pub fn check_name(n: &str) -> Result<(), String> {
    if n.is_empty() || n.len() > 63 {
        return Err("Name: 1 bis 63 Zeichen".into());
    }
    let ok = |c: char| c.is_alphanumeric() || " -_.@+".contains(c);
    if !n.chars().all(ok) || n.trim() != n {
        return Err("Name: nur Buchstaben, Ziffern, Leerzeichen und - _ . @ +".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const CONF: &str = "# mein Server\n[Interface]\nListen = [::]:443\n; alt\n\n[auth]\n# Schlüssel\nKey = abc\n  user = alice : k1 \nMaxClients = 64\nUser = bob:k2:10.0.0.9\n\n[Foo]\nUser = x:y\n[Control]\nListen = 127.0.0.1:9090";

    fn u(n: &str, k: &str) -> User {
        User { name: n.into(), key: k.into(), ip: None }
    }

    #[test]
    fn reads_like_the_server() {
        let i = Ini::parse(CONF).unwrap();
        assert_eq!(i.text(), CONF);
        assert_eq!(i.users(), [u("alice", "k1"), User { name: "bob".into(), key: "k2".into(), ip: Some("10.0.0.9".parse().unwrap()) }]);
        assert!(i.has_global_key());
        assert_eq!(i.control(), Some("127.0.0.1:9090".parse().unwrap()));
        assert!(Ini::parse(" {\"a\":1}").is_err());
        assert_eq!(Ini::parse("[Control]\nListen = 0.0.0.0:1\n").unwrap().control(), Some("127.0.0.1:1".parse().unwrap()));
    }

    #[test]
    fn changes_only_its_line() {
        let mut i = Ini::parse(CONF).unwrap();
        i.set_user(&u("carol", "k3")).unwrap();
        assert_eq!(i.text(), CONF.replace("10.0.0.9\n", "10.0.0.9\nUser = carol:k3\n"));
        i.set_user(&u("alice", "new")).unwrap();
        assert!(i.text().contains("Key = abc\nUser = alice:new\nMaxClients"));
        assert!(i.remove_user("carol") && !i.remove_user("carol"));
        assert!(!i.remove_user("x")); // not in [Auth]
        let mut twice = Ini::parse("[Auth]\nUser = a:1\nUser = b:1\nUser = a:2\n").unwrap();
        twice.set_user(&u("a", "3")).unwrap();
        assert_eq!(twice.text(), "[Auth]\nUser = a:3\nUser = b:1\n");
        i.set_user(&u("alice", "k1")).unwrap();
        assert_eq!(i.text(), CONF.replace("  user = alice : k1 \n", "User = alice:k1\n"));
    }

    #[test]
    fn first_user() {
        for (from, to) in [
            ("[Auth]\nKey = a\n\n[TLS]\n", "[Auth]\nKey = a\nUser = a:k\n\n[TLS]\n"),
            ("[Auth]\n[TLS]\n", "[Auth]\nUser = a:k\n[TLS]\n"),
            ("[TLS]\nCert = x", "[TLS]\nCert = x\n[Auth]\nUser = a:k\n"),
            ("[Auth]\r\nKey = a\r\n", "[Auth]\r\nKey = a\r\nUser = a:k\r\n"),
            ("", "[Auth]\nUser = a:k\n"),
        ] {
            let mut i = Ini::parse(from).unwrap();
            i.set_user(&u("a", "k")).unwrap();
            assert_eq!(i.text(), to);
        }
    }

    #[test]
    fn bad_input() {
        for n in ["", " a", "a ", "a:b", "a\nKey = x", "a#", "[x]", "a=b", "<b>", "a\u{202e}b", &"x".repeat(64)] {
            assert!(check_name(n).is_err(), "{n:?}");
        }
        for n in ["Handy", "Müller s Laptop", "a.b-c_d@x+1"] {
            assert!(check_name(n).is_ok(), "{n:?}");
        }
        let mut i = Ini::parse("").unwrap();
        for k in ["", "a:b", "a b", "a\n", "ä"] {
            assert!(i.set_user(&u("a", k)).is_err());
        }
        for n in 0..MAX_USERS {
            i.set_user(&u(&format!("n{n}"), "k")).unwrap();
        }
        assert!(i.set_user(&u("more", "k")).is_err() && i.set_user(&u("n3", "k2")).is_ok());
    }
}
