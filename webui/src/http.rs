//! As much HTTP/1.1 as this page needs: small requests with Content-Length,
//! keep-alive, a deadline for each request.

use std::io::{Read, Write};
use std::time::{Duration, Instant};

const MAX_HEAD: usize = 16 << 10;
const MAX_BODY: usize = 16 << 10;
/// A request that has begun must be complete by then.
const DEADLINE: Duration = Duration::from_secs(10);

#[derive(Debug)]
pub struct Request {
    pub method: String,
    pub path: String,
    headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl Request {
    pub fn header(&self, n: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(n)).map(|(_, v)| &v[..])
    }

    pub fn cookie(&self, n: &str) -> Option<&str> {
        self.header("cookie")?.split(';').find_map(|c| c.trim().split_once('=').filter(|(k, _)| *k == n).map(|(_, v)| v))
    }
}

pub struct Response {
    pub status: u16,
    pub kind: &'static str,
    pub body: Vec<u8>,
    pub cookie: Option<String>,
}

impl Response {
    pub fn json(status: u16, v: &serde_json::Value) -> Response {
        Response { status, kind: "application/json", body: v.to_string().into_bytes(), cookie: None }
    }

    pub fn error(status: u16, e: &str) -> Response {
        Response::json(status, &serde_json::json!({ "error": e }))
    }

    pub fn write(&self, w: &mut dyn Write, keep: bool) -> std::io::Result<()> {
        let text = match self.status {
            200 => "OK",
            400 => "Bad Request",
            401 => "Unauthorized",
            403 => "Forbidden",
            404 => "Not Found",
            405 => "Method Not Allowed",
            429 => "Too Many Requests",
            _ => "Error",
        };
        let mut h = format!(
            "HTTP/1.1 {} {text}\r\nContent-Type: {}\r\nContent-Length: {}\r\nConnection: {}\r\n\
             Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n\
             Cross-Origin-Opener-Policy: same-origin\r\nCross-Origin-Resource-Policy: same-origin\r\n\
             Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; \
             connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'\r\n",
            self.status,
            self.kind,
            self.body.len(),
            if keep { "keep-alive" } else { "close" }
        );
        if let Some(c) = &self.cookie {
            h += &format!("Set-Cookie: {c}\r\n");
        }
        h += "\r\n";
        let mut out = h.into_bytes();
        out.extend_from_slice(&self.body);
        w.write_all(&out)?;
        w.flush()
    }
}

/// The next request; None when the peer closed. `rest` keeps what came after it.
pub fn read(r: &mut dyn Read, rest: &mut Vec<u8>) -> Result<Option<Request>, String> {
    let mut begun = (!rest.is_empty()).then(Instant::now);
    let mut more = |buf: &mut Vec<u8>| -> Result<bool, String> {
        if begun.is_some_and(|t| t.elapsed() > DEADLINE) {
            return Err("zu langsam".into());
        }
        let mut chunk = [0u8; 4096];
        let n = r.read(&mut chunk).map_err(|e| e.to_string())?;
        begun.get_or_insert_with(Instant::now);
        buf.extend_from_slice(&chunk[..n]);
        Ok(n > 0)
    };
    let (mut req, len) = loop {
        let mut hs = [httparse::EMPTY_HEADER; 64];
        let mut p = httparse::Request::new(&mut hs);
        match p.parse(rest).map_err(|e| e.to_string())? {
            httparse::Status::Complete(n) => {
                let headers = p
                    .headers
                    .iter()
                    .map(|h| Ok((h.name.to_string(), std::str::from_utf8(h.value).map_err(|e| e.to_string())?.trim().to_string())))
                    .collect::<Result<Vec<_>, String>>()?;
                let q = Request { method: p.method.unwrap().into(), path: p.path.unwrap().into(), headers, body: Vec::new() };
                rest.drain(..n);
                let count = |k: &str| q.headers.iter().filter(|(n, _)| n.eq_ignore_ascii_case(k)).count();
                if count("transfer-encoding") > 0 || count("content-length") > 1 || count("host") != 1 {
                    return Err("nicht unterstützt".into());
                }
                let len = match q.header("content-length") {
                    Some(l) if l.bytes().all(|b| b.is_ascii_digit()) => l.parse().map_err(|_| "Content-Length")?,
                    Some(_) => return Err("Content-Length".into()),
                    None => 0,
                };
                break (q, len);
            }
            httparse::Status::Partial if rest.len() > MAX_HEAD => return Err("zu groß".into()),
            httparse::Status::Partial => {
                if !more(rest)? {
                    return if rest.is_empty() { Ok(None) } else { Err("abgebrochen".into()) };
                }
            }
        }
    };
    if len > MAX_BODY {
        return Err("zu groß".into());
    }
    while rest.len() < len {
        if !more(rest)? {
            return Err("abgebrochen".into());
        }
    }
    req.body = rest.drain(..len).collect();
    Ok(Some(req))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn all(s: &str) -> Vec<Result<Option<Request>, String>> {
        let (mut r, mut rest, mut out) = (s.as_bytes(), Vec::new(), Vec::new());
        loop {
            let q = read(&mut r, &mut rest);
            let end = !matches!(q, Ok(Some(_)));
            out.push(q);
            if end {
                return out;
            }
        }
    }

    #[test]
    fn requests() {
        let v = all("POST /a HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\nCookie: x=1; s=abc\r\n\r\nxyzGET /b HTTP/1.1\r\nhost: h\r\n\r\n");
        let (a, b) = (v[0].as_ref().unwrap().as_ref().unwrap(), v[1].as_ref().unwrap().as_ref().unwrap());
        assert_eq!((&a.body[..], a.cookie("s"), a.cookie("y")), (&b"xyz"[..], Some("abc"), None));
        assert_eq!((&b.path[..], v.len()), ("/b", 3));
        for bad in [
            "GET / HTTP/1.1\r\n\r\n",
            "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: a\r\nContent-Length: +3\r\n\r\nabc",
            "POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 99999\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\n\r\nabc",
            "GET / HT",
            "\x16\x03\x01",
        ] {
            assert!(all(bad)[0].is_err(), "{bad:?}");
        }
        assert!(all(&format!("GET / HTTP/1.1\r\nHost: {}", "a".repeat(20000)))[0].is_err());
    }
}
