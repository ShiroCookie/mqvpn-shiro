//! Client of the server's control API (docs/control-api.md): one JSON object per
//! connection.

use serde_json::Value;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

const MAX_RESP: u64 = 2 << 20;

#[derive(Debug, PartialEq)]
pub enum Error {
    /// Nothing listens: the server is stopped, or its control API is off.
    Down,
    /// The server said no.
    Refused(String),
    Broken(String),
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Error::Down => write!(f, "der Server läuft nicht oder seine Control-API ist aus"),
            Error::Refused(e) => write!(f, "der Server lehnt ab: {e}"),
            Error::Broken(e) => write!(f, "Antwort des Servers: {e}"),
        }
    }
}

pub fn call(at: SocketAddr, req: &Value) -> Result<Value, Error> {
    let t = Duration::from_secs(3);
    let mut s = TcpStream::connect_timeout(&at, t).map_err(|_| Error::Down)?;
    let io = |e: std::io::Error| Error::Broken(e.to_string());
    s.set_read_timeout(Some(t)).and(s.set_write_timeout(Some(t))).map_err(io)?;
    s.write_all(format!("{req}\n").as_bytes()).map_err(io)?;
    let mut buf = Vec::new();
    s.take(MAX_RESP).read_to_end(&mut buf).map_err(io)?;
    let v: Value = serde_json::from_slice(&buf).map_err(|e| Error::Broken(e.to_string()))?;
    if v["ok"] == true {
        Ok(v)
    } else {
        Err(Error::Refused(v["error"].as_str().unwrap_or("?").to_string()))
    }
}
