//! The root half: a fixed set of commands on a Unix socket, for the web half
//! only. It changes the INI, tells the running server, makes links and installs
//! updates. systemd starts it on the first connection; it leaves when idle.

use crate::control::{self, Error};
use crate::ini::{check_name, Ini, User};
use crate::update::{self, Available, Progress};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::Ipv4Addr;
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::fs::{fchown, DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const IDLE: Duration = Duration::from_secs(60);
const SERVER_ASSET: &str = "mqvpn-linux-x86_64";
const WEBUI_ASSET: &str = "mqvpn-webui-linux-x86_64";
/// Swaps the server's program and puts the old one back if the new one does not
/// start. Built in, so the release signature covers it.
pub const SCRIPT: &str = include_str!("../../homelab/mqvpn-server-update.sh");

#[derive(Debug, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case", deny_unknown_fields)]
pub enum Req {
    Info {},
    Clients {},
    Add { name: String, ip: Option<Ipv4Addr> },
    Remove { name: String },
    /// A new key; the old one stops working at once.
    Renew { name: String },
    /// `name` None = the key all devices share. `host` = HOST or HOST:PORT.
    Link { name: Option<String>, host: Option<String> },
    UpdateCheck {},
    UpdateStart {},
    UpdateState {},
    Rollback {},
}

pub struct Env {
    pub conf: PathBuf,
    pub mqvpn: PathBuf,
    /// This program as installed; replaced by an update.
    pub webui: PathBuf,
    pub work: PathBuf,
}

#[derive(Default, Clone, Serialize)]
pub struct Upd {
    /// checking, loading, installing or "" when nothing runs
    phase: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    progress: Option<Progress>,
    available: Option<Available>,
    /// How the last check or update ended.
    note: String,
    failed: bool,
}

pub struct Helper {
    env: Env,
    upd: Mutex<Upd>,
    /// This program was replaced then.
    replaced: Mutex<Option<Instant>>,
}

/// The INI as it is and a way to put a new text in its place.
struct Conf {
    path: PathBuf,
    text: Vec<u8>,
}

impl Conf {
    fn read(p: &Path) -> Result<Conf, String> {
        let path = fs::canonicalize(p).map_err(|e| format!("{}: {e}", p.display()))?;
        let text = fs::read(&path).map_err(|e| format!("{}: {e}", path.display()))?;
        Ok(Conf { path, text })
    }

    /// Whole file or nothing: written beside it, then renamed. Keeps owner and mode.
    fn write(&self, text: &[u8]) -> Result<(), String> {
        let side = |ext: &str| {
            let mut n = self.path.file_name().unwrap_or_default().to_os_string();
            n.push(ext);
            self.path.with_file_name(n)
        };
        let put = || -> std::io::Result<()> {
            let m = fs::metadata(&self.path)?;
            for (to, data) in [(side(".webui.bak"), &self.text[..]), (side(".webui.new"), text)] {
                let _ = fs::remove_file(&to);
                let mut f = fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&to)?;
                fchown(&f, Some(m.uid()), Some(m.gid()))?;
                f.set_permissions(fs::Permissions::from_mode(m.mode() & 0o777))?;
                f.write_all(data)?;
                f.sync_all()?;
            }
            fs::rename(side(".webui.new"), &self.path)?;
            fs::File::open(self.path.parent().unwrap_or(Path::new("/")))?.sync_all()
        };
        put().map_err(|e| format!("{} schreiben: {e}", self.path.display()))
    }
}

/// 32 random bytes in base64, as `mqvpn --genkey`.
fn new_key() -> Result<String, String> {
    use ring::rand::SecureRandom;
    let mut b = [0u8; 32];
    ring::rand::SystemRandom::new().fill(&mut b).map_err(|_| "kein Zufall vom System")?;
    Ok(base64(&b))
}

fn base64(b: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    b.chunks(3)
        .flat_map(|c| {
            let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
            (0..4).map(move |i| if i <= c.len() { T[(n >> (18 - 6 * i)) as usize & 63] as char } else { '=' })
        })
        .collect()
}

pub fn check_host(h: &str) -> Result<(), String> {
    let ok = |c: char| c.is_ascii_alphanumeric() || ".-:[]".contains(c);
    if h.is_empty() || h.len() > 255 || h.starts_with('-') || !h.chars().all(ok) {
        return Err("Adresse: Name oder IP, auf Wunsch mit :Port".into());
    }
    Ok(())
}

