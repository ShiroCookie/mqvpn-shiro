//! Changes the `User = NAME:KEY[:IP]` lines in the server's INI and leaves every
//! other byte alone. Reads like `mqvpn_config_load` in src/config.c: sections and
//! keys in any case, lines starting with # or ; are comments, no comments behind
//! a value.

use std::net::{IpAddr, Ipv4Addr, SocketAddr};

pub const MAX_USERS: usize = 64; // MQVPN_MAX_USERS
const POOL_MAX: u32 = 254; // MQVPN_ADDR_POOL_MAX

#[derive(Debug, Clone, PartialEq)]
pub struct User {
    pub name: String,
    pub key: String,
    pub ip: Option<Ipv4Addr>,
}

/// One line with its end. `raw` is what the file holds, maybe not UTF-8 (an old
/// comment); `text` is for reading it.
struct Line {
    raw: Vec<u8>,
    text: String,
}

impl Line {
    fn new(raw: &[u8]) -> Line {
        // the server skips a byte order mark too
        let text = raw.strip_prefix(b"\xef\xbb\xbf").unwrap_or(raw);
        Line { raw: raw.to_vec(), text: String::from_utf8_lossy(text).into_owned() }
    }
}

pub struct Ini {
    lines: Vec<Line>,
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
    pub fn parse(data: impl AsRef<[u8]>) -> Result<Ini, String> {
        let data = data.as_ref();
        if data.strip_prefix(b"\xef\xbb\xbf").unwrap_or(data).trim_ascii_start().starts_with(b"{") {
            return Err("die Server-Konfig ist JSON, die WebUI ändert nur INI-Dateien".into());
        }
        Ok(Ini { lines: data.split_inclusive(|b| *b == b'\n').map(Line::new).collect() })
    }

    pub fn bytes(&self) -> Vec<u8> {
        self.lines.iter().flat_map(|l| l.raw.iter().copied()).collect()
    }

