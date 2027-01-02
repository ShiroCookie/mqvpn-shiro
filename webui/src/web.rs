//! The web half: HTTPS for local machines, login, and a small JSON interface.
//! No root, no work while no page is open.

use crate::auth::{Sessions, Settings, SESSION};
use crate::control;
use crate::helper::{ask, check_host, Req};
use crate::http::{self, Request, Response};
use crate::local::{self, Peer};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const MAX_CONNS: usize = 48;
/// Of one sender; a browser opens up to 6.
const MAX_PER_SENDER: usize = 12;
/// For a handshake, for waiting and reading one request, and for its answer.
const STEP: Duration = Duration::from_secs(15);
const COOKIE: &str = "__Host-mqvpn";

pub struct Web {
    pub state: PathBuf,
    pub helper: PathBuf,
    pub settings: Mutex<Settings>,
    pub sessions: Mutex<Sessions>,
    /// One password check at a time: 19 MB each, and a brake on guessing.
    pub login: Mutex<()>,
    /// Where the server's control API is, once known.
    pub control: Mutex<Option<SocketAddr>>,
    /// The server's address in the tunnel, and until when that is good.
    pub tunnel: Mutex<Option<(Instant, Option<Ipv4Addr>)>>,
    pub hostname: String,
}

/// The socket with one deadline for everything until the next `step`: dribbling
/// single bytes does not hold a place longer.
struct Timed {
    tcp: TcpStream,
    until: Instant,
}

impl Timed {
    fn step(&mut self) {
        self.until = Instant::now() + STEP;
    }

    fn left(&self) -> std::io::Result<Option<Duration>> {
        match self.until.checked_duration_since(Instant::now()) {
            Some(d) if !d.is_zero() => Ok(Some(d)),
            _ => Err(std::io::ErrorKind::TimedOut.into()),
        }
    }
}

/// The socket's timeout says "would block"; rustls takes that for a good end.
fn timed_out(e: std::io::Error) -> std::io::Error {
    if e.kind() == std::io::ErrorKind::WouldBlock { std::io::ErrorKind::TimedOut.into() } else { e }
}

impl Read for Timed {
    fn read(&mut self, b: &mut [u8]) -> std::io::Result<usize> {
        self.tcp.set_read_timeout(self.left()?)?;
        self.tcp.read(b).map_err(timed_out)
    }
}

impl Write for Timed {
    fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
        self.tcp.set_write_timeout(self.left()?)?;
        self.tcp.write(b).map_err(timed_out)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.tcp.flush()
    }
}

/// Open connections per sender; `None` from `enter` = no more.
#[derive(Default)]
struct Places(Mutex<HashMap<IpAddr, usize>>);

struct Place(Arc<Places>, IpAddr);

impl Places {
    fn enter(self: &Arc<Self>, ip: IpAddr) -> Option<Place> {
        let who = local::sender(ip);
        let mut m = self.0.lock().unwrap();
        if m.values().sum::<usize>() >= MAX_CONNS || m.get(&who).is_some_and(|n| *n >= MAX_PER_SENDER) {
            return None;
        }
        *m.entry(who).or_default() += 1;
        Some(Place(self.clone(), who))
    }
}

impl Drop for Place {
    fn drop(&mut self) {
        let mut m = self.0 .0.lock().unwrap();
        if let Some(n) = m.get_mut(&self.1) {
            *n -= 1;
            if *n == 0 {
                m.remove(&self.1);
            }
        }
    }
}

fn asset(path: &str) -> Option<Response> {
    let (kind, body): (&str, &[u8]) = match path {
        "/" => ("text/html; charset=utf-8", include_bytes!("../www/index.html")),
        "/app.js" => ("text/javascript; charset=utf-8", include_bytes!("../www/app.js")),
        "/style.css" => ("text/css; charset=utf-8", include_bytes!("../www/style.css")),
        "/icon.svg" => ("image/svg+xml", include_bytes!("../www/icon.svg")),
        _ => return None,
    };
    Some(Response { status: 200, kind, body: body.to_vec(), cookie: None })
}

/// "name:8444" / "[::1]:8444" -> name or address without the port.
fn host_name(h: &str) -> &str {
    if let Some(r) = h.strip_prefix('[') {
        return r.split_once(']').map_or("", |(a, _)| a);
    }
    h.rsplit_once(':').map_or(h, |(n, _)| n)
}

