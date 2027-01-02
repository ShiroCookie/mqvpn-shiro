//! Who may connect at all: only machines on a network this server is directly
//! attached to, and the tunnel's clients unless that is switched off. Checked
//! before TLS, so an open port on the router leads nowhere.

use std::ffi::CStr;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

#[derive(Debug, Clone)]
pub struct Net {
    dev: String,
    addr: IpAddr,
    mask: IpAddr,
    tun: bool,
}

pub fn plain(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v) => v.to_ipv4_mapped().map_or(ip, IpAddr::V4),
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

pub fn allowed(peer: IpAddr, nets: &[Net], tunnel: bool) -> bool {
    let peer = plain(peer);
    if peer.is_loopback() {
        return true;
    }
    // From one of this machine's own addresses: with TCP boost the server itself
    // opens the connection for a client in the tunnel (EgressAllow).
    if nets.iter().any(|n| n.addr == peer) {
        return tunnel;
    }
    nets.iter().any(|n| {
        // Public IPv6 and link-local are a LAN only beside a private address; on a
        // rented server the neighbours there are strangers.
        let lan = || private(n.addr) || n.addr.is_ipv6() && nets.iter().any(|o| o.dev == n.dev && private(o.addr));
        same_net(peer, n.addr, n.mask) && if n.tun { tunnel } else { lan() }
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
            let dev = CStr::from_ptr(i.ifa_name).to_string_lossy().into_owned();
            let point = i.ifa_flags & libc::IFF_POINTOPOINT as libc::c_uint != 0;
            let tun = point || std::path::Path::new("/sys/class/net").join(&dev).join("tun_flags").exists();
            out.push(Net { dev, addr, mask, tun });
        }
        libc::freeifaddrs(head);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn n(dev: &str, addr: &str, mask: &str, tun: bool) -> Net {
        Net { dev: dev.into(), addr: addr.parse().unwrap(), mask: mask.parse().unwrap(), tun }
    }

    #[test]
    fn only_local() {
        let home = [
            n("eth0", "192.168.178.5", "255.255.255.0", false),
            n("eth0", "2001:db8:1::5", "ffff:ffff:ffff:ffff::", false),
            n("eth0", "fe80::5", "ffff:ffff:ffff:ffff::", false),
            n("mqvpn0", "10.0.0.1", "255.255.255.0", true),
        ];
        let ok = |p: &str, t| allowed(p.parse().unwrap(), &home, t);
        for p in ["127.0.0.1", "::1", "192.168.178.20", "::ffff:192.168.178.20", "2001:db8:1::77"] {
            assert!(ok(p, false), "{p}");
        }
        assert!(ok("10.0.0.7", true) && !ok("10.0.0.7", false));
        for p in ["203.0.113.9", "::ffff:203.0.113.9", "192.168.1.1", "2001:db8:2::1", "10.0.1.7"] {
            assert!(!ok(p, true), "{p}");
        }
        assert!(ok("fe80::9", false));
        // the server dialled for a client in the tunnel
        assert!(ok("192.168.178.5", true) && !ok("192.168.178.5", false) && !ok("2001:db8:1::5", false));
        let rented = [
            n("eth0", "203.0.113.5", "255.255.255.0", false),
            n("eth0", "2001:db8:1::5", "ffff:ffff:ffff:ffff::", false),
            n("eth0", "fe80::5", "ffff:ffff:ffff:ffff::", false),
        ];
        for p in ["203.0.113.9", "2001:db8:1::77", "fe80::9"] {
            assert!(!allowed(p.parse().unwrap(), &rented, true), "{p}");
        }
        assert!(nets().iter().any(|n| n.addr.is_loopback()));
    }
}