    /// (line number, key, value) of every setting in `sec`.
    fn settings<'a>(&'a self, sec: &'static str) -> impl Iterator<Item = (usize, &'a str, &'a str)> {
        let mut inside = false;
        self.lines.iter().enumerate().filter_map(move |(i, l)| {
            if let Some(s) = section(&l.text) {
                inside = s.trim().eq_ignore_ascii_case(sec);
                return None;
            }
            key_value(&l.text).filter(|_| inside).map(|(k, v)| (i, k, v))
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

    /// As the server sees them: a repeated name has its last key and the last
    /// address given.
    pub fn users(&self) -> Vec<User> {
        let mut out: Vec<User> = Vec::new();
        for (_, u) in self.user_lines() {
            match out.iter_mut().find(|x| x.name == u.name) {
                Some(x) => *x = User { ip: u.ip.or(x.ip), ..u },
                None => out.push(u),
            }
        }
        out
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
        if self.lines.first().is_some_and(|l| l.text.ends_with("\r\n")) { "\r\n" } else { "\n" }
    }

    fn insert(&mut self, at: usize, line: String) {
        let eol = self.eol();
        if at > 0 && !self.lines[at - 1].raw.ends_with(b"\n") {
            self.lines[at - 1].raw.extend_from_slice(eol.as_bytes());
        }
        self.lines.insert(at, Line::new((line + eol).as_bytes()));
    }

    /// Network address and prefix of the tunnel.
    fn subnet(&self) -> Option<(Ipv4Addr, u32)> {
        let (base, len) = self.get("Interface", "Subnet").unwrap_or("10.0.0.0/24").split_once('/')?;
        Some((base.trim().parse().ok()?, len.trim().parse().ok()?))
    }

    /// The server's own address in the tunnel: the first one.
    pub fn tunnel_ip(&self) -> Option<Ipv4Addr> {
        Some(u32::from(self.subnet()?.0).checked_add(1)?.into())
    }

    /// Nobody could log in, and the server would not start.
    pub fn nobody_left(&self) -> bool {
        self.users().is_empty() && !self.has_global_key()
    }

    /// Would the server take this fixed address? It does not start with a wrong one
    /// (mqvpn_addr_pool_reserve).
    pub fn check_ip(&self, ip: Ipv4Addr) -> Result<(), String> {
        let (base, len) = self.subnet().ok_or("Subnet in der Server-Konfig nicht lesbar")?;
        let last = (1u32.checked_shl(32u32.saturating_sub(len)).unwrap_or(0)).saturating_sub(2).min(POOL_MAX);
        match u32::from(ip).checked_sub(u32::from(base)) {
            Some(off) if off >= 2 && off <= last => Ok(()),
            _ => Err(format!("die feste Adresse muss in {base}/{len} liegen und darf nicht die des Servers sein")),
        }
    }

    /// Adds the user, or replaces their line. A new name is checked with `check_name`
    /// before; one from the file may be anything the server takes.
    pub fn set_user(&mut self, u: &User) -> Result<(), String> {
        if u.name.is_empty() || u.name.contains([':', '\n', '\r', '\u{fffd}']) {
            return Err("diesen Namen kann die WebUI nicht ändern, bitte in der server.conf".into());
        }
        if u.key.is_empty() || u.key.len() > 255 || !u.key.bytes().all(|b| b.is_ascii_graphic() && b != b':') {
            return Err("ungültiger Schlüssel".into());
        }
        let ip = u.ip.map(|i| format!(":{i}")).unwrap_or_default();
        let line = format!("User = {}:{}{ip}", u.name, u.key);
        let all = self.user_lines();
        let old: Vec<usize> = all.iter().filter(|(_, x)| x.name == u.name).map(|(i, _)| *i).collect();
        if let Some((first, again)) = old.split_first() {
            self.lines[*first] = Line::new((line + self.eol()).as_bytes());
            for i in again.iter().rev() {
                self.lines.remove(*i); // the server takes the last one
            }
            return Ok(());
        }
        if self.users().len() >= MAX_USERS {
            return Err(format!("mehr als {MAX_USERS} Clients kann der Server nicht"));
        }
        // behind the last user, else behind the last setting of [Auth]
        let at = all.last().map(|(i, _)| i + 1).or_else(|| self.settings("Auth").map(|(i, _, _)| i + 1).last());
        let header = self.lines.iter().position(|l| section(&l.text).is_some_and(|s| s.trim().eq_ignore_ascii_case("Auth")));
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

    impl Ini {
        fn str(&self) -> String {
            String::from_utf8(self.bytes()).unwrap()
        }
    }

    #[test]
    fn keeps_foreign_bytes() {
        let old = b"# f\xfcr Handy\n[Auth]\nUser = Anna's (alt):k\n";
        let mut i = Ini::parse(old).unwrap();
        assert_eq!(i.bytes(), old);
        i.set_user(&u("Anna's (alt)", "k2")).unwrap(); // a name from the file
        assert_eq!(i.bytes(), b"# f\xfcr Handy\n[Auth]\nUser = Anna's (alt):k2\n");
        assert!(!i.nobody_left() && i.remove_user("Anna's (alt)") && i.nobody_left());
    }

    #[test]
    fn byte_order_mark() {
        assert!(Ini::parse("\u{feff}{\"a\":1}").is_err());
        let old = "\u{feff}[Auth]\nKey = a\n";
        let mut i = Ini::parse(old).unwrap();
        assert!(i.has_global_key());
        i.set_user(&u("x", "k")).unwrap();
        assert_eq!(i.str(), format!("{old}User = x:k\n"));
    }

    #[test]
    fn repeated_name_as_the_server_reads_it() {
        let i = Ini::parse("[Auth]\nUser = nas:k1:10.0.0.9\nUser = b:k\nUser = nas:k2\n").unwrap();
        assert_eq!(i.users(), [User { ip: Some("10.0.0.9".parse().unwrap()), ..u("nas", "k2") }, u("b", "k")]);
        assert_eq!(i.tunnel_ip(), Some("10.0.0.1".parse().unwrap()));
    }

    #[test]
    fn fixed_addresses() {
        let i = Ini::parse("[Interface]\nSubnet = 10.0.0.0/24\n").unwrap();
        for (a, ok) in [("10.0.0.0", false), ("10.0.0.1", false), ("10.0.0.2", true), ("10.0.0.254", true), ("10.0.0.255", false), ("10.0.1.5", false), ("9.9.9.9", false), ("192.168.178.50", false)] {
            assert_eq!(i.check_ip(a.parse().unwrap()).is_ok(), ok, "{a}");
        }
        assert!(Ini::parse("").unwrap().check_ip("10.0.0.7".parse().unwrap()).is_ok());
        assert!(Ini::parse("[Interface]\nSubnet = x\n").unwrap().check_ip("10.0.0.7".parse().unwrap()).is_err());
    }

    fn u(n: &str, k: &str) -> User {
        User { name: n.into(), key: k.into(), ip: None }
    }

    #[test]
    fn reads_like_the_server() {
        let i = Ini::parse(CONF).unwrap();
        assert_eq!(i.str(), CONF);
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
        assert_eq!(i.str(), CONF.replace("10.0.0.9\n", "10.0.0.9\nUser = carol:k3\n"));
        i.set_user(&u("alice", "new")).unwrap();
        assert!(i.str().contains("Key = abc\nUser = alice:new\nMaxClients"));
        assert!(i.remove_user("carol") && !i.remove_user("carol"));
        assert!(!i.remove_user("x")); // not in [Auth]
        let mut twice = Ini::parse("[Auth]\nUser = a:1\nUser = b:1\nUser = a:2\n").unwrap();
        twice.set_user(&u("a", "3")).unwrap();
        assert_eq!(twice.str(), "[Auth]\nUser = a:3\nUser = b:1\n");
        i.set_user(&u("alice", "k1")).unwrap();
        assert_eq!(i.str(), CONF.replace("  user = alice : k1 \n", "User = alice:k1\n"));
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
            assert_eq!(i.str(), to);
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
