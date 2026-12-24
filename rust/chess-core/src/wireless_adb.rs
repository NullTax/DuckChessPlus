use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jint, jstring};
use jni::JNIEnv;
use libadb::keys::{rsa::rand_core::OsRng, AdbKey, KeyName};
use libadb::pairing;
use libadb::shell::v2;
use libadb::transport::tls::MaybeTls;
use libadb::{Connection, ConnectionConfig, Feature, HostBanner, TlsClientConfig, TlsIdentity, TokioTcp};
use std::future::Future;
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

fn load_key(der: &[u8]) -> Result<AdbKey, String> {
    let mut rng = OsRng;
    let name = KeyName::new("duckchessplus@android")
        .map_err(|error| format!("key name: {error}"))?;
    AdbKey::from_pkcs8_der(der, &mut rng, name)
        .map_err(|error| format!("invalid saved ADB key: {error}"))
}

async fn pair_impl(host: String, port: u16, code: String, key_der: Vec<u8>) -> Result<(), String> {
    let mut rng = OsRng;
    let name = KeyName::new("duckchessplus@android")
        .map_err(|error| format!("key name: {error}"))?;
    let key = AdbKey::from_pkcs8_der(&key_der, &mut rng, name)
        .map_err(|error| format!("invalid saved ADB key: {error}"))?;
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
    let mut key = load_key(&key_der)?;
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
        ConnectionConfig::new(),
        &tls,
    )
    .await
    .map_err(|error| format!("ADB TLS connection: {error:?}"))?;
    let mut receive_buffer = [0u8; 64 * 1024];
    let output = v2::exec(&mut connection, &command, &mut receive_buffer)
        .await
        .map_err(|error| format!("ADB shell: {error:?}"))?;
    Ok(format!(
        "OK\nEXIT={:?}\nSTDOUT:\n{}\nSTDERR:\n{}",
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

fn shell_quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', "'\\''"))
}

fn valid_apk_path(path: &str) -> bool {
    path.starts_with("/data/app/") && path.ends_with("/base.apk") &&
        path.bytes().all(|byte| byte.is_ascii_alphanumeric() || b"/._-+~=".contains(&byte))
}

fn valid_helper_path(path: &str, suffix: &str) -> bool {
    path.starts_with("/data/local/tmp/duckchessplus_") &&
        path.ends_with(suffix) &&
        path.bytes().all(|byte| byte.is_ascii_alphanumeric() || b"/._-".contains(&byte))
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
        "rm -f {status} {log}; CLASSPATH={apk} nohup app_process /system/bin --nice-name=duckchessplus_debug_helper com.duckchess.live.debug.DetachedHelper {app_pid} {status} {secret} </dev/null >{log} 2>&1 & echo $!; i=0; while [ $i -lt 60 ] && [ ! -s {status} ]; do sleep 0.1; i=$((i+1)); done; if [ -s {status} ]; then cat {status}; else cat {log} 2>/dev/null; fi"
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
    let result = runtime_block_on(shell_impl(host, port as u16, key_der, command));
    let message = match result {
        Ok(output) => output,
        Err(error) => format!("ERR:{error}"),
    };
    env.new_string(message).map_or(std::ptr::null_mut(), |value| value.into_raw())
}
