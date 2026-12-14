//! mqvpn client built into mqvpn-gui (see build.rs). The root supervisor writes
//! it to a root-only directory and runs it from there; the unprivileged GUI
//! never writes a file that root later executes.

use std::fs;
use std::io::Write;
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::Path;

static BIN: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/mqvpn-embedded"));
/// `mqvpn --version` of the embedded client, empty when none is built in.
pub const VERSION: &str = env!("MQVPN_EMBED_VERSION");
/// Where the supervisor puts the embedded client (persistent, executable, root only).
pub const PATH: &str = "/var/lib/mqvpn-gui/mqvpn";

pub fn available() -> bool {
    !BIN.is_empty()
}

/// Root only: make sure PATH holds exactly the embedded client; returns PATH.
pub fn install() -> Result<String, String> {
    let file = Path::new(PATH);
    let dir = file.parent().unwrap();
    let err = |e: std::io::Error| format!("{}: {e}", dir.display());
    fs::DirBuilder::new().recursive(true).mode(0o700).create(dir).map_err(err)?;
    let m = fs::symlink_metadata(dir).map_err(err)?;
    if !m.is_dir() || m.uid() != 0 {
        return Err(format!("{}: muss ein Verzeichnis von root sein", dir.display()));
    }
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700)).map_err(err)?;
    if fs::read(file).map(|cur| cur == BIN).unwrap_or(false) {
        return Ok(PATH.into());
    }
    let tmp = dir.join("mqvpn.tmp");
    let _ = fs::remove_file(&tmp);
    let mut f = fs::OpenOptions::new().write(true).create_new(true).mode(0o700).open(&tmp).map_err(err)?;
    f.write_all(BIN).and_then(|_| f.sync_all()).map_err(err)?;
    fs::rename(&tmp, file).map_err(err)?;
    Ok(PATH.into())
}

/// Text for the settings field: what an empty mqvpn path means.
pub fn empty_path_hint() -> String {
    if available() {
        let v = if VERSION.is_empty() { "mqvpn".to_string() } else { VERSION.to_string() };
        format!("leer = eingebaut ({v})")
    } else {
        crate::config::default_mqvpn_path()
    }
}