/// "mqvpn 1.7.12+shiro (upstream ...)" -> "1.7.12"; None for another program than `name`.
fn version_of(bin: &Path, name: &str) -> Option<String> {
    let o = Command::new(bin).arg("--version").output().ok()?;
    let t = String::from_utf8_lossy(&o.stdout);
    let (n, v) = t.split_once(' ')?;
    (n == name).then(|| v.split(['+', ' ', '\n']).next().unwrap_or("").to_string())
}

impl Helper {
    pub fn new(env: Env) -> Arc<Helper> {
        Arc::new(Helper { env, upd: Mutex::default(), replaced: Mutex::default() })
    }

    pub fn handle(self: &Arc<Self>, r: Req) -> Result<Value, String> {
        match r {
            Req::Info {} => {
                let ini = Ini::parse(Conf::read(&self.env.conf)?.text)?;
                Ok(json!({
                    "control": ini.control(),
                    "tunnel_ip": ini.tunnel_ip(),
                    "version": version_of(&self.env.mqvpn, "mqvpn"),
                    "update_enabled": update::enabled(),
                    "rollback": self.previous().is_file(),
                }))
            }
            Req::Clients {} => {
                let ini = Ini::parse(Conf::read(&self.env.conf)?.text)?;
                let users: Vec<Value> = ini.users().iter().map(|u| json!({"name": u.name, "ip": u.ip})).collect();
                Ok(json!({"users": users, "shared_key": ini.has_global_key()}))
            }
            Req::Add { name, ip } => {
                check_name(&name)?;
                let c = Conf::read(&self.env.conf)?;
                let mut ini = Ini::parse(&c.text)?;
                if ini.users().iter().any(|u| u.name == name) {
                    return Err(format!("„{name}“ gibt es schon"));
                }
                if let Some(u) = ini.users().iter().find(|u| ip.is_some() && u.ip == ip) {
                    return Err(format!("die Adresse hat schon „{}“", u.name));
                }
                if let Some(ip) = ip {
                    ini.check_ip(ip)?;
                }
                self.put_user(&c, &mut ini, User { name, key: new_key()?, ip })
            }
            Req::Renew { name } => {
                let c = Conf::read(&self.env.conf)?;
                let mut ini = Ini::parse(&c.text)?;
                let old = ini.users().into_iter().find(|u| u.name == name).ok_or("diesen Client gibt es nicht")?;
                let u = User { key: new_key()?, ..old.clone() };
                ini.set_user(&u)?;
                // The server first, so a failure leaves everything as it was. add_user
                // alone would leave the sessions of the old key open.
                let mut live = self.tell(&ini, &remove_cmd(&name), Some("user not found"))?;
                if let Err(e) = c.write(&ini.bytes()) {
                    let _ = self.tell(&ini, &add_cmd(&old), None);
                    return Err(e);
                }
                if live {
                    let add = || self.tell(&ini, &add_cmd(&u), None);
                    live = add().or_else(|_| {
                        std::thread::sleep(Duration::from_millis(500));
                        add()
                    }) == Ok(true);
                }
                Ok(json!({"live": live}))
            }
            Req::Remove { name } => {
                let c = Conf::read(&self.env.conf)?;
                let mut ini = Ini::parse(&c.text)?;
                if !ini.remove_user(&name) {
                    return Err("diesen Client gibt es nicht".into());
                }
                if name.contains('\u{fffd}') {
                    return Err("diesen Namen kann die WebUI nicht ändern, bitte in der server.conf".into());
                }
                if ini.nobody_left() {
                    return Err("das ist der letzte Zugang, ohne einen startet der Server nicht mehr. Lege erst einen anderen Client an".into());
                }
                // The server first: if it does not answer, the client stays in the list
                // and can be removed again.
                let live = self.tell(&ini, &remove_cmd(&name), Some("user not found")).map_err(|e| format!("nicht gelöscht, versuch es noch einmal: {e}"))?;
                c.write(&ini.bytes())?;
                Ok(json!({"live": live}))
            }
            Req::Link { name, host } => self.link(name, host),
            Req::UpdateState {} => Ok(json!({"update": *self.upd.lock().unwrap()})),
            Req::UpdateCheck {} => self.spawn("checking", |h| h.check()),
            Req::UpdateStart {} => self.spawn("loading", |h| h.install()),
            Req::Rollback {} => self.spawn("installing", |h| {
                h.script(&["--rollback"])?;
                Ok(format!("Zurück auf {}", version_of(&h.env.mqvpn, "mqvpn").unwrap_or_default()))
            }),
        }
    }

