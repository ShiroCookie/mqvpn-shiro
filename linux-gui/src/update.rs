//! Updates from the mqvpn-shiro releases on GitHub. The GUI (no root) only
//! asks GitHub for the newest release; the root supervisor downloads the
//! desktop package, accepts it only with a valid Ed25519 signature from the
//! key built into this binary, and installs it with the package's install.sh.

use serde::{Deserialize, Serialize};
use std::fs;
use std::io::Read;
use std::os::unix::fs::{DirBuilderExt, MetadataExt, PermissionsExt};
use std::path::Path;
use std::process::Command;

/// Release this binary was built for ("" for local builds).
pub const RELEASE: &str = env!("MQVPN_RELEASE_TAG");
/// Hex Ed25519 public key of the release signature ("" = no auto-update).
const PUBKEY_HEX: &str = env!("MQVPN_UPDATE_PUBKEY");
const REPO: &str = "ShiroCookie/mqvpn-shiro";
pub const ASSET: &str = "mqvpn-shiro-desktop-linux-x86_64.tar.gz";
const DIR: &str = "/var/lib/mqvpn-gui/update";
const MAX_SIZE: u64 = 200 << 20;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Available {
    pub tag: String,
    pub url: String,
    pub sig_url: String,
}

/// Auto-update needs a release build with a signing key.
pub fn enabled() -> bool {
    !RELEASE.is_empty() && pubkey().is_some()
}

fn pubkey() -> Option<[u8; 32]> {
    let h = PUBKEY_HEX.trim();
    if h.len() != 64 {
        return None;
    }
    let mut k = [0u8; 32];
    for (i, b) in k.iter_mut().enumerate() {
        *b = u8::from_str_radix(h.get(2 * i..2 * i + 2)?, 16).ok()?;
    }
    Some(k)
}

/// Eigene Version "1.2.3" → [1, 2, 3, 0]; ältere Builds "0.24.0-exp28" → [0, 24, 0, 28]
/// (also immer älter als 1.0.0). None für alles andere, z. B. Upstreams "v0.25.0".
fn version_key(tag: &str) -> Option<[u64; 4]> {
    let (ver, exp) = tag.trim().split_once("-exp").unwrap_or((tag.trim(), "0"));
    let mut p = ver.split('.').map(|p| p.parse().ok());
    let k = [p.next()??, p.next()??, p.next()??, exp.parse().ok()?];
    p.next().is_none().then_some(k)
}

pub fn is_newer(tag: &str, than: &str) -> bool {
    match (version_key(tag), version_key(than)) {
        (Some(a), Some(b)) => a > b,
        _ => false,
    }
}

/// HTTPS with the system's CA bundle (like curl), so a TLS-inspecting proxy the
/// system trusts works too; falls back to the bundled Mozilla roots.
fn agent() -> ureq::Agent {
    use ureq::tls::{Certificate, RootCerts, TlsConfig};
    let files = std::env::var("SSL_CERT_FILE").into_iter().chain(
        ["/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/ca-bundle.pem"].map(String::from),
    );
    let mut certs = Vec::new();
    for f in files {
        if let Ok(pem) = fs::read(&f) {
            certs = ureq::tls::parse_pem(&pem)
                .filter_map(|i| match i {
                    Ok(ureq::tls::PemItem::Certificate(c)) => Some(c.to_owned()),
                    _ => None,
                })
                .collect::<Vec<Certificate<'static>>>();
            if !certs.is_empty() {
                break;
            }
        }
    }
    let mut cfg = ureq::Agent::config_builder().timeout_global(Some(std::time::Duration::from_secs(300)));
    if !certs.is_empty() {
        cfg = cfg.tls_config(TlsConfig::builder().root_certs(RootCerts::Specific(std::sync::Arc::new(certs))).build());
    }
    ureq::Agent::new_with_config(cfg.build())
}

