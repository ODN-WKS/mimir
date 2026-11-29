//! A link key kept on disk is 32 secret bytes. After library updates the same
//! bytes must give the same public key (the PC's address the phone knows),
//! and a signature made before the update must still verify.

use iroh::{SecretKey, Signature};

// Made before the update (curve25519-dalek 5.0.0): secret [7; 32].
const OLD_PUBLIC: &str = "ea4a6c63e29c520abef5507b132ec5f9954776aebebe7b92421eea691446d22c";
const OLD_SIG: [u8; 64] = [
    242, 188, 234, 225, 181, 90, 97, 186, 106, 99, 72, 174, 226, 185, 108, 234, 18, 35, 182, 54,
    98, 249, 152, 31, 108, 237, 163, 70, 219, 84, 163, 24, 232, 17, 189, 123, 64, 108, 214, 10,
    247, 70, 186, 163, 193, 8, 178, 227, 254, 163, 234, 85, 200, 220, 185, 247, 27, 54, 183, 36, 5,
    125, 214, 15,
];
const MESSAGE: &[u8] = b"made by iroh before the update";

#[test]
fn kept_link_key_gives_same_address_and_old_signature_verifies() {
    let key = SecretKey::from_bytes(&[7u8; 32]);
    assert_eq!(key.public().to_string(), OLD_PUBLIC);
    let sig = Signature::from_bytes(&OLD_SIG);
    assert!(key.public().verify(MESSAGE, &sig).is_ok());
    assert_eq!(key.sign(MESSAGE).to_bytes(), OLD_SIG);
    assert!(key.public().verify(b"another message", &sig).is_err());
}