    fn put_user(&self, c: &Conf, ini: &mut Ini, u: User) -> Result<Value, String> {
        ini.set_user(&u)?;
        // no key for a stranger on that port
        let who = self.ask_server(ini, &json!({"cmd": "get_build_info"}))?;
        if who.is_some_and(|v| !v["version"].is_string()) {
            return Err("auf der Adresse der Control-API antwortet nicht der mqvpn-Server".into());
        }
        c.write(&ini.bytes())?;
        match self.tell(ini, &add_cmd(&u), None) {
            Ok(live) => Ok(json!({"live": live})),
            Err(e) => {
                // the old file again; the server may have taken it all the same
                let now = Conf { path: c.path.clone(), text: ini.bytes() };
                now.write(&c.text)?;
                let _ = self.tell(ini, &remove_cmd(&u.name), Some("user not found"));
                Err(e)
            }
        }
    }

    /// None = not reachable.
    fn ask_server(&self, ini: &Ini, cmd: &Value) -> Result<Option<Value>, String> {
        match ini.control().map(|at| control::call(at, cmd)) {
            None | Some(Err(Error::Down)) => Ok(None),
            Some(r) => r.map(Some).map_err(|e| e.to_string()),
        }
    }

    /// Tells the running server; false = it is not reachable, the INI counts at
    /// its next start. `fine` is a refusal that changes nothing.
    fn tell(&self, ini: &Ini, cmd: &Value, fine: Option<&str>) -> Result<bool, String> {
        let Some(at) = ini.control() else { return Ok(false) };
        match control::call(at, cmd) {
            Ok(_) => Ok(true),
            Err(Error::Down) => Ok(false),
            Err(Error::Refused(e)) if Some(&e[..]) == fine => Ok(true),
            Err(e) => Err(e.to_string()),
        }
    }

    fn link(&self, name: Option<String>, host: Option<String>) -> Result<Value, String> {
        let mut c = Command::new(&self.env.mqvpn);
        c.arg("--config").arg(&self.env.conf).arg("--show-link");
        if let Some(n) = &name {
            if !Ini::parse(Conf::read(&self.env.conf)?.text)?.users().iter().any(|u| u.name == *n) {
                return Err("diesen Client gibt es nicht".into());
            }
            c.arg(format!("--link-user={n}"));
        }
        if let Some(h) = &host {
            check_host(h)?;
            c.arg(format!("--host={h}"));
        }
        let o = c.output().map_err(|e| format!("{}: {e}", self.env.mqvpn.display()))?;
        let link = String::from_utf8_lossy(&o.stdout).trim().to_string();
        if o.status.success() && link.starts_with("mqvpn://") && !link.contains(char::is_whitespace) {
            return Ok(json!({"link": link}));
        }
        if host.is_none() {
            return Err("trag erst unter „Server“ die Adresse ein, unter der dein Server von außen erreichbar ist".into());
        }
        let err = String::from_utf8_lossy(&o.stderr);
        Err(format!("Link: {}", err.lines().last().unwrap_or("?").trim_start_matches("error: ")))
    }

    // ---- update ----

    fn previous(&self) -> PathBuf {
        let mut p = self.env.mqvpn.clone().into_os_string();
        p.push(".previous");
        p.into()
    }

    fn busy(&self) -> bool {
        !self.upd.lock().unwrap().phase.is_empty()
    }

