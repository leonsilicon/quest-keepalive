use std::path::PathBuf;
use std::thread::sleep;
use std::time::{Duration, Instant};

use adb_client::tcp::ADBTcpDevice;
use serde::{Deserialize, Serialize};

use crate::adb::{ConnectError, connect, listening, shell, switch_to_tcp};
use crate::key::{ensure_key, public_key_fingerprint};

/// The proximity override: the headset acts as worn, so it never sleeps. Horizon OS clears it on every restart.
const PROX_CLOSE: &str = "am broadcast -a com.oculus.vrpowermanager.prox_close";
/// Stay awake while charging (global `stay_on_while_plugged_in`). Persists across restarts; re-asserted anyway.
const STAY_ON: &str = "svc power stayon true";
/// The longest screen timeout. Persists across restarts; re-asserted anyway.
const SCREEN_TIMEOUT: &str = "settings put system screen_off_timeout 2147483647";
const PROX_STATE: &str = "dumpsys vrpowermanager | grep -m1 'Virtual proximity state'";

/// What to do, as the app's toggles set it.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Options {
    /// The app's adb private key (PKCS#8 PEM); generated when missing.
    pub key_path: PathBuf,
    /// The wireless debugging (TLS) port, when the app found one. Used only when adbd is not in TCP mode.
    pub tls_port: Option<u16>,
    /// The legacy adb TCP port to turn on (`adb tcpip`).
    pub tcp_port: u16,
    /// Turn adb over Wi-Fi on (`tcpip:<tcp_port>`).
    pub adb_tcp: bool,
    /// Send the proximity override.
    pub awake: bool,
    /// Re-assert stay-on-while-charging and the maximum screen timeout.
    pub stay_on: bool,
    /// How long to keep retrying while the wearer has not allowed the key yet.
    pub authorize_seconds: u64,
    /// Go through the wireless debugging port even when adbd already listens on TCP (to test that route).
    #[serde(default)]
    pub force_tls: bool,
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Step {
    pub name: String,
    pub ok: bool,
    pub detail: String,
}

/// What happened, for the status screen and the log.
#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Report {
    /// Every requested action succeeded.
    pub ok: bool,
    /// A new key was generated on this run.
    pub new_key: bool,
    pub key_fingerprint: String,
    /// Whether adbd accepted the key; `None` when no adbd could be reached.
    pub key_trusted: Option<bool>,
    /// adbd is not in TCP mode and no TLS port was given: the app must turn wireless debugging on and call again.
    pub needs_tls: bool,
    /// How the app reached adbd: "tcp", "tls", or "tls+tcpip" (through wireless debugging, then switched to TCP).
    pub route: Option<String>,
    /// Something listens on the TCP port after the run.
    pub tcp_listening: bool,
    /// `dumpsys vrpowermanager` reports the virtual proximity state CLOSE.
    pub awake_override: Option<bool>,
    pub steps: Vec<Step>,
}

impl Report {
    fn step(&mut self, name: &str, ok: bool, detail: impl Into<String>) {
        let detail = detail.into();
        if ok {
            log::info!("{name}: ok {detail}");
        } else {
            log::warn!("{name}: FAILED {detail}");
        }
        self.steps.push(Step { name: name.into(), ok, detail });
    }
}

/// Reach the headset's adbd, turn adb over TCP on, keep the headset awake.
pub fn run(options: &Options) -> Report {
    let mut report = Report::default();
    match ensure_key(&options.key_path) {
        Ok(new_key) => {
            report.new_key = new_key;
            report.key_fingerprint = public_key_fingerprint(&options.key_path).unwrap_or_default();
            report.step("key", true, if new_key { "generated" } else { "present" });
        }
        Err(e) => {
            report.step("key", false, e);
            return finish(report, options);
        }
    }

    let Some(device) = reach(options, &mut report) else {
        return finish(report, options);
    };

    if options.awake {
        let result = shell(&device, PROX_CLOSE);
        let ok = matches!(&result, Ok((out, _)) if out.contains("Broadcast completed"));
        report.step("prox_close", ok, describe(result));
    }
    if options.stay_on {
        let result = shell(&device, STAY_ON);
        let ok = matches!(&result, Ok((_, Some(0)) | (_, None)));
        report.step("stay_on", ok, describe(result));
        let result = shell(&device, SCREEN_TIMEOUT);
        let ok = matches!(&result, Ok((_, Some(0)) | (_, None)));
        report.step("screen_timeout", ok, describe(result));
    }
    if let Ok((out, _)) = shell(&device, PROX_STATE) {
        report.awake_override = Some(out.contains("CLOSE"));
    }
    finish(report, options)
}

