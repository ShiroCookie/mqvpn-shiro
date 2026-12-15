//! GUI side of the supervisor connection: starts `mqvpn-gui supervise` as
//! root (pkexec, once per GUI session) and exchanges JSON lines with it.

use crate::config::Settings;
use crate::supervisor::{Cmd, Event};
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::{Arc, Mutex};

pub struct SupervisorClient {
    child: Child,
    stdin: Option<ChildStdin>,
    events: Arc<Mutex<Vec<Event>>>,
}

impl SupervisorClient {
    pub fn spawn() -> Result<Self, String> {
        let exe = std::env::current_exe().map_err(|e| e.to_string())?;
        let mut cmd = if unsafe { libc::geteuid() } == 0 {
            Command::new(&exe)
        } else {
            let mut c = Command::new("pkexec");
            c.arg(&exe);
            c
        };
        cmd.arg("supervise").stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
        let mut child = cmd.spawn().map_err(|e| format!("pkexec: {e} (Paket polkit/pkexec installiert?)"))?;
        let stdin = child.stdin.take().ok_or("stdin")?;
        let events = Arc::new(Mutex::new(Vec::new()));

        let out = child.stdout.take().ok_or("stdout")?;
        let ev = events.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(out).lines().map_while(Result::ok) {
                if let Ok(e) = serde_json::from_str::<Event>(&line) {
                    ev.lock().unwrap().push(e);
                }
            }
        });
        let err = child.stderr.take().ok_or("stderr")?;
        let ev = events.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(err).lines().map_while(Result::ok) {
                ev.lock().unwrap().push(Event::Log { line: format!("[supervisor] {line}") });
            }
        });
        Ok(Self { child, stdin: Some(stdin), events })
    }

    fn send(&mut self, c: &Cmd) -> Result<(), String> {
        let line = serde_json::to_string(c).unwrap();
        let stdin = self.stdin.as_mut().ok_or("closed")?;
        writeln!(stdin, "{line}").and_then(|_| stdin.flush()).map_err(|e| e.to_string())
    }

    pub fn apply(&mut self, s: &Settings) -> Result<(), String> {
        self.send(&Cmd::Apply { settings: s.clone() })
    }

    pub fn update(&mut self, a: &crate::update::Available) -> Result<(), String> {
        self.send(&Cmd::Update { update: a.clone() })
    }

    pub fn stop(&mut self) -> Result<(), String> {
        self.send(&Cmd::Stop)
    }

    pub fn drain(&self) -> Vec<Event> {
        std::mem::take(&mut *self.events.lock().unwrap())
    }

    /// Exit status once the supervisor is gone (pkexec refused, crashed, …).
    pub fn exited(&mut self) -> Option<std::process::ExitStatus> {
        self.child.try_wait().ok().flatten()
    }
}

impl Drop for SupervisorClient {
    fn drop(&mut self) {
        // closing stdin makes the supervisor stop mqvpn and exit
        let _ = self.stop();
        drop(self.stdin.take());
        // give it a moment to tear down routes/DNS cleanly
        for _ in 0..80 {
            if self.child.try_wait().ok().flatten().is_some() {
                return;
            }
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
    }
}