    fn spawn(self: &Arc<Self>, phase: &'static str, f: fn(&Helper) -> Result<String, String>) -> Result<Value, String> {
        {
            let mut u = self.upd.lock().unwrap();
            if !u.phase.is_empty() {
                return Err("es läuft schon ein Update".into());
            }
            *u = Upd { phase, available: u.available.take(), ..Upd::default() };
        }
        let h = self.clone();
        std::thread::spawn(move || {
            let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(&h))).unwrap_or(Err("Absturz im Helfer".into()));
            let mut u = h.upd.lock().unwrap();
            (u.phase, u.progress, u.failed) = ("", None, r.is_err());
            u.note = r.unwrap_or_else(|e| e);
        });
        Ok(json!({}))
    }

    fn check(&self) -> Result<String, String> {
        if !update::enabled() {
            return Err("dieser Build hat keinen Update-Schlüssel".into());
        }
        let now = version_of(&self.env.mqvpn, "mqvpn").ok_or("installierte Version unbekannt")?;
        // the server may be new already (script, timer) and only the WebUI old
        let ui = version_of(&self.env.webui, "mqvpn-webui").unwrap_or_default();
        let found = update::latest(if update::is_newer(&now, &ui) { &ui } else { &now }, SERVER_ASSET)?;
        let note = if found.is_some() { String::new() } else { "Du hast die neueste Version".into() };
        self.upd.lock().unwrap().available = found;
        Ok(note)
    }

    /// Loads `asset` beside `a`, checks signature and version, leaves it in the work directory.
    fn fetch(&self, a: &Available, asset: &str, progress: &mut dyn FnMut(Progress)) -> Result<PathBuf, String> {
        update::check_origin(a)?;
        let data = update::get_with(&a.url, update::MAX_SIZE, progress)?;
        update::verify(&data, &update::get(&a.sig_url, 1024)?)?;
        let file = self.env.work.join(asset);
        fs::write(&file, &data).and_then(|_| fs::set_permissions(&file, fs::Permissions::from_mode(0o755))).map_err(|e| e.to_string())?;
        // an old file, or the other program, with its valid signature under this name
        match version_of(&file, asset.trim_end_matches("-linux-x86_64")) {
            Some(v) if v == a.tag => Ok(file),
            v => Err(format!("die Datei meldet Version {}, erwartet {}", v.unwrap_or("?".into()), a.tag)),
        }
    }

    fn install(&self) -> Result<String, String> {
        self.check()?;
        let Some(a) = self.upd.lock().unwrap().available.clone() else { return Ok("Du hast die neueste Version".into()) };
        let _ = fs::remove_dir_all(&self.env.work);
        fs::DirBuilder::new().recursive(true).mode(0o700).create(&self.env.work).map_err(|e| e.to_string())?;

        let server = self.fetch(&a, SERVER_ASSET, &mut |p| self.upd.lock().unwrap().progress = Some(p))?;
        let name = |u: &str| u.replace(SERVER_ASSET, WEBUI_ASSET);
        let ui = Available { tag: a.tag.clone(), url: name(&a.url), sig_url: name(&a.sig_url) };
        let ui = self.fetch(&ui, WEBUI_ASSET, &mut |_| {});
        self.upd.lock().unwrap().phase = "installing";

        // the release may be new for the WebUI only
        let now = version_of(&self.env.mqvpn, "mqvpn").ok_or("installierte Version unbekannt")?;
        let newer = update::is_newer(&a.tag, &now);
        if newer {
            self.script(&["--no-config", &server.to_string_lossy()])?;
        }
        self.upd.lock().unwrap().available = None;
        let mut note = if newer { format!("Version {} läuft", a.tag) } else { format!("WebUI {} ist da, der Server bleibt bei {now}", a.tag) };
        // The server counts; an old WebUI works on with it.
        match ui.and_then(|f| self.replace_webui(&f)) {
            Ok(()) => {}
            Err(e) => note += &format!(". Die WebUI blieb alt: {e}"),
        }
        let _ = fs::remove_dir_all(&self.env.work);
        Ok(note)
    }

    fn replace_webui(&self, new: &Path) -> Result<(), String> {
        let mut side = self.env.webui.clone().into_os_string();
        side.push(".new");
        fs::copy(new, &side).and_then(|_| fs::rename(&side, &self.env.webui)).map_err(|e| e.to_string())?;
        // this process is the old program until it leaves, soon
        *self.replaced.lock().unwrap() = Some(Instant::now());
        update::run(Command::new("systemctl").args(["try-restart", "--no-block", "mqvpn-webui.service"])).map(|_| ())
    }

    fn script(&self, args: &[&str]) -> Result<(), String> {
        fs::DirBuilder::new().recursive(true).mode(0o700).create(&self.env.work).map_err(|e| e.to_string())?;
        let file = self.env.work.join("update.sh");
        fs::write(&file, SCRIPT).map_err(|e| e.to_string())?;
        let o = Command::new("bash").arg(&file).args(args).output().map_err(|e| e.to_string())?;
        if o.status.success() {
            return Ok(());
        }
        let t = String::from_utf8_lossy(&o.stderr).into_owned();
        eprintln!("{t}");
        let e = t.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("Update-Skript fehlgeschlagen").trim_start_matches("FEHLER: ");
        let runs = Command::new("systemctl").args(["is-active", "--quiet", "mqvpn-server"]).status().is_ok_and(|s| s.success());
        Err(match version_of(&self.env.mqvpn, "mqvpn") {
            Some(v) if runs => format!("Das hat nicht geklappt, der Server läuft weiter mit {v}"),
            _ => format!("Update fehlgeschlagen: {e}"),
        })
    }
}