/// Connect to adbd: its TCP port when adbd already listens there, else the wireless debugging port, switching adbd
/// to TCP when asked.
fn reach(options: &Options, report: &mut Report) -> Option<ADBTcpDevice> {
    let patience = Duration::from_secs(options.authorize_seconds);
    let legacy = if options.force_tls {
        Err(ConnectError::NotListening)
    } else {
        connect(options.tcp_port, &options.key_path, patience)
    };
    match legacy {
        Ok(device) => {
            report.key_trusted = Some(true);
            report.route = Some("tcp".into());
            report.step("connect_tcp", true, format!("127.0.0.1:{}", options.tcp_port));
            return Some(device);
        }
        Err(ConnectError::NotAuthorized(why)) => {
            report.key_trusted = Some(false);
            report.step("connect_tcp", false, why);
            return None;
        }
        Err(ConnectError::NotListening) => {
            report.step("connect_tcp", true, format!("port {} is closed or skipped; trying wireless debugging", options.tcp_port));
        }
    }

    let Some(tls_port) = options.tls_port else {
        report.needs_tls = true;
        return None;
    };
    let device = match connect(tls_port, &options.key_path, patience) {
        Ok(device) => device,
        Err(e) => {
            if let ConnectError::NotAuthorized(_) = e {
                report.key_trusted = Some(false);
            }
            report.step("connect_tls", false, format!("127.0.0.1:{tls_port}: {e}"));
            return None;
        }
    };
    report.key_trusted = Some(true);
    report.step("connect_tls", true, format!("127.0.0.1:{tls_port}"));
    if !options.adb_tcp {
        report.route = Some("tls".into());
        return Some(device);
    }

    match switch_to_tcp(&device, options.tcp_port) {
        Ok(reply) => report.step("tcpip", true, reply),
        Err(e) => {
            report.step("tcpip", false, e);
            report.route = Some("tls".into());
            return Some(device);
        }
    }
    drop(device);
    // adbd answers, then restarts: the old adbd may still accept for a moment, so retry until the new one takes the
    // key on the TCP port (the key is trusted on both).
    let deadline = Instant::now() + Duration::from_secs(25);
    let mut last_error = String::from("port did not open");
    while Instant::now() < deadline {
        sleep(Duration::from_secs(1));
        if !listening(options.tcp_port) {
            continue;
        }
        // One attempt each time: the key is already trusted, so a failure here means adbd is still restarting.
        match connect(options.tcp_port, &options.key_path, Duration::ZERO) {
            Ok(device) => {
                report.route = Some("tls+tcpip".into());
                report.step("reconnect_tcp", true, format!("127.0.0.1:{}", options.tcp_port));
                return Some(device);
            }
            Err(e) => last_error = e.to_string(),
        }
    }
    report.step("reconnect_tcp", false, format!("127.0.0.1:{}: {last_error}", options.tcp_port));
    None
}

fn finish(mut report: Report, options: &Options) -> Report {
    report.tcp_listening = listening(options.tcp_port);
    let actions_ok = report.steps.iter().all(|s| s.ok);
    let tcp_ok = !options.adb_tcp || report.tcp_listening;
    let awake_ok = !options.awake || report.awake_override == Some(true);
    report.ok = actions_ok && tcp_ok && awake_ok && !report.needs_tls && report.key_trusted == Some(true);
    report
}

fn describe(result: Result<(String, Option<u8>), String>) -> String {
    match result {
        Ok((out, Some(code))) => format!("exit {code} {out}").trim().to_string(),
        Ok((out, None)) => out,
        Err(e) => e,
    }
}
