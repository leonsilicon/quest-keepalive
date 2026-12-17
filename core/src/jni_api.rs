//! The JNI surface: `io.github.leonsilicon.questkeepalive.Core`. Options and the report cross as JSON.

use std::sync::Once;

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring};

use crate::adb::listening;
use crate::keepalive::{Options, Report, run};

static LOGGER: Once = Once::new();

fn init_logging() {
    LOGGER.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default().with_tag("QuestKeepalive").with_max_level(log::LevelFilter::Info),
        );
    });
}

/// `Core.run(optionsJson): String` (the report as JSON). Blocks: call it off the main thread.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_leonsilicon_questkeepalive_Core_run<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    options: JString<'local>,
) -> jstring {
    init_logging();
    let options: Result<Options, String> = env
        .get_string(&options)
        .map_err(|e| e.to_string())
        .and_then(|s| serde_json::from_str(&String::from(s)).map_err(|e| e.to_string()));
    let report = match options {
        Ok(options) => run(&options),
        Err(e) => {
            log::error!("bad options: {e}");
            Report::default()
        }
    };
    let json = serde_json::to_string(&report).unwrap_or_else(|_| "{}".into());
    env.new_string(json).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// `Core.listening(port): Boolean`: something accepts TCP connections on the loopback port.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_leonsilicon_questkeepalive_Core_listening<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    port: jint,
) -> jboolean {
    init_logging();
    u16::try_from(port).map(listening).unwrap_or(false).into()
}
