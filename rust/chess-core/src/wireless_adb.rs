use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jbyteArray, jint, jstring};
use jni::JNIEnv;
use libadb::keys::{rsa::rand_core::OsRng, AdbKey, KeyName};
use libadb::pairing;
use libadb::shell::v2;
use libadb::transport::tls::MaybeTls;
use libadb::{Connection, Feature, TlsClientConfig, TlsIdentity, TokioTcp};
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
    let transport = MaybeTls::plain(TokioTcp::new(tcp));
    let mut connection = Connection::connect_tls(
        transport,
        &mut key,
        &[Feature::ShellV2],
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

#[no_mangle]
pub extern "system" fn Java_com_duckchess_live_chess_RustChessCore_nativeAdbRunShell(
    mut env: JNIEnv<'_>,
    _class: JClass,
    host: JString,
    port: jint,
    key_der: JByteArray,
    command: JString,
) -> jstring {
    if !(1..=65535).contains(&port) {
        return std::ptr::null_mut();
    }
    let host: String = match env.get_string(&host) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let command: String = match env.get_string(&command) { Ok(value) => value.into(), Err(_) => return std::ptr::null_mut() };
    let key_der = match env.convert_byte_array(&key_der) { Ok(value) => value, Err(_) => return std::ptr::null_mut() };
    if command.len() > 16 * 1024 || command.contains('\0') {
        return env.new_string("ERR:invalid command length")
            .map_or(std::ptr::null_mut(), |value| value.into_raw());
    }
    let result = runtime_block_on(shell_impl(host, port as u16, key_der, command));
    let message = match result {
        Ok(output) => output,
        Err(error) => format!("ERR:{error}"),
    };
    env.new_string(message).map_or(std::ptr::null_mut(), |value| value.into_raw())
}
