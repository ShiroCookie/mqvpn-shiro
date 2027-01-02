//! Who may connect at all: only machines on a network this server is directly
//! attached to, and mqvpn's own clients unless that is switched off. Other tunnels
//! of this machine (a VPN provider) are full of strangers. Checked before TLS, so an
//! open port on the router leads nowhere.

use std::ffi::CStr;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

#[derive(Debug, Clone)]
pub struct Net {
    dev: String,
    addr: IpAddr,
    mask: IpAddr,
    /// The interface's number, for link-local addresses only: fe80::/64 is on all.
    scope: u32,
    tun: bool,
}

fn plain(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v) => v.to_ipv4_mapped().map_or(ip, IpAddr::V4),
        _ => ip,
    }
}

/// The sender without its port; an IPv4 address inside IPv6 as IPv4.
#[derive(Debug, Clone, Copy)]
pub struct Peer {
    pub ip: IpAddr,
    scope: u32,
}

impl From<SocketAddr> for Peer {
    fn from(a: SocketAddr) -> Peer {
        let scope = match a {
            SocketAddr::V6(v) if v.ip().is_unicast_link_local() => v.scope_id(),
            _ => 0,
        };
        Peer { ip: plain(a.ip()), scope }
    }
}

impl From<IpAddr> for Peer {
    fn from(ip: IpAddr) -> Peer {
        Peer { ip, scope: 0 }
    }
}

/// What counts as one sender for limits: a machine can take any address of its
/// IPv6 /64.
pub fn sender(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(a) => Ipv6Addr::from(u128::from(a) >> 64 << 64).into(),
        _ => ip,
    }
}

fn same_net(a: IpAddr, b: IpAddr, mask: IpAddr) -> bool {
    match (a, b, mask) {
        (IpAddr::V4(a), IpAddr::V4(b), IpAddr::V4(m)) => u32::from(a) & u32::from(m) == u32::from(b) & u32::from(m),
        (IpAddr::V6(a), IpAddr::V6(b), IpAddr::V6(m)) => u128::from(a) & u128::from(m) == u128::from(b) & u128::from(m),
        _ => false,
    }
}

fn private(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => a.is_private(),
        IpAddr::V6(a) => a.is_unique_local(),
    }
}

/// With TCP boost the server itself opens the connection for a client in the
/// tunnel (EgressAllow), from one of its own addresses.
pub fn own(from: Peer, nets: &[Net]) -> bool {
    !from.ip.is_loopback() && nets.iter().any(|n| n.addr == from.ip && n.scope == from.scope)
}

/// Could it come through some tunnel? Then `allowed` needs the right one.
pub fn maybe_tunnel(from: Peer, nets: &[Net]) -> bool {
    own(from, nets) || nets.iter().any(|n| n.tun && n.scope == from.scope && same_net(from.ip, n.addr, n.mask))
}

/// `tunnel`: the server's address in mqvpn's tunnel, None = nobody from there.
pub fn allowed(from: Peer, nets: &[Net], tunnel: Option<Ipv4Addr>) -> bool {
    let peer = from.ip;
    if peer.is_loopback() {
        return true;
    }
    let ours = tunnel.and_then(|t| nets.iter().find(|n| n.tun && n.addr == IpAddr::V4(t))).map(|n| &n.dev);
    if own(from, nets) {
        return ours.is_some();
    }
    nets.iter().any(|n| {
        // Public IPv6 and link-local are a LAN only beside a private address; on a
        // rented server the neighbours there are strangers.
        let lan = || private(n.addr) || n.addr.is_ipv6() && nets.iter().any(|o| o.dev == n.dev && private(o.addr));
        n.scope == from.scope && same_net(peer, n.addr, n.mask) && if n.tun { ours == Some(&n.dev) } else { lan() }
    })
}

