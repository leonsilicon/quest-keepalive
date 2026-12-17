use std::fs;
use std::path::Path;

use rand::rngs::SysRng;
use rsa::PrivateKey;
use rsa::pkcs8::{EncodePrivateKey, LineEnding};
use rsa::traits::PublicKeyParts;

/// adbd only accepts 2048-bit RSA keys.
const KEY_BITS: usize = 2048;

/// Make sure an adb private key exists at `path` (PKCS#8 PEM, the format adb_client reads). Returns true when a new
/// key was generated: the headset has never seen it, so the wearer must allow it once.
pub fn ensure_key(path: &Path) -> Result<bool, String> {
    if path.exists() {
        return Ok(false);
    }
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("cannot create {}: {e}", parent.display()))?;
    }
    let key = PrivateKey::new(&mut SysRng, KEY_BITS).map_err(|e| format!("cannot generate the adb key: {e}"))?;
    let pem = key
        .to_pkcs8_pem(LineEnding::LF)
        .map_err(|e| format!("cannot encode the adb key: {e}"))?;
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, pem.as_bytes()).map_err(|e| format!("cannot write {}: {e}", tmp.display()))?;
    fs::rename(&tmp, path).map_err(|e| format!("cannot write {}: {e}", path.display()))?;
    log::info!("generated a new adb key at {}", path.display());
    Ok(true)
}

/// A short, stable label for the key, shown in the app so the wearer can tell it is the same key.
pub fn public_key_fingerprint(path: &Path) -> Result<String, String> {
    use rsa::pkcs8::DecodePrivateKey;
    let pem = fs::read_to_string(path).map_err(|e| format!("cannot read {}: {e}", path.display()))?;
    let key = PrivateKey::from_pkcs8_pem(&pem).map_err(|e| format!("cannot read the adb key: {e}"))?;
    let modulus = key.n_bytes();
    let tail: Vec<String> = modulus.iter().rev().take(4).rev().map(|b| format!("{b:02x}")).collect();
    Ok(tail.join(":"))
}
