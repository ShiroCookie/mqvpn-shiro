//! Embeds an mqvpn client binary into mqvpn-gui when MQVPN_EMBED_BIN points to
//! one (the release workflow does this). Without it the embedded blob is empty
//! and the GUI uses the configured or installed mqvpn as before.
use std::{env, fs, path::Path, process::Command};

fn main() {
    println!("cargo:rerun-if-env-changed=MQVPN_EMBED_BIN");
    let out = Path::new(&env::var("OUT_DIR").unwrap()).join("mqvpn-embedded");
    let mut version = String::new();
    match env::var("MQVPN_EMBED_BIN") {
        Ok(p) if !p.trim().is_empty() => {
            println!("cargo:rerun-if-changed={p}");
            fs::copy(&p, &out).unwrap_or_else(|e| panic!("MQVPN_EMBED_BIN={p}: {e}"));
            if let Ok(o) = Command::new(&p).arg("--version").output() {
                version = String::from_utf8_lossy(&o.stdout).trim().to_string();
            }
        }
        _ => fs::write(&out, b"").unwrap(),
    }
    println!("cargo:rustc-env=MQVPN_EMBED_VERSION={version}");

    // Release tag (e.g. 0.24.0-exp29) and the hex Ed25519 key that signs the
    // desktop package; both set by the release workflow. Empty = no auto-update.
    for k in ["MQVPN_RELEASE_TAG", "MQVPN_UPDATE_PUBKEY"] {
        println!("cargo:rerun-if-env-changed={k}");
        println!("cargo:rustc-env={k}={}", env::var(k).unwrap_or_default().trim());
    }
}
