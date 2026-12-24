use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jint, jstring};
use jni::JNIEnv;
use libadb::keys::{rsa::rand_core::OsRng, AdbKey, KeyName};
use libadb::pairing;
use libadb::shell::v2;
use libadb::transport::tls::MaybeTls;
use libadb::{Connection, ConnectionConfig, Feature, HostBanner, TlsClientConfig, TlsIdentity, TokioTcp};
use std::future::Future;
use std::time::Duration;
use tokio::net::TcpStream;
use tokio::runtime::Builder;

fn runtime_block_on<F, T>(future: F) -> Result<T, String>
where
    F: Future<Output = Result<T, String>>,
{
    let runtime = Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|error| format!("runtime: {error}"))?;
    runtime.block_on(future)
}

fn load_key(mut der: Vec<u8>) -> Result<AdbKey, String> {
    let mut rng = OsRng;
    let name = KeyName::new("duckchessplus@android")
        .map_err(|error| format!("key name: {error}"));
    let parsed = match name {
        Ok(name) => AdbKey::from_pkcs8_der(&der, &mut rng, name)
            .map_err(|error| format!("invalid saved ADB key: {error}")),
        Err(error) => Err(error),
    };
    der.fill(0);
    parsed
}

async fn pair_impl(host: String, port: u16, code: String, key_der: Vec<u8>) -> Result<(), String> {
    let mut rng = OsRng;
    let name = KeyName::new("duckchessplus@android")
        .map_err(|error| format!("key name: {error}"))?;
    let parsed_key = AdbKey::from_pkcs8_der(&key_der, &mut rng, name)
        .map_err(|error| format!("invalid saved ADB key: {error}"));
    let mut key_der = key_der;
    key_der.fill(0);
    let key = parsed_key?;
    let identity = TlsIdentity::from_key(&key, &mut rng)
        .map_err(|error| format!("TLS identity: {error}"))?;
    let tls = TlsClientConfig::adb(&identity)
        .map_err(|error| format!("TLS config: {error}"))?;
    let tcp = TcpStream::connect((host.as_str(), port))
        .await
        .map_err(|error| format!("pairing port connection: {error}"))?;
    let mut tcp = tcp;
    tcp.set_nodelay(true).map_err(|error| format!("pairing socket: {error}"))?;
    let mut transport = MaybeTls::plain(TokioTcp::new(tcp));
    pairing::pair(&mut transport, &tls, &key, &code, &mut rng)
        .await
        .map_err(|error| format!("pairing failed: {error:?}"))?;
    Ok(())
}