/// The addresses of this machine now.
pub fn nets() -> Vec<Net> {
    let mut out = Vec::new();
    unsafe {
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut head) != 0 {
            return out;
        }
        let ip = |sa: *const libc::sockaddr| -> Option<IpAddr> {
            match sa.as_ref()?.sa_family as i32 {
                libc::AF_INET => {
                    Some(Ipv4Addr::from(u32::from_be((*(sa as *const libc::sockaddr_in)).sin_addr.s_addr)).into())
                }
                libc::AF_INET6 => Some(Ipv6Addr::from((*(sa as *const libc::sockaddr_in6)).sin6_addr.s6_addr).into()),
                _ => None,
            }
        };
        let mut p = head;
        while let Some(i) = p.as_ref() {
            p = i.ifa_next;
            let (Some(addr), Some(mask)) = (ip(i.ifa_addr), ip(i.ifa_netmask)) else { continue };
            let scope = match addr {
                IpAddr::V6(a) if a.is_unicast_link_local() => (*(i.ifa_addr as *const libc::sockaddr_in6)).sin6_scope_id,
                _ => 0,
            };
            let dev = CStr::from_ptr(i.ifa_name).to_string_lossy().into_owned();
            let point = i.ifa_flags & libc::IFF_POINTOPOINT as libc::c_uint != 0;
            let tun = point || std::path::Path::new("/sys/class/net").join(&dev).join("tun_flags").exists();
            out.push(Net { dev, addr, mask, scope, tun });
        }
        libc::freeifaddrs(head);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn n(dev: &str, addr: &str, mask: &str, tun: bool) -> Net {
        let scope = if !addr.starts_with("fe80") { 0 } else if tun { 3 } else { 2 };
        Net { dev: dev.into(), addr: addr.parse().unwrap(), mask: mask.parse().unwrap(), scope, tun }
    }

    /// "fe80::9%2": through interface 2.
    fn peer(s: &str) -> Peer {
        let (a, scope) = s.split_once('%').unwrap_or((s, "0"));
        match a.parse().unwrap() {
            IpAddr::V6(v) => SocketAddr::from(std::net::SocketAddrV6::new(v, 1, 0, scope.parse().unwrap())).into(),
            v4 => SocketAddr::new(v4, 1).into(),
        }
    }

    #[test]
    fn one_sender() {
        let s = |a: &str| sender(a.parse().unwrap()).to_string();
        assert_eq!((s("2001:db8:1:2:3::4"), s("10.0.0.7")), ("2001:db8:1:2::".into(), "10.0.0.7".into()));
    }

    #[test]
    fn only_local() {
        let home = [
            n("eth0", "192.168.178.5", "255.255.255.0", false),
            n("eth0", "2001:db8:1::5", "ffff:ffff:ffff:ffff::", false),
            n("eth0", "fe80::5", "ffff:ffff:ffff:ffff::", false),
            n("mqvpn0", "10.0.0.1", "255.255.255.0", true),
            n("mqvpn0", "fe80::1", "ffff:ffff:ffff:ffff::", true),
            n("tun0", "10.8.0.5", "255.255.0.0", true), // a VPN provider
        ];
        let ip = Some(Ipv4Addr::new(10, 0, 0, 1));
        let ok = |p: &str, t: bool| allowed(peer(p), &home, ip.filter(|_| t));
        assert!(!ok("10.8.3.9", true) && maybe_tunnel(peer("10.8.3.9"), &home) && !maybe_tunnel(peer("203.0.113.9"), &home));
        for p in ["127.0.0.1", "::1", "192.168.178.20", "::ffff:192.168.178.20", "2001:db8:1::77"] {
            assert!(ok(p, false), "{p}");
        }
        assert!(ok("10.0.0.7", true) && !ok("10.0.0.7", false));
        for p in ["203.0.113.9", "::ffff:203.0.113.9", "192.168.1.1", "2001:db8:2::1", "10.0.1.7"] {
            assert!(!ok(p, true), "{p}");
        }
        assert!(ok("fe80::9%2", false) && ok("fe80::9%3", true) && !ok("fe80::9%3", false));
        // the server dialled for a client in the tunnel
        assert!(ok("192.168.178.5", true) && !ok("192.168.178.5", false) && !ok("2001:db8:1::5", false));
        let rented = [
            n("eth0", "203.0.113.5", "255.255.255.0", false),
            n("eth0", "2001:db8:1::5", "ffff:ffff:ffff:ffff::", false),
            n("eth0", "fe80::5", "ffff:ffff:ffff:ffff::", false),
            n("mqvpn0", "10.0.0.1", "255.255.255.0", true),
            n("mqvpn0", "fe80::1", "ffff:ffff:ffff:ffff::", true),
        ];
        for p in ["203.0.113.9", "2001:db8:1::77", "fe80::9%2"] {
            assert!(!allowed(peer(p), &rented, ip), "{p}");
        }
        assert!(nets().iter().any(|n| n.addr.is_loopback()));
    }
}
