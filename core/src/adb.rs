use std::io::{ErrorKind, Read};
use std::net::{Ipv4Addr, SocketAddr, TcpStream};
use std::path::Path;
use std::thread::sleep;
use std::time::{Duration, Instant};

use adb_client::tcp::ADBTcpDevice;
use adb_client::{ADBDeviceExt, RustADBError};

/// Why a connection to adbd failed.
#[derive(Debug)]
pub enum ConnectError {
    /// Nothing listens on the port: adbd is not in TCP mode, or wireless debugging is off.
    NotListening,
    /// adbd answered but did not accept the key (the wearer has not allowed it, or a TLS handshake was refused).
    NotAuthorized(String),
}

impl std::fmt::Display for ConnectError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NotListening => write!(f, "nothing is listening"),
            Self::NotAuthorized(why) => write!(f, "not authorized: {why}"),
        }
    }
}

const PROBE_TIMEOUT: Duration = Duration::from_millis(500);

/// How long to leave the wearer with one "Allow USB debugging?" prompt before connecting again. adb_client waits
/// 10 s for the answer on its connection; a later "Always allow" still stores the key (adbd only drops its reply for
/// the closed connection), so the next attempt signs in without a prompt. Reconnecting sooner opens a new prompt
/// each time and the wearer's Allow keeps landing on dead connections.
const AUTH_RETRY: Duration = Duration::from_secs(30);

/// The headset's own adbd, on its loopback address.
fn loopback(port: u16) -> SocketAddr {
    (Ipv4Addr::LOCALHOST, port).into()
}

/// Whether something accepts TCP connections on the loopback `port`.
pub fn listening(port: u16) -> bool {
    TcpStream::connect_timeout(&loopback(port), PROBE_TIMEOUT).is_ok()
}

/// Connect to the headset's adbd on `port` with the key at `key_path`, retrying every [`AUTH_RETRY`] until
/// `patience` runs out while the key is not authorized yet (the wearer may still be answering the "Allow USB
/// debugging?" prompt). adb_client upgrades the connection to TLS when adbd asks for it, as the wireless debugging
/// port does.
pub fn connect(port: u16, key_path: &Path, patience: Duration) -> Result<ADBTcpDevice, ConnectError> {
    let deadline = Instant::now() + patience;
    loop {
        if !listening(port) {
            return Err(ConnectError::NotListening);
        }
        match ADBTcpDevice::new_with_custom_private_key(loopback(port), key_path) {
            Ok(device) => return Ok(device),
            Err(RustADBError::IOError(e)) if e.kind() == ErrorKind::ConnectionRefused => {
                return Err(ConnectError::NotListening);
            }
            Err(e) => {
                if Instant::now() + AUTH_RETRY > deadline {
                    return Err(ConnectError::NotAuthorized(e.to_string()));
                }
                log::info!(
                    "adbd on port {port} did not accept the key yet ({e}); trying again in {} s",
                    AUTH_RETRY.as_secs()
                );
                sleep(AUTH_RETRY);
            }
        }
    }
}

/// Ask adbd to restart listening on TCP `tcp_port`: the `tcpip:<port>` service, as `adb tcpip <port>` sends it.
///
/// adb_client opens arbitrary device services only through forwards (its `ADBLocalCommand::TcpIp` is reachable
/// from the adb-server client alone), so this forwards a loopback port to the `tcpip:` service and connects to it.
pub fn switch_to_tcp(device: &ADBTcpDevice, tcp_port: u16) -> Result<String, String> {
    let local = device
        .forward(&format!("tcpip:{tcp_port}"), "tcp:0")
        .map_err(|e| format!("cannot open the tcpip service: {e}"))?;
    let port: u16 = local
        .strip_prefix("tcp:")
        .and_then(|p| p.parse().ok())
        .ok_or_else(|| format!("unexpected forward endpoint {local}"))?;
    let mut stream =
        TcpStream::connect(loopback(port)).map_err(|e| format!("cannot reach the forward on {port}: {e}"))?;
    stream.set_read_timeout(Some(Duration::from_secs(5))).ok();
    let mut reply = String::new();
    // adbd answers "restarting in TCP mode port: 5555", then restarts and drops every connection.
    let _ = stream.read_to_string(&mut reply);
    Ok(reply.trim().to_string())
}

/// Run `command` in a shell, returning its output and exit status.
pub fn shell(device: &ADBTcpDevice, command: &str) -> Result<(String, Option<u8>), String> {
    let mut out = Vec::new();
    let mut err = Vec::new();
    let status = device
        .shell_command(command, Some(&mut out), Some(&mut err))
        .map_err(|e| format!("{command}: {e}"))?;
    let mut text = String::from_utf8_lossy(&out).trim().to_string();
    let err = String::from_utf8_lossy(&err).trim().to_string();
    if !err.is_empty() {
        if !text.is_empty() {
            text.push('\n');
        }
        text.push_str(&err);
    }
    Ok((text, status))
}