async fn shell_impl(
    host: String,
    port: u16,
    key_der: Vec<u8>,
    command: String,
) -> Result<String, String> {
    let mut key = load_key(key_der)?;
    let mut rng = OsRng;
    let identity = TlsIdentity::from_key(&key, &mut rng)
        .map_err(|error| format!("TLS identity: {error}"))?;
    let tls = TlsClientConfig::adb(&identity)
        .map_err(|error| format!("TLS config: {error}"))?;
    let tcp = TcpStream::connect((host.as_str(), port))
        .await
        .map_err(|error| format!("ADB connect: {error}"))?;
    let mut tcp = tcp;
    tcp.set_nodelay(true).map_err(|error| format!("ADB socket: {error}"))?;
    let transport = MaybeTls::plain(TokioTcp::new(tcp));
    let mut connection = Connection::connect_tls(
        transport,
        &mut key,
        HostBanner::Features(&[Feature::ShellV2]),
        ConnectionConfig::embedded(),
        &tls,
    )
    .await
    .map_err(|error| format!("ADB TLS connection: {error:?}"))?;
    let mut receive_buffer = [0u8; 64 * 1024];
    let output = v2::exec(&mut connection, &command, &mut receive_buffer)
        .await
        .map_err(|error| format!("ADB shell: {error:?}"))?;
    Ok(format!(
        "OK\nEXIT={}\nSTDOUT:\n{}\nSTDERR:\n{}",
        output.exit_code,
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    ))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbGenerateKey(
    mut env: JNIEnv<'_>,
    _class: JClass,
) -> jbyteArray {
    let mut rng = OsRng;
    let name = match KeyName::new("duckchessplus@android") {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };
    let key = match AdbKey::generate(&mut rng, name) {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };
    let der = match key.to_pkcs8_der() {
        Ok(value) => value,
        Err(_) => return std::ptr::null_mut(),
    };
    env.byte_array_from_slice(der.as_bytes())
        .map_or(std::ptr::null_mut(), |array| array.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbPair(
    mut env: JNIEnv<'_>,
    _class: JClass,
    host: JString,
    port: jint,
    code: JString,
    key_der: JByteArray,
) -> jstring {
    if !(1..=65535).contains(&port) {
        return std::ptr::null_mut();
    }
    let host: String = match env.get_string(&host) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    if host != "127.0.0.1" {
        return env.new_string("ERR:only local ADB pairing is supported")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let code: String = match env.get_string(&code) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let key_der = match env.convert_byte_array(&key_der) { Ok(value) => value, Err(_) => return std::ptr::null_mut() };
    if !code.bytes().all(|value| value.is_ascii_digit()) || code.len() != 6 {
        return env.new_string("ERR:pairing code must be six digits")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let result = runtime_block_on(pair_impl(host, port as u16, code, key_der));
    let message = match result {
        Ok(()) => "OK".to_string(),
        Err(error) => format!("ERR:{error}"),
    };
    env.new_string(message).map_or(std::ptr::null_mut(), |value| value.into_raw())
}

async fn start_helper_with_pairing_retry(
    host: String,
    port: u16,
    key_der: Vec<u8>,
    command: String,
) -> Result<String, String> {
    let mut last_error = String::from("ADB helper launch did not complete");
    for attempt in 0..4u64 {
        match shell_impl(host.clone(), port, key_der.clone(), command.clone()).await {
            Ok(output) => return Ok(output),
            Err(error) => {
                last_error = error;
                if attempt < 3 {
                    tokio::time::sleep(Duration::from_millis(250 * (attempt + 1))).await;
                }
            }
        }
    }
    Err(last_error)
}

fn shell_quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', "'\\''"))
}

fn valid_apk_path(path: &str) -> bool {
    path.starts_with("/data/app/") && path.ends_with("/base.apk") &&
        path.bytes().all(|byte| byte.is_ascii_alphanumeric() || b"/._-+~=".contains(&byte))
}

fn valid_helper_path(path: &str, suffix: &str) -> bool {
    let Some(name) = path.strip_prefix("/data/local/tmp/duckchessplus_") else {
        return false;
    };
    let Some(stem) = name.strip_suffix(suffix) else {
        return false;
    };
    !stem.is_empty() &&
        stem.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-')
}

fn build_helper_command(
    apk_path: &str,
    app_pid: i32,
    status_path: &str,
    log_path: &str,
    token: &str,
) -> Result<String, String> {
    if !valid_apk_path(apk_path) {
        return Err("APK path is not an installed application base.apk".into());
    }
    if app_pid <= 1 {
        return Err("invalid application PID".into());
    }
    if !valid_helper_path(status_path, ".status") ||
        !valid_helper_path(log_path, ".log") ||
        status_path.trim_end_matches(".status") != log_path.trim_end_matches(".log") {
        return Err("invalid helper status or log path".into());
    }
    if token.len() != 43 ||
        !token.bytes().all(|byte| byte.is_ascii_alphanumeric() || byte == b'_' || byte == b'-') {
        return Err("invalid helper authentication token".into());
    }
    let apk = shell_quote(apk_path);
    let status = shell_quote(status_path);
    let log = shell_quote(log_path);
    let secret = shell_quote(token);
    Ok(format!(
        "old_pids=$(pidof duckchessplus_debug_helper 2>/dev/null); if [ -n \"$old_pids\" ]; then for old_pid in $old_pids; do kill \"$old_pid\" 2>/dev/null; done; i=0; while [ $i -lt 20 ]; do alive=0; for old_pid in $old_pids; do [ -d \"/proc/$old_pid\" ] && alive=1; done; [ \"$alive\" -eq 0 ] && break; sleep 0.1; i=$((i+1)); done; for old_pid in $old_pids; do [ -d \"/proc/$old_pid\" ] && kill -9 \"$old_pid\" 2>/dev/null; done; i=0; while [ $i -lt 10 ]; do alive=0; for old_pid in $old_pids; do [ -d \"/proc/$old_pid\" ] && alive=1; done; [ \"$alive\" -eq 0 ] && break; sleep 0.1; i=$((i+1)); done; for old_pid in $old_pids; do if [ -d \"/proc/$old_pid\" ]; then echo \"ERROR: previous helper did not exit\"; exit 1; fi; done; fi; rm -f {status} {log}; CLASSPATH={apk} nohup app_process /system/bin --nice-name=duckchessplus_debug_helper com.duckchess.live.debug.DetachedHelper {app_pid} {status} {secret} </dev/null >{log} 2>&1 & echo $!; i=0; while [ $i -lt 60 ] && [ ! -s {status} ]; do sleep 0.1; i=$((i+1)); done; if [ -s {status} ]; then cat {status}; else cat {log} 2>/dev/null; fi"
    ))
}

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbStartDetachedHelper(
    mut env: JNIEnv<'_>,
    _class: JClass,
    host: JString,
    port: jint,
    key_der: JByteArray,
    apk_path: JString,
    app_pid: jint,
    status_path: JString,
    log_path: JString,
    token: JString,
) -> jstring {
    if !(1..=65535).contains(&port) {
        return std::ptr::null_mut();
    }
    let host: String = match env.get_string(&host) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    if host != "127.0.0.1" {
        return env.new_string("ERR:only local ADB connections are supported")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let apk_path: String = match env.get_string(&apk_path) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let status_path: String = match env.get_string(&status_path) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let log_path: String = match env.get_string(&log_path) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let token: String = match env.get_string(&token) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let key_der = match env.convert_byte_array(&key_der) { Ok(value) => value, Err(_) => return std::ptr::null_mut() };
    let command = match build_helper_command(&apk_path, app_pid, &status_path, &log_path, &token) {
        Ok(value) => value,
        Err(error) => return env.new_string(format!("ERR:{error}"))
            .map_or(std::ptr::null_mut(), |value| value.into_raw()),
    };
    // The pairing server sends its final response before the key is necessarily
    // visible to the TLS server. Retry short TLS handshakes during that hand-off.
    let result = runtime_block_on(start_helper_with_pairing_retry(host, port as u16, key_der, command));
    let message = match result {
        Ok(output) => output,
        Err(error) => format!("ERR:{error}"),
    };
    env.new_string(message).map_or(std::ptr::null_mut(), |value| value.into_raw())
}


#[cfg(test)]
mod tests {
    use super::*;

    const APK: &str = "/data/app/~~ExampleToken==/com.duckchess.plus-AbCdEf/base.apk";
    const STATUS: &str = "/data/local/tmp/duckchessplus_com_duckchess_plus_Ab12cd34.status";
    const LOG: &str = "/data/local/tmp/duckchessplus_com_duckchess_plus_Ab12cd34.log";
    const TOKEN: &str = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ";

    #[test]
    fn test_token_fixture_has_expected_length() {
        assert_eq!(TOKEN.len(), 43);
    }

    #[test]
    fn builds_only_the_fixed_detached_helper_command() {
        let command = build_helper_command(APK, 12345, STATUS, LOG, TOKEN).unwrap();
        assert!(command.contains("app_process /system/bin"));
        assert!(command.contains("com.duckchess.live.debug.DetachedHelper 12345"));
        assert!(command.contains("duckchessplus_debug_helper"));
        assert!(command.contains("old_pids=$(pidof duckchessplus_debug_helper"));
        assert!(command.contains("kill -9 \"$old_pid\""));
        assert!(command.find("pidof duckchessplus_debug_helper").unwrap()
            < command.find("nohup app_process").unwrap());
        assert!(!command.contains("exec "));
    }

    #[test]
    fn rejects_apk_shell_injection() {
        assert!(build_helper_command(
            "/data/app/base.apk; id",
            12345,
            STATUS,
            LOG,
            TOKEN
        ).is_err());
    }

    #[test]
    fn rejects_status_path_traversal_and_mismatched_log_paths() {
        assert!(build_helper_command(
            APK,
            12345,
            "/data/local/tmp/duckchessplus_../victim.status",
            LOG,
            TOKEN
        ).is_err());
        assert!(build_helper_command(
            APK,
            12345,
            STATUS,
            "/data/local/tmp/duckchessplus_other.log",
            TOKEN
        ).is_err());
    }

    #[test]
    fn rejects_bad_app_pid_and_non_random_token() {
        assert!(build_helper_command(APK, 1, STATUS, LOG, TOKEN).is_err());
        assert!(build_helper_command(APK, 12345, STATUS, LOG, "not-a-token").is_err());
    }
}