fn get(url: &str, limit: u64) -> Result<Vec<u8>, String> {
    let mut resp = agent()
        .get(url)
        .header("User-Agent", "mqvpn-gui")
        .header("Accept", "application/vnd.github+json")
        .call()
        .map_err(|e| format!("{url}: {e}"))?;
    let mut buf = Vec::new();
    resp.body_mut()
        .as_reader()
        .take(limit + 1)
        .read_to_end(&mut buf)
        .map_err(|e| format!("{url}: {e}"))?;
    if buf.len() as u64 > limit {
        return Err(format!("{url}: zu groß"));
    }
    Ok(buf)
}

/// GUI side: the newest release, if it is newer than this build and carries
/// a signed desktop package.
pub fn check() -> Result<Option<Available>, String> {
    if !enabled() {
        return Ok(None);
    }
    let body = get(&format!("https://api.github.com/repos/{REPO}/releases/latest"), 4 << 20)?;
    parse_release(&body, RELEASE)
}

/// The release in GitHub's answer, if it is newer than `than`.
fn parse_release(body: &[u8], than: &str) -> Result<Option<Available>, String> {
    #[derive(Deserialize)]
    struct Asset {
        name: String,
        browser_download_url: String,
    }
    #[derive(Deserialize)]
    struct Release {
        tag_name: String,
        assets: Vec<Asset>,
    }
    let r: Release = serde_json::from_slice(body).map_err(|e| format!("GitHub-Antwort: {e}"))?;
    if !is_newer(&r.tag_name, than) {
        return Ok(None);
    }
    let url = |name: &str| r.assets.iter().find(|a| a.name == name).map(|a| a.browser_download_url.clone());
    match (url(ASSET), url(&format!("{ASSET}.sig"))) {
        (Some(url), Some(sig_url)) => Ok(Some(Available { tag: r.tag_name, url, sig_url })),
        _ => Ok(None), // release without a signed desktop package
    }
}

/// `mqvpn-gui --verify-update PAKET SIG`: checks a package by hand with the built-in key.
pub fn verify_files(pkg: &str, sig: &str) -> Result<(), String> {
    let data = fs::read(pkg).map_err(|e| format!("{pkg}: {e}"))?;
    let sig = fs::read(sig).map_err(|e| format!("{sig}: {e}"))?;
    verify(&data, &sig)
}

fn verify(data: &[u8], sig: &[u8]) -> Result<(), String> {
    let key = pubkey().ok_or("kein Update-Schlüssel eingebaut")?;
    ring::signature::UnparsedPublicKey::new(&ring::signature::ED25519, key)
        .verify(data, sig)
        .map_err(|_| "Signatur ungültig – Update verworfen".to_string())
}

fn run(cmd: &mut Command) -> Result<String, String> {
    let o = cmd.output().map_err(|e| format!("{:?}: {e}", cmd.get_program()))?;
    if !o.status.success() {
        return Err(format!("{:?}: {}", cmd.get_program(), String::from_utf8_lossy(&o.stderr).trim()));
    }
    Ok(String::from_utf8_lossy(&o.stdout).trim().to_string())
}