/// Names a page from the internet cannot point here (DNS rebinding): addresses,
/// this machine's name in a home domain, and what the settings list.
fn host_ok(h: &str, machine: &str, extra: &[String]) -> bool {
    let n = host_name(h).trim_end_matches('.').to_ascii_lowercase();
    if n.parse::<IpAddr>().is_ok() || n == "localhost" || extra.iter().any(|e| e.eq_ignore_ascii_case(&n)) {
        return true;
    }
    let m = machine.to_ascii_lowercase();
    let home = ["", ".fritz.box", ".local", ".lan", ".home", ".home.arpa", ".internal"];
    !m.is_empty() && n.strip_prefix(&m).is_some_and(|rest| home.contains(&rest))
}

fn qr(link: &str) -> Option<Value> {
    use qrcodegen::{QrCode, QrCodeEcc};
    let q = QrCode::encode_text(link, QrCodeEcc::Low).ok()?;
    let mut d = String::new();
    for y in 0..q.size() {
        for x in 0..q.size() {
            if q.get_module(x, y) {
                d += &format!("M{x} {y}h1v1h-1z");
            }
        }
    }
    Some(json!({"size": q.size(), "path": d}))
}

fn field(b: &Value, k: &str) -> Result<String, String> {
    b[k].as_str().map(String::from).ok_or(format!("{k} fehlt"))
}

impl Web {
    fn ask(&self, r: Req) -> Result<Value, String> {
        let mut v = ask(&self.helper, &r)?;
        if let Some(o) = v.as_object_mut() {
            o.remove("ok");
        }
        Ok(v)
    }

    fn respond(&self, r: &Request, peer: IpAddr) -> Response {
        // behind a proxy every visitor would look local
        if ["forwarded", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-real-ip", "via"].iter().any(|h| r.header(h).is_some()) {
            return Response::error(403, "Die WebUI ist nur direkt erreichbar, nicht über einen Proxy");
        }
        let host = r.header("host").unwrap_or("");
        if !host_ok(host, &self.hostname, &self.settings.lock().unwrap().hosts) {
            return Response::error(403, "Unbekannter Name. Ruf die WebUI über die IP-Adresse auf");
        }
        if r.header("sec-fetch-site").is_some_and(|s| s == "cross-site") && r.path != "/" {
            return Response::error(403, "fremde Seite");
        }
        match &r.method[..] {
            "GET" => {
                if let Some(a) = asset(&r.path) {
                    return a;
                }
            }
            "POST" => {
                let same = r.header("origin").is_some_and(|o| o.strip_prefix("https://") == Some(host));
                if !same || r.header("content-type") != Some("application/json") {
                    return Response::error(403, "fremde Seite");
                }
            }
            _ => return Response::error(405, "nicht erlaubt"),
        }
        let body: Value = if r.body.is_empty() { json!({}) } else { serde_json::from_slice(&r.body).unwrap_or(Value::Null) };
        let now = Instant::now();
        if (&r.method[..], &r.path[..]) == ("POST", "/api/login") {
            return self.log_in(&body, peer);
        }
        let token = r.cookie(COOKIE).unwrap_or("");
        let Some(csrf) = self.sessions.lock().unwrap().csrf(token, now).map(String::from) else {
            return Response::error(401, "bitte anmelden");
        };
        if r.method == "POST" && r.header("x-csrf") != Some(&csrf) {
            return Response::error(403, "Sitzung passt nicht, bitte neu laden");
        }
        match (&r.method[..], &r.path[..]) {
            ("GET", "/api/session") => Response::json(200, &json!({"csrf": csrf})),
            ("POST", "/api/logout") => {
                self.sessions.lock().unwrap().close(token);
                Response { cookie: Some(cookie("", 0)), ..Response::json(200, &json!({})) }
            }
            ("POST", "/api/password") => self.change_password(&body, peer),
            (m, p) => match self.api(m, p, &body) {
                Some(Ok(v)) => Response::json(200, &v),
                Some(Err(e)) => Response::error(400, &e),
                None => Response::error(404, "gibt es nicht"),
            },
        }
    }

