//! The headset-side logic of Quest Keepalive: connect to the headset's own adbd, switch it to TCP, keep the headset
//! awake. The Android app calls it through `jni_api`.

mod adb;
mod jni_api;
mod keepalive;
mod key;

pub use adb::{ConnectError, connect, listening, switch_to_tcp};
pub use keepalive::{Options, Report, Step, run};
pub use key::{ensure_key, public_key_fingerprint};
