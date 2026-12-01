// SPDX-License-Identifier: Apache-2.0
//! JNI core of the tablet proxy app ("mqvpn Proxy").
//!
//! Everything the device sends goes into a VpnService TUN; tun2proxy turns the
//! packets back into TCP connections and UDP datagrams and sends them through
//! the phone's SOCKS5 proxy (mqvpn app, hotspot side). Kotlin only builds the
//! TUN and calls these four functions:
//!
//! - `run(args, mtu)`   blocks until `stop()`; args = tun2proxy command line
//! - `stop()`
//! - `traffic()`        [tx, rx] bytes since start
//! - `log()`            last log lines (newest last)

use jni_sys::{jclass, jint, jlongArray, jsize, jstring, JNIEnv, JNI_FALSE};
use std::collections::VecDeque;
use std::ffi::{c_char, c_int, c_ushort, c_void, CStr, CString};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use tun2proxy as _; // link the crate: its #[no_mangle] C API is used below

#[repr(C)]
struct TrafficStatus {
    tx: u64,
    rx: u64,
}

extern "C" {
    fn tun2proxy_run_with_cli_args(cli_args: *const c_char, tun_mtu: c_ushort, packet_information: bool) -> c_int;
    fn tun2proxy_stop() -> c_int;
    fn tun2proxy_set_traffic_status_callback(
        send_interval_secs: u32,
        callback: Option<unsafe extern "C" fn(*const TrafficStatus, *mut c_void)>,
        ctx: *mut c_void,
    );
    fn tun2proxy_set_log_callback(callback: Option<unsafe extern "C" fn(c_int, *const c_char, *mut c_void)>, ctx: *mut c_void);
}

static TX: AtomicU64 = AtomicU64::new(0);
static RX: AtomicU64 = AtomicU64::new(0);
static LOG: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());
const LOG_KEEP: usize = 60;

fn push_log(line: String) {
    if let Ok(mut l) = LOG.lock() {
        if l.len() >= LOG_KEEP {
            l.pop_front();
        }
        l.push_back(line);
    }
}

unsafe extern "C" fn on_traffic(s: *const TrafficStatus, _: *mut c_void) {
    if let Some(s) = unsafe { s.as_ref() } {
        TX.store(s.tx, Ordering::Relaxed);
        RX.store(s.rx, Ordering::Relaxed);
    }
}

unsafe extern "C" fn on_log(level: c_int, msg: *const c_char, _: *mut c_void) {
    if msg.is_null() {
        return;
    }
    let m = unsafe { CStr::from_ptr(msg) }.to_string_lossy();
    let tag = match level {
        1 => "E",
        2 => "W",
        3 => "I",
        _ => "D",
    };
    push_log(format!("{tag} {m}"));
}

unsafe fn jstr(env: *mut JNIEnv, s: jstring) -> Option<String> {
    if s.is_null() {
        return None;
    }
    let f = unsafe { &**env };
    let p = unsafe { (f.GetStringUTFChars?)(env, s, std::ptr::null_mut()) };
    if p.is_null() {
        return None;
    }
    let out = unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned();
    unsafe { (f.ReleaseStringUTFChars?)(env, s, p) };
    Some(out)
}

/// Blocks while the proxy runs. Returns tun2proxy's exit code (0 = stopped).
#[no_mangle]
pub unsafe extern "C" fn Java_org_mqvpn_tabproxy_Native_run(env: *mut JNIEnv, _: jclass, args: jstring, mtu: jint) -> jint {
    let Some(a) = (unsafe { jstr(env, args) }) else { return -1 };
    let Ok(c) = CString::new(a) else { return -1 };
    TX.store(0, Ordering::Relaxed);
    RX.store(0, Ordering::Relaxed);
    if let Ok(mut l) = LOG.lock() {
        l.clear();
    }
    unsafe {
        tun2proxy_set_traffic_status_callback(1, Some(on_traffic), std::ptr::null_mut());
        tun2proxy_set_log_callback(Some(on_log), std::ptr::null_mut());
    }
    push_log("I start".into());
    let rc = unsafe { tun2proxy_run_with_cli_args(c.as_ptr(), mtu.clamp(576, 65535) as c_ushort, false) };
    push_log(format!("I stopped (rc={rc})"));
    rc
}

#[no_mangle]
pub unsafe extern "C" fn Java_org_mqvpn_tabproxy_Native_stop(_: *mut JNIEnv, _: jclass) -> jint {
    unsafe { tun2proxy_stop() }
}

/// [tx, rx] bytes through the proxy since `run`.
#[no_mangle]
pub unsafe extern "C" fn Java_org_mqvpn_tabproxy_Native_traffic(env: *mut JNIEnv, _: jclass) -> jlongArray {
    let f = unsafe { &**env };
    let Some(new) = f.NewLongArray else { return std::ptr::null_mut() };
    let Some(set) = f.SetLongArrayRegion else { return std::ptr::null_mut() };
    let arr = unsafe { new(env, 2) };
    if arr.is_null() {
        return arr;
    }
    let v = [TX.load(Ordering::Relaxed) as i64, RX.load(Ordering::Relaxed) as i64];
    unsafe { set(env, arr, 0, 2 as jsize, v.as_ptr()) };
    arr
}

/// The last log lines, newline separated.
#[no_mangle]
pub unsafe extern "C" fn Java_org_mqvpn_tabproxy_Native_log(env: *mut JNIEnv, _: jclass) -> jstring {
    let text = LOG.lock().map(|l| l.iter().cloned().collect::<Vec<_>>().join("\n")).unwrap_or_default();
    let c = CString::new(text.replace('\0', " ")).unwrap_or_default();
    let f = unsafe { &**env };
    match f.NewStringUTF {
        Some(n) => unsafe { n(env, c.as_ptr()) },
        None => std::ptr::null_mut(),
    }
}

#[allow(dead_code)]
const _UNUSED: u8 = JNI_FALSE;
