//! Kill switch while mqvpn is not running: mqvpn blocks traffic outside the
//! tunnel itself, but only from just before its first connect until it exits.
//! Restarts (new interface, changed settings), the wait before a retry and
//! "no line" would leave gaps, so the supervisor keeps its own chain from
//! Apply to Stop.
//!
//! mqvpn puts its chain in front of ours and decides there, so while it runs
//! nothing here matters. Alone, ours lets through: loopback, the tunnel, root's
//! packets to the server port (the client connecting), DNS (the client must
//! look up the server; a resolver that only does DNS over HTTPS needs the server
//! as an IP address) and the ICMPv6 a link needs. The rest is dropped.

use std::process::{Command, Stdio};

const CHAIN: &str = "MQVPN-GUI-KS";
/// Router/neighbour discovery and MLD, as in mqvpn's killswitch.c.
const ICMP6_LINK: [&str; 5] = ["133", "135", "136", "131", "143"];

fn rules(v6: bool, tun: &str, port: u16) -> Vec<Vec<String>> {
    let port = port.to_string();
    let mut r: Vec<Vec<&str>> = vec![
        vec!["-o", "lo", "-j", "ACCEPT"],
        vec!["-o", tun, "-j", "ACCEPT"],
        vec!["-p", "udp", "--dport", &port, "-m", "owner", "--uid-owner", "0", "-j", "ACCEPT"],
        vec!["-p", "udp", "--dport", "53", "-j", "ACCEPT"],
        vec!["-p", "tcp", "--dport", "53", "-j", "ACCEPT"],
        vec!["-p", "udp", "--dport", "853", "-j", "ACCEPT"], // DNS over QUIC / TLS
        vec!["-p", "tcp", "--dport", "853", "-j", "ACCEPT"],
    ];
    if v6 {
        r.extend(ICMP6_LINK.iter().map(|t| vec!["-p", "ipv6-icmp", "--icmpv6-type", *t, "-j", "ACCEPT"]));
    }
    r.push(vec!["-j", "DROP"]);
    r.into_iter().map(|l| l.into_iter().map(String::from).collect()).collect()
}

fn run(ipt: &str, args: &[&str]) -> Result<(), String> {
    let o = Command::new(ipt)
        .args(["-w", "5"])
        .args(args)
        .stdin(Stdio::null())
        .output()
        .map_err(|e| format!("{ipt}: {e}"))?;
    if o.status.success() {
        Ok(())
    } else {
        Err(format!("{ipt}: {}", String::from_utf8_lossy(&o.stderr).trim()))
    }
}

fn families() -> Vec<(&'static str, bool)> {
    let mut f = vec![("iptables", false)];
    if std::path::Path::new("/proc/net/if_inet6").exists() {
        f.push(("ip6tables", true));
    }
    f
}

#[derive(Default)]
pub struct Guard {
    /// (tun, port) the chain was built for.
    active: Option<(String, u16)>,
}

impl Guard {
    pub fn active(&self) -> bool {
        self.active.is_some()
    }

    /// Blocks (or keeps blocking); true = newly set up. Complete before OUTPUT
    /// jumps to it. A chain a firewall reload threw out is put back.
    pub fn block(&mut self, tun: &str, port: u16) -> Result<bool, String> {
        let want = (tun.to_string(), port);
        let fams = families();
        if self.active.as_ref() == Some(&want)
            && fams.iter().all(|(ipt, _)| run(ipt, &["-C", "OUTPUT", "-j", CHAIN]).is_ok())
        {
            return Ok(false);
        }
        self.open();
        for (ipt, v6) in fams {
            let r = run(ipt, &["-N", CHAIN]).and_then(|_| {
                for rule in rules(v6, tun, port) {
                    let mut a = vec!["-A", CHAIN];
                    a.extend(rule.iter().map(String::as_str));
                    run(ipt, &a)?;
                }
                // last in OUTPUT's own order does not matter: mqvpn inserts itself first
                run(ipt, &["-I", "OUTPUT", "-j", CHAIN])
            });
            if let Err(e) = r {
                self.open();
                return Err(e);
            }
        }
        self.active = Some(want);
        Ok(true)
    }

    /// Removes the chain, also one a killed supervisor left behind. True = we had one.
    pub fn open(&mut self) -> bool {
        for (ipt, _) in families() {
            while run(ipt, &["-D", "OUTPUT", "-j", CHAIN]).is_ok() {}
            let _ = run(ipt, &["-F", CHAIN]);
            let _ = run(ipt, &["-X", CHAIN]);
        }
        self.active.take().is_some()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_client_reaches_the_server_and_the_rest_is_dropped() {
        for v6 in [false, true] {
            let r: Vec<String> = rules(v6, "mqvpn0", 8443).iter().map(|l| l.join(" ")).collect();
            assert!(r.contains(&"-p udp --dport 8443 -m owner --uid-owner 0 -j ACCEPT".to_string()));
            assert!(r.contains(&"-o mqvpn0 -j ACCEPT".to_string()));
            assert_eq!(r.last().unwrap(), "-j DROP");
            assert_eq!(r.iter().filter(|l| l.contains("icmpv6-type")).count(), if v6 { 5 } else { 0 });
        }
    }
}
