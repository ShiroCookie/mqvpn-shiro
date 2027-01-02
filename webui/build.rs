//! Release tag and the hex Ed25519 key that signs the release files; both set by
//! the release workflow. Empty = no update button.
fn main() {
    for k in ["MQVPN_RELEASE_TAG", "MQVPN_UPDATE_PUBKEY"] {
        println!("cargo:rerun-if-env-changed={k}");
        println!("cargo:rustc-env={k}={}", std::env::var(k).unwrap_or_default().trim());
    }
}
