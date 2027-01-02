//! mqvpn-webui: a small local web page for the mqvpn server. `serve` is the web
//! half without rights, `helper` the root half. See docs/webui-plan.md.

mod auth;
mod control;
mod helper;
mod http;
mod ini;
mod local;
#[allow(dead_code)]
#[path = "../../linux-gui/src/update.rs"]
mod update;
mod web;

use auth::Settings;
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, PrivateKeyDer};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

const USAGE: &str = "mqvpn-webui serve [--listen [::]:8444] [--state DIR] [--cert PEM --key PEM] [--helper SOCKET]
mqvpn-webui helper --user NAME [--config INI] [--mqvpn FILE] [--socket PATH]
mqvpn-webui set-password [--state DIR]   (reads the password from standard input)
mqvpn-webui new-password                 (prints a random one)
mqvpn-webui update-script                (prints the built-in mqvpn-server-update.sh)
mqvpn-webui --version";

fn tls(cert: &Path, key: &Path) -> Result<Arc<rustls::ServerConfig>, String> {
    let bad = |p: &Path, e: &dyn std::fmt::Display| format!("{}: {e}", p.display());
    let chain: Vec<CertificateDer<'static>> =
        CertificateDer::pem_file_iter(cert).and_then(|i| i.collect()).map_err(|e| bad(cert, &e))?;
    let key = PrivateKeyDer::from_pem_file(key).map_err(|e| bad(key, &e))?;
    // ring as in the Linux app; aws-lc-rs would need a C toolchain for one local page
    #[allow(deprecated)]
    let p = Arc::new(rustls::crypto::ring::default_provider());
    let c = rustls::ServerConfig::builder_with_provider(p)
        .with_safe_default_protocol_versions()
        .map_err(|e| e.to_string())?
        .with_no_client_auth()
        .with_single_cert(chain, key)
        .map_err(|e| bad(cert, &e))?;
    Ok(Arc::new(c))
}

fn uid_of(user: &str) -> Result<u32, String> {
    let n = std::ffi::CString::new(user).map_err(|e| e.to_string())?;
    let p = unsafe { libc::getpwnam(n.as_ptr()) };
    if p.is_null() { Err(format!("Benutzer {user} gibt es nicht")) } else { Ok(unsafe { (*p).pw_uid }) }
}

fn run() -> Result<(), String> {
    let mut args = std::env::args().skip(1);
    let cmd = args.next().unwrap_or_default();
    let mut o: HashMap<String, String> = HashMap::new();
    while let Some(k) = args.next() {
        let v = args.next().ok_or(format!("{k}: Wert fehlt"))?;
        o.insert(k, v);
    }
    let mut take = |k: &str, d: &str| o.remove(k).unwrap_or_else(|| d.to_string());
    match &cmd[..] {
        "--version" => {
            let t = update::RELEASE;
            println!("mqvpn-webui {}", if t.is_empty() { env!("CARGO_PKG_VERSION") } else { t });
            Ok(())
        }
        "new-password" => {
            let r = auth::random(10);
            println!("{}", r.as_bytes().chunks(5).map(|c| std::str::from_utf8(c).unwrap()).collect::<Vec<_>>().join("-"));
            Ok(())
        }
        "update-script" => {
            print!("{}", helper::SCRIPT);
            Ok(())
        }
        "set-password" => {
            let dir = PathBuf::from(take("--state", "/var/lib/mqvpn-webui"));
            let mut p = String::new();
            std::io::stdin().read_line(&mut p).map_err(|e| e.to_string())?;
            let mut s = Settings::load(&dir)?;
            s.set_password(p.trim_end_matches(['\r', '\n']))?;
            s.save(&dir)
        }
        "helper" => {
            let env = helper::Env {
                conf: take("--config", "/etc/mqvpn/server.conf").into(),
                mqvpn: take("--mqvpn", "/usr/local/bin/mqvpn").into(),
                webui: take("--webui", "/usr/local/bin/mqvpn-webui").into(),
                work: take("--work", "/var/lib/mqvpn-webui-update").into(),
            };
            let uids = [0, uid_of(&take("--user", "mqvpn-webui"))?];
            let sock = take("--socket", "");
            helper::serve(helper::Helper::new(env), (!sock.is_empty()).then(|| Path::new(&sock)), &uids)
        }
        "serve" => {
            // gives the 19 MB of a password check back at once, in whichever thread it ran
            #[cfg(target_env = "gnu")]
            unsafe {
                libc::mallopt(libc::M_MMAP_THRESHOLD, 1 << 20);
            }
            let state = PathBuf::from(take("--state", "/var/lib/mqvpn-webui"));
            let c = tls(Path::new(&take("--cert", "/etc/mqvpn-webui/cert.pem")), Path::new(&take("--key", "/etc/mqvpn-webui/key.pem")))?;
            let at = take("--listen", "[::]:8444");
            // a machine without IPv6
            let l = std::net::TcpListener::bind(&at)
                .or_else(|e| at.strip_prefix("[::]").map_or(Err(e), |p| std::net::TcpListener::bind(format!("0.0.0.0{p}"))))
                .map_err(|e| format!("{at}: {e}"))?;
            let s = Settings::load(&state)?;
            if s.password.is_empty() {
                return Err("noch kein Passwort: mqvpn-webui set-password".into());
            }
            let hostname = std::fs::read_to_string("/proc/sys/kernel/hostname").unwrap_or_default();
            let w = web::Web {
                state,
                helper: take("--helper", "/run/mqvpn-webui.sock").into(),
                settings: Mutex::new(s),
                sessions: Mutex::default(),
                login: Mutex::default(),
                control: Mutex::default(),
                tunnel: Mutex::default(),
                hostname: hostname.trim().split('.').next().unwrap_or("").to_string(),
            };
            eprintln!("mqvpn-webui: https://{}", l.local_addr().map_err(|e| e.to_string())?);
            Arc::new(w).serve(l, c)
        }
        _ => Err(USAGE.into()),
    }
}

fn main() {
    if let Err(e) = run() {
        eprintln!("{e}");
        std::process::exit(1);
    }
}