fn remove_cmd(name: &str) -> Value {
    json!({"cmd": "remove_user", "name": name})
}

fn add_cmd(u: &User) -> Value {
    match u.ip {
        Some(ip) => json!({"cmd": "add_user", "name": u.name, "key": u.key, "ip": ip}),
        None => json!({"cmd": "add_user", "name": u.name, "key": u.key}),
    }
}

// ---- socket ----

fn peer_uid(s: &UnixStream) -> Option<u32> {
    let mut c = libc::ucred { pid: 0, uid: u32::MAX, gid: u32::MAX };
    let mut n = std::mem::size_of_val(&c) as libc::socklen_t;
    let r = unsafe { libc::getsockopt(s.as_raw_fd(), libc::SOL_SOCKET, libc::SO_PEERCRED, &mut c as *mut _ as *mut _, &mut n) };
    (r == 0).then_some(c.uid)
}

fn answer(h: &Arc<Helper>, s: UnixStream, uids: &[u32]) -> Result<(), String> {
    if !peer_uid(&s).is_some_and(|u| uids.contains(&u)) {
        return Err("fremder Benutzer abgewiesen".into());
    }
    let t = Some(Duration::from_secs(5));
    s.set_read_timeout(t).and(s.set_write_timeout(t)).map_err(|e| e.to_string())?;
    let mut line = String::new();
    BufReader::new((&s).take(8192)).read_line(&mut line).map_err(|e| e.to_string())?;
    let r = serde_json::from_str::<Req>(&line).map_err(|e| format!("Anfrage: {e}")).and_then(|r| h.handle(r));
    let v = match r {
        Ok(mut v) => {
            v["ok"] = true.into();
            v
        }
        Err(e) => json!({"ok": false, "error": e}),
    };
    (&s).write_all(format!("{v}\n").as_bytes()).map_err(|e| e.to_string())
}

/// Serves until idle (started by systemd) or for ever (own socket, for tests).
pub fn serve(h: Arc<Helper>, path: Option<&Path>, uids: &[u32]) -> Result<(), String> {
    let l = match path {
        Some(p) => {
            let _ = fs::remove_file(p);
            UnixListener::bind(p).map_err(|e| format!("{}: {e}", p.display()))?
        }
        None => {
            let env = |k: &str| std::env::var(k).ok();
            if env("LISTEN_FDS").as_deref() != Some("1") || env("LISTEN_PID") != Some(std::process::id().to_string()) {
                return Err("wird von systemd gestartet (mqvpn-webui-helper.socket), sonst --socket PFAD".into());
            }
            unsafe { UnixListener::from_raw_fd(3) }
        }
    };
    let mut last = Instant::now();
    loop {
        // time for the page to fetch how it went; systemd then starts the new one
        if h.replaced.lock().unwrap().is_some_and(|t| t.elapsed() > Duration::from_secs(30)) && !h.busy() {
            return Ok(());
        }
        let mut p = libc::pollfd { fd: l.as_raw_fd(), events: libc::POLLIN, revents: 0 };
        let n = unsafe { libc::poll(&mut p, 1, 10_000) };
        if n > 0 {
            if let Ok((s, _)) = l.accept() {
                if let Err(e) = answer(&h, s, uids) {
                    eprintln!("mqvpn-webui helper: {e}");
                }
            }
            last = Instant::now();
        } else if path.is_none() && last.elapsed() > IDLE && !h.busy() {
            return Ok(());
        }
    }
}

