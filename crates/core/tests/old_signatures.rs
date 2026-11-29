//! Signatures and keys made by the old signing library (ed25519-dalek 2.2)
//! must keep verifying after library updates. The bytes below are fixed:
//! the real 0.13 update list and its published signature under the release
//! key built into the app, and a test key's signature made by version 2.2.

use mimir_core::update::{public_from_hex, sign, to_hex, verify};

const RELEASE_KEY: &str = include_str!("../../ui/src/release-key.pub");
const MANIFEST_0_13: &[u8] = include_bytes!("data/manifest-0.13.json");
const MANIFEST_0_13_SIG: &str = "4645fdaa24c26de1e774b06044ece78a6a5d621cff985565b17b4051b0cd007d52102e8a3d62479ed72e8341a9aed63be2faa53a4ff4061c362139ed4f4eb40b";

// Made with ed25519-dalek 2.2.0: seed [7; 32], version "0.13".
const OLD_PUBLIC: &str = "ea4a6c63e29c520abef5507b132ec5f9954776aebebe7b92421eea691446d22c";
const OLD_SIG: &str = "0fa4262b1f4f06c7da8080f4e86cdbc8d432cfc2e9687139067874c9a20dab155f56b7c5938efeec391587478f582ced503e6fe44b70714e8c7f0fdb55bf1a09";
const OLD_FILE: &[u8] = b"made by ed25519-dalek 2.2";

fn bytes(hex: &str) -> Vec<u8> {
    (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
        .collect()
}

#[test]
fn published_0_13_update_list_still_verifies() {
    let public = public_from_hex(RELEASE_KEY).expect("release key");
    let sig = bytes(MANIFEST_0_13_SIG);
    assert_eq!(verify(&public, "0.13", MANIFEST_0_13, &sig), Ok(()));
    // A changed list or another version must still be refused.
    assert!(verify(&public, "0.12", MANIFEST_0_13, &sig).is_err());
    let mut changed = MANIFEST_0_13.to_vec();
    changed[0] ^= 1;
    assert!(verify(&public, "0.13", &changed, &sig).is_err());
}

#[test]
fn old_library_signature_still_verifies_and_signing_is_unchanged() {
    let public = public_from_hex(OLD_PUBLIC).unwrap();
    assert_eq!(verify(&public, "0.13", OLD_FILE, &bytes(OLD_SIG)), Ok(()));
    let key = ed25519_dalek::SigningKey::from_bytes(&[7u8; 32]);
    assert_eq!(to_hex(&key.verifying_key().to_bytes()), OLD_PUBLIC);
    assert_eq!(to_hex(&sign(&key, "0.13", OLD_FILE)), OLD_SIG);
}