    fn api(&self, method: &str, path: &str, b: &Value) -> Option<Result<Value, String>> {
        let name = || field(b, "name");
        Some(match (method, path) {
            ("GET", "/api/overview") => self.overview(),
            ("GET", "/api/server") => self.ask(Req::Info {}).map(|mut v| {
                let s = self.settings.lock().unwrap();
                v["link_host"] = s.link_host.clone().into();
                v["allow_tunnel"] = s.allow_tunnel.into();
                v["hosts"] = json!(s.hosts);
                v["webui"] = crate::update::RELEASE.into();
                v
            }),
            ("GET", "/api/clients") => self.ask(Req::Clients {}),
            ("POST", "/api/clients/add") => name().and_then(|name| {
                let ip = match b["ip"].as_str().map(str::trim).filter(|s| !s.is_empty()) {
                    Some(s) => Some(s.parse().map_err(|_| "feste Adresse: keine IPv4-Adresse")?),
                    None => None,
                };
                self.ask(Req::Add { name, ip })
            }),
            ("POST", "/api/clients/remove") => name().and_then(|name| self.ask(Req::Remove { name })),
            ("POST", "/api/clients/renew") => name().and_then(|name| self.ask(Req::Renew { name })),
            ("POST", "/api/clients/link") => {
                let host = Some(self.settings.lock().unwrap().link_host.clone()).filter(|h| !h.is_empty());
                self.ask(Req::Link { name: b["name"].as_str().map(String::from), host }).map(|mut v| {
                    v["qr"] = v["link"].as_str().and_then(qr).unwrap_or(Value::Null);
                    v
                })
            }
            ("POST", "/api/settings") => self.change_settings(b),
            ("GET", "/api/update") => self.ask(Req::UpdateState {}),
            ("POST", "/api/update/check") => self.ask(Req::UpdateCheck {}),
            ("POST", "/api/update/start") => self.ask(Req::UpdateStart {}),
            ("POST", "/api/update/rollback") => self.ask(Req::Rollback {}),
            _ => return None,
        })
    }

    /// Straight from the server's control API, without the root half.
    fn overview(&self) -> Result<Value, String> {
        let known = *self.control.lock().unwrap();
        let at = match known {
            Some(a) => a,
            None => {
                let v = self.ask(Req::Info {})?;
                let a = v["control"].as_str().and_then(|s| s.parse().ok()).ok_or("im Server ist die Control-API aus ([Control] Listen)")?;
                *self.control.lock().unwrap() = Some(a);
                a
            }
        };
        let get = |cmd: &str| control::call(at, &json!({ "cmd": cmd }));
        match (get("get_stats"), get("get_status"), get("get_build_info")) {
            (Ok(s), Ok(c), Ok(b)) => Ok(json!({"stats": s, "clients": c["clients"], "version": b["version"]})),
            (Err(e), ..) | (_, Err(e), _) | (.., Err(e)) => {
                *self.control.lock().unwrap() = None; // it may have moved
                Err(e.to_string())
            }
        }
    }

    fn check_password(&self, p: &str, peer: IpAddr) -> Result<(), Response> {
        let _one = self.login.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(s) = self.sessions.lock().unwrap().locked(peer, local::own(peer.into(), &local::nets()), Instant::now()) {
            return Err(Response::error(429, &format!("zu viele falsche Passwörter von diesem Gerät oder aus seinem Netz, warte {} min", s.div_ceil(60))));
        }
        if self.settings.lock().unwrap().clone().password_ok(p) {
            return Ok(());
        }
        self.sessions.lock().unwrap().failed(peer, Instant::now());
        eprintln!("mqvpn-webui: falsches Passwort von {peer}");
        std::thread::sleep(Duration::from_millis(500)); // holds the lock: for all
        Err(Response::error(403, "falsches Passwort"))
    }

    fn log_in(&self, b: &Value, peer: IpAddr) -> Response {
        if let Err(r) = self.check_password(b["password"].as_str().unwrap_or(""), peer) {
            return r;
        }
        let (token, csrf) = self.sessions.lock().unwrap().open(peer, Instant::now());
        Response { cookie: Some(cookie(&token, SESSION.as_secs())), ..Response::json(200, &json!({"csrf": csrf})) }
    }

    fn change_password(&self, b: &Value, peer: IpAddr) -> Response {
        if let Err(r) = self.check_password(b["old"].as_str().unwrap_or(""), peer) {
            return r;
        }
        let mut s = self.settings.lock().unwrap();
        let mut new = s.clone();
        if let Err(e) = new.set_password(b["new"].as_str().unwrap_or("")).and_then(|_| new.save(&self.state)) {
            return Response::error(400, &e);
        }
        *s = new;
        self.sessions.lock().unwrap().close_all();
        Response { cookie: Some(cookie("", 0)), ..Response::json(200, &json!({})) }
    }

    fn change_settings(&self, b: &Value) -> Result<Value, String> {
        let mut s = self.settings.lock().unwrap();
        let mut new = s.clone();
        if let Some(h) = b["link_host"].as_str().map(str::trim) {
            if !h.is_empty() {
                check_host(h)?;
            }
            new.link_host = h.into();
        }
        if let Some(t) = b["allow_tunnel"].as_bool() {
            new.allow_tunnel = t;
        }
        new.save(&self.state)?;
        *s = new;
        Ok(json!({}))
    }

