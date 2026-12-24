//! One GUI per desktop session: a second start hands its wish to the running
//! one (show the window, connect) and ends. Two of them would fight over the
//! same tunnel device, settings and history files.

use crate::tray::TrayCmd;
use std::io::{Read, Write};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::mpsc::Sender;
use std::time::{Duration, Instant};

fn socket_path() -> Option<PathBuf> {
    std::env::var_os("XDG_RUNTIME_DIR").map(|d| PathBuf::from(d).join("mqvpn-gui.sock"))
}

pub enum Start {
    /// We are the one; the listener is None without a runtime directory.
    First(Option<UnixListener>),
    /// Another one runs and got the message.
    Handed,
}

/// `replace`: restart after an update, the old one is about to end – wait for it.
pub fn start(wish: &str, replace: bool) -> Start {
    match socket_path() {
        Some(p) => start_at(&p, wish, if replace { Duration::from_secs(15) } else { Duration::ZERO }),
        None => Start::First(None),
    }
}

fn start_at(path: &Path, wish: &str, wait: Duration) -> Start {
    let until = Instant::now() + wait;
    while let Ok(mut s) = UnixStream::connect(path) {
        if Instant::now() >= until {
            return match s.write_all(wish.as_bytes()) {
                Ok(()) => Start::Handed,
                Err(_) => Start::First(None),
            };
        }
        std::thread::sleep(Duration::from_millis(200));
    }
    let _ = std::fs::remove_file(path); // left by a crash: nobody answers
    Start::First(UnixListener::bind(path).map_err(|e| eprintln!("mqvpn-gui: {}: {e}", path.display())).ok())
}

/// Passes the wishes of later starts on as tray commands.
pub fn listen(l: UnixListener, tx: Sender<TrayCmd>) {
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let _ = s.set_read_timeout(Some(Duration::from_secs(1)));
            let mut b = [0u8; 16];
            let n = s.read(&mut b).unwrap_or(0);
            let cmd = match &b[..n] {
                b"show" => TrayCmd::ShowWindow,
                b"connect" => TrayCmd::Connect,
                _ => continue, // "none" (--tray), or just looking whether we live
            };
            if tx.send(cmd).is_err() {
                return;
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn second_start_hands_over_and_a_dead_socket_does_not_block() {
        let p = std::env::temp_dir().join(format!("mqvpn-gui-test-{}.sock", std::process::id()));
        let _ = std::fs::remove_file(&p);
        let Start::First(Some(l)) = start_at(&p, "show", Duration::ZERO) else { panic!("not first") };
        let (tx, rx) = std::sync::mpsc::channel();
        assert!(matches!(start_at(&p, "show", Duration::ZERO), Start::Handed));
        listen(l, tx);
        assert!(matches!(rx.recv_timeout(Duration::from_secs(2)), Ok(TrayCmd::ShowWindow)));
        // a crashed one leaves the file, but nobody listens
        let q = p.with_extension("dead");
        let _ = std::fs::remove_file(&q);
        drop(UnixListener::bind(&q).unwrap());
        assert!(matches!(start_at(&q, "show", Duration::ZERO), Start::First(Some(_))));
        let _ = (std::fs::remove_file(&p), std::fs::remove_file(&q));
    }
}
