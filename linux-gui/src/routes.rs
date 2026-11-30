//! Split tunnel: the list of networks sent through the tunnel
//! ("192.168.178.0/24, 10.20.0.0/16, 2001:db8::/48, 1.2.3.4").

use std::fmt;
use std::net::IpAddr;
use std::process::Command;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Net {
    pub addr: IpAddr,
    pub prefix: u8,
}

impl fmt::Display for Net {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}/{}", self.addr, self.prefix)
    }
}

impl Net {
    /// Parses "a.b.c.d[/n]" or an IPv6 equivalent; host bits are cleared
    /// (`ip route` refuses 192.168.1.5/24).
    pub fn parse(s: &str) -> Result<Net, String> {
        let (a, p) = match s.split_once('/') {
            Some((a, p)) => (a, Some(p)),
            None => (s, None),
        };
        let addr: IpAddr = a.parse().map_err(|_| format!("„{s}“ ist keine IP-Adresse"))?;
        let max = if addr.is_ipv4() { 32 } else { 128 };
        let prefix = match p {
            Some(p) => p.parse::<u8>().ok().filter(|v| *v <= max).ok_or(format!("„{s}“: Präfix 0–{max}"))?,
            None => max,
        };
        if prefix == 0 {
            return Err(format!("„{s}“ wäre der gesamte Verkehr – dafür die Liste leer lassen"));
        }
        Ok(Net { addr: mask(addr, prefix), prefix })
    }

    pub fn contains(&self, ip: &IpAddr) -> bool {
        ip.is_ipv4() == self.addr.is_ipv4() && mask(*ip, self.prefix) == self.addr
    }
}

fn mask(addr: IpAddr, prefix: u8) -> IpAddr {
    match addr {
        IpAddr::V4(a) => {
            let m = if prefix == 0 { 0 } else { u32::MAX << (32 - prefix as u32) };
            IpAddr::V4((u32::from(a) & m).into())
        }
        IpAddr::V6(a) => {
            let m = if prefix == 0 { 0 } else { u128::MAX << (128 - prefix as u32) };
            IpAddr::V6((u128::from(a) & m).into())
        }
    }
}

/// Splits on commas, semicolons and whitespace; empty text = no split tunnel.
pub fn parse_list(s: &str) -> Result<Vec<Net>, String> {
    let mut out: Vec<Net> = Vec::new();
    for part in s.split(|c: char| c == ',' || c == ';' || c.is_whitespace()).filter(|p| !p.is_empty()) {
        let n = Net::parse(part)?;
        if !out.contains(&n) {
            out.push(n);
        }
    }
    Ok(out)
}

/// Adds (or refreshes) the routes on the tunnel device. Returns errors as text.
pub fn apply(nets: &[Net], dev: &str) -> Vec<String> {
    let mut errs = Vec::new();
    for n in nets {
        let fam = if n.addr.is_ipv4() { "-4" } else { "-6" };
        let r = Command::new("ip")
            .args([fam, "route", "replace", &n.to_string(), "dev", dev])
            .output();
        match r {
            Ok(o) if o.status.success() => {}
            Ok(o) => errs.push(format!("{n}: {}", String::from_utf8_lossy(&o.stderr).trim())),
            Err(e) => errs.push(format!("{n}: {e}")),
        }
    }
    errs
}

/// Are all routes present on `dev`? (cheap check for the periodic refresh)
pub fn present(nets: &[Net], dev: &str) -> bool {
    let show = |fam: &str| {
        Command::new("ip")
            .args([fam, "route", "show", "dev", dev])
            .output()
            .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
            .unwrap_or_default()
    };
    let (v4, v6) = (show("-4"), show("-6"));
    nets.iter().all(|n| {
        let table = if n.addr.is_ipv4() { &v4 } else { &v6 };
        let full = n.to_string();
        // `ip` prints host routes without "/32" / "/128"
        let host = n.addr.to_string();
        table.lines().any(|l| {
            let first = l.split_whitespace().next().unwrap_or("");
            first == full || ((n.prefix == 32 || n.prefix == 128) && first == host)
        })
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_normalizes() {
        let l = parse_list("192.168.178.5/24, 10.20.0.0/16;1.2.3.4\n2001:db8::1/48  192.168.178.0/24").unwrap();
        let s: Vec<String> = l.iter().map(|n| n.to_string()).collect();
        assert_eq!(s, ["192.168.178.0/24", "10.20.0.0/16", "1.2.3.4/32", "2001:db8::/48"]);
        assert!(parse_list("").unwrap().is_empty());
    }

    #[test]
    fn rejects_bad_input() {
        assert!(parse_list("192.168.1.0/33").is_err());
        assert!(parse_list("heimnetz").is_err());
        assert!(parse_list("0.0.0.0/0").is_err());
    }

    #[test]
    fn contains() {
        let n = Net::parse("192.168.178.0/24").unwrap();
        assert!(n.contains(&"192.168.178.1".parse().unwrap()));
        assert!(!n.contains(&"192.168.179.1".parse().unwrap()));
        assert!(!n.contains(&"::1".parse().unwrap()));
    }
}
