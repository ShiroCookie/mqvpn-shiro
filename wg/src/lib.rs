//! mqvpn_wg: one WireGuard peer session (boringtun's Noise state machine)
//! behind a small C ABI. The mqvpn client's WireGuard gateway
//! (src/wg_gateway.c) owns the UDP socket, the NAT and the timers; this only
//! encrypts, decrypts and runs the handshake.
//!
//! Results: return value = bytes written to `dst`, `*op` says what they are:
//!   0 done (nothing to send), 1 send to the peer (network),
//!   4 IPv4 packet for the tunnel, 6 IPv6 packet for the tunnel, 2 error.
//! After op 1 from decap, call decap again with an empty datagram until op 0:
//! boringtun queues packets while a handshake completes.

use boringtun::noise::{Tunn, TunnResult};
use boringtun::x25519::{PublicKey, StaticSecret};
use std::os::raw::c_int;

pub struct WgPeer(Tunn);

fn result(r: TunnResult, op: *mut c_int) -> usize {
    let (code, n) = match r {
        TunnResult::Done => (0, 0),
        TunnResult::Err(_) => (2, 0),
        TunnResult::WriteToNetwork(b) => (1, b.len()),
        TunnResult::WriteToTunnelV4(b, _) => (4, b.len()),
        TunnResult::WriteToTunnelV6(b, _) => (6, b.len()),
    };
    if !op.is_null() {
        unsafe { *op = code };
    }
    n
}

/// Public key for a 32-byte private key (clamped as X25519 requires).
#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_public_key(private: *const u8, public_out: *mut u8) {
    let mut k = [0u8; 32];
    k.copy_from_slice(std::slice::from_raw_parts(private, 32));
    let p = PublicKey::from(&StaticSecret::from(k));
    std::ptr::copy_nonoverlapping(p.as_bytes().as_ptr(), public_out, 32);
}

/// New session: our private key, the peer's public key, optional preshared
/// key (NULL = none), persistent keepalive in seconds (0 = off) and a local
/// index (24 bits, unique per peer: it routes the peer's packets back).
#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_new(
    private: *const u8,
    peer_public: *const u8,
    psk: *const u8,
    keepalive_s: u16,
    index: u32,
) -> *mut WgPeer {
    let mut k = [0u8; 32];
    k.copy_from_slice(std::slice::from_raw_parts(private, 32));
    let mut p = [0u8; 32];
    p.copy_from_slice(std::slice::from_raw_parts(peer_public, 32));
    let psk = if psk.is_null() {
        None
    } else {
        let mut s = [0u8; 32];
        s.copy_from_slice(std::slice::from_raw_parts(psk, 32));
        Some(s)
    };
    let t = Tunn::new(
        StaticSecret::from(k),
        PublicKey::from(p),
        psk,
        if keepalive_s == 0 { None } else { Some(keepalive_s) },
        index & 0x00ff_ffff,
        None,
    );
    Box::into_raw(Box::new(WgPeer(t)))
}

#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_free(t: *mut WgPeer) {
    if !t.is_null() {
        drop(Box::from_raw(t));
    }
}

/// IP packet from the tunnel → datagram for the peer (op 1), or queued while
/// a handshake starts (the handshake initiation comes back as op 1).
#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_encap(
    t: *mut WgPeer,
    src: *const u8,
    len: usize,
    dst: *mut u8,
    cap: usize,
    op: *mut c_int,
) -> usize {
    let t = &mut (*t).0;
    let src = std::slice::from_raw_parts(src, len);
    let dst = std::slice::from_raw_parts_mut(dst, cap);
    result(t.encapsulate(src, dst), op)
}

/// Datagram from the peer → IP packet (op 4/6), handshake reply (op 1), …
#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_decap(
    t: *mut WgPeer,
    src: *const u8,
    len: usize,
    dst: *mut u8,
    cap: usize,
    op: *mut c_int,
) -> usize {
    let t = &mut (*t).0;
    let src = if len == 0 { &[][..] } else { std::slice::from_raw_parts(src, len) };
    let dst = std::slice::from_raw_parts_mut(dst, cap);
    result(t.decapsulate(None, src, dst), op)
}

/// Timers (handshake retry, rekey, keepalive); call about once a second.
#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_tick(t: *mut WgPeer, dst: *mut u8, cap: usize, op: *mut c_int) -> usize {
    let t = &mut (*t).0;
    let dst = std::slice::from_raw_parts_mut(dst, cap);
    result(t.update_timers(dst), op)
}

/// Seconds since the last completed handshake, -1 = never.
#[no_mangle]
pub unsafe extern "C" fn mqvpn_wgc_handshake_age_s(t: *const WgPeer) -> i64 {
    match (*t).0.stats().0 {
        Some(d) => d.as_secs() as i64,
        None => -1,
    }
}