    fn connection(&self, tcp: TcpStream, peer: Peer, tls: Arc<rustls::ServerConfig>) -> Result<(), String> {
        tcp.set_nodelay(true).map_err(|e| e.to_string())?;
        let conn = rustls::ServerConnection::new(tls).map_err(|e| e.to_string())?;
        let mut s = rustls::StreamOwned::new(conn, Timed { tcp, until: Instant::now() + STEP });
        s.conn.complete_io(&mut s.sock).map_err(|e| e.to_string())?;
        let mut rest = Vec::new();
        loop {
            s.sock.step();
            let r = match http::read(&mut s, &mut rest) {
                Ok(Some(r)) => r,
                Ok(None) => return Ok(()),
                Err(e) => {
                    let _ = Response::error(400, &e).write(&mut s, false);
                    return Err(e);
                }
            };
            // the rule may have changed while the connection was open
            if !self.local(peer) {
                return Ok(());
            }
            let keep = r.header("connection").is_none_or(|c| !c.eq_ignore_ascii_case("close"));
            let answer = self.respond(&r, peer.ip);
            s.sock.step();
            answer.write(&mut s, keep).map_err(|e| e.to_string())?;
            if !keep {
                s.conn.send_close_notify();
                let _ = s.flush();
                return Ok(());
            }
        }
    }

    fn local(&self, peer: Peer) -> bool {
        let nets = local::nets();
        local::allowed(peer, &nets, None) || local::maybe_tunnel(peer, &nets) && local::allowed(peer, &nets, self.tunnel_ip())
    }

    /// None when tunnel access is off or the helper does not know.
    fn tunnel_ip(&self) -> Option<Ipv4Addr> {
        if !self.settings.lock().unwrap().allow_tunnel {
            return None;
        }
        let mut t = self.tunnel.lock().unwrap();
        if let Some((until, ip)) = *t {
            if until > Instant::now() {
                return ip;
            }
        }
        let ip = self.ask(Req::Info {}).ok().and_then(|v| v["tunnel_ip"].as_str()?.parse().ok());
        *t = Some((Instant::now() + Duration::from_secs(if ip.is_some() { 60 } else { 5 }), ip));
        ip
    }

    pub fn serve(self: Arc<Self>, l: TcpListener, tls: Arc<rustls::ServerConfig>) -> ! {
        let places = Arc::new(Places::default());
        loop {
            let Ok((tcp, from)) = l.accept() else {
                std::thread::sleep(Duration::from_millis(100)); // out of descriptors
                continue;
            };
            let peer = Peer::from(from);
            let nets = local::nets();
            if !local::allowed(peer, &nets, None) && !local::maybe_tunnel(peer, &nets) {
                continue; // closes it without a word
            }
            let Some(place) = places.enter(peer.ip) else { continue };
            let (w, tls) = (self.clone(), tls.clone());
            std::thread::spawn(move || {
                let _place = place;
                // may ask the helper, so not in the loop above
                if w.local(peer) {
                    let _ = w.connection(tcp, peer, tls);
                }
            });
        }
    }
}