/// Web side: one request to the helper.
pub fn ask(path: &Path, r: &Req) -> Result<Value, String> {
    let down = |e: std::io::Error| format!("der Helfer antwortet nicht ({e})");
    let s = UnixStream::connect(path).map_err(down)?;
    let t = Some(Duration::from_secs(20));
    s.set_read_timeout(t).and(s.set_write_timeout(t)).map_err(down)?;
    (&s).write_all(format!("{}\n", serde_json::to_string(r).unwrap()).as_bytes()).map_err(down)?;
    let mut buf = String::new();
    (&s).take(1 << 20).read_to_string(&mut buf).map_err(down)?;
    let v: Value = serde_json::from_str(&buf).map_err(|e| format!("Helfer: {e}"))?;
    if v["ok"] == true {
        Ok(v)
    } else {
        Err(v["error"].as_str().unwrap_or("Helfer: unbekannter Fehler").to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn setup(name: &str, conf: &str) -> (Arc<Helper>, PathBuf) {
        let d = std::env::temp_dir().join(format!("webui-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        let c = d.join("server.conf");
        fs::write(&c, conf).unwrap();
        fs::set_permissions(&c, fs::Permissions::from_mode(0o640)).unwrap();
        let env = Env { conf: c.clone(), mqvpn: "/bin/false".into(), webui: d.join("ui"), work: d.join("work") };
        (Helper::new(env), c)
    }

    fn add(h: &Arc<Helper>, n: &str) -> Result<Value, String> {
        h.handle(Req::Add { name: n.into(), ip: None })
    }

    /// A control API that answers `replies` in turn and returns what it was asked.
    fn server(replies: &'static [&'static str]) -> (u16, std::thread::JoinHandle<Vec<Value>>) {
        let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let t = std::thread::spawn(move || {
            replies
                .iter()
                .map(|r| {
                    let (s, _) = l.accept().unwrap();
                    let mut line = String::new();
                    BufReader::new(&s).read_line(&mut line).unwrap();
                    (&s).write_all(r.as_bytes()).unwrap();
                    serde_json::from_str(&line).unwrap()
                })
                .collect()
        });
        (port, t)
    }

    #[test]
    fn base64_and_keys() {
        assert_eq!(["", "f", "fo", "foo"].map(|s| base64(s.as_bytes())), ["", "Zg==", "Zm8=", "Zm9v"]);
        assert_eq!(new_key().unwrap().len(), 44);
        assert_ne!(new_key(), new_key());
    }

    #[test]
    fn stopped_server_gets_it_from_the_file() {
        let (h, c) = setup("off", "[Auth]\nKey = a\n");
        assert_eq!(add(&h, "Handy").unwrap()["live"], false);
        assert!(add(&h, "Handy").is_err() && add(&h, "a:b").is_err());
        let t = fs::read_to_string(&c).unwrap();
        assert!(t.starts_with("[Auth]\nKey = a\nUser = Handy:"));
        assert_eq!(fs::metadata(&c).unwrap().mode() & 0o777, 0o640);
        h.handle(Req::Renew { name: "Handy".into() }).unwrap();
        assert_ne!(fs::read_to_string(&c).unwrap(), t);
        let v = h.handle(Req::Clients {}).unwrap();
        assert_eq!(v, json!({"users": [{"name": "Handy", "ip": null}], "shared_key": true})); // no keys
        h.handle(Req::Remove { name: "Handy".into() }).unwrap();
        assert_eq!(fs::read_to_string(&c).unwrap(), "[Auth]\nKey = a\n");
        assert!(h.handle(Req::Remove { name: "Handy".into() }).is_err());
    }

    #[test]
    fn refusal_restores_the_file() {
        let (port, t) = server(&[INFO, "{\"ok\":false,\"error\":\"add_user failed (-1)\"}\n", "{\"ok\":false,\"error\":\"user not found\"}\n"]);
        let conf = format!("[Auth]\nKey = a\n[Control]\nListen = 127.0.0.1:{port}\n");
        let (h, c) = setup("no", &conf);
        let e = h.handle(Req::Add { name: "x".into(), ip: Some("10.0.0.9".parse().unwrap()) }).unwrap_err();
        assert!(e.contains("add_user failed"));
        assert_eq!(fs::read_to_string(&c).unwrap(), conf);
        let asked = t.join().unwrap();
        assert_eq!((&asked[1]["cmd"], &asked[1]["ip"], &asked[2]["cmd"]), (&json!("add_user"), &json!("10.0.0.9"), &json!("remove_user")));
    }

    const INFO: &str = "{\"ok\":true,\"version\":\"1\"}\n";

    #[test]
    fn no_key_for_a_stranger() {
        for reply in ["HTTP/1.1 400 Bad Request\r\n\r\n", "{\"ok\":true}\n"] {
            let (port, t) = server(Box::leak(Box::new([reply])));
            let conf = format!("[Auth]\nKey = a\n[Control]\nListen = 127.0.0.1:{port}\n");
            let (h, c) = setup("stranger", &conf);
            assert!(add(&h, "x").is_err());
            assert_eq!(fs::read_to_string(&c).unwrap(), conf);
            assert!(t.join().unwrap().iter().all(|v| v["key"].is_null()));
        }
    }

    #[test]
    fn renew_ends_the_old_sessions() {
        let (port, t) = server(&["{\"ok\":true}\n", "{\"ok\":true}\n"]);
        let (h, _) = setup("renew", &format!("[Auth]\nUser = x:old:10.0.0.7\n[Control]\nListen = 127.0.0.1:{port}\n"));
        assert_eq!(h.handle(Req::Renew { name: "x".into() }).unwrap()["live"], true);
        let asked = t.join().unwrap();
        assert_eq!((&asked[0]["cmd"], &asked[1]["cmd"], &asked[1]["ip"]), (&json!("remove_user"), &json!("add_user"), &json!("10.0.0.7")));
        assert_ne!(asked[1]["key"], "old");
    }

    #[test]
    fn failed_removal_can_be_repeated() {
        let (port, t) = server(&["{\"ok\":false,\"error\":\"too many connections\"}\n", "{\"ok\":true}\n"]);
        let conf = format!("[Auth]\nKey = a\nUser = x:k\n[Control]\nListen = 127.0.0.1:{port}\n");
        let (h, c) = setup("again", &conf);
        let rm = || h.handle(Req::Remove { name: "x".into() });
        assert!(rm().unwrap_err().contains("noch einmal"));
        assert_eq!(fs::read_to_string(&c).unwrap(), conf);
        assert_eq!(rm().unwrap()["live"], true);
        t.join().unwrap();
    }

    #[test]
    fn half_renewed_is_reported() {
        const NO: &str = "{\"ok\":false,\"error\":\"x\"}\n";
        let (port, t) = server(&[NO, "{\"ok\":true}\n", NO, NO]);
        let (h, c) = setup("half", &format!("[Auth]\nUser = x:old\n[Control]\nListen = 127.0.0.1:{port}\n"));
        let renew = || h.handle(Req::Renew { name: "x".into() });
        assert!(renew().is_err() && fs::read_to_string(&c).unwrap().contains("x:old"));
        assert_eq!(renew().unwrap()["live"], false);
        assert!(!fs::read_to_string(&c).unwrap().contains("x:old"));
        t.join().unwrap();
    }

    #[test]
    fn never_writes_what_stops_the_server() {
        let (h, c) = setup("stop", "[Interface]\nSubnet = 10.0.0.0/24\n[Auth]\nUser = x:k\n");
        let before = fs::read(&c).unwrap();
        assert!(h.handle(Req::Remove { name: "x".into() }).unwrap_err().contains("letzte"));
        assert!(h.handle(Req::Add { name: "y".into(), ip: Some("192.168.178.50".parse().unwrap()) }).is_err());
        assert_eq!(fs::read(&c).unwrap(), before);
    }

    #[test]
    fn link_arguments() {
        for h in ["", "-x", "a b", "a;b", "a/b", "$(x)"] {
            assert!(check_host(h).is_err(), "{h:?}");
        }
        for h in ["vpn.example.org", "vpn.example.org:8443", "[2001:db8::1]:443", "203.0.113.9"] {
            assert!(check_host(h).is_ok(), "{h:?}");
        }
    }

    #[test]
    fn socket_checks_the_user() {
        let (h, c) = setup("sock", "[Auth]\nUser = x:k\n");
        let me = unsafe { libc::getuid() };
        for (n, uids, ok) in [("a", vec![me], true), ("b", vec![me + 1], false)] {
            let p = c.with_file_name(n);
            let (h, q) = (h.clone(), p.clone());
            std::thread::spawn(move || serve(h, Some(&q), &uids));
            while !p.exists() {
                std::thread::sleep(Duration::from_millis(5));
            }
            assert_eq!(ask(&p, &Req::Clients {}).is_ok(), ok);
        }
        assert!(serde_json::from_str::<Req>(r#"{"cmd":"info","path":"/x"}"#).is_err());
    }
}