/// Root only: download, verify and install `a`. Returns the installed tag.
pub fn install(a: &Available) -> Result<String, String> {
    if unsafe { libc::geteuid() } != 0 {
        return Err("Update braucht root".into());
    }
    if !enabled() {
        return Err("dieser Build hat kein Auto-Update".into());
    }
    if !is_newer(&a.tag, RELEASE) {
        return Err(format!("{} ist nicht neuer als {RELEASE}", a.tag));
    }
    let prefix = format!("https://github.com/{REPO}/releases/download/");
    if !a.url.starts_with(&prefix) || !a.sig_url.starts_with(&prefix) {
        return Err("Update-Adresse gehört nicht zu den mqvpn-shiro-Releases".into());
    }
    let pkg = get(&a.url, MAX_SIZE)?;
    let sig = get(&a.sig_url, 1024)?;
    verify(&pkg, &sig)?;

    // Root-only working directory, emptied first.
    let dir = Path::new(DIR);
    let _ = fs::remove_dir_all(dir);
    fs::DirBuilder::new().recursive(true).mode(0o700).create(dir).map_err(|e| format!("{DIR}: {e}"))?;
    let m = fs::symlink_metadata(dir).map_err(|e| e.to_string())?;
    if !m.is_dir() || m.uid() != 0 {
        return Err(format!("{DIR}: kein root-Verzeichnis"));
    }
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700)).map_err(|e| e.to_string())?;
    let file = dir.join(ASSET);
    fs::write(&file, &pkg).map_err(|e| e.to_string())?;
    run(Command::new("tar").arg("-xzf").arg(&file).arg("-C").arg(dir).arg("--no-same-owner"))?;
    let root = dir.join("mqvpn-shiro-desktop");
    let tag = run(Command::new(root.join("mqvpn-gui")).arg("--release-tag"))?;
    if tag != a.tag {
        return Err(format!("Paket meldet {tag}, erwartet {}", a.tag));
    }
    run(Command::new("sh").arg(root.join("install.sh")))?;
    let _ = fs::remove_dir_all(dir);
    Ok(tag)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions() {
        assert!(is_newer("0.24.0-exp29", "0.24.0-exp28"));
        assert!(is_newer("0.25.0-exp1", "0.24.0-exp28"));
        assert!(is_newer("0.24.0-exp100", "0.24.0-exp99"));
        assert!(!is_newer("0.24.0-exp28", "0.24.0-exp28"));
        assert!(!is_newer("0.24.0-exp27", "0.24.0-exp28"));
        assert!(!is_newer("v0.25.0", "0.24.0-exp28"));
        assert!(!is_newer("0.25.0-exp1", ""));
        assert!(is_newer("1.0.0", "0.24.0-exp37"));
        assert!(is_newer("1.0.1", "1.0.0"));
        assert!(is_newer("1.10.0", "1.9.3"));
        assert!(!is_newer("1.0.0", "1.0.0"));
        assert!(!is_newer("0.24.0-exp38", "1.0.0"));
        assert!(!is_newer("1.0", "0.24.0-exp37"));
        assert!(!is_newer("1.0.0.1", "0.24.0-exp37"));
        assert!(!is_newer("v1.1.0", "1.0.0"));
    }

    #[test]
    fn signature() {
        // RFC 8032 test 1: empty message
        let pk = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";
        let sig = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b";
        let h = |s: &str| (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).unwrap()).collect::<Vec<u8>>();
        let key = ring::signature::UnparsedPublicKey::new(&ring::signature::ED25519, h(pk));
        assert!(key.verify(b"", &h(sig)).is_ok());
        assert!(key.verify(b"x", &h(sig)).is_err());
    }

    #[test]
    fn release_json() {
        let j = br#"{"tag_name":"99.0.0-exp1","assets":[
            {"name":"mqvpn-shiro-desktop-linux-x86_64.tar.gz","browser_download_url":"https://github.com/ShiroCookie/mqvpn-shiro/releases/download/99.0.0-exp1/a"},
            {"name":"mqvpn-shiro-desktop-linux-x86_64.tar.gz.sig","browser_download_url":"https://github.com/ShiroCookie/mqvpn-shiro/releases/download/99.0.0-exp1/b"}]}"#;
        let a = parse_release(j, "1.0.0").unwrap().unwrap();
        assert_eq!(a.tag, "99.0.0-exp1");
        assert!(a.url.ends_with("/a") && a.sig_url.ends_with("/b"));
        assert_eq!(parse_release(j, "99.0.0-exp1").unwrap(), None); // not newer
        assert_eq!(parse_release(j, "").unwrap(), None); // local build
        let unsigned = String::from_utf8_lossy(j).replace(".tar.gz.sig", ".tar.gz.txt");
        assert_eq!(parse_release(unsigned.as_bytes(), "1.0.0").unwrap(), None);
    }
}