fn cookie(token: &str, age: u64) -> String {
    format!("{COOKIE}={token}; Path=/; Max-Age={age}; Secure; HttpOnly; SameSite=Strict")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hosts() {
        let ok = |h: &str| host_ok(h, "vpn", &["ui.example.org".into()]);
        for h in ["192.168.1.5:8444", "192.168.1.5", "[fd00::1]:8444", "localhost:8444", "vpn:8444", "VPN.fritz.box:8444", "vpn.local", "ui.example.org:8444"] {
            assert!(ok(h), "{h}");
        }
        for h in ["", "evil.example.com:8444", "vpn.evil.com", "vpn.local.evil.com", "192.168.1.5.evil.com", "[x]:1", "vpnx.local"] {
            assert!(!ok(h), "{h}");
        }
        assert!(!host_ok("", "", &[]) && !host_ok(".local", "", &[]));
    }

    #[test]
    fn places() {
        let p = Arc::new(Places::default());
        let ip = |i: usize| IpAddr::from([192, 168, 1, i as u8]);
        let mine: Vec<_> = (0..MAX_PER_SENDER).map(|_| p.enter(ip(1)).unwrap()).collect();
        assert!(p.enter(ip(1)).is_none() && p.enter(ip(2)).is_some());
        drop(mine);
        assert!(p.0.lock().unwrap().is_empty());
        let _all: Vec<_> = (0..MAX_CONNS).map(|i| p.enter(ip(i)).unwrap()).collect();
        assert!(p.enter(ip(200)).is_none());
    }

    fn web(name: &str) -> Web {
        let state = std::env::temp_dir().join(format!("webui-web-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&state).unwrap();
        let mut s = Settings::default();
        s.set_password("ein gutes Passwort").unwrap();
        Web {
            state,
            helper: "/nonexistent".into(),
            settings: Mutex::new(s),
            sessions: Mutex::default(),
            login: Mutex::default(),
            control: Mutex::default(),
            tunnel: Mutex::default(),
            hostname: "vpn".into(),
        }
    }

    fn send(w: &Web, line: &str, more: &str, body: &str) -> Response {
        let t = format!("{line} HTTP/1.1\r\nHost: 192.168.1.5:8444\r\nContent-Length: {}\r\n{more}\r\n{body}", body.len());
        let r = http::read(&mut t.as_bytes(), &mut Vec::new()).unwrap().unwrap();
        w.respond(&r, "192.168.1.9".parse().unwrap())
    }

    const POST: &str = "Origin: https://192.168.1.5:8444\r\nContent-Type: application/json\r\n";

    #[test]
    fn login_and_guards() {
        let w = web("login");
        assert_eq!(send(&w, "GET /", "", "").status, 200);
        assert_eq!(send(&w, "GET /", "X-Forwarded-For: 1.2.3.4\r\n", "").status, 403);
        assert_eq!(send(&w, "PUT /", "", "").status, 405);
        for p in ["/api/session", "/api/overview", "/api/clients", "/api/server", "/api/update", "/x", "/../etc/passwd"] {
            assert_eq!(send(&w, &format!("GET {p}"), "", "").status, 401, "{p}");
        }
        let good = r#"{"password":"ein gutes Passwort"}"#;
        assert_eq!(send(&w, "POST /api/login", "Content-Type: application/json\r\n", good).status, 403); // no Origin
        assert_eq!(send(&w, "POST /api/login", "Origin: https://evil.example\r\nContent-Type: application/json\r\n", good).status, 403);
        assert_eq!(send(&w, "POST /api/login", "Origin: https://192.168.1.5:8444\r\nContent-Type: text/plain\r\n", good).status, 403);
        assert_eq!(send(&w, "POST /api/login", POST, r#"{"password":"x"}"#).status, 403);
        let r = send(&w, "POST /api/login", POST, good);
        assert_eq!(r.status, 200);
        let c = r.cookie.unwrap();
        assert!(c.contains("; Secure; HttpOnly; SameSite=Strict"));
        let c = format!("Cookie: {}\r\n", c.split(';').next().unwrap());
        let csrf: Value = serde_json::from_slice(&r.body).unwrap();
        let x = format!("{POST}{c}X-CSRF: {}\r\n", csrf["csrf"].as_str().unwrap());
        assert_eq!(send(&w, "GET /api/session", &c, "").status, 200);
        assert_eq!(send(&w, "GET /nope", &c, "").status, 404);
        assert_eq!(send(&w, "POST /api/settings", &format!("{POST}{c}"), "{}").status, 403); // no token
        assert_eq!(send(&w, "POST /api/settings", &x, r#"{"link_host":"a b"}"#).status, 400);
        assert_eq!(send(&w, "POST /api/settings", &x, r#"{"link_host":"vpn.example.org:8443","allow_tunnel":false}"#).status, 200);
        assert!(!Settings::load(&w.state).unwrap().allow_tunnel);
        assert_eq!(send(&w, "POST /api/clients/add", &x, "kaputt").status, 400);
        // a new password ends every session
        assert_eq!(send(&w, "POST /api/password", &x, r#"{"old":"falsch","new":"noch ein Passwort"}"#).status, 403);
        assert_eq!(send(&w, "POST /api/password", &x, r#"{"old":"ein gutes Passwort","new":"kurz"}"#).status, 400);
        assert_eq!(send(&w, "POST /api/password", &x, r#"{"old":"ein gutes Passwort","new":"noch ein Passwort"}"#).status, 200);
        assert_eq!(send(&w, "GET /api/session", &c, "").status, 401);
    }

    #[test]
    fn guessing_is_locked() {
        let w = web("lock");
        for _ in 0..5 {
            assert_eq!(send(&w, "POST /api/login", POST, r#"{"password":"x"}"#).status, 403);
        }
        assert_eq!(send(&w, "POST /api/login", POST, r#"{"password":"ein gutes Passwort"}"#).status, 429);
    }
}
